// JNI bridge for com.example.stemdj.NativeBridge
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "AudioPlayer.h"
#include "BeatTracker.h"
#include "WavIO.h"
#include "DemucsBackend.h"
#include "OnnxBackend.h"
#include "Pcm.h"
#include "Resampler.h"
#include "Separator.h"

using namespace stemdj;
using karaoke::P;
using karaoke::Pcm;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "StemDJ", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "StemDJ", __VA_ARGS__)

namespace {

struct Native {
    AudioPlayer player;
    std::mutex controlMutex;  // serialises loadTrack/collectGarbage (SPSC consumer side)
    std::mutex sepMutex;      // one separation at a time
    // Engine 0: demucs.cpp (hand-written layers, Eigen)
    // Engine 1: ONNX Runtime (demucs.onnx). Only one model is kept in memory.
    std::unique_ptr<DemucsBackend> demucs;
    std::unique_ptr<OnnxBackend> onnx;
    bool onnxWantsNpu = false;
    std::string onnxConfig;
    std::string onnxPath;
    std::string cacheDir;
    std::string qnnPluginPath;  // libonnxruntime_providers_qnn.so in the app's lib dir
    std::atomic<bool> cancel{false};
    std::string lastError;  // separatePcm's, for lastError()
};

// Engine ids from Kotlin (Engine.id): 0 = demucs.cpp (the default path below),
constexpr int kEngineOnnx = 1;
constexpr int kEngineNpu = 2;  // ONNX Runtime + QNN (Hexagon NPU), CPU fallback

int workerCores(int cores) { return cores > 3 ? cores - 2 : 1; }

// Splits StemDJ's own keys out of an NPU config before the rest goes to QNN:
//   stemdj_npu_parts=0,3,4  -> parts that run on the NPU (others on the CPU)
//   stemdj_only_part=2      -> probe: compile just this part
void applyStemdjKeys(OnnxOptions& o, int* onlyPart) {
    std::vector<std::pair<std::string, std::string>> rest;
    for (auto& kv : o.qnnOptions) {
        if (kv.first == "stemdj_npu_parts") {
            std::string v = kv.second;
            size_t pos = 0;
            while (pos < v.size()) {
                size_t end = v.find(',', pos);
                if (end == std::string::npos) end = v.size();
                if (end > pos) o.npuParts.push_back(std::atoi(v.substr(pos, end - pos).c_str()));
                pos = end + 1;
            }
            if (o.npuParts.empty()) o.npuParts.push_back(-1);  // explicit "none"
        } else if (kv.first == "stemdj_only_part") {
            if (onlyPart) *onlyPart = std::atoi(kv.second.c_str());
        } else if (kv.first == "stemdj_bench") {
            o.benchRun = kv.second == "1";
        } else if (kv.first == "stemdj_cpu") {
            o.cpuOnly = kv.second == "1";
        } else if (kv.first.rfind("stemdj_", 0) == 0) {
            // app-level keys (e.g. stemdj_model): never pass them to QNN
        } else {
            rest.push_back(kv);
        }
    }
    o.qnnOptions = rest;
}

// "k=v;k=v" -> pairs (QNN provider options chosen by the NPU probe).
std::vector<std::pair<std::string, std::string>> parseOptions(const std::string& s) {
    std::vector<std::pair<std::string, std::string>> out;
    size_t pos = 0;
    while (pos < s.size()) {
        size_t end = s.find(';', pos);
        if (end == std::string::npos) end = s.size();
        const std::string item = s.substr(pos, end - pos);
        const size_t eq = item.find('=');
        if (eq != std::string::npos && eq > 0) out.emplace_back(item.substr(0, eq), item.substr(eq + 1));
        pos = end + 1;
    }
    return out;
}

Native* N(jlong h) { return reinterpret_cast<Native*>(h); }

// Peak memory per parallel separation window. CI memory-profile (20 s windows):
// 1 worker 2067 MB, 2 workers 3613 MB, 4 workers 5852 MB  ->  ~1.6 GB each.
// Speed barely improves past 2 workers (memory-bandwidth bound), so cap at 2.
constexpr long kMbPerWorker = 1700;
constexpr int kMaxWorkers = 2;

long memAvailableMb() {
    FILE* f = std::fopen("/proc/meminfo", "r");
    if (!f) return -1;
    char line[256];
    long kb = -1;
    while (std::fgets(line, sizeof line, f))
        if (std::sscanf(line, "MemAvailable: %ld kB", &kb) == 1) break;
    std::fclose(f);
    return kb < 0 ? -1 : kb / 1024;
}

// Parallel windows limited by cores (leave 2 for audio/UI) *and* memory:
// use at most half of what is currently available, so Android's low-memory
// killer doesn't take the app down mid-separation.
int pickThreads(int cores, long availMb) {
    const int byCores = std::min(cores > 3 ? cores - 2 : 1, kMaxWorkers);
    if (availMb <= 0) return 1;
    const long byMem = (availMb / 2) / kMbPerWorker;
    return static_cast<int>(std::clamp<long>(byMem, 1, byCores));
}

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

jstring jstr(JNIEnv* env, const std::string& s) { return s.empty() ? nullptr : env->NewStringUTF(s.c_str()); }

}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_example_stemdj_NativeBridge_##name

