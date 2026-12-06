// StemEngine — real-time 2-deck x up-to-6-stem mixer.
//
// Threading model
//   * Control thread (UI / JNI): load tracks, set parameters, read state.
//   * Audio thread: calls render() only. render() never allocates, frees,
//     locks or blocks.
//
// Parameters are plain atomics. Tracks are handed to the audio thread through
// an atomic pointer and handed back for deletion through a lock-free SPSC
// queue, so memory is only ever freed on the control thread
// (call collectGarbage() periodically, e.g. from a UI timer).
#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <vector>

#include "BeatTracker.h"

namespace stemdj {

constexpr int kMaxStems = 7;  // htdemucs: 4; Mac BS-RoFormer: 6, or 7 with the guitar split in two
constexpr int kNumDecks = 2;

// Stem order follows Demucs: drums, bass, other, vocals.
enum Stem : int { kDrums = 0, kBass = 1, kOther = 2, kVocals = 3 };

// Stems are stored as interleaved stereo int16 (L,R,L,R...) to halve memory:
// a 5-minute track with 4 stems is ~210 MB instead of ~420 MB as float.
struct TrackData {
    double sampleRate = 44100.0;
    int64_t length = 0;  // frames, identical for every stem
    int numStems = 0;
    std::array<std::vector<int16_t>, kMaxStems> pcm;  // size >= 2 * length
};

// Single-producer / single-consumer ring of raw pointers.
template <typename T, size_t N>
class SpscQueue {
public:
    bool push(T v) {
        const size_t h = head_.load(std::memory_order_relaxed);
        const size_t next = (h + 1) % N;
        if (next == tail_.load(std::memory_order_acquire)) return false;
        buf_[h] = v;
        head_.store(next, std::memory_order_release);
        return true;
    }
    bool pop(T& out) {
        const size_t t = tail_.load(std::memory_order_relaxed);
        if (t == head_.load(std::memory_order_acquire)) return false;
        out = buf_[t];
        tail_.store((t + 1) % N, std::memory_order_release);
        return true;
    }
    bool full() const {
        const size_t h = head_.load(std::memory_order_relaxed);
        return (h + 1) % N == tail_.load(std::memory_order_acquire);
    }

private:
    std::array<T, N> buf_{};
    std::atomic<size_t> head_{0};
    std::atomic<size_t> tail_{0};
};

class Deck {
public:
    Deck();
    ~Deck();
    Deck(const Deck&) = delete;
    Deck& operator=(const Deck&) = delete;

    void prepare(double outputSampleRate);

    // ---- control thread ----
    void loadTrack(std::unique_ptr<TrackData> track);
    void collectGarbage();

    void setPlaying(bool p) {
        if (p && !playing_.load()) syncSnap_.store(true);  // SYNC: line up on the first beat
        playing_.store(p);
    }
    void seekSeconds(double s) {
        userSeek_.store(true);
        seekRequest_.store(s < 0 ? 0 : s);
    }
    void setRate(float r) { rate_.store(r < 0.25f ? 0.25f : (r > 4.f ? 4.f : r)); }
    void setGain(float g) { gain_.store(g < 0 ? 0 : g); }
    // Keylock: tempo changes keep the pitch (time-stretch) instead of varispeed.
    void setKeylock(bool on) { keylock_.store(on); }
    bool keylock() const { return keylock_.load(); }
    // Key change (karaoke): pitch moves by `semitones` (-12..12) and tempo does
    // not, through the same time-stretcher as keylock. 0 = off.
    void setTransposeSemitones(float semitones) {
        transpose_.store(semitones < -12.f ? -12.f : (semitones > 12.f ? 12.f : semitones));
    }
    float transposeSemitones() const { return transpose_.load(); }
    // Scratch (jog wheel touched): while active the deck follows `velocity` in
    // track seconds per second (1 = normal, negative = backwards, 0 = held
    // still), whether or not it is playing. Keylock is bypassed meanwhile.
    void setScratch(bool active) { scratching_.store(active); }
    void setScratchVelocity(float v) { scratchVel_.store(v < -8.f ? -8.f : (v > 8.f ? 8.f : v)); }
    // Pitch bend (jog edge): temporary tempo multiplier on top of the rate.
    void setBend(float b) { bend_.store(b < 0.5f ? 0.5f : (b > 1.5f ? 1.5f : b)); }
    // Beats of the loaded track (from trackBeats on its drums). Cleared by loadTrack.
    void setBeatGrid(std::vector<double> beats, int downbeat);
    // SYNC: follow the other deck's tempo and beat (the engine adjusts this deck).
    void setSync(bool on) {
        if (on && !sync_.load()) syncSnap_.store(true);
        sync_.store(on);
    }
    bool sync() const { return sync_.load(); }
    // Tempo heard now (beats per minute, with rate, bend and SYNC), 0 without beats.
    float currentBpm() const { return bpmNow_.load(); }
    // Extra speed factor SYNC applies on top of the rate (1 = none).
    float syncFactor() const { return syncMulShown_.load(); }
    // Loop [startSec, endSec) of the track; end <= start turns it off. A jump
    // (seekSeconds) out of the loop leaves it.
    void setLoop(double startSec, double endSec);
    void clearLoop() { setLoop(0, 0); }
    // Loops `beats` beats starting at the beat nearest the playhead (or, when a
    // loop is on, from its start: resizing). Needs the beat grid; false without.
    bool loopBeats(double beats);
    // The loop playing now (track seconds), or -1 / -1 when there is none.
    double loopStartSec() const { return loopShownS_.load(std::memory_order_relaxed); }
    double loopEndSec() const { return loopShownE_.load(std::memory_order_relaxed); }
    void setStemGain(int stem, float g);
    void setStemMute(int stem, bool m);
    void setStemSolo(int stem, bool s);

