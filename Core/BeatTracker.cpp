#include "BeatTracker.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <numeric>

namespace stemdj {
namespace {

constexpr double kPi = 3.14159265358979323846;

// In-place radix-2 complex FFT (n = power of two).
void fft(std::vector<std::complex<float>>& a) {
    const size_t n = a.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        const double ang = -2 * kPi / static_cast<double>(len);
        const std::complex<float> wl(static_cast<float>(std::cos(ang)), static_cast<float>(std::sin(ang)));
        for (size_t i = 0; i < n; i += len) {
            std::complex<float> w(1, 0);
            for (size_t k = 0; k < len / 2; ++k) {
                const auto u = a[i + k];
                const auto v = a[i + k + len / 2] * w;
                a[i + k] = u + v;
                a[i + k + len / 2] = u - v;
                w *= wl;
            }
        }
    }
}

struct Onsets {
    std::vector<float> all;  // full-band flux, normalised
    std::vector<float> low;  // < 150 Hz flux (kick)
    double fps = 100;
    double latency = 0;      // seconds to add to frame times
};

Onsets onsetStrength(const float* x, int64_t n, double sr) {
    Onsets o;
    const int hop = std::max(1, static_cast<int>(std::lround(sr / 100.0)));
    const int N = sr > 60000 ? 2048 : 1024;
    o.fps = sr / hop;
    // The flux of frame t compares the window starting at t*hop with the one
    // before: an onset already shows once it is a third of the way into the
    // window, so frame times run early by ~2/3 of a window. Calibrated with
    // synthetic drum tracks (44.1 and 48 kHz).
    o.latency = 0.66 * N / sr;
    const int64_t frames = n > N ? (n - N) / hop + 1 : 0;
    if (frames < 8) return o;
    std::vector<float> win(N);
    for (int i = 0; i < N; ++i) win[i] = static_cast<float>(0.5 - 0.5 * std::cos(2 * kPi * i / N));
    const int bins = N / 2 + 1;
    const int lowBins = std::max(2, static_cast<int>(150.0 * N / sr));
    std::vector<float> prev(bins, 0.f), cur(bins);
    std::vector<std::complex<float>> buf(N);
    o.all.assign(frames, 0.f);
    o.low.assign(frames, 0.f);
    for (int64_t t = 0; t < frames; ++t) {
        const float* s = x + t * hop;
        for (int i = 0; i < N; ++i) buf[i] = {s[i] * win[i], 0.f};
        fft(buf);
        float f = 0, fl = 0;
        for (int k = 0; k < bins; ++k) {
            cur[k] = std::log1p(100.f * std::abs(buf[k]));
            const float d = cur[k] - prev[k];
            if (d > 0) {
                f += d;
                if (k > 0 && k <= lowBins) fl += d;
            }
        }
        if (t > 0) { o.all[t] = f; o.low[t] = fl; }
        std::swap(prev, cur);
    }
    // Remove the slowly varying part (sustained noise, fades) and normalise.
    auto detrend = [](std::vector<float>& v) {
        const int64_t m = static_cast<int64_t>(v.size());
        std::vector<double> c(m + 1, 0.0);
        for (int64_t i = 0; i < m; ++i) c[i + 1] = c[i] + v[i];
        std::vector<float> out(m);
        const int64_t w = 16;
        for (int64_t i = 0; i < m; ++i) {
            const int64_t a = std::max<int64_t>(0, i - w), b = std::min<int64_t>(m, i + w + 1);
            out[i] = std::max(0.f, v[i] - static_cast<float>((c[b] - c[a]) / (b - a)));
        }
        double s2 = 0;
        for (float y : out) s2 += double(y) * y;
        const float sd = static_cast<float>(std::sqrt(s2 / std::max<int64_t>(1, m)));
        if (sd > 1e-9f) for (auto& y : out) y /= sd;
        v.swap(out);
    };
    detrend(o.all);
    detrend(o.low);
    return o;
}

// Autocorrelation of v[a..b) at `lag`.
double acf(const std::vector<float>& v, int64_t a, int64_t b, int lag) {
    double s = 0;
    for (int64_t i = a + lag; i < b; ++i) s += double(v[i]) * v[i - lag];
    return s / std::max<int64_t>(1, b - a - lag);
}

// Best lag in [lo, hi] (frames, fractional via parabolic fit), weighted by prior(lag).
template <class Prior>
double bestLag(const std::vector<float>& v, int64_t a, int64_t b, int lo, int hi, Prior prior) {
    lo = std::max(lo, 2);
    if (hi <= lo + 1) return lo;
    std::vector<double> r(hi + 2, 0.0);
    for (int L = lo - 1; L <= hi + 1; ++L) r[L] = acf(v, a, b, L);
    int best = lo;
    double bestS = -1e300;
    for (int L = lo; L <= hi; ++L) {
        const double s = r[L] * prior(L);
        if (s > bestS) { bestS = s; best = L; }
    }
    const double y0 = r[best - 1], y1 = r[best], y2 = r[best + 1];
    const double den = y0 - 2 * y1 + y2;
    const double off = std::fabs(den) > 1e-12 ? std::clamp(0.5 * (y0 - y2) / den, -0.5, 0.5) : 0.0;
    return best + off;
}

}  // namespace

