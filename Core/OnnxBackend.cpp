#include "OnnxBackend.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <functional>
#include <unordered_map>
#include <vector>

#include "third_party/demucs_onnx/demucs.hpp"

namespace stemdj {

namespace {

bool readFile(const std::string& path, std::vector<char>& bytes, std::string* error) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) {
        if (error) *error = "cannot open " + path;
        return false;
    }
    bytes.resize(static_cast<size_t>(f.tellg()));
    f.seekg(0);
    f.read(bytes.data(), static_cast<std::streamsize>(bytes.size()));
    if (!f) {
        if (error) *error = "cannot read " + path;
        return false;
    }
    return true;
}

bool fileExists(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    return static_cast<bool>(f);
}

// Collects ORT log lines that matter for diagnosing NPU use, and optionally
// mirrors everything to a file (flushed per line: survives native crashes).
struct LogSink {
    std::mutex m;
    std::string text;
    FILE* file = nullptr;
    long fileBytes = 0;

    ~LogSink() {
        if (file) std::fclose(file);
    }
    void toFile(const std::string& line) {  // caller holds m
        if (!file || fileBytes > 2 * 1024 * 1024) return;
        fileBytes += static_cast<long>(line.size()) + 1;
        std::fputs(line.c_str(), file);
        std::fputc('\n', file);
        std::fflush(file);
    }
    void step(const std::string& line) {
        std::lock_guard<std::mutex> g(m);
        toFile("[stemdj] " + line);
    }
};

void ORT_API_CALL ortLog(void* param, OrtLoggingLevel severity, const char* /*category*/,
                         const char* /*logid*/, const char* /*codeLocation*/, const char* message) {
    auto* sink = static_cast<LogSink*>(param);
    const std::string msg = message ? message : "";
    const bool relevant = severity >= ORT_LOGGING_LEVEL_WARNING ||
                          msg.find("QNN") != std::string::npos ||
                          msg.find("partition") != std::string::npos ||
                          msg.find("nodes") != std::string::npos;
    std::lock_guard<std::mutex> g(sink->m);
    sink->toFile(msg);
    if (relevant && sink->text.size() < 6000) sink->text += msg + "\n";
}

std::unordered_map<std::string, std::string> qnnProviderOptions(const OnnxOptions& o) {
    std::unordered_map<std::string, std::string> qnn;
    if (o.qnnOptions.empty()) {
        qnn = {{"htp_performance_mode", "burst"},
               {"enable_htp_fp16_precision", "1"}};  // fp32 model, fp16 on the HTP
    } else {
        for (const auto& kv : o.qnnOptions) qnn[kv.first] = kv.second;
    }
    qnn["backend_path"] = "libQnnHtp.so";
    return qnn;
}

// Adds the QNN execution provider to `so`: through Qualcomm's plugin library
// when one is given (registered once per process), else ORT's built-in QNN.
void appendQnn(Ort::Env& env, Ort::SessionOptions& so, const OnnxOptions& o,
               const std::unordered_map<std::string, std::string>& qnn, std::string& report) {
    if (o.qnnPluginPath.empty()) {
        so.AppendExecutionProvider("QNN", qnn);
        return;
    }
    // Registration lives in ORT's environment, which is recreated when all
    // Env handles are gone, so register every time and tolerate "already registered".
    try {
        env.RegisterExecutionProviderLibrary("QNNExecutionProvider", o.qnnPluginPath);
        report += "QNN plugin registered: " + o.qnnPluginPath + "\n";
    } catch (const Ort::Exception& e) {
        report += std::string("QNN plugin register: ") + e.what() + "\n";
    }
    std::vector<Ort::ConstEpDevice> qnnDevices, npuDevices;
    for (const auto& d : env.GetEpDevices()) {
        const std::string ep = d.EpName();
        const int type = static_cast<int>(d.Device().Type());
        report += "ep device: " + ep + " (" + d.EpVendor() + "), hw type " + std::to_string(type) + "\n";
        if (ep == "QNNExecutionProvider") {
            qnnDevices.push_back(d);
            if (d.Device().Type() == OrtHardwareDeviceType_NPU) npuDevices.push_back(d);
        }
    }
    if (qnnDevices.empty()) throw std::runtime_error("QNN plugin loaded but reported no device");
    so.AppendExecutionProvider_V2(env, npuDevices.empty() ? qnnDevices : npuDevices, qnn);
}

}  // namespace

