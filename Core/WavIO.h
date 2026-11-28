// Minimal WAV reader/writer (no dependencies).
// Reads PCM 16/24/32-bit int, 32-bit float, incl. WAVE_FORMAT_EXTENSIBLE.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace stemdj {

struct AudioBuffer {
    double sampleRate = 0.0;
    std::vector<std::vector<float>> channels;  // planar
    int64_t frames() const { return channels.empty() ? 0 : static_cast<int64_t>(channels[0].size()); }
};

// Returns false (and sets *error) on failure.
bool readWav(const std::string& path, AudioBuffer& out, std::string* error = nullptr);

// Writes 16-bit stereo from interleaved int16 (L,R,L,R...).
bool writeWav16Stereo(const std::string& path, const int16_t* interleaved, int64_t frames,
                      int sampleRate, std::string* error = nullptr);

// Reads a 16-bit stereo WAV straight into interleaved int16 (no float detour).
// Falls back to the generic reader for other formats.
bool readWavAsInt16Stereo(const std::string& path, std::vector<int16_t>& interleaved,
                          int64_t& frames, double& sampleRate, std::string* error = nullptr);

}  // namespace stemdj
