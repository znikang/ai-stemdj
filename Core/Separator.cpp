#include "Separator.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <exception>
#include <mutex>
#include <thread>
#include <vector>

#include "Resampler.h"
#include "WavIO.h"

namespace stemdj {

const char* const kStemNames[kMaxStems] = {"drums", "bass", "other", "vocals", "guitar", "piano"};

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
    const int requestedThreads = std::max(1, opt.threads);

    // ---- window layout
    const int64_t maxChunk = std::max<int64_t>(
        1, static_cast<int64_t>(opt.chunkSeconds * kSeparationSampleRate));
    int64_t chunk = maxChunk;
    if (requestedThreads > 1) {
        const int64_t even = (n + requestedThreads - 1) / requestedThreads;
        const int64_t minChunk = std::min<int64_t>(
            maxChunk, static_cast<int64_t>(opt.minChunkSeconds * kSeparationSampleRate));
        chunk = std::clamp<int64_t>(even, std::max<int64_t>(1, minChunk), maxChunk);
    }
    const int64_t ov = std::clamp<int64_t>(
        static_cast<int64_t>(opt.overlapSeconds * kSeparationSampleRate), 0, chunk);

    struct Window { int64_t start, len; bool last; };
    std::vector<Window> wins;
    for (int64_t start = 0;; start += chunk) {
        const bool last = start + chunk + ov >= n;
        const int64_t end = last ? n : start + chunk + ov;
        wins.push_back({start, end - start, last});
        if (last) break;
    }
    const int W = static_cast<int>(wins.size());
    const int T = std::min(requestedThreads, W);

    auto track = std::make_unique<TrackData>();
    track->sampleRate = kSeparationSampleRate;
    track->length = n;
    track->numStems = stems;
    for (int s = 0; s < stems; ++s) track->pcm[s].assign(static_cast<size_t>(n) * 2, 0);

    // Overlap regions are kept as float and blended after all windows finish.
    // Window k's head = its first `ov` frames, tail = frames [chunk, len).
    std::vector<std::vector<float>> heads(W), tails(W);
    std::unique_ptr<std::atomic<float>[]> winProgress(new std::atomic<float>[W]);
    for (int k = 0; k < W; ++k) winProgress[k].store(0.0f);

    std::atomic<int> nextWindow{0};
    std::atomic<bool> failed{false};
    std::atomic<int> runningWorkers{T};
    std::exception_ptr firstError;
    std::mutex errMutex;
    std::mutex doneMutex;
    std::condition_variable doneCv;

    auto worker = [&] {
        std::vector<float> out;
        for (;;) {
            if (failed.load() || (cancel && cancel->load())) break;  // don't start new work
            const int k = nextWindow.fetch_add(1);
            if (k >= W) break;
            const Window& w = wins[k];
            try {
                out.assign(static_cast<size_t>(stems) * 2 * w.len, 0.0f);
                backend.process(left + w.start, right + w.start, w.len, out.data(), [&](float p) {
                    if (failed.load() || (cancel && cancel->load())) throw Cancelled();
                    winProgress[k].store(std::clamp(p, 0.0f, 1.0f));
                });
                if (cancel && cancel->load()) throw Cancelled();

                const int64_t headLen = k > 0 ? ov : 0;
                const int64_t coreEnd = w.last ? w.len : chunk;
                if (headLen) heads[k].resize(static_cast<size_t>(stems) * 2 * ov);
                if (!w.last) tails[k].resize(static_cast<size_t>(stems) * 2 * (w.len - chunk));
                for (int s = 0; s < stems; ++s) {
                    int16_t* dst = track->pcm[s].data();
                    for (int c = 0; c < 2; ++c) {
                        const int sc = s * 2 + c;
                        const float* src = out.data() + static_cast<int64_t>(sc) * w.len;
                        for (int64_t i = headLen; i < coreEnd; ++i)
                            dst[2 * (w.start + i) + c] = toInt16(src[i]);
                        if (headLen) std::copy_n(src, ov, heads[k].data() + sc * ov);
                        if (!w.last)
                            std::copy_n(src + chunk, w.len - chunk,
                                        tails[k].data() + sc * (w.len - chunk));
                    }
                }
                winProgress[k].store(1.0f);
            } catch (...) {
                std::lock_guard<std::mutex> g(errMutex);
                if (!firstError) firstError = std::current_exception();
                failed.store(true);
            }
        }
        {
            std::lock_guard<std::mutex> g(doneMutex);
            runningWorkers.fetch_sub(1);
        }
        doneCv.notify_all();
    };

    std::vector<std::thread> threads;
    threads.reserve(T);
    for (int t = 0; t < T; ++t) threads.emplace_back(worker);

    auto joinAll = [&] {
        for (auto& th : threads)
            if (th.joinable()) th.join();
    };

    // Report progress from *this* thread only (callers may be JNI-bound).
    float lastReported = -1.0f;
    try {
        for (;;) {
            {
                std::unique_lock<std::mutex> lk(doneMutex);
                doneCv.wait_for(lk, std::chrono::milliseconds(100),
                                [&] { return runningWorkers.load() == 0; });
            }
            if (progress && !failed.load()) {
                float sum = 0.0f;
                for (int k = 0; k < W; ++k) sum += winProgress[k].load();
                const float p = sum / static_cast<float>(W);
                if (p > lastReported) {
                    lastReported = p;
                    progress(p);
                }
            }
            if (runningWorkers.load() == 0) break;
        }
    } catch (...) {
        failed.store(true);  // the callback threw: stop workers, then propagate
        joinAll();
        throw;
    }
    joinAll();
    if (firstError) std::rethrow_exception(firstError);
    if (cancel && cancel->load()) throw Cancelled();  // stopped before taking more windows

    // Crossfade the overlaps between neighbouring windows.
    for (int k = 1; k < W; ++k) {
        const int64_t start = wins[k].start;
        for (int s = 0; s < stems; ++s) {
            int16_t* dst = track->pcm[s].data();
            for (int c = 0; c < 2; ++c) {
                const int sc = s * 2 + c;
                const float* prev = tails[k - 1].data() + sc * ov;
                const float* cur = heads[k].data() + sc * ov;
                for (int64_t i = 0; i < ov; ++i) {
                    const float a = (static_cast<float>(i) + 0.5f) / static_cast<float>(ov);
                    dst[2 * (start + i) + c] = toInt16(prev[i] * (1.0f - a) + cur[i] * a);
                }
            }
        }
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
        // Both channels at once.
        std::exception_ptr rErr;
        std::thread rt([&] {
            try {
                R = resample(R.data(), static_cast<int64_t>(R.size()), in.sampleRate, kSeparationSampleRate);
            } catch (...) {
                rErr = std::current_exception();
            }
        });
        try {
            L = resample(L.data(), static_cast<int64_t>(L.size()), in.sampleRate, kSeparationSampleRate);
        } catch (...) {
            rt.join();
            throw;
        }
        rt.join();
        if (rErr) std::rethrow_exception(rErr);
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