    bool isPlaying() const { return playing_.load(); }
    bool isLoaded() const { return loaded_.load(); }
    double positionSeconds() const { return positionSec_.load(); }
    double durationSeconds() const { return durationSec_.load(); }
    float peak() const { return peak_.load(); }

    // ---- audio thread ----
    // Adds (does not overwrite) into outL/outR.
    void render(float* outL, float* outR, int frames);

    // What SYNC needs to know about a deck (audio thread, before render()).
    struct BeatState {
        bool ok = false;        // loaded and has beats
        bool playing = false;
        double posSec = 0;      // heard position, track seconds
        double phase = 0;       // fractional beat index
        double period = 0.5;    // track seconds per beat here
        double baseRate = 1;    // rate * bend (without SYNC)
        double effRate = 1;     // rate actually played
    };
    BeatState beatState() const;
    // SYNC result for the next block: speed factor, and an optional jump (track s).
    void applySync(double factor, double seekSec);

private:
    struct Stretcher;  // Signalsmith Stretch + its buffers (StemEngine.cpp)

    void computeTargets(float* targets) const;
    void renderVarispeed(float* outL, float* outR, int frames, const float* targets, bool playing,
                         float& blockPeak);
    void renderKeylock(float* outL, float* outR, int frames, const float* targets, bool playing,
                       float& blockPeak);
    void renderScratch(float* outL, float* outR, int frames, const float* targets, float& blockPeak);
    float baseRate() const { return rate_.load(std::memory_order_relaxed) * bend_.load(std::memory_order_relaxed); }
    float effectiveRate() const { return baseRate() * syncMul_; }
    // Mixes `count` track frames from readPos_ (1x speed) into inL/inR, zero past the end.
    void mixInput(float* inL, float* inR, int count, const float* targets);
    // Stems mixed at track frame `pos` (linear interpolation), gains as they are now.
    void frameAt(double pos, float& l, float& r) const;
    void pollLoop(bool userSeek);  // audio thread: pick up a new loop
    // Advances `pos` by `step`; wraps at the loop end (starts a short crossfade).
    void advance(double& pos, double step);
    double heardPos() const;  // track frame that is audible now (keylock adds latency)

