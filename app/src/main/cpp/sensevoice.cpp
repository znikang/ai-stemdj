#include "sensevoice.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <stdexcept>

#ifndef SV_NO_ORT
#include <onnxruntime_cxx_api.h>
#endif

namespace sv {

// ---------------------------------------------------------------- features

namespace {

constexpr int kRate = 16000;
constexpr int kFrameLen = 400;   // 25 ms
constexpr int kFrameShift = 160; // 10 ms
constexpr int kFft = 512;
constexpr int kBins = 80;

double melOf(double f) { return 1127.0 * std::log(1.0 + f / 700.0); }

// In-place radix-2 FFT of kFft points.
void fft(std::vector<std::complex<double>>& a) {
    const int n = static_cast<int>(a.size());
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (int len = 2; len <= n; len <<= 1) {
        const double ang = -2 * M_PI / len;
        const std::complex<double> wl(std::cos(ang), std::sin(ang));
        for (int i = 0; i < n; i += len) {
            std::complex<double> w(1);
            for (int k = 0; k < len / 2; ++k) {
                const auto u = a[i + k], v = a[i + k + len / 2] * w;
                a[i + k] = u + v;
                a[i + k + len / 2] = u - v;
                w *= wl;
            }
        }
    }
}

struct MelBanks {
    std::vector<std::vector<std::pair<int, float>>> w;  // per bin: (fft bin, weight)
    MelBanks() {
        const double lo = melOf(20.0), hi = melOf(kRate / 2.0);
        const double delta = (hi - lo) / (kBins + 1);
        const double binHz = static_cast<double>(kRate) / kFft;
        w.resize(kBins);
        for (int b = 0; b < kBins; ++b) {
            const double left = lo + b * delta, center = left + delta, right = center + delta;
            for (int i = 0; i < kFft / 2; ++i) {
                const double m = melOf(binHz * i);
                if (m > left && m < right) {
                    const double v = m <= center ? (m - left) / (center - left) : (right - m) / (right - center);
                    w[b].emplace_back(i, static_cast<float>(v));
                }
            }
        }
    }
};

}  // namespace

std::vector<float> fbank(const float* pcm, size_t n, int* frames) {
    static const MelBanks banks;
    static const std::vector<double> window = [] {
        std::vector<double> h(kFrameLen);
        for (int i = 0; i < kFrameLen; ++i) h[i] = 0.54 - 0.46 * std::cos(2 * M_PI * i / (kFrameLen - 1));
        return h;
    }();
    const int nf = n < static_cast<size_t>(kFrameLen) ? 0 : 1 + static_cast<int>((n - kFrameLen) / kFrameShift);
    *frames = nf;
    std::vector<float> out(static_cast<size_t>(nf) * kBins);
    std::vector<double> x(kFrameLen);
    std::vector<std::complex<double>> spec(kFft);
    std::vector<double> power(kFft / 2 + 1);
    for (int f = 0; f < nf; ++f) {
        const float* s = pcm + static_cast<size_t>(f) * kFrameShift;
        double mean = 0;
        for (int i = 0; i < kFrameLen; ++i) { x[i] = s[i] * 32768.0; mean += x[i]; }  // int16 scale
        mean /= kFrameLen;
        for (int i = 0; i < kFrameLen; ++i) x[i] -= mean;                             // remove DC
        for (int i = kFrameLen - 1; i > 0; --i) x[i] -= 0.97 * x[i - 1];              // pre-emphasis
        x[0] -= 0.97 * x[0];
        for (int i = 0; i < kFft; ++i) spec[i] = i < kFrameLen ? x[i] * window[i] : 0.0;
        fft(spec);
        for (int i = 0; i <= kFft / 2; ++i) power[i] = std::norm(spec[i]);
        float* o = out.data() + static_cast<size_t>(f) * kBins;
        for (int b = 0; b < kBins; ++b) {
            double e = 0;
            for (const auto& [i, v] : banks.w[b]) e += v * power[i];
            o[b] = static_cast<float>(std::log(std::max(e, 1.1920928955078125e-07)));
        }
    }
    return out;
}

std::vector<float> lfrCmvn(const std::vector<float>& fb, int frames, const std::vector<float>& negMean,
                           const std::vector<float>& invStd, int window, int shift, int* outFrames) {
    const int nOut = frames < window ? 0 : (frames - window) / shift + 1;
    *outFrames = nOut;
    const int dim = kBins * window;
    std::vector<float> out(static_cast<size_t>(nOut) * dim);
    for (int i = 0; i < nOut; ++i) {
        const float* in = fb.data() + static_cast<size_t>(i) * shift * kBins;
        float* o = out.data() + static_cast<size_t>(i) * dim;
        for (int k = 0; k < dim; ++k) o[k] = (in[k] + negMean[k]) * invStd[k];
    }
    return out;
}

// ---------------------------------------------------------------- decoding

std::vector<Token> ctcGreedy(const float* logits, int frames, int vocab, const std::vector<std::string>& tokens,
                             double offsetSec) {
    std::vector<Token> out;
    int prev = -1;
    for (int t = 0; t < frames; ++t) {
        const float* row = logits + static_cast<size_t>(t) * vocab;
        const int id = static_cast<int>(std::max_element(row, row + vocab) - row);
        if (id != prev && id != 0 && t >= 4 && id < static_cast<int>(tokens.size())) {
            const std::string& s = tokens[id];
            if (!(s.size() > 4 && s.compare(0, 2, "<|") == 0)) {  // <|zh|>, <|NEUTRAL|>, ...
                out.push_back({s, offsetSec + (t - 4) * 0.06});
            }
        }
        prev = id;
    }
    return out;
}

namespace {

void jsonEscape(std::string& out, const std::string& s) {
    for (const char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': case '\t': out += ' '; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) out += ' ';
                else out += c;
        }
    }
}

// SentencePiece's word start (U+2581) -> a leading space, as Whisper's tokens have it.
std::string spaceWord(const std::string& t) {
    static const std::string kMark = "\xE2\x96\x81";
    std::string s = t;
    for (size_t p; (p = s.find(kMark)) != std::string::npos;) s.replace(p, kMark.size(), " ");
    return s;
}

}  // namespace

