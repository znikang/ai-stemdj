// Chunked source separation.
//
// The model backend is injected (SeparatorBackend) so the chunking/crossfade
// logic can be unit-tested without the 80 MB model. Separating in ~60 s
// overlapping windows keeps peak memory bounded regardless of track length,
// and is the basis for "play while separating" later.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <stdexcept>
#include <string>

#include "StemEngine.h"

namespace stemdj {

constexpr double kSeparationSampleRate = 44100.0;  // what htdemucs expects

class SeparatorBackend {
public:
    virtual ~SeparatorBackend() = default;
    virtual int numStems() const = 0;
    // in: planar stereo, n frames at 44.1 kHz.
    // out: preallocated, planar, layout out[(stem * 2 + channel) * n + i].
    // progress: 0..1 within this call. May throw (e.g. Cancelled).
    virtual void process(const float* left, const float* right, int64_t n, float* out,
                         const std::function<void(float)>& progress) = 0;
};

struct Cancelled : std::runtime_error {
    Cancelled() : std::runtime_error("separation cancelled") {}
};

struct SeparateOptions {
    double chunkSeconds = 60.0;
    double overlapSeconds = 4.0;  // linear crossfade between windows
};

using ProgressFn = std::function<void(float progress)>;

// Separates 44.1 kHz planar stereo into an int16 TrackData ready for a Deck.
// Throws Cancelled if *cancel becomes true. Returns nullptr on bad input.
std::unique_ptr<TrackData> separate(SeparatorBackend& backend, const float* left,
                                    const float* right, int64_t n, const SeparateOptions& opt,
                                    const ProgressFn& progress, const std::atomic<bool>* cancel);

// Full pipeline used by the app:
// any WAV -> stereo -> 44.1 kHz -> separate -> <outDir>/{drums,bass,other,vocals}.wav
// Returns empty string on success, otherwise an error message.
std::string separateWavFile(SeparatorBackend& backend, const std::string& inWav,
                            const std::string& outDir, const SeparateOptions& opt,
                            const ProgressFn& progress, const std::atomic<bool>* cancel);

// Loads stem WAVs (same length, any rate) into a TrackData for Deck::loadTrack.
std::unique_ptr<TrackData> loadStemFiles(const std::string* paths, int count, std::string* error);

extern const char* const kStemNames[kMaxStems];  // "drums","bass","other","vocals"

}  // namespace stemdj