BeatInfo trackBeats(const float* mono, int64_t n, double sr) {
    BeatInfo out;
    if (!mono || sr <= 0 || n < static_cast<int64_t>(sr * 4)) return out;
    const Onsets o = onsetStrength(mono, n, sr);
    // Full band + kick band (each normalised): a soft kick between loud snares
    // would otherwise disappear and the tempo come out halved.
    std::vector<float> env(o.all.size());
    for (size_t i = 0; i < env.size(); ++i) env[i] = o.all[i] + o.low[i];
    const int64_t m = static_cast<int64_t>(env.size());
    if (m < 400) return out;
    const double fps = o.fps;

    // ---- global tempo: 60..200 BPM, log-normal prior around 120 BPM (1 octave)
    const int lo = static_cast<int>(std::floor(fps * 60.0 / 200.0));
    const int hi = static_cast<int>(std::ceil(fps * 60.0 / 60.0));
    auto prior = [&](double L) {
        const double bpm = 60.0 * fps / L;
        const double z = std::log2(bpm / 120.0);
        return std::exp(-0.5 * z * z);
    };
    const double P0 = bestLag(env, 0, m, lo, hi, prior);

    // ---- local tempo every second over 8 s windows, close to the global one
    const int64_t W = static_cast<int64_t>(8 * fps), step = static_cast<int64_t>(fps);
    std::vector<double> centers, periods;
    for (int64_t a = 0; a + W / 2 < m; a += step) {
        const int64_t b = std::min(m, a + W);
        if (b - a < W / 2) break;
        const int l2 = static_cast<int>(std::floor(P0 * 0.85)), h2 = static_cast<int>(std::ceil(P0 * 1.18));
        const double p = bestLag(env, a, b, l2, h2, [&](double L) {
            const double z = std::log(L / P0) / 0.08;
            return std::exp(-0.5 * z * z);
        });
        centers.push_back(0.5 * (a + b));
        periods.push_back(p);
    }
    if (periods.empty()) { centers.push_back(m / 2.0); periods.push_back(P0); }
    // median of 5 against outliers
    std::vector<double> sm(periods.size());
    for (size_t i = 0; i < periods.size(); ++i) {
        std::vector<double> w;
        for (size_t j = (i >= 2 ? i - 2 : 0); j <= std::min(periods.size() - 1, i + 2); ++j) w.push_back(periods[j]);
        std::nth_element(w.begin(), w.begin() + w.size() / 2, w.end());
        sm[i] = w[w.size() / 2];
    }
    auto periodAt = [&](int64_t t) {
        if (t <= centers.front()) return sm.front();
        if (t >= centers.back()) return sm.back();
        const size_t k = std::upper_bound(centers.begin(), centers.end(), double(t)) - centers.begin();
        const double f = (t - centers[k - 1]) / (centers[k] - centers[k - 1]);
        return sm[k - 1] + f * (sm[k] - sm[k - 1]);
    };

    // ---- dynamic programming beat tracker
    const double tight = 100.0;
    std::vector<double> score(m), lp(m);
    std::vector<int64_t> back(m, -1);
    for (int64_t t = 0; t < m; ++t) {
        const double P = periodAt(t);
        const int64_t a = t - static_cast<int64_t>(std::lround(2 * P));
        const int64_t b = t - static_cast<int64_t>(std::lround(P / 2));
        double best = 0;
        int64_t arg = -1;
        for (int64_t p = std::max<int64_t>(0, a); p <= b; ++p) {
            const double z = std::log((t - p) / P);
            const double s = score[p] - tight * z * z;
            if (arg < 0 || s > best) { best = s; arg = p; }
        }
        score[t] = env[t] + (arg >= 0 ? std::max(0.0, best) : 0.0);
        back[t] = (arg >= 0 && best > 0) ? arg : -1;
    }
    // last beat: best score in the final period
    const int64_t tailFrom = std::max<int64_t>(0, m - static_cast<int64_t>(std::lround(periodAt(m - 1))) - 1);
    int64_t t = tailFrom;
    for (int64_t k = tailFrom; k < m; ++k) if (score[k] > score[t]) t = k;
    std::vector<int64_t> bf;
    for (; t >= 0; t = back[t]) bf.push_back(t);
    std::reverse(bf.begin(), bf.end());

    // Trim beats in silent intros / outros (no onsets nearby).
    std::vector<float> loc(m, 0.f);
    {
        const int64_t w = static_cast<int64_t>(fps * 2);
        std::vector<double> c(m + 1, 0.0);
        for (int64_t i = 0; i < m; ++i) c[i + 1] = c[i] + env[i];
        for (int64_t i = 0; i < m; ++i) {
            const int64_t a = std::max<int64_t>(0, i - w), b = std::min<int64_t>(m, i + w + 1);
            loc[i] = static_cast<float>((c[b] - c[a]) / (b - a));
        }
    }
    const float mean = std::accumulate(env.begin(), env.end(), 0.f) / m;
    while (!bf.empty() && loc[bf.front()] < 0.2f * mean) bf.erase(bf.begin());
    while (!bf.empty() && loc[bf.back()] < 0.2f * mean) bf.pop_back();
    if (bf.size() < 4) return out;

    // Snap each beat to the strongest onset within ±30 ms (frame accuracy).
    for (auto& b : bf) {
        int64_t bestK = b;
        for (int64_t k = std::max<int64_t>(0, b - 3); k <= std::min(m - 1, b + 3); ++k)
            if (env[k] > env[bestK]) bestK = k;
        if (env[bestK] > 1.5f * env[b]) b = bestK;
    }
    // Sub-frame position: parabola through the onset peak.
    for (auto b : bf) {
        double off = 0;
        if (b > 0 && b + 1 < m) {
            const double y0 = env[b - 1], y1 = env[b], y2 = env[b + 1];
            const double den = y0 - 2 * y1 + y2;
            if (y1 >= y0 && y1 >= y2 && std::fabs(den) > 1e-9) off = std::clamp(0.5 * (y0 - y2) / den, -0.5, 0.5);
        }
        out.beats.push_back((b + off) / fps + o.latency);
    }
    for (size_t i = 1; i < out.beats.size(); ++i)
        if (out.beats[i] <= out.beats[i - 1]) out.beats[i] = out.beats[i - 1] + 1e-3;

    // ---- bar start: phase with the most kick at the beat
    double bestS = -1;
    for (int ph = 0; ph < 4; ++ph) {
        double s = 0;
        int c = 0;
        for (size_t i = ph; i < bf.size(); i += 4) {
            float mx = 0;
            for (int64_t k = std::max<int64_t>(0, bf[i] - 2); k <= std::min(m - 1, bf[i] + 2); ++k) mx = std::max(mx, o.low[k]);
            s += mx;
            ++c;
        }
        s /= std::max(1, c);
        if (s > bestS) { bestS = s; out.downbeat = ph; }
    }
    // Average tempo: least-squares slope of beat time against beat number.
    const double nb = static_cast<double>(out.beats.size());
    double sx = 0, sy = 0, sxx = 0, sxy = 0;
    for (size_t i = 0; i < out.beats.size(); ++i) {
        sx += i; sy += out.beats[i]; sxx += double(i) * i; sxy += i * out.beats[i];
    }
    const double slope = (nb * sxy - sx * sy) / std::max(1e-12, nb * sxx - sx * sx);
    out.bpm = slope > 0 ? 60.0 / slope : 0;
    return out;
}

