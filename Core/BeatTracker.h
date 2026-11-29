#pragma once
// Beat tracking for SYNC, meant to run on the separated drums stem.
//
//   onset strength (log spectral flux, 100 frames/s)
//   -> global tempo (autocorrelation, prior around 120 BPM)
//   -> local tempo every second (follows live bands that drift)
//   -> beats by dynamic programming (Ellis 2007) with the local tempo
//   -> bar start: the beat phase (of 4) with the most kick (low-band) energy
#include <cstdint>
#include <vector>

namespace stemdj {

struct BeatInfo {
    std::vector<double> beats;  // seconds, increasing
    int downbeat = 0;           // index (0..3) of the first beat that starts a bar
    double bpm = 0;             // median over the song
};

// mono: samples at sampleRate. Returns no beats for silence or very short input.
BeatInfo trackBeats(const float* mono, int64_t frames, double sampleRate);

// Beat grid lookups (also used by the engine's SYNC).
struct BeatGrid {
    std::vector<double> t;  // beat times, seconds
    int downbeat = 0;

    bool valid() const { return t.size() >= 4; }
    // Fractional beat index at `sec` (extrapolated past both ends).
    double phaseAt(double sec) const;
    // Seconds per beat around `sec` (average over a few beats).
    double periodAt(double sec) const;
    // Time of (fractional) beat `index` (extrapolated past both ends).
    double timeAt(double index) const;
};

}  // namespace stemdj
