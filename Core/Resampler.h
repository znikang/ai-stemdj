// Offline windowed-sinc resampler (Blackman window, 16 zero crossings).
// Used once per imported track to bring audio to demucs' 44.1 kHz.
#pragma once

#include <cstdint>
#include <vector>

namespace stemdj {

std::vector<float> resample(const float* in, int64_t n, double inRate, double outRate);

}  // namespace stemdj
