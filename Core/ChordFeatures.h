// Input features for the BTC chord model (Park et al., ISMIR 2019): log |CQT|,
// 144 bins at 24 per octave from C1, 22050 Hz, hop 2048, computed in 10 s
// chunks exactly like the model's training pipeline (librosa.cqt per chunk).
//
// A direct full-rate CQT (no octave downsampling): the same Hann-windowed
// complex filters as librosa (L1-normalised, scaled by sqrt(length)), so the
// numbers match librosa within ~0.04 in log magnitude.
#pragma once

#include <cstdint>
#include <vector>

namespace stemdj {

struct ChordFeatures {
    static constexpr int kBins = 144;
    static constexpr int kSampleRate = 22050;
    static constexpr int kHop = 2048;
    static constexpr int kChunk = 220500;  // 10 s at 22050 Hz
    static constexpr double kFrameSeconds = 10.0 / 108.0;  // BTC's time unit per frame

    int frames = 0;
    std::vector<float> data;  // frames x kBins, row-major
};

// `mono` at `sampleRate` (22050, or 44100 which is halved first; anything else
// is resampled linearly — fine for chords).
ChordFeatures computeChordFeatures(const float* mono, int64_t count, double sampleRate);

// 22050 Hz mono from `count` samples at `sampleRate`.
std::vector<float> toChordRate(const float* mono, int64_t count, double sampleRate);

}  // namespace stemdj
