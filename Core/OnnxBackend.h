// SeparatorBackend running htdemucs through ONNX Runtime (sevagh/demucs.onnx).
// STFT/iSTFT happen in C++, only the network runs in ORT, which uses heavily
// optimised CPU kernels (MLAS/NEON) and can later target NPUs.
#pragma once

#include <memory>
#include <mutex>
#include <string>

#include "Separator.h"

namespace stemdj {

class OnnxBackend : public SeparatorBackend {
public:
    OnnxBackend();
    ~OnnxBackend() override;

    // intraOpThreads: threads ORT uses inside one inference call.
    // lowMemory: no CPU memory arena / memory-pattern preallocation. The
    // default arena grows by doubling and peaked at ~5.3 GB on htdemucs,
    // which gets the app killed on phones.
    bool load(const std::string& modelPath, int intraOpThreads, std::string* error = nullptr,
              bool lowMemory = true);
    bool isLoaded() const;

    int numStems() const override;
    void process(const float* left, const float* right, int64_t n, float* out,
                 const std::function<void(float)>& progress) override;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    std::mutex runMutex_;  // one inference at a time; ORT parallelises internally
};

}  // namespace stemdj