FN(jlong, create)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new Native()); }

FN(void, destroy)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    n->cancel = true;
    {   // wait for a running separation to notice the cancel flag
        std::lock_guard<std::mutex> g(n->sepMutex);
    }
    n->player.stop();
    delete n;
}

FN(jboolean, start)(JNIEnv*, jobject, jlong h) { return N(h)->player.start(); }
FN(void, stop)(JNIEnv*, jobject, jlong h) { N(h)->player.stop(); }

// ------------------------------------------------------------------ separation

// Loads the model for `engine`, freeing the other engine's model.
// Returns null on success, else an error message.
FN(jstring, loadModel)(JNIEnv* env, jobject, jlong h, jint engine, jstring path, jstring npuConfig) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    const std::string p = str(env, path);
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    std::string err;
    try {
        if (engine == kEngineOnnx || engine == kEngineNpu) {
            const bool npu = engine == kEngineNpu;
            n->demucs.reset();
            const std::string cfg = npu ? str(env, npuConfig) : std::string();
            if (n->onnx && n->onnx->isLoaded() && n->onnxWantsNpu == npu && n->onnxConfig == cfg &&
                n->onnxPath == p) return nullptr;
            n->onnx.reset();  // free the previous session before building a new one
            LOGI("loadModel[%s]: %s", npu ? "npu" : "onnx", p.c_str());
            OnnxOptions o;
            o.intraOpThreads = workerCores(cores);
            o.useNpu = npu;
            o.qnnOptions = parseOptions(cfg);
            applyStemdjKeys(o, nullptr);
            o.qnnPluginPath = n->qnnPluginPath;
            o.cacheDir = n->cacheDir;
            if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/ort_log.txt";
            auto b = std::make_unique<OnnxBackend>();
            const bool ok = b->load(p, o, &err);
            LOGI("onnx load report:\n%s", b->diagnostics().c_str());
            if (!ok) {
                LOGE("loadModel[onnx] failed: %s", err.c_str());
                return env->NewStringUTF(("ONNX 模型載入失敗: " + err).c_str());
            }
            n->onnx = std::move(b);
            n->onnxWantsNpu = npu;
            n->onnxConfig = cfg;
            n->onnxPath = p;
        } else {
            n->onnx.reset();
            if (n->demucs && n->demucs->isLoaded()) return nullptr;
            LOGI("loadModel[demucs.cpp]: %s", p.c_str());
            auto b = std::make_unique<DemucsBackend>();
            if (!b->load(p)) {
                LOGE("loadModel[demucs.cpp] failed");
                return env->NewStringUTF("demucs.cpp 模型載入失敗");
            }
            n->demucs = std::move(b);
        }
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("載入模型時記憶體不足");
    }
    LOGI("loadModel ok");
    return nullptr;
}

