#include "ChordFeatures.h"

#include <algorithm>
#include <cmath>

namespace stemdj {
namespace {

constexpr double kPi = 3.14159265358979323846;

struct Filter {
    std::vector<float> re, im;
    int offset;    // index of n = 0 (= -n[0])
    float scale;   // sqrt(length) / sum(window)
};

const std::vector<Filter>& filters() {
    static const std::vector<Filter> f = [] {
        std::vector<Filter> out(ChordFeatures::kBins);
        const double sr = ChordFeatures::kSampleRate;
        const double fmin = 440.0 * std::pow(2.0, (24 - 69) / 12.0);  // C1
        const double q = 1.0 / (std::pow(2.0, 1.0 / 24.0) - 1.0);
        for (int k = 0; k < ChordFeatures::kBins; ++k) {
            const double freq = fmin * std::pow(2.0, k / 24.0);
            const double len = q * sr / freq;
            // librosa: n = arange(floor(-len/2), len/2)
            const int64_t n0 = static_cast<int64_t>(std::floor(-len / 2.0));
            const int64_t n1 = static_cast<int64_t>(std::ceil(len / 2.0));  // exclusive
            const int size = static_cast<int>(n1 - n0);
            Filter& fl = out[k];
            fl.re.resize(size);
            fl.im.resize(size);
            fl.offset = static_cast<int>(-n0);
            double wsum = 0;
            for (int i = 0; i < size; ++i) {
                const double w = 0.5 - 0.5 * std::cos(2.0 * kPi * i / size);  // periodic Hann
                const double ph = 2.0 * kPi * freq * static_cast<double>(n0 + i) / sr;
                fl.re[i] = static_cast<float>(w * std::cos(ph));
                fl.im[i] = static_cast<float>(w * std::sin(ph));
                wsum += w;
            }
            fl.scale = static_cast<float>(std::sqrt(len) / wsum);
        }
        return out;
    }();
    return f;
}

// One chunk (zero outside it), 1 + n / hop frames.
void chunkCqt(const float* x, int64_t n, std::vector<float>& out) {
    const auto& fs = filters();
    const int64_t frames = 1 + n / ChordFeatures::kHop;
    for (int64_t t = 0; t < frames; ++t) {
        const int64_t centre = t * ChordFeatures::kHop;
        for (int k = 0; k < ChordFeatures::kBins; ++k) {
            const Filter& f = fs[k];
            const int size = static_cast<int>(f.re.size());
            int64_t start = centre - f.offset;
            int i0 = 0, i1 = size;
            if (start < 0) i0 = static_cast<int>(-start);
            if (start + size > n) i1 = static_cast<int>(std::max<int64_t>(0, n - start));
            float sr = 0, si = 0;
            const float* xp = x + start;
            for (int i = i0; i < i1; ++i) {
                sr += xp[i] * f.re[i];
                si += xp[i] * f.im[i];
            }
            const float mag = std::sqrt(sr * sr + si * si) * f.scale;
            out.push_back(std::log(mag + 1e-6f));
        }
    }
}

}  // namespace

std::vector<float> toChordRate(const float* x, int64_t count, double sr) {
    std::vector<float> y;
    if (count <= 0) return y;
    if (std::fabs(sr - ChordFeatures::kSampleRate) < 1e-6) return std::vector<float>(x, x + count);
    if (std::fabs(sr - 2.0 * ChordFeatures::kSampleRate) < 1e-6) {
        // Halve: windowed-sinc low-pass at 0.45 of the new rate, 63 taps.
        constexpr int kTaps = 63, kHalf = kTaps / 2;
        float h[kTaps];
        double sum = 0;
        for (int i = 0; i < kTaps; ++i) {
            const double m = i - kHalf;
            const double c = 0.45;  // cutoff / (old rate / 2)
            const double s = m == 0 ? c : std::sin(kPi * c * m) / (kPi * m);
            const double w = 0.42 - 0.5 * std::cos(2 * kPi * i / (kTaps - 1)) + 0.08 * std::cos(4 * kPi * i / (kTaps - 1));
            h[i] = static_cast<float>(s * w);
            sum += h[i];
        }
        for (float& v : h) v = static_cast<float>(v / sum);
        y.resize(static_cast<size_t>((count + 1) / 2));
        for (size_t j = 0; j < y.size(); ++j) {
            const int64_t c = static_cast<int64_t>(j) * 2;
            float acc = 0;
            for (int i = 0; i < kTaps; ++i) {
                const int64_t s = c + i - kHalf;
                if (s >= 0 && s < count) acc += h[i] * x[s];
            }
            y[j] = acc;
        }
        return y;
    }
    const double ratio = sr / ChordFeatures::kSampleRate;
    y.resize(static_cast<size_t>(count / ratio));
    for (size_t j = 0; j < y.size(); ++j) {
        const double p = j * ratio;
        const int64_t i = static_cast<int64_t>(p);
        const float f = static_cast<float>(p - i);
        y[j] = i + 1 < count ? x[i] + f * (x[i + 1] - x[i]) : x[i];
    }
    return y;
}

ChordFeatures computeChordFeatures(const float* mono, int64_t count, double sampleRate) {
    ChordFeatures out;
    const std::vector<float> x = toChordRate(mono, count, sampleRate);
    const int64_t n = static_cast<int64_t>(x.size());
    if (n == 0) return out;
    // BTC: full 10 s chunks while more than one chunk is left, then the rest.
    int64_t cur = 0;
    while (n > cur + ChordFeatures::kChunk) {
        chunkCqt(x.data() + cur, ChordFeatures::kChunk, out.data);
        cur += ChordFeatures::kChunk;
    }
    chunkCqt(x.data() + cur, n - cur, out.data);
    out.frames = static_cast<int>(out.data.size() / ChordFeatures::kBins);
    return out;
}

}  // namespace stemdj
