#include "OnnxBackend.h"

#include <algorithm>
#include <fstream>
#include <vector>

#include "third_party/demucs_onnx/demucs.hpp"

namespace stemdj {

struct OnnxBackend::Impl {
    demucsonnx::demucs_model model;
    bool loaded = false;
};

OnnxBackend::OnnxBackend() : impl_(std::make_unique<Impl>()) {}
OnnxBackend::~OnnxBackend() = default;

bool OnnxBackend::isLoaded() const { return impl_->loaded; }

bool OnnxBackend::load(const std::string& modelPath, int intraOpThreads, std::string* error,
                       bool lowMemory) {
    std::vector<char> bytes;
    {
        std::ifstream f(modelPath, std::ios::binary | std::ios::ate);
        if (!f) {
            if (error) *error = "cannot open " + modelPath;
            return false;
        }
        bytes.resize(static_cast<size_t>(f.tellg()));
        f.seekg(0);
        f.read(bytes.data(), static_cast<std::streamsize>(bytes.size()));
        if (!f) {
            if (error) *error = "cannot read " + modelPath;
            return false;
        }
    }
    try {
        Ort::SessionOptions so;
        so.SetIntraOpNumThreads(std::max(1, intraOpThreads));
        so.SetInterOpNumThreads(1);
        so.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        if (lowMemory) {
            so.DisableCpuMemArena();
            so.DisableMemPattern();
            so.AddConfigEntry("session.use_device_allocator_for_initializers", "1");
        }
        impl_ = std::make_unique<Impl>();  // fresh model/env on reload
        impl_->loaded = demucsonnx::load_model(bytes, impl_->model, so);
        if (!impl_->loaded && error) *error = "unexpected model outputs";
    } catch (const Ort::Exception& e) {
        if (error) *error = std::string("onnxruntime: ") + e.what();
        impl_->loaded = false;
    }
    return impl_->loaded;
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