// Blocking: call from a background thread. Returns null on success, else error text.
FN(jstring, separate)(JNIEnv* env, jobject, jlong h, jint engine, jstring inWav, jstring outDir,
                      jobject listener) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    n->cancel = false;
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    SeparateOptions opt;
    SeparatorBackend* backend = nullptr;
    if (engine == kEngineOnnx || engine == kEngineNpu) {
        if (!n->onnx || !n->onnx->isLoaded()) return env->NewStringUTF("model not loaded");
        backend = n->onnx.get();
        opt.threads = 1;  // ORT already uses all worker cores inside each run
        LOGI("separate[onnx%s]: start, %d cores", n->onnx->npuActive() ? "+npu" : "", cores);
    } else {
        if (!n->demucs || !n->demucs->isLoaded()) return env->NewStringUTF("model not loaded");
        backend = n->demucs.get();
        // Parallel windows limited by cores and free memory (see pickThreads).
        const long availMb = memAvailableMb();
        opt.threads = pickThreads(cores, availMb);
        // With a single window at a time, let Eigen use the spare cores instead.
        n->demucs->setIntraOpThreads(opt.threads > 1 ? 1 : workerCores(cores));
        LOGI("separate[demucs.cpp]: start, %d cores, %ld MB available, %d worker threads", cores,
             availMb, opt.threads);
    }
    const auto t0 = std::chrono::steady_clock::now();

    jmethodID onProgress = nullptr;
    if (listener) onProgress = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(F)V");
    float lastSent = -1.0f;
    auto progress = [&](float p) {
        if (!onProgress || (p - lastSent < 0.002f && p < 1.0f)) return;  // throttle
        if (static_cast<int>(p * 20) != static_cast<int>(lastSent * 20)) LOGI("separate: %.0f%%", p * 100);
        lastSent = p;
        env->CallVoidMethod(listener, onProgress, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    };

    try {
        std::string err = separateWavFile(*backend, str(env, inWav), str(env, outDir),
                                          opt, progress, &n->cancel);
        const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        LOGI("separate: done in %.1f s (%s)", secs, err.empty() ? "ok" : err.c_str());
        return jstr(env, err);
    } catch (const Cancelled&) {
        LOGI("separate: cancelled");
        return env->NewStringUTF("cancelled");
    } catch (const std::bad_alloc&) {
        LOGE("separate: out of memory");
        return env->NewStringUTF("out of memory");
    } catch (const std::exception& e) {
        return env->NewStringUTF(e.what());
    }
}