struct OnnxBackend::Impl {
    LogSink log;  // declared before model: the Env (inside model) logs into it
    demucsonnx::demucs_model model;
    bool loaded = false;
    bool npu = false;
    std::string report;

    void resetModelNames() {
        model.sess.reset();
        model.input_names.clear();
        model.output_names.clear();
        model.input_names_ptrs.clear();
        model.output_names_ptrs.clear();
    }
};

namespace {

bool endsWith(const std::string& s, const std::string& suffix) {
    return s.size() >= suffix.size() && s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

// A ".txt" model path is a manifest of a split model:
//   inputs <names...> / outputs <names...> / part <file> (one line per part)
struct Manifest {
    std::vector<std::string> inputs, outputs, parts;
};

bool readManifest(const std::string& path, Manifest& m, std::string* error) {
    std::ifstream f(path);
    if (!f) {
        if (error) *error = "cannot open " + path;
        return false;
    }
    const std::string dir = path.substr(0, path.find_last_of('/') + 1);
    std::string line;
    while (std::getline(f, line)) {
        std::istringstream ls(line);
        std::string key, word;
        ls >> key;
        if (key == "inputs") {
            while (ls >> word) m.inputs.push_back(word);
        } else if (key == "outputs") {
            while (ls >> word) m.outputs.push_back(word);
        } else if (key == "part" && (ls >> word)) {
            m.parts.push_back(dir + word);
        }
    }
    if (m.inputs.empty() || m.outputs.empty() || m.parts.empty()) {
        if (error) *error = "bad model manifest " + path;
        return false;
    }
    return true;
}

std::vector<std::string> partFiles(const std::string& modelPath) {
    if (!endsWith(modelPath, ".txt")) return {modelPath};
    Manifest m;
    readManifest(modelPath, m, nullptr);
    return m.parts;
}

std::string ctxFile(const std::string& base, int part) { return base + "_p" + std::to_string(part) + ".onnx"; }

std::string qnnOptionKey(const OnnxOptions& o) {
    std::string k;
    for (const auto& kv : o.qnnOptions) k += kv.first + "=" + kv.second + ";";
    return k.empty() ? "(defaults)" : k;
}

// Compiled-graph cache prefix. Depends on the QNN options and the model: a
// graph compiled with other settings must not be reused. Shared by the
// per-part probe (which fills the cache) and normal loads (which use it).
std::string ctxBaseFor(const OnnxOptions& o, const std::string& modelPath) {
    if (o.cacheDir.empty() || !o.useContextCache) return "";
    return o.cacheDir + "/htdemucs_qnn_" +
           std::to_string(std::hash<std::string>{}(qnnOptionKey(o) + "|" + modelPath) % 1000000);
}

}  // namespace

// Creates the session(s) for a single .onnx model or a split-model manifest.
// `options(i, file)` returns the session options and the file to load for
// part i (it may substitute a cached compiled-context file).
// Signature of the optional per-part fallback: options to retry part i on the CPU.
using CpuFallbackFn = std::function<std::pair<Ort::SessionOptions, std::string>(int, const std::string&)>;

template <typename OptionsFn>
static bool loadFilesImpl(demucsonnx::demucs_model& model, LogSink& log, const std::string& modelPath,
                          const OptionsFn& options, std::string* error,
                          const CpuFallbackFn& cpuFallback = nullptr, std::vector<int>* onCpu = nullptr) {
    model.sess.reset();
    model.parts.clear();
    model.input_names.clear();
    model.output_names.clear();
    model.input_names_ptrs.clear();
    model.output_names_ptrs.clear();

    if (!endsWith(modelPath, ".txt")) {
        auto opt = options(0, modelPath);
        std::vector<char> bytes;
        if (!readFile(opt.second, bytes, error)) return false;
        log.step("creating session: " + opt.second);
        const bool ok = demucsonnx::load_model(bytes, model, opt.first);
        log.step(std::string("session ") + (ok ? "ok" : "failed"));
        if (!ok && error) *error = "unexpected model outputs";
        return ok;
    }

    Manifest m;
    if (!readManifest(modelPath, m, error)) return false;
    Ort::AllocatorWithDefaultOptions alloc;
    for (size_t i = 0; i < m.parts.size(); ++i) {
        auto opt = options(static_cast<int>(i), m.parts[i]);
        log.step("part " + std::to_string(i) + "/" + std::to_string(m.parts.size()) +
                 ": creating session from " + opt.second);
        demucsonnx::model_part part;
        try {
            part.sess = std::make_unique<Ort::Session>(model.env, opt.second.c_str(), opt.first);
        } catch (const Ort::Exception& e) {
            if (!cpuFallback) throw;
            // e.g. QNN_COMMON_ERROR_MEM_ALLOC once earlier parts filled the NPU:
            // run just this part on the CPU instead of giving up on the NPU.
            log.step("part " + std::to_string(i) + ": NPU failed (" + e.what() + "), using CPU");
            auto cpu = cpuFallback(static_cast<int>(i), m.parts[i]);
            part.sess = std::make_unique<Ort::Session>(model.env, cpu.second.c_str(), cpu.first);
            if (onCpu) onCpu->push_back(static_cast<int>(i));
        }
        for (size_t k = 0; k < part.sess->GetInputCount(); ++k)
            part.in.push_back(part.sess->GetInputNameAllocated(k, alloc).get());
        for (size_t k = 0; k < part.sess->GetOutputCount(); ++k)
            part.out.push_back(part.sess->GetOutputNameAllocated(k, alloc).get());
        log.step("part " + std::to_string(i) + ": ok");
        model.parts.push_back(std::move(part));
    }
    for (auto& part : model.parts) {  // pointers after the vectors stopped moving
        for (auto& n : part.in) part.in_ptrs.push_back(n.c_str());
        for (auto& n : part.out) part.out_ptrs.push_back(n.c_str());
    }
    model.input_names = m.inputs;
    model.output_names = m.outputs;
    for (auto& n : model.input_names) model.input_names_ptrs.push_back(n.c_str());
    for (auto& n : model.output_names) model.output_names_ptrs.push_back(n.c_str());

    // nb_sources = dim 1 of the first model output, as in load_model().
    for (auto& part : model.parts)
        for (size_t k = 0; k < part.out.size(); ++k)
            if (part.out[k] == model.output_names[0]) {
                auto shape = part.sess->GetOutputTypeInfo(k).GetTensorTypeAndShapeInfo().GetShape();
                model.nb_sources = shape.size() > 1 ? static_cast<int>(shape[1]) : 0;
            }
    if (model.nb_sources <= 0) {
        if (error) *error = "cannot find model output " + model.output_names[0];
        return false;
    }
    return true;
}

OnnxBackend::OnnxBackend() : impl_(std::make_unique<Impl>()) {}
OnnxBackend::~OnnxBackend() = default;

bool OnnxBackend::isLoaded() const { return impl_->loaded; }
bool OnnxBackend::npuActive() const { return impl_->npu; }

std::string OnnxBackend::diagnostics() const {
    std::lock_guard<std::mutex> g(impl_->log.m);
    std::string s = impl_->report;
    if (!impl_->log.text.empty()) s += "--- onnxruntime ---\n" + impl_->log.text;
    return s;
}

bool OnnxBackend::load(const std::string& modelPath, int intraOpThreads, std::string* error,
                       bool lowMemory) {
    OnnxOptions o;
    o.intraOpThreads = intraOpThreads;
    o.lowMemory = lowMemory;
    return load(modelPath, o, error);
}


bool OnnxBackend::load(const std::string& modelPath, const OnnxOptions& o, std::string* error) {
    impl_ = std::make_unique<Impl>();
    Impl& im = *impl_;
    if (!o.logFile.empty()) im.log.file = std::fopen(o.logFile.c_str(), "w");
    im.log.step("load start: " + modelPath + (o.useNpu ? " (npu)" : " (cpu)"));
    try {
        im.model.env = Ort::Env(o.useNpu ? ORT_LOGGING_LEVEL_INFO : ORT_LOGGING_LEVEL_WARNING,
                                "stemdj", ortLog, &im.log);
    } catch (const std::exception& e) {
        if (error) *error = std::string("onnxruntime env: ") + e.what();
        return false;
    }

    auto baseOptions = [&] {
        Ort::SessionOptions so;
        so.SetIntraOpNumThreads(std::max(1, o.intraOpThreads));
        so.SetInterOpNumThreads(1);
        so.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        if (o.lowMemory) {
            so.DisableCpuMemArena();
            so.DisableMemPattern();
            so.AddConfigEntry("session.use_device_allocator_for_initializers", "1");
        }
        return so;
    };

    std::string err;
    if (o.useNpu) {
        // Per part: load its cached compiled NPU graph if there is one, else
        // compile it (and cache it). Compiling several large parts in one
        // process exhausts memory inside QNN's graph preparation (abort), so
        // the NPU test compiles each part in its own process first and normal
        // loads only deserialize cached graphs.
        const std::string ctxBase = ctxBaseFor(o, modelPath);
        im.log.step("qnn options: " + qnnOptionKey(o));
        auto isNpuPart = [&](int i) {
            return o.npuParts.empty() || std::find(o.npuParts.begin(), o.npuParts.end(), i) != o.npuParts.end();
        };
        std::vector<int> fellBack;
        int cached = 0, compiled = 0;
        try {
            im.loaded = loadFilesImpl(im.model, im.log, modelPath, [&](int i, const std::string& file) {
                Ort::SessionOptions so = baseOptions();
                if (!isNpuPart(i)) {
                    im.log.step("part " + std::to_string(i) + " -> CPU");
                    return std::make_pair(std::move(so), file);
                }
                appendQnn(im.model.env, so, o, qnnProviderOptions(o), im.report);
                const std::string ctx = ctxBase.empty() ? "" : ctxFile(ctxBase, i);
                if (!ctx.empty() && fileExists(ctx)) {
                    im.log.step("part " + std::to_string(i) + " -> NPU (cached)");
                    ++cached;
                    return std::make_pair(std::move(so), ctx);
                }
                im.log.step("part " + std::to_string(i) + " -> NPU (compile)");
                ++compiled;
                if (!ctx.empty()) {
                    so.AddConfigEntry("ep.context_enable", "1");
                    so.AddConfigEntry("ep.context_file_path", ctx.c_str());
                }
                return std::make_pair(std::move(so), file);
            }, &err, [&](int i, const std::string& file) {
                if (!ctxBase.empty()) std::remove(ctxFile(ctxBase, i).c_str());  // maybe a stale cache
                return std::make_pair(baseOptions(), file);
            }, &fellBack);
        } catch (const std::exception& e) {
            im.log.step(std::string("QNN exception: ") + e.what());
            im.report += std::string("NPU attempt failed: ") + e.what() + "\n";
            im.loaded = false;
        }
        if (im.loaded) {
            int requested = 0;
            const int total = std::max<int>(1, static_cast<int>(partFiles(modelPath).size()));
            for (int i = 0; i < total; ++i) requested += isNpuPart(i) ? 1 : 0;
            const int onNpu = requested - static_cast<int>(fellBack.size());
            im.report += "NPU parts: " + std::to_string(onNpu) + "/" + std::to_string(total) +
                         " (cached " + std::to_string(cached) + ", compiled " + std::to_string(compiled) + ")";
            if (!fellBack.empty()) {
                im.report += " (fell back to CPU:";
                for (int p : fellBack) im.report += " " + std::to_string(p);
                im.report += ")";
            }
            im.report += "\n";
            im.npu = onNpu > 0;
        }
        if (!im.loaded) im.report += "NPU unavailable -> running on CPU\n";
    }

    if (!im.loaded && o.useCoreML) {
        std::vector<int> fellBack;
        try {
            im.loaded = loadFilesImpl(im.model, im.log, modelPath, [&](int i, const std::string& file) {
                Ort::SessionOptions so = baseOptions();
                std::unordered_map<std::string, std::string> coreml = {
                    {"ModelFormat", "MLProgram"},
                    {"MLComputeUnits", "ALL"},
                    {"AllowLowPrecisionAccumulationOnGPU", "1"},
                };
                if (!o.cacheDir.empty()) coreml["ModelCacheDirectory"] = o.cacheDir + "/coreml";
                so.AppendExecutionProvider("CoreML", coreml);
                im.log.step("part " + std::to_string(i) + " -> Core ML");
                return std::make_pair(std::move(so), file);
            }, &err, [&](int, const std::string& file) {
                return std::make_pair(baseOptions(), file);
            }, &fellBack);
            if (im.loaded) {
                const int total = std::max<int>(1, static_cast<int>(partFiles(modelPath).size()));
                im.report += "Core ML parts: " + std::to_string(total - static_cast<int>(fellBack.size())) + "/" +
                             std::to_string(total) + "\n";
                im.npu = fellBack.size() < static_cast<size_t>(total);
            }
        } catch (const std::exception& e) {
            im.report += std::string("Core ML failed: ") + e.what() + " -> CPU\n";
            im.loaded = false;
        }
    }

    if (!im.loaded) {
        try {
            im.loaded = loadFilesImpl(im.model, im.log, modelPath, [&](int, const std::string& file) {
                return std::make_pair(baseOptions(), file);
            }, &err);
            im.report += "CPU: " + std::string(im.loaded ? "ok" : "failed") + "\n";
        } catch (const std::exception& e) {
            err = std::string("onnxruntime: ") + e.what();
            im.loaded = false;
        }
    }
    if (!im.loaded && error) *error = err;
    return im.loaded;
}

std::string OnnxBackend::probePart(const std::string& manifestPath, int part, const OnnxOptions& o) {
    LogSink sink;
    if (!o.logFile.empty()) sink.file = std::fopen(o.logFile.c_str(), "w");
    std::string report;
    try {
        Manifest m;
        std::string err;
        if (!readManifest(manifestPath, m, &err)) throw std::runtime_error(err);
        if (part < 0 || part >= static_cast<int>(m.parts.size())) throw std::runtime_error("no such part");
        sink.step("part probe " + std::to_string(part) + "/" + std::to_string(m.parts.size()) + ": " + m.parts[part]);
        Ort::Env env(ORT_LOGGING_LEVEL_INFO, "stemdj-part", ortLog, &sink);
        Ort::SessionOptions so;
        so.SetIntraOpNumThreads(std::max(1, o.intraOpThreads));
        so.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        so.DisableCpuMemArena();
        so.DisableMemPattern();
        if (!o.cpuOnly) appendQnn(env, so, o, qnnProviderOptions(o), report);
        // Cache the compiled graph where normal loads look for it.
        const std::string base = o.cpuOnly ? "" : ctxBaseFor(o, manifestPath);
        const std::string ctx = base.empty() ? "" : ctxFile(base, part);
        if (!ctx.empty()) {
            std::remove(ctx.c_str());
            so.AddConfigEntry("ep.context_enable", "1");
            so.AddConfigEntry("ep.context_file_path", ctx.c_str());
        }
        const auto t0 = std::chrono::steady_clock::now();
        Ort::Session sess(env, m.parts[part].c_str(), so);
        if (!ctx.empty()) report += fileExists(ctx) ? "cached compiled graph\n" : "compiled graph NOT cached\n";
        const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        sink.step("part session ok");
        double runSecs = -1;
        if (o.benchRun) {
            // Zero inputs of the (static) input shapes; first run warms up, second is timed.
            Ort::AllocatorWithDefaultOptions alloc;
            Ort::MemoryInfo mem = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
            std::vector<std::string> inNames, outNames;
            std::vector<std::vector<float>> bufs;
            std::vector<Ort::Value> inputs;
            for (size_t k = 0; k < sess.GetInputCount(); ++k) {
                inNames.push_back(sess.GetInputNameAllocated(k, alloc).get());
                auto shape = sess.GetInputTypeInfo(k).GetTensorTypeAndShapeInfo().GetShape();
                size_t count = 1;
                for (auto& d : shape) {
                    if (d < 0) d = 1;
                    count *= static_cast<size_t>(d);
                }
                bufs.emplace_back(count, 0.0f);
                inputs.push_back(Ort::Value::CreateTensor<float>(mem, bufs.back().data(), count, shape.data(), shape.size()));
            }
            for (size_t k = 0; k < sess.GetOutputCount(); ++k)
                outNames.push_back(sess.GetOutputNameAllocated(k, alloc).get());
            std::vector<const char*> inP, outP;
            for (auto& n : inNames) inP.push_back(n.c_str());
            for (auto& n : outNames) outP.push_back(n.c_str());
            sink.step("part bench: warm-up run");
            sess.Run(Ort::RunOptions{nullptr}, inP.data(), inputs.data(), inputs.size(), outP.data(), outP.size());
            sink.step("part bench: timed run");
            const auto r0 = std::chrono::steady_clock::now();
            sess.Run(Ort::RunOptions{nullptr}, inP.data(), inputs.data(), inputs.size(), outP.data(), outP.size());
            runSecs = std::chrono::duration<double>(std::chrono::steady_clock::now() - r0).count();
            sink.step("part bench done");
        }
        char buf[128];
        if (runSecs >= 0)
            std::snprintf(buf, sizeof buf, "RESULT npu=%d part=%d load=%.1f run=%.3f\n", o.cpuOnly ? 0 : 1, part,
                          secs, runSecs);
        else
            std::snprintf(buf, sizeof buf, "RESULT npu=1 part=%d load=%.1f\n", part, secs);
        report = buf + report;
    } catch (const std::exception& e) {
        sink.step(std::string("part exception: ") + e.what());
        report = std::string("RESULT error=") + e.what() + "\n" + report;
    }
    std::lock_guard<std::mutex> g(sink.m);
    return report + "--- onnxruntime ---\n" + sink.text;
}

std::string OnnxBackend::probeTiny(const std::string& modelPath, const OnnxOptions& o) {
    LogSink sink;
    if (!o.logFile.empty()) sink.file = std::fopen(o.logFile.c_str(), "w");
    std::string report;
    try {
        sink.step("tiny probe: " + modelPath);
        Ort::Env env(ORT_LOGGING_LEVEL_INFO, "stemdj-tiny", ortLog, &sink);
        Ort::SessionOptions so;
        so.AddConfigEntry("session.disable_cpu_ep_fallback", "1");  // everything must run on QNN
        appendQnn(env, so, o, qnnProviderOptions(o), report);
        sink.step("tiny: creating session");
        Ort::Session sess(env, modelPath.c_str(), so);
        sink.step("tiny: session ok, running");
        std::vector<float> in(8 * 64 * 64, 0.5f);
        const int64_t shape[4] = {1, 8, 64, 64};
        Ort::MemoryInfo mem = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
        Ort::Value t = Ort::Value::CreateTensor<float>(mem, in.data(), in.size(), shape, 4);
        const char* inName = "x";
        const char* outName = "y";
        auto out = sess.Run(Ort::RunOptions{nullptr}, &inName, &t, 1, &outName, 1);
        const float y0 = out[0].GetTensorData<float>()[0];
        sink.step("tiny: run ok");
        report = "RESULT npu=1 tiny y0=" + std::to_string(y0) + "\n" + report;
    } catch (const std::exception& e) {
        sink.step(std::string("tiny: exception ") + e.what());
        report = std::string("RESULT error=") + e.what() + "\n" + report;
    }
    std::lock_guard<std::mutex> g(sink.m);
    return report + "--- onnxruntime ---\n" + sink.text;
}

int OnnxBackend::numStems() const { return impl_->loaded ? impl_->model.nb_sources : 4; }

void OnnxBackend::process(const float* left, const float* right, int64_t n, float* out,
                          const std::function<void(float)>& progress) {
    std::lock_guard<std::mutex> g(runMutex_);
    Eigen::MatrixXf audio(2, n);
    for (int64_t i = 0; i < n; ++i) {
        audio(0, i) = left[i];
        audio(1, i) = right[i];
    }
    demucsonnx::ProgressCallback cb = [&](float p, const std::string&) {
        if (progress) progress(p);  // may throw Cancelled: called between ORT runs
    };
    Eigen::Tensor3dXf result = demucsonnx::demucs_inference(impl_->model, audio, cb);

    const int stems = std::min(numStems(), kMaxStems);
    for (int s = 0; s < stems; ++s)
        for (int c = 0; c < 2; ++c) {
            float* dst = out + (static_cast<int64_t>(s) * 2 + c) * n;
            for (int64_t i = 0; i < n; ++i) dst[i] = result(s, c, i);
        }
}

}  // namespace stemdj
