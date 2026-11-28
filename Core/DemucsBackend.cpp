#include "DemucsBackend.h"

#include <algorithm>

#include "model.hpp"  // demucs.cpp

#ifdef _OPENMP
#include <omp.h>
#endif

namespace stemdj {

DemucsBackend::DemucsBackend() : model_(std::make_unique<demucscpp::demucs_model>()) {}
DemucsBackend::~DemucsBackend() = default;

bool DemucsBackend::load(const std::string& modelPath) {
    loaded_ = demucscpp::load_demucs_model(modelPath, model_.get());
    return loaded_;
}

int DemucsBackend::numStems() const {
    // The 6-stem model adds guitar + piano; the engine uses the first 4.
    return model_->is_4sources ? 4 : 6;
}

void DemucsBackend::process(const float* left, const float* right, int64_t n, float* out,
                            const std::function<void(float)>& progress) {
#ifdef _OPENMP
    omp_set_num_threads(intraThreads_);  // per calling thread
#endif
    // demucs_inference takes the model by const& and keeps no global state,
    // so concurrent calls from several threads are safe (as in demucs_mt).
    Eigen::MatrixXf audio(2, n);
    for (int64_t i = 0; i < n; ++i) {
        audio(0, i) = left[i];
        audio(1, i) = right[i];
    }
    demucscpp::ProgressCallback cb = [&](float p, const std::string&) {
        if (progress) progress(p);  // may throw Cancelled; demucs calls this outside OpenMP regions
    };
    Eigen::Tensor3dXf result = demucscpp::demucs_inference(*model_, audio, cb);

    // result is (sources, 2, n). Copy only what the caller allocated.
    const int stems = std::min<int>(numStems(), kMaxStems);
    for (int s = 0; s < stems; ++s)
        for (int c = 0; c < 2; ++c) {
            float* dst = out + (static_cast<int64_t>(s) * 2 + c) * n;
            for (int64_t i = 0; i < n; ++i) dst[i] = result(s, c, i);
        }
}

}  // namespace stemdj