// Blocking (background thread): the song in memory (Pcm) -> its stems as new Pcm handles
// (drums, bass, other, vocals[, guitar, piano]; the caller frees them). No WAV is written.
// Null on failure: lastError() says why ("cancelled"...).
FN(jlongArray, separatePcm)(JNIEnv* env, jobject, jlong h, jint engine, jlong src, jobject listener) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    n->cancel = false;
    n->lastError.clear();
    Pcm* in = P(src);
    if (!in || in->frames() < 2) { n->lastError = "沒有聲音"; return nullptr; }
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    SeparateOptions opt;
    SeparatorBackend* backend = nullptr;
    if (engine == kEngineOnnx || engine == kEngineNpu) {
        if (!n->onnx || !n->onnx->isLoaded()) { n->lastError = "model not loaded"; return nullptr; }
        backend = n->onnx.get();
        opt.threads = 1;
    } else {
        if (!n->demucs || !n->demucs->isLoaded()) { n->lastError = "model not loaded"; return nullptr; }
        backend = n->demucs.get();
        const long availMb = memAvailableMb();
        opt.threads = pickThreads(cores, availMb);
        n->demucs->setIntraOpThreads(opt.threads > 1 ? 1 : workerCores(cores));
    }
    jmethodID onProgress = nullptr;
    if (listener) onProgress = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(F)V");
    float lastSent = -1.0f;
    auto progress = [&](float p) {
        if (!onProgress || (p - lastSent < 0.002f && p < 1.0f)) return;  // throttle
        lastSent = p;
        env->CallVoidMethod(listener, onProgress, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    };
    const auto t0 = std::chrono::steady_clock::now();
    std::vector<jlong> out;
    try {
        const int64_t frames = in->frames();
        std::vector<float> L(static_cast<size_t>(frames)), R(static_cast<size_t>(frames));
        for (int64_t i = 0; i < frames; ++i) {
            L[i] = in->data[2 * i] * (1.0f / 32768.0f);
            R[i] = in->data[2 * i + 1] * (1.0f / 32768.0f);
        }
        if (std::abs(in->rate - 44100.0) > 0.5) {
            L = resample(L.data(), frames, in->rate, 44100.0);
            R = resample(R.data(), frames, in->rate, 44100.0);
        }
        std::unique_ptr<TrackData> t = separate(*backend, L.data(), R.data(), static_cast<int64_t>(std::min(L.size(), R.size())),
                                                opt, progress, &n->cancel);
        L = {};
        R = {};
        if (!t || t->numStems < 1) { n->lastError = "分軌失敗"; return nullptr; }
        for (int s = 0; s < t->numStems; ++s) {
            auto p = std::make_unique<Pcm>();
            p->rate = t->sampleRate;
            p->data = std::move(t->pcm[static_cast<size_t>(s)]);
            p->data.resize(static_cast<size_t>(t->length) * 2);
            out.push_back(reinterpret_cast<jlong>(p.release()));
        }
    } catch (const Cancelled&) {
        n->lastError = "cancelled";
    } catch (const std::bad_alloc&) {
        n->lastError = "out of memory";
    } catch (const std::exception& e) {
        n->lastError = e.what();
    }
    if (!n->lastError.empty()) {
        for (jlong p : out) delete P(p);
        return nullptr;
    }
    LOGI("separatePcm: done in %.1f s, %zu stems",
         std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(), out.size());
    jlongArray r = env->NewLongArray(static_cast<jsize>(out.size()));
    env->SetLongArrayRegion(r, 0, static_cast<jsize>(out.size()), out.data());
    return r;
}

FN(jstring, lastError)(JNIEnv* env, jobject, jlong h) { return jstr(env, N(h)->lastError); }

// Where to cache compiled NPU graphs, and where the QNN skel libraries live
// (the Hexagon DSP loads them via ADSP_LIBRARY_PATH).
FN(void, setPaths)(JNIEnv* env, jobject, jlong h, jstring cacheDir, jstring nativeLibDir) {
    Native* n = N(h);
    n->cacheDir = str(env, cacheDir);
    const std::string libDir = str(env, nativeLibDir);
    const std::string plugin = libDir + "/libonnxruntime_providers_qnn.so";
    if (FILE* f = std::fopen(plugin.c_str(), "rb")) {  // only packaged on arm64
        std::fclose(f);
        n->qnnPluginPath = plugin;
    }
    const std::string adsp = libDir +
                             ";/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp";
    setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
}

// Report of the last ONNX model load (NPU status etc.), or "" if none.
FN(jstring, engineInfo)(JNIEnv* env, jobject, jlong h) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    std::string s;
    if (n->onnx) s = (n->onnx->npuActive() ? "NPU 啟用\n" : "CPU\n") + n->onnx->diagnostics();
    return env->NewStringUTF(s.c_str());
}

