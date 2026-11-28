// SeparatorBackend implemented with demucs.cpp (htdemucs, MIT license).
#pragma once

#include <memory>
#include <string>

#include "Separator.h"

namespace demucscpp { struct demucs_model; }

namespace stemdj {

class DemucsBackend : public SeparatorBackend {
public:
    DemucsBackend();
    ~DemucsBackend() override;

    // Path to e.g. ggml-model-htdemucs-4s-f16.bin
    bool load(const std::string& modelPath);
    bool isLoaded() const { return loaded_; }

    // Threads used *inside* one inference call (Eigen GEMM via OpenMP).
    // Set to 1 when Separator runs several windows in parallel.
    void setIntraOpThreads(int n) { intraThreads_ = n < 1 ? 1 : n; }

    int numStems() const override;
    void process(const float* left, const float* right, int64_t n, float* out,
                 const std::function<void(float)>& progress) override;

private:
    std::unique_ptr<demucscpp::demucs_model> model_;  // large struct: keep on heap
    bool loaded_ = false;
    int intraThreads_ = 1;
};

}  // namespace stemdj
