#pragma once
// Decoded audio kept in native memory (not the Java heap, not a WAV file): what the
// app decodes a song into (AudioDecoder.decodeToPcm) and what separation hands back.
// 16-bit stereo interleaved at `rate` (mono is doubled, more channels: the first two).
#include <cstdint>
#include <vector>

namespace karaoke {

struct Pcm {
    std::vector<int16_t> data;  // L R L R ...
    double rate = 44100.0;
    int64_t frames() const { return static_cast<int64_t>(data.size() / 2); }
};

inline Pcm* P(int64_t h) { return reinterpret_cast<Pcm*>(h); }

}  // namespace karaoke
