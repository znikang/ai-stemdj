// SeparatorBackend running htdemucs through ONNX Runtime (sevagh/demucs.onnx).
// STFT/iSTFT happen in C++, only the network runs in ORT: on the CPU (MLAS
// kernels) or, with useNpu, on a Snapdragon Hexagon NPU via the QNN EP.
#pragma once

#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "Separator.h"

namespace stemdj {

struct OnnxOptions {
    int intraOpThreads = 1;  // ORT threads inside one run (CPU nodes)
    // No CPU memory arena / memory-pattern preallocation: the default arena
    // peaked at ~5.3 GB on htdemucs (2.8 GB without), killing the app on phones.
    bool lowMemory = true;
    // Try the QNN execution provider (Hexagon NPU, fp16). Falls back to the
    // CPU if QNN is unavailable or fails. Unsupported nodes run on the CPU.
    bool useNpu = false;
    // Where the compiled NPU graph is cached (first compile can take minutes).
    std::string cacheDir;
    // Path of Qualcomm's QNN plugin execution provider
    // (libonnxruntime_providers_qnn.so). Empty = ORT's built-in QNN EP.
    std::string qnnPluginPath;
    // QNN provider options (key, value); empty = built-in defaults.
    std::vector<std::pair<std::string, std::string>> qnnOptions;
    // Split models: which parts go to the NPU (empty = all). Other parts run
    // on the CPU. Parts that make QNN abort are left out by the probe.
    std::vector<int> npuParts;
    // Cache the compiled NPU graph in cacheDir (off for probing).
    bool useContextCache = true;
    // If set, every ORT/QNN log line (INFO+) and each load step is appended and
    // flushed here, so the trail survives a native crash inside QNN.
    std::string logFile;
    // probePart only: run the part once on zero inputs and report its time
    // ("run=<s>"), and/or skip QNN to time it on the CPU.
    bool benchRun = false;
    bool cpuOnly = false;
    // Apple: run what Core ML supports on the Neural Engine / GPU (ORT's CoreML
    // execution provider, compiled models cached in cacheDir); the rest stays
    // on the CPU. Falls back to the CPU per part if Core ML refuses it.
    bool useCoreML = false;
};

class OnnxBackend : public SeparatorBackend {
public:
    OnnxBackend();
    ~OnnxBackend() override;

    bool load(const std::string& modelPath, const OnnxOptions& options, std::string* error = nullptr);
    // Back-compat helper (CPU).
    bool load(const std::string& modelPath, int intraOpThreads, std::string* error = nullptr,
              bool lowMemory = true);

    bool isLoaded() const;
    bool npuActive() const;           // true if the session runs with the QNN EP
    std::string diagnostics() const;  // human-readable load report (NPU status, ORT notes)

    // NPU reachability check with a tiny model (no CPU fallback allowed).
    // First line: "RESULT npu=1 ..." or "RESULT error=...".
    static std::string probeTiny(const std::string& modelPath, const OnnxOptions& options);
    // Compiles only part `part` of a split model for the NPU (no inference).
    // First line: "RESULT npu=1 part=<i> load=<s>" or "RESULT error=...".
    static std::string probePart(const std::string& manifestPath, int part, const OnnxOptions& options);

    int numStems() const override;
    void process(const float* left, const float* right, int64_t n, float* out,
                 const std::function<void(float)>& progress) override;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    std::mutex runMutex_;  // one inference at a time; ORT parallelises internally
};

}  // namespace stemdj