std::string toJson(const std::vector<Token>& toks) {
    std::string out = "[";
    bool firstSeg = true;
    size_t i = 0;
    while (i < toks.size()) {
        size_t j = i + 1;
        while (j < toks.size() && toks[j].start - toks[j - 1].start <= 1.0) ++j;  // one stretch of singing
        std::string text;
        for (size_t k = i; k < j; ++k) text += spaceWord(toks[k].text);
        const size_t a = text.find_first_not_of(' ');
        text = a == std::string::npos ? "" : text.substr(a);
        if (!text.empty()) {
            if (!firstSeg) out += ",";
            firstSeg = false;
            out += "{\"text\":\"";
            jsonEscape(out, text);
            out += "\",\"words\":[";
            for (size_t k = i; k < j; ++k) {
                const double s = toks[k].start;
                const double e = k + 1 < j ? std::min(toks[k + 1].start, s + 0.5) : s + 0.3;
                if (k > i) out += ",";
                out += "{\"w\":\"";
                jsonEscape(out, spaceWord(toks[k].text));
                char times[64];
                std::snprintf(times, sizeof times, "\",\"s\":%.2f,\"e\":%.2f}", s, e);
                out += times;
            }
            out += "]}";
        }
        i = j;
    }
    return out + "]";
}

std::vector<std::pair<size_t, size_t>> chunks(const float* pcm, size_t n, double maxSec) {
    // Level per 100 ms.
    const size_t hop = kRate / 10;
    const size_t nb = n / hop + 1;
    std::vector<float> rms(nb, 0.f);
    float loud = 0;
    for (size_t b = 0; b < nb; ++b) {
        double acc = 0;
        const size_t s = b * hop, e = std::min(n, s + hop);
        for (size_t i = s; i < e; ++i) acc += pcm[i] * pcm[i];
        rms[b] = e > s ? static_cast<float>(std::sqrt(acc / (e - s))) : 0.f;
    }
    {
        std::vector<float> sorted = rms;
        std::sort(sorted.begin(), sorted.end());
        loud = sorted[std::min(sorted.size() - 1, sorted.size() * 9 / 10)];
    }
    const float silent = std::max(loud * 0.05f, 1e-4f);  // ~-26 dB under the loud parts
    std::vector<std::pair<size_t, size_t>> out;
    const size_t maxB = static_cast<size_t>(maxSec * 10);
    size_t start = 0;
    while (start < nb) {
        size_t end = std::min(nb, start + maxB);
        if (end < nb) {  // cut at the quietest 200 ms in the last third
            size_t best = end;
            float bestLevel = 1e9f;
            for (size_t b = start + maxB * 2 / 3; b + 2 <= end; ++b) {
                const float l = rms[b] + rms[b + 1];
                if (l < bestLevel) { bestLevel = l; best = b + 1; }
            }
            end = best;
        }
        bool any = false;
        for (size_t b = start; b < end && !any; ++b) any = rms[b] > silent;
        if (any) out.emplace_back(start * hop, std::min(n, end * hop));
        start = end;
    }
    return out;
}

// ---------------------------------------------------------------- the model

#ifndef SV_NO_ORT

struct Model::Impl {
    Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "sensevoice"};
    std::unique_ptr<Ort::Session> session;
    std::vector<std::string> tokens;
    std::vector<float> negMean, invStd;
    int window = 7, shift = 6;
    int vocab = 0;
    std::vector<std::pair<std::string, int64_t>> langs;
    int64_t withoutItn = 15;

    static std::vector<float> floats(const std::string& csv) {
        std::vector<float> v;
        std::stringstream ss(csv);
        std::string item;
        while (std::getline(ss, item, ',')) v.push_back(std::stof(item));
        return v;
    }
};