double BeatGrid::phaseAt(double sec) const {
    const size_t n = t.size();
    if (n < 2) return 0;
    if (sec <= t.front()) return (sec - t.front()) / (t[1] - t[0]);
    if (sec >= t.back()) return (n - 1) + (sec - t.back()) / (t[n - 1] - t[n - 2]);
    const size_t i = std::upper_bound(t.begin(), t.end(), sec) - t.begin() - 1;
    return i + (sec - t[i]) / (t[i + 1] - t[i]);
}

double BeatGrid::timeAt(double index) const {
    const size_t n = t.size();
    if (n < 2) return 0;
    if (index <= 0) return t[0] + index * (t[1] - t[0]);
    if (index >= static_cast<double>(n - 1)) return t[n - 1] + (index - (n - 1)) * (t[n - 1] - t[n - 2]);
    const size_t i = static_cast<size_t>(index);
    return t[i] + (index - i) * (t[i + 1] - t[i]);
}

double BeatGrid::periodAt(double sec) const {
    const size_t n = t.size();
    if (n < 2) return 0.5;
    size_t i = std::upper_bound(t.begin(), t.end(), sec) - t.begin();
    i = i == 0 ? 0 : i - 1;
    const size_t a = i >= 2 ? i - 2 : 0;
    const size_t b = std::min(n - 1, a + 4);
    const size_t a2 = b >= 4 ? b - 4 : 0;
    return (t[b] - t[a2]) / static_cast<double>(b - a2);
}

}  // namespace stemdj
