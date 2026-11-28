#include "Resampler.h"

#include <algorithm>
#include <cmath>

namespace stemdj {

namespace {
constexpr double kPi = 3.14159265358979323846;
constexpr int kZeroCrossings = 32;   // filter half-length in zero crossings
constexpr int kTableRes = 512;       // kernel samples per zero crossing
constexpr double kCutoffFactor = 0.91;  // passband edge, fraction of the lower Nyquist

// Blackman-windowed sinc tabulated over u in [0, Z] zero-crossing units.
struct KernelTable {
    std::vector<float> k;
    KernelTable() : k(kZeroCrossings * kTableRes + 2, 0.0f) {
        for (int i = 0; i <= kZeroCrossings * kTableRes; ++i) {
            const double u = static_cast<double>(i) / kTableRes;
            const double sinc = i == 0 ? 1.0 : std::sin(kPi * u) / (kPi * u);
            const double r = u / kZeroCrossings;  // 0..1
            const double w = 0.42 + 0.5 * std::cos(kPi * r) + 0.08 * std::cos(2.0 * kPi * r);
            k[i] = static_cast<float>(sinc * w);
        }
    }
    float at(double u) const {  // u >= 0
        const double p = u * kTableRes;
        const int i = static_cast<int>(p);
        if (i >= kZeroCrossings * kTableRes) return 0.0f;
        const float f = static_cast<float>(p - i);
        return k[i] + f * (k[i + 1] - k[i]);
    }
};

const KernelTable& table() {
    static const KernelTable t;
    return t;
}
}  // namespace

std::vector<float> resample(const float* in, int64_t n, double inRate, double outRate) {
    if (n <= 0 || inRate <= 0 || outRate <= 0) return {};
    if (std::fabs(inRate - outRate) < 1e-9) return std::vector<float>(in, in + n);

    const KernelTable& kt = table();
    const double ratio = inRate / outRate;  // input samples per output sample
    const double cutoff = std::min(1.0, 1.0 / ratio) * kCutoffFactor;  // vs input Nyquist
    const double halfWidth = kZeroCrossings / cutoff;  // in input samples

    const int64_t outN = static_cast<int64_t>(std::floor(static_cast<double>(n) / ratio));
    std::vector<float> out(static_cast<size_t>(std::max<int64_t>(outN, 0)));

    for (int64_t j = 0; j < outN; ++j) {
        const double t = static_cast<double>(j) * ratio;
        const int64_t i0 = std::max<int64_t>(0, static_cast<int64_t>(std::ceil(t - halfWidth)));
        const int64_t i1 = std::min<int64_t>(n - 1, static_cast<int64_t>(std::floor(t + halfWidth)));
        float acc = 0.0f, wsum = 0.0f;
        for (int64_t i = i0; i <= i1; ++i) {
            const float k = kt.at(std::fabs(t - static_cast<double>(i)) * cutoff);
            acc += in[i] * k;
            wsum += k;
        }
        // Normalising by the kernel sum keeps DC gain exactly 1 (also at the edges).
        out[j] = wsum != 0.0f ? acc / wsum : 0.0f;
    }
    return out;
}

}  // namespace stemdj