Model::Model(const std::string& modelPath, const std::string& tokensPath, int threads) : impl_(new Impl) {
    Ort::SessionOptions so;
    so.SetIntraOpNumThreads(std::max(1, threads));
    so.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
    impl_->session = std::make_unique<Ort::Session>(impl_->env, modelPath.c_str(), so);

    Ort::AllocatorWithDefaultOptions alloc;
    Ort::ModelMetadata md = impl_->session->GetModelMetadata();
    auto meta = [&](const char* key) -> std::string {
        auto v = md.LookupCustomMetadataMapAllocated(key, alloc);
        return v ? std::string(v.get()) : std::string();
    };
    impl_->negMean = Impl::floats(meta("neg_mean"));
    impl_->invStd = Impl::floats(meta("inv_stddev"));
    if (!meta("lfr_window_size").empty()) impl_->window = std::stoi(meta("lfr_window_size"));
    if (!meta("lfr_window_shift").empty()) impl_->shift = std::stoi(meta("lfr_window_shift"));
    if (!meta("vocab_size").empty()) impl_->vocab = std::stoi(meta("vocab_size"));
    if (!meta("without_itn").empty()) impl_->withoutItn = std::stoll(meta("without_itn"));
    for (const char* l : {"auto", "zh", "en", "yue", "ja", "ko"}) {
        const std::string v = meta((std::string("lang_") + l).c_str());
        if (!v.empty()) impl_->langs.emplace_back(l, std::stoll(v));
    }
    if (impl_->negMean.size() != static_cast<size_t>(kBins * impl_->window) || impl_->invStd.size() != impl_->negMean.size())
        throw std::runtime_error("SenseVoice: model metadata (CMVN) missing");

    std::ifstream in(tokensPath);
    if (!in) throw std::runtime_error("SenseVoice: tokens.txt missing");
    std::string line;
    while (std::getline(in, line)) {
        // "<token> <id>" (the token itself may be a space-less piece)
        const size_t sp = line.rfind(' ');
        if (sp == std::string::npos) continue;
        const int id = std::stoi(line.substr(sp + 1));
        if (id >= static_cast<int>(impl_->tokens.size())) impl_->tokens.resize(id + 1);
        impl_->tokens[id] = line.substr(0, sp);
    }
}

Model::~Model() = default;

std::string Model::transcribe(const float* pcm, size_t n, const std::string& lang, const std::atomic<bool>* abort,
                              std::atomic<int>* progress) {
    int64_t langId = 0;
    for (const auto& [name, id] : impl_->langs) if (name == lang) langId = id;
    Ort::MemoryInfo mem = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    const char* inNames[] = {"x", "x_length", "language", "text_norm"};
    const char* outNames[] = {"logits"};
    std::vector<Token> all;
    const auto parts = chunks(pcm, n, 25.0);
    if (progress) progress->store(0);
    size_t done = 0;
    for (const auto& [s, e] : parts) {
        if (abort && abort->load()) return "";
        if (progress) progress->store(static_cast<int>(100 * done++ / std::max<size_t>(1, parts.size())));
        int frames = 0, lfrFrames = 0;
        const std::vector<float> fb = fbank(pcm + s, e - s, &frames);
        std::vector<float> x = lfrCmvn(fb, frames, impl_->negMean, impl_->invStd, impl_->window, impl_->shift, &lfrFrames);
        if (lfrFrames <= 0) continue;
        const int64_t dim = static_cast<int64_t>(kBins) * impl_->window;
        const int64_t xShape[] = {1, lfrFrames, dim};
        const int64_t oneShape[] = {1};
        int32_t len = lfrFrames;
        int32_t lid = static_cast<int32_t>(langId);
        int32_t norm = static_cast<int32_t>(impl_->withoutItn);
        Ort::Value inputs[] = {
            Ort::Value::CreateTensor<float>(mem, x.data(), x.size(), xShape, 3),
            Ort::Value::CreateTensor<int32_t>(mem, &len, 1, oneShape, 1),
            Ort::Value::CreateTensor<int32_t>(mem, &lid, 1, oneShape, 1),
            Ort::Value::CreateTensor<int32_t>(mem, &norm, 1, oneShape, 1),
        };
        auto outs = impl_->session->Run(Ort::RunOptions{nullptr}, inNames, inputs, 4, outNames, 1);
        auto shape = outs[0].GetTensorTypeAndShapeInfo().GetShape();
        const int t = static_cast<int>(shape[1]);
        const int v = static_cast<int>(shape[2]);
        auto toks = ctcGreedy(outs[0].GetTensorData<float>(), t, v, impl_->tokens, static_cast<double>(s) / kRate);
        all.insert(all.end(), toks.begin(), toks.end());
    }
    if (progress) progress->store(100);
    return toJson(all);
}

#endif  // SV_NO_ORT

}  // namespace sv
