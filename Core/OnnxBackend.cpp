#include "OnnxBackend.h"

#include <algorithm>
#include <cstdio>
#include <fstream>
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
        // Cache file name depends on the options: a graph compiled with other
        // settings must not be reused.
        std::string optKey;
        for (const auto& kv : o.qnnOptions) optKey += kv.first + "=" + kv.second + ";";
        const std::string ctx = (o.cacheDir.empty() || !o.useContextCache)
                                    ? ""
                                    : o.cacheDir + "/htdemucs_qnn_ctx_" +
                                          std::to_string(std::hash<std::string>{}(optKey) % 1000000) + ".onnx";
        im.log.step("qnn options: " + (optKey.empty() ? std::string("(defaults)") : optKey));
        for (int attempt = 0; attempt < 2 && !im.loaded; ++attempt) {
            const bool useCtx = !ctx.empty() && fileExists(ctx);
            try {
                Ort::SessionOptions so = baseOptions();
                im.log.step("adding QNN execution provider");
                appendQnn(im.model.env, so, o, qnnProviderOptions(o), im.report);
                if (!useCtx && !ctx.empty()) {
                    // Dump the compiled graph so the next load skips compilation.
                    so.AddConfigEntry("ep.context_enable", "1");
                    so.AddConfigEntry("ep.context_file_path", ctx.c_str());
                }
                std::vector<char> bytes;
                if (!readFile(useCtx ? ctx : modelPath, bytes, &err)) throw std::runtime_error(err);
                im.resetModelNames();
                im.log.step(std::string("creating QNN session from ") + (useCtx ? "cached context" : "model"));
                im.loaded = demucsonnx::load_model(bytes, im.model, so);
                im.log.step(std::string("QNN session ") + (im.loaded ? "ok" : "failed"));
                im.npu = im.loaded;
                im.report += useCtx ? "NPU: loaded cached compiled model\n"
                                    : "NPU: compiled model for this device\n";
            } catch (const std::exception& e) {
                im.log.step(std::string("QNN exception: ") + e.what());
                im.report += std::string("NPU attempt failed: ") + e.what() + "\n";
                im.loaded = false;
                im.npu = false;
                if (useCtx) {
                    std::remove(ctx.c_str());  // stale cache (e.g. after an update): recompile
                } else {
                    break;
                }
            }
        }
        if (!im.loaded) im.report += "NPU unavailable -> running on CPU\n";
    }

    if (!im.loaded) {
        try {
            std::vector<char> bytes;
            if (!readFile(modelPath, bytes, &err)) {
                if (error) *error = err;
                return false;
            }
            Ort::SessionOptions so = baseOptions();
            im.resetModelNames();
            im.log.step("creating CPU session");
            im.loaded = demucsonnx::load_model(bytes, im.model, so);
            im.log.step(std::string("CPU session ") + (im.loaded ? "ok" : "failed"));
            if (!im.loaded) err = "unexpected model outputs";
            im.report += "CPU: " + std::string(im.loaded ? "ok" : "failed") + "\n";
        } catch (const std::exception& e) {
            err = std::string("onnxruntime: ") + e.what();
            im.loaded = false;
        }
    }
    if (!im.loaded && error) *error = err;
    return im.loaded;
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