    // shared
    std::atomic<TrackData*> pending_{nullptr};
    SpscQueue<TrackData*, 16> retired_;
    std::atomic<bool> playing_{false};
    std::atomic<bool> loaded_{false};
    std::atomic<double> seekRequest_{-1.0};
    std::atomic<float> rate_{1.0f};
    std::atomic<float> gain_{1.0f};
    std::atomic<bool> keylock_{false};
    std::atomic<float> transpose_{0.0f};
    std::atomic<bool> scratching_{false};
    std::atomic<float> scratchVel_{0.0f};
    std::atomic<float> bend_{1.0f};
    std::array<std::atomic<float>, kMaxStems> stemGain_;
    std::array<std::atomic<bool>, kMaxStems> stemMute_;
    std::array<std::atomic<bool>, kMaxStems> stemSolo_;
    std::atomic<double> positionSec_{0.0};
    std::atomic<double> durationSec_{0.0};
    std::atomic<float> peak_{0.0f};
    std::atomic<const BeatGrid*> grid_{nullptr};
    std::vector<std::unique_ptr<BeatGrid>> grids_;  // control thread; kept alive for the audio thread
    std::atomic<bool> sync_{false};
    std::atomic<bool> syncSnap_{false};
    std::atomic<float> bpmNow_{0.0f};
    std::atomic<float> syncMulShown_{1.0f};
    std::atomic<bool> userSeek_{false};
    // Loop, control -> audio: a seqlock (odd generation = being written).
    std::atomic<uint32_t> loopGen_{0};
    std::atomic<double> loopReqS_{0.0}, loopReqE_{0.0};
    std::atomic<double> loopShownS_{-1.0}, loopShownE_{-1.0};

    // audio-thread only
    TrackData* current_ = nullptr;
    double outputRate_ = 48000.0;
    double readPos_ = 0.0;  // in track frames
    float smoothCoef_ = 0.01f;
    std::array<float, kMaxStems> curStemGain_{};
    float curPlay_ = 0.0f;  // ramps 0..1 on play/pause to avoid clicks
    std::unique_ptr<Stretcher> st_;
    bool stretchOn_ = false;      // keylock path active (keylock or transpose)
    float curTranspose_ = 0.0f;   // transpose the stretcher is set to (audio thread)
    bool stretchPrimed_ = false;  // outputSeek done since the last jump
    double stretchAcc_ = 0.0;     // fractional input frames
    bool wasScratching_ = false;
    double curScratchVel_ = 0.0;  // smoothed
    float scratchCoef_ = 0.01f;   // ~8 ms smoothing of the hand's speed
    double stretchLead_ = 0;      // input frames fed ahead of what is heard (stretcher pre-roll)
    float syncMul_ = 1.0f;        // SYNC speed factor (smoothed)
    float syncTarget_ = 1.0f;
    uint32_t loopSeen_ = 0;
    bool loopOn_ = false;
    double loopS_ = 0, loopE_ = 0;  // track frames
    static constexpr int kLoopXfade = 128;  // frames of crossfade at the wrap (~3 ms)
    int xfLeft_ = 0;        // crossfade frames still to go
    double xfPos_ = 0;      // where the audio would have continued (past the loop end)

    friend class StemEngine;
};

class StemEngine {
public:
    explicit StemEngine(double outputSampleRate);

    // Only call while render() is not running (e.g. audio stream closed).
    void setOutputSampleRate(double outputSampleRate);

    Deck& deck(int i) { return decks_[i < 0 ? 0 : (i >= kNumDecks ? kNumDecks - 1 : i)]; }

    // 0 = full deck A, 1 = full deck B (equal-power curve)
    void setCrossfader(float x) { crossfader_.store(x < 0 ? 0 : (x > 1 ? 1 : x)); }
    void setMasterGain(float g) { master_.store(g < 0 ? 0 : g); }
    void collectGarbage();

    // Audio thread. Writes (overwrites) non-interleaved output.
    void render(float* outL, float* outR, int frames);
    // Convenience for interleaved stereo callbacks (Oboe float stereo).
    void renderInterleaved(float* out, int frames);

private:
    static constexpr int kBlock = 256;
    std::array<Deck, kNumDecks> decks_;
    std::atomic<float> crossfader_{0.5f};
    std::atomic<float> master_{0.8f};
    float smoothCoef_ = 0.01f;
    double outputRate_ = 48000.0;
    float curXA_ = 0.70710678f, curXB_ = 0.70710678f, curMaster_ = 0.8f;
    std::array<std::array<float, kBlock>, kNumDecks> bufL_{}, bufR_{};
    std::array<float, kBlock> tmpL_{}, tmpR_{};

    void updateSync(double blockSeconds);
};

}  // namespace stemdj