// NPU probe (runs in the isolated :npuprobe process, so a crash inside the
// Qualcomm stack only kills that process). Loads the model with `config`
// without caching, then separates 10 s of noise and reports timings.
// First line: "RESULT npu=<0|1> load=<s> infer=<s>" or "RESULT error=...".
FN(jstring, probeNpu)(JNIEnv* env, jobject, jlong h, jstring modelPath, jstring config) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->sepMutex);
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
    OnnxOptions o;
    o.intraOpThreads = workerCores(cores);
    o.useNpu = true;
    o.useContextCache = true;  // hybrid run loads the graphs the part probes cached
    o.qnnOptions = parseOptions(str(env, config));
    int onlyPart = -1;
    applyStemdjKeys(o, &onlyPart);
    o.qnnPluginPath = n->qnnPluginPath;
    o.cacheDir = n->cacheDir;
    if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/probe_log.txt";
    if (onlyPart >= 0) {
        o.useContextCache = true;  // the per-part probe fills the compiled-graph cache
        std::string r = OnnxBackend::probePart(str(env, modelPath), onlyPart, o);
        LOGI("probePart: %s", r.substr(0, r.find('\n')).c_str());
        return env->NewStringUTF(r.c_str());
    }
    std::string err;
    std::string out;
    try {
        OnnxBackend b;
        const auto t0 = std::chrono::steady_clock::now();
        const bool ok = b.load(str(env, modelPath), o, &err);
        const double loadS = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if (!ok) {
            out = "RESULT error=" + err + "\n";
        } else {
            const int64_t len = 441000;  // 10 s at 44.1 kHz
            std::vector<float> L(len), R(len), res(static_cast<size_t>(b.numStems()) * 2 * len);
            uint32_t x = 12345;
            for (int64_t i = 0; i < len; ++i) {
                x = x * 1664525u + 1013904223u;
                L[i] = R[i] = (static_cast<float>(x >> 8) / 16777216.0f - 0.5f) * 0.2f;
            }
            const auto t1 = std::chrono::steady_clock::now();
            b.process(L.data(), R.data(), len, res.data(), nullptr);
            const double inferS = std::chrono::duration<double>(std::chrono::steady_clock::now() - t1).count();
            char buf[160];
            std::snprintf(buf, sizeof buf, "RESULT npu=%d load=%.1f infer=%.2f\n", b.npuActive() ? 1 : 0,
                          loadS, inferS);
            // Surface "NPU parts: x/y" from the load report on the first lines.
            out = buf;
        }
        out += b.diagnostics();
    } catch (const std::exception& e) {
        out = std::string("RESULT error=") + e.what() + "\n";
    }
    LOGI("probeNpu: %s", out.substr(0, out.find('\n')).c_str());
    return env->NewStringUTF(out.c_str());
}

// Tiny-model NPU reachability check (isolated :npuprobe process).
FN(jstring, probeTiny)(JNIEnv* env, jobject, jlong h, jstring modelPath) {
    Native* n = N(h);
    OnnxOptions o;
    o.useNpu = true;
    o.qnnPluginPath = n->qnnPluginPath;
    if (!n->cacheDir.empty()) o.logFile = n->cacheDir + "/probe_log.txt";
    std::string out = OnnxBackend::probeTiny(str(env, modelPath), o);
    if (n->qnnPluginPath.empty()) out += "(no QNN plugin in this build/ABI)\n";
    LOGI("probeTiny: %s", out.substr(0, out.find('\n')).c_str());
    return env->NewStringUTF(out.c_str());
}

FN(void, cancelSeparation)(JNIEnv*, jobject, jlong h) { N(h)->cancel = true; }

// ------------------------------------------------------------------ decks

// Blocking file I/O: call from a background thread. Returns null on success.
FN(jstring, loadStems)(JNIEnv* env, jobject, jlong h, jint deck, jobjectArray paths) {
    Native* n = N(h);
    const int count = env->GetArrayLength(paths);
    std::vector<std::string> p(count);
    for (int i = 0; i < count; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        p[i] = str(env, js);
        env->DeleteLocalRef(js);
    }
    std::string err;
    std::unique_ptr<TrackData> track;
    try {
        track = loadStemFiles(p.data(), count, &err);
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("out of memory");
    }
    if (!track) {
        LOGE("loadStems failed: %s", err.c_str());
        return env->NewStringUTF(err.empty() ? "load failed" : err.c_str());
    }
    LOGI("loadStems: deck %d, %lld frames @ %.0f Hz", deck, static_cast<long long>(track->length), track->sampleRate);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->deck(deck).loadTrack(std::move(track));
    return nullptr;
}

