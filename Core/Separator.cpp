#include "Separator.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "Resampler.h"
#include "WavIO.h"

namespace stemdj {

const char* const kStemNames[kMaxStems] = {"drums", "bass", "other", "vocals"};

namespace {
inline int16_t toInt16(float v) {
    return static_cast<int16_t>(std::lrint(std::clamp(v, -1.0f, 1.0f) * 32767.0f));
}
}  // namespace

std::unique_ptr<TrackData> separate(SeparatorBackend& backend, const float* left,
                                    const float* right, int64_t n, const SeparateOptions& opt,
                                    const ProgressFn& progress, const std::atomic<bool>* cancel) {
    const int stems = std::min(backend.numStems(), kMaxStems);
    if (n < 2 || stems < 1) return nullptr;

    const int64_t chunk = std::max<int64_t>(
        1, static_cast<int64_t>(opt.chunkSeconds * kSeparationSampleRate));
    const int64_t ov = std::clamp<int64_t>(
        static_cast<int64_t>(opt.overlapSeconds * kSeparationSampleRate), 0, chunk);

    auto track = std::make_unique<TrackData>();
    track->sampleRate = kSeparationSampleRate;
    track->length = n;
    track->numStems = stems;
    for (int s = 0; s < stems; ++s) track->pcm[s].assign(static_cast<size_t>(n) * 2, 0);

    // Count windows for progress reporting.
    int numWindows = 0;
    for (int64_t st = 0;; st += chunk) {
        ++numWindows;
        if (st + chunk + ov >= n) break;
    }

    std::vector<float> out;
    std::vector<float> tail;  // previous window's overlap region, [stem][ch][ov]
    int64_t tailLen = 0;

    auto checkCancel = [&] {
        if (cancel && cancel->load()) throw Cancelled();
    };

    int w = 0;
    for (int64_t start = 0;; start += chunk, ++w) {
        checkCancel();
        const bool last = start + chunk + ov >= n;
        const int64_t winEnd = last ? n : start + chunk + ov;
        const int64_t len = winEnd - start;

        out.assign(static_cast<size_t>(stems) * 2 * len, 0.0f);
        backend.process(left + start, right + start, len, out.data(), [&](float p) {
            checkCancel();
            if (progress) progress((w + std::clamp(p, 0.0f, 1.0f)) / numWindows);
        });

        const int64_t blend = (w > 0) ? std::min(tailLen, len) : 0;
        const int64_t writeEnd = last ? len : chunk;  // relative to start

        for (int s = 0; s < stems; ++s) {
            int16_t* dst = track->pcm[s].data();
            for (int c = 0; c < 2; ++c) {
                const float* src = out.data() + (static_cast<int64_t>(s) * 2 + c) * len;
                const float* prev = blend ? tail.data() + (static_cast<int64_t>(s) * 2 + c) * tailLen : nullptr;
                for (int64_t i = 0; i < writeEnd; ++i) {
                    float v = src[i];
                    if (i < blend) {
                        const float a = (static_cast<float>(i) + 0.5f) / static_cast<float>(blend);
                        v = prev[i] * (1.0f - a) + v * a;
                    }
                    dst[2 * (start + i) + c] = toInt16(v);
                }
            }
        }

        if (last) break;

        // Save [chunk, len) as the next window's crossfade source.
        tailLen = len - chunk;
        tail.assign(static_cast<size_t>(stems) * 2 * tailLen, 0.0f);
        for (int sc = 0; sc < stems * 2; ++sc)
            std::copy_n(out.data() + sc * len + chunk, tailLen, tail.data() + sc * tailLen);
    }
    if (progress) progress(1.0f);
    return track;
}

std::string separateWavFile(SeparatorBackend& backend, const std::string& inWav,
                            const std::string& outDir, const SeparateOptions& opt,
                            const ProgressFn& progress, const std::atomic<bool>* cancel) {
    AudioBuffer in;
    std::string err;
    if (!readWav(inWav, in, &err)) return err;
    if (in.frames() < 2) return "audio too short";

    // To stereo.
    std::vector<float> L = std::move(in.channels[0]);
    std::vector<float> R = in.channels.size() > 1 ? std::move(in.channels[1]) : L;
    in.channels.clear();

    // To 44.1 kHz. Resampling is ~2% of total time, report it as such.
    if (std::fabs(in.sampleRate - kSeparationSampleRate) > 0.5) {
        L = resample(L.data(), static_cast<int64_t>(L.size()), in.sampleRate, kSeparationSampleRate);
        R = resample(R.data(), static_cast<int64_t>(R.size()), in.sampleRate, kSeparationSampleRate);
    }
    if (progress) progress(0.02f);

    auto track = separate(backend, L.data(), R.data(), static_cast<int64_t>(L.size()), opt,
                          [&](float p) { if (progress) progress(0.02f + 0.96f * p); }, cancel);
    if (!track) return "separation failed";
    L.clear(); L.shrink_to_fit();
    R.clear(); R.shrink_to_fit();

    for (int s = 0; s < track->numStems; ++s) {
        // Write to a temp name then rename, so a crash never leaves a half
        // file that the cache would treat as valid.
        const std::string finalPath = outDir + "/" + kStemNames[s] + ".wav";
        const std::string tmpPath = finalPath + ".tmp";
        if (!writeWav16Stereo(tmpPath, track->pcm[s].data(), track->length,
                              static_cast<int>(kSeparationSampleRate), &err))
            return err;
        if (std::rename(tmpPath.c_str(), finalPath.c_str()) != 0) return "rename failed: " + finalPath;
    }
    if (progress) progress(1.0f);
    return {};
}

std::unique_ptr<TrackData> loadStemFiles(const std::string* paths, int count, std::string* error) {
    count = std::clamp(count, 1, kMaxStems);
    auto track = std::make_unique<TrackData>();
    track->numStems = count;
    for (int s = 0; s < count; ++s) {
        int64_t frames = 0;
        double rate = 0;
        if (!readWavAsInt16Stereo(paths[s], track->pcm[s], frames, rate, error)) return nullptr;
        if (s == 0) {
            track->length = frames;
            track->sampleRate = rate;
        } else {
            if (rate != track->sampleRate) {
                if (error) *error = "stems have different sample rates";
                return nullptr;
            }
            track->length = std::min(track->length, frames);  // tolerate off-by-a-few
        }
    }
    if (track->length < 2) {
        if (error) *error = "stems too short";
        return nullptr;
    }
    return track;
}

}  // namespace stemdj