// A deck from memory: one Pcm per stem (copied; they stay the caller's). No WAV in between.
FN(jstring, loadStemsPcm)(JNIEnv* env, jobject, jlong h, jint deck, jlongArray pcms) {
    Native* n = N(h);
    const int count = std::clamp<int>(env->GetArrayLength(pcms), 1, kMaxStems);
    std::vector<jlong> hs(static_cast<size_t>(count));
    env->GetLongArrayRegion(pcms, 0, count, hs.data());
    auto track = std::make_unique<TrackData>();
    try {
        track->numStems = count;
        for (int s = 0; s < count; ++s) {
            Pcm* p = P(hs[static_cast<size_t>(s)]);
            if (!p || p->frames() < 2) return env->NewStringUTF("沒有聲音");
            if (s == 0) {
                track->sampleRate = p->rate;
                track->length = p->frames();
            } else {
                if (std::abs(p->rate - track->sampleRate) > 0.5) return env->NewStringUTF("stems have different sample rates");
                track->length = std::min(track->length, p->frames());
            }
            track->pcm[static_cast<size_t>(s)] = p->data;
        }
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("out of memory");
    }
    LOGI("loadStemsPcm: deck %d, %d stems, %lld frames @ %.0f Hz", deck, count, static_cast<long long>(track->length), track->sampleRate);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->deck(deck).loadTrack(std::move(track));
    return nullptr;
}

FN(void, collectGarbage)(JNIEnv*, jobject, jlong h) {
    Native* n = N(h);
    std::lock_guard<std::mutex> g(n->controlMutex);
    n->player.engine()->collectGarbage();
}

#define DECK(h, d) N(h)->player.engine()->deck(d)

FN(void, setPlaying)(JNIEnv*, jobject, jlong h, jint d, jboolean v) { DECK(h, d).setPlaying(v); }
FN(void, seek)(JNIEnv*, jobject, jlong h, jint d, jdouble s) { DECK(h, d).seekSeconds(s); }
FN(void, setRate)(JNIEnv*, jobject, jlong h, jint d, jfloat r) { DECK(h, d).setRate(r); }
FN(void, setKeylock)(JNIEnv*, jobject, jlong h, jint d, jboolean on) { DECK(h, d).setKeylock(on); }
FN(void, setScratch)(JNIEnv*, jobject, jlong h, jint d, jboolean on) { DECK(h, d).setScratch(on); }
FN(void, setScratchVelocity)(JNIEnv*, jobject, jlong h, jint d, jfloat v) { DECK(h, d).setScratchVelocity(v); }
FN(void, setBend)(JNIEnv*, jobject, jlong h, jint d, jfloat b) { DECK(h, d).setBend(b); }
FN(void, setDeckGain)(JNIEnv*, jobject, jlong h, jint d, jfloat g) { DECK(h, d).setGain(g); }
FN(void, setStemGain)(JNIEnv*, jobject, jlong h, jint d, jint s, jfloat g) { DECK(h, d).setStemGain(s, g); }
FN(void, setStemMute)(JNIEnv*, jobject, jlong h, jint d, jint s, jboolean m) { DECK(h, d).setStemMute(s, m); }
FN(void, setStemSolo)(JNIEnv*, jobject, jlong h, jint d, jint s, jboolean v) { DECK(h, d).setStemSolo(s, v); }
FN(void, setCrossfader)(JNIEnv*, jobject, jlong h, jfloat x) { N(h)->player.engine()->setCrossfader(x); }
FN(void, setMasterGain)(JNIEnv*, jobject, jlong h, jfloat g) { N(h)->player.engine()->setMasterGain(g); }

// out = [positionSec, durationSec, isPlaying(0/1), peak, isLoaded(0/1), bpmNow, syncFactor]
FN(void, getDeckState)(JNIEnv* env, jobject, jlong h, jint d, jfloatArray out) {
    Deck& dk = DECK(h, d);
    const jfloat v[9] = {static_cast<jfloat>(dk.positionSeconds()),
                         static_cast<jfloat>(dk.durationSeconds()),
                         dk.isPlaying() ? 1.0f : 0.0f, dk.peak(), dk.isLoaded() ? 1.0f : 0.0f,
                         dk.currentBpm(), dk.syncFactor(),
                         static_cast<jfloat>(dk.loopStartSec()), static_cast<jfloat>(dk.loopEndSec())};
    env->SetFloatArrayRegion(out, 0, std::min<jsize>(9, env->GetArrayLength(out)), v);
}

// Beats of audio in memory (a drums stem, or the mix): as analyzeBeats.
FN(jdoubleArray, analyzeBeatsPcm)(JNIEnv* env, jobject, jlong pcm) {
    Pcm* p = P(pcm);
    if (!p || p->frames() < 2) return nullptr;
    const int64_t n = p->frames();
    std::vector<float> mono(static_cast<size_t>(n));
    for (int64_t i = 0; i < n; ++i) mono[i] = (p->data[2 * i] + p->data[2 * i + 1]) * (0.5f / 32768.0f);
    const stemdj::BeatInfo r = stemdj::trackBeats(mono.data(), n, p->rate);
    if (r.beats.size() < 4) return nullptr;
    std::vector<jdouble> v;
    v.reserve(r.beats.size() + 2);
    v.push_back(r.downbeat);
    v.push_back(r.bpm);
    v.insert(v.end(), r.beats.begin(), r.beats.end());
    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(v.size()));
    if (out) env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
    return out;
}

// Beats of a drums stem: [downbeat, bpm, beat1, beat2, ...] (seconds), or null.
FN(jdoubleArray, analyzeBeats)(JNIEnv* env, jobject, jstring jpath) {
    const char* p = env->GetStringUTFChars(jpath, nullptr);
    const std::string path = p ? p : "";
    if (p) env->ReleaseStringUTFChars(jpath, p);
    stemdj::AudioBuffer buf;
    if (!stemdj::readWav(path, buf) || buf.channels.empty()) return nullptr;
    const int64_t n = buf.frames();
    std::vector<float> mono(static_cast<size_t>(n), 0.f);
    const float g = 1.0f / static_cast<float>(buf.channels.size());
    for (const auto& ch : buf.channels)
        for (int64_t i = 0; i < n; ++i) mono[i] += g * ch[i];
    buf.channels.clear();
    const stemdj::BeatInfo r = stemdj::trackBeats(mono.data(), n, buf.sampleRate);
    if (r.beats.size() < 4) return nullptr;
    std::vector<jdouble> v;
    v.reserve(r.beats.size() + 2);
    v.push_back(r.downbeat);
    v.push_back(r.bpm);
    v.insert(v.end(), r.beats.begin(), r.beats.end());
    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(v.size()));
    if (out) env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
    return out;
}

FN(void, setBeatGrid)(JNIEnv* env, jobject, jlong h, jint d, jdoubleArray jbeats, jint downbeat) {
    std::vector<double> beats;
    if (jbeats) {
        beats.resize(env->GetArrayLength(jbeats));
        env->GetDoubleArrayRegion(jbeats, 0, static_cast<jsize>(beats.size()), beats.data());
    }
    DECK(h, d).setBeatGrid(std::move(beats), downbeat);
}

FN(void, setSync)(JNIEnv*, jobject, jlong h, jint d, jboolean on) { DECK(h, d).setSync(on); }
FN(jboolean, loopBeats)(JNIEnv*, jobject, jlong h, jint d, jdouble beats) { return DECK(h, d).loopBeats(beats); }
FN(void, setLoop)(JNIEnv*, jobject, jlong h, jint d, jdouble s, jdouble e) { DECK(h, d).setLoop(s, e); }
FN(void, clearLoop)(JNIEnv*, jobject, jlong h, jint d) { DECK(h, d).clearLoop(); }
