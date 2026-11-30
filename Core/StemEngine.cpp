#include "StemEngine.h"

#include <algorithm>
#include <cmath>

#include "third_party/signalsmith/signalsmith-stretch.h"

namespace stemdj {

namespace {
constexpr float kHalfPi = 1.57079632679f;
constexpr double kSmoothSeconds = 0.005;  // 5 ms parameter ramps
constexpr float kInt16ToFloat = 1.0f / 32768.0f;

float smoothingCoef(double sampleRate) {
    return static_cast<float>(1.0 - std::exp(-1.0 / (kSmoothSeconds * sampleRate)));
}
}  // namespace

// ============================================================ Deck

// Keylock: Signalsmith Stretch runs at the stems' own sample rate (44.1 kHz;
// using its transpose to also convert the rate measurably detunes, ~0.3 %),
// writes into a small FIFO, and the FIFO is resampled to the output rate.
struct Deck::Stretcher {
    static constexpr double kRate = 44100.0;  // stems are always 44.1 kHz
    static constexpr int kMaxInput = 32768;   // outputSeekLength at 4x is ~20k
    static constexpr int kChunk = 256;        // stretched frames per process() call
    static constexpr int kFifo = 4096;
    signalsmith::stretch::SignalsmithStretch<float> s;
    std::vector<float> inL, inR, fifoL, fifoR;
    int fifoCount = 0;    // valid frames in the FIFO
    double fifoPos = 0;   // fractional read position in the FIFO
    double trackRate = 0;
};

Deck::Deck() : st_(std::make_unique<Stretcher>()) {
    for (int s = 0; s < kMaxStems; ++s) {
        stemGain_[s].store(1.0f);
        stemMute_[s].store(false);
        stemSolo_[s].store(false);
    }
}

Deck::~Deck() {
    // Only safe once the audio stream is stopped.
    delete pending_.exchange(nullptr);
    collectGarbage();
    delete current_;
}

void Deck::prepare(double outputSampleRate) {
    outputRate_ = outputSampleRate > 0 ? outputSampleRate : 48000.0;
    smoothCoef_ = smoothingCoef(outputRate_);
    scratchCoef_ = static_cast<float>(1.0 - std::exp(-1.0 / (0.008 * outputRate_)));
    // Control thread, stream stopped: configure and pre-allocate everything so
    // the audio thread never allocates (outputSeek grows two scratch buffers
    // the first time it runs).
    Stretcher& st = *st_;
    st.s.presetCheaper(2, static_cast<float>(Stretcher::kRate), true);
    st.inL.assign(Stretcher::kMaxInput, 0.0f);
    st.inR.assign(Stretcher::kMaxInput, 0.0f);
    st.fifoL.assign(Stretcher::kFifo, 0.0f);
    st.fifoR.assign(Stretcher::kFifo, 0.0f);
    st.fifoCount = 0;
    st.fifoPos = 0;
    float* in[2] = {st.inL.data(), st.inR.data()};
    st.s.outputSeek(in, std::min(Stretcher::kMaxInput, st.s.outputSeekLength(4.0f)));
    st.s.reset();
    st.trackRate = 0;
    stretchOn_ = false;
    stretchPrimed_ = false;
}

void Deck::setBeatGrid(std::vector<double> beats, int downbeat) {
    auto g = std::make_unique<BeatGrid>();
    g->t = std::move(beats);
    g->downbeat = downbeat;
    grid_.store(g->valid() ? g.get() : nullptr, std::memory_order_release);
    grids_.push_back(std::move(g));  // freed with the deck: a few KB per song
}

Deck::BeatState Deck::beatState() const {
    BeatState b;
    const BeatGrid* g = grid_.load(std::memory_order_acquire);
    if (!current_ || !g) return b;
    b.ok = true;
    b.playing = playing_.load(std::memory_order_relaxed) && !scratching_.load(std::memory_order_relaxed);
    b.posSec = heardPos() / current_->sampleRate;
    b.phase = g->phaseAt(b.posSec);
    b.period = g->periodAt(b.posSec);
    b.baseRate = baseRate();
    b.effRate = effectiveRate();
    return b;
}

void Deck::applySync(double factor, double seekSec) {
    syncTarget_ = static_cast<float>(factor);
    if (seekSec >= 0) seekRequest_.store(seekSec, std::memory_order_release);
}

void Deck::setLoop(double startSec, double endSec) {
    const uint32_t g = loopGen_.load(std::memory_order_relaxed);
    loopGen_.store(g + 1);  // odd: writing (all seq_cst: a simple, correct seqlock)
    loopReqS_.store(startSec);
    loopReqE_.store(endSec);
    loopGen_.store(g + 2);
}

bool Deck::loopBeats(double beats) {
    const BeatGrid* g = grid_.load(std::memory_order_acquire);
    if (!g || beats <= 0) return false;
    double startBeat;
    const double ls = loopShownS_.load(std::memory_order_relaxed);
    if (ls >= 0) startBeat = std::round(g->phaseAt(ls));  // resize the loop that plays
    else startBeat = std::round(g->phaseAt(positionSec_.load(std::memory_order_relaxed)));
    const double s = g->timeAt(startBeat), e = g->timeAt(startBeat + beats);
    if (!(e > s)) return false;
    setLoop(std::max(0.0, s), e);
    return true;
}

void Deck::pollLoop(bool userSeek) {
    if (!current_) return;
    bool fresh = false;  // a loop set together with a jump keeps the loop
    const uint32_t g1 = loopGen_.load();
    if (g1 != loopSeen_ && !(g1 & 1u)) {
        const double s = loopReqS_.load();
        const double e = loopReqE_.load();
        if (loopGen_.load() == g1) {
            loopSeen_ = g1;
            fresh = true;
            const double sr = current_->sampleRate;
            const double last = static_cast<double>(current_->length - 2);
            loopOn_ = e > s && s * sr < last;
            if (loopOn_) {
                loopS_ = s * sr;
                loopE_ = std::min(e * sr, last);
                const double len = loopE_ - loopS_;
                const double hp = heardPos();
                if (hp >= loopE_) {  // already past it: jump in, same place in the bar
                    readPos_ = loopS_ + std::fmod(hp - loopS_, len);
                    stretchPrimed_ = false;
                } else if (stretchOn_ && stretchPrimed_ && readPos_ >= loopE_) {
                    readPos_ = hp;  // keylock fed past the end already: feed again from what is heard
                    stretchPrimed_ = false;
                }
            }
            xfLeft_ = 0;
        }
    }
    if (loopOn_ && userSeek && !fresh) {
        const double p = readPos_;
        if (p < loopS_ || p >= loopE_) loopOn_ = false;  // jumped out
    } else if (loopOn_ && readPos_ >= loopE_ && !stretchOn_) {
        readPos_ = loopS_ + std::fmod(readPos_ - loopS_, loopE_ - loopS_);  // e.g. SYNC jumped past the end
    }
    const double sr = current_->sampleRate;
    loopShownS_.store(loopOn_ ? loopS_ / sr : -1.0, std::memory_order_relaxed);
    loopShownE_.store(loopOn_ ? loopE_ / sr : -1.0, std::memory_order_relaxed);
}

void Deck::advance(double& pos, double step) {
    const double before = pos;
    pos += step;
    if (loopOn_ && before < loopE_ && pos >= loopE_) {
        xfPos_ = pos;  // keep the tail going for a moment: no click at the wrap
        xfLeft_ = kLoopXfade;
        pos -= loopE_ - loopS_;
    }
}

void Deck::frameAt(double pos, float& l, float& r) const {
    const TrackData& tr = *current_;
    l = r = 0.0f;
    if (pos < 0 || pos >= static_cast<double>(tr.length - 1)) return;
    const int64_t idx = static_cast<int64_t>(pos);
    const float frac = static_cast<float>(pos - static_cast<double>(idx));
    for (int s = 0; s < tr.numStems; ++s) {
        const int16_t* p = tr.pcm[s].data() + 2 * idx;
        l += curStemGain_[s] * (static_cast<float>(p[0]) + frac * static_cast<float>(p[2] - p[0]));
        r += curStemGain_[s] * (static_cast<float>(p[1]) + frac * static_cast<float>(p[3] - p[1]));
    }
}

void Deck::loadTrack(std::unique_ptr<TrackData> track) {
    if (!track) return;
    grid_.store(nullptr);
    clearLoop();
    track->numStems = std::clamp(track->numStems, 1, kMaxStems);
    if (track->length < 2 || track->sampleRate <= 0) return;
    for (int s = 0; s < track->numStems; ++s) {
        if (static_cast<int64_t>(track->pcm[s].size()) < 2 * track->length)
            return;  // malformed, refuse
    }
    playing_.store(false);
    // If the audio thread never picked up the previous pending track,
    // we still own it and can free it here.
    delete pending_.exchange(track.release(), std::memory_order_acq_rel);
    collectGarbage();
}

void Deck::collectGarbage() {
    TrackData* t = nullptr;
    while (retired_.pop(t)) delete t;
}

void Deck::setStemGain(int stem, float g) {
    if (stem >= 0 && stem < kMaxStems) stemGain_[stem].store(std::max(0.0f, g));
}
void Deck::setStemMute(int stem, bool m) {
    if (stem >= 0 && stem < kMaxStems) stemMute_[stem].store(m);
}
void Deck::setStemSolo(int stem, bool s) {
    if (stem >= 0 && stem < kMaxStems) stemSolo_[stem].store(s);
}

void Deck::computeTargets(float* targets) const {
    const int n = current_ ? current_->numStems : 0;
    bool anySolo = false;
    for (int s = 0; s < n; ++s) anySolo |= stemSolo_[s].load(std::memory_order_relaxed);
    const float deckGain = gain_.load(std::memory_order_relaxed);
    for (int s = 0; s < kMaxStems; ++s) {
        float t = 0.0f;
        if (s < n && !stemMute_[s].load(std::memory_order_relaxed) &&
            (!anySolo || stemSolo_[s].load(std::memory_order_relaxed)))
            t = stemGain_[s].load(std::memory_order_relaxed) * deckGain;
        targets[s] = t;
    }
}

void Deck::render(float* outL, float* outR, int frames) {
    // 1. Pick up a newly loaded track (only if we can hand the old one back).
    if (!retired_.full()) {
        TrackData* incoming = pending_.exchange(nullptr, std::memory_order_acq_rel);
        if (incoming) {
            if (current_) retired_.push(current_);
            current_ = incoming;
            readPos_ = 0.0;
            curPlay_ = 0.0f;
            stretchPrimed_ = false;
            positionSec_.store(0.0);
            durationSec_.store(static_cast<double>(current_->length) / current_->sampleRate);
            loaded_.store(true);
            float t[kMaxStems];
            computeTargets(t);
            for (int s = 0; s < kMaxStems; ++s) curStemGain_[s] = t[s];
        }
    }
    if (!current_) return;

    const TrackData& tr = *current_;
    const int64_t last = tr.length - 1;

    // 2. Keylock switched (scratching bypasses it): continue from what is audible now, re-prime.
    const bool scratching = scratching_.load(std::memory_order_relaxed);
    const bool wantStretch = (keylock_.load(std::memory_order_relaxed) ||
                              transpose_.load(std::memory_order_relaxed) != 0.0f) && !scratching;
    if (wantStretch != stretchOn_) {
        readPos_ = heardPos();
        stretchOn_ = wantStretch;
        stretchPrimed_ = false;
    }

    // 3. Seek.
    const double seek = seekRequest_.exchange(-1.0, std::memory_order_acq_rel);
    const bool userSeek = seek >= 0.0 && userSeek_.exchange(false, std::memory_order_acq_rel);
    if (seek >= 0.0) {
        readPos_ = std::min(seek * tr.sampleRate, static_cast<double>(last));
        stretchPrimed_ = false;
        xfLeft_ = 0;
    }
    pollLoop(userSeek);

    // SYNC factor: glide to the target over a few blocks (no zipper noise).
    syncMul_ += (syncTarget_ - syncMul_) * 0.25f;
    syncMulShown_.store(syncMul_, std::memory_order_relaxed);

    const bool playing = playing_.load(std::memory_order_relaxed);
    if (scratching) {
        if (!wasScratching_) {  // hand lands on the platter: start from the current speed
            curScratchVel_ = playing ? effectiveRate() * curPlay_ : 0.0;
            wasScratching_ = true;
        }
        float targets[kMaxStems];
        computeTargets(targets);
        float blockPeak = 0.0f;
        renderScratch(outL, outR, frames, targets, blockPeak);
        positionSec_.store(readPos_ / tr.sampleRate, std::memory_order_relaxed);
        const float decayed = peak_.load(std::memory_order_relaxed) * 0.9f;
        peak_.store(std::max(decayed, blockPeak), std::memory_order_relaxed);
        return;
    }
    if (wasScratching_) {  // released: carry on at once, like a record let go
        wasScratching_ = false;
        curPlay_ = playing ? 1.0f : 0.0f;
    }
    if (!playing && curPlay_ < 1e-4f) {
        if (stretchPrimed_) {  // paused: resume from the audible position
            readPos_ = heardPos();
            stretchPrimed_ = false;
        }
        curPlay_ = 0.0f;
        positionSec_.store(readPos_ / tr.sampleRate, std::memory_order_relaxed);
        peak_.store(peak_.load(std::memory_order_relaxed) * 0.9f, std::memory_order_relaxed);
        return;
    }

    float targets[kMaxStems];
    computeTargets(targets);
    float blockPeak = 0.0f;
    if (stretchOn_)
        renderKeylock(outL, outR, frames, targets, playing, blockPeak);
    else
        renderVarispeed(outL, outR, frames, targets, playing, blockPeak);

    positionSec_.store(heardPos() / tr.sampleRate, std::memory_order_relaxed);
    const float decayed = peak_.load(std::memory_order_relaxed) * 0.9f;
    peak_.store(std::max(decayed, blockPeak), std::memory_order_relaxed);
}

double Deck::heardPos() const {
    if (!current_) return 0.0;
    double p = readPos_;
    if (stretchOn_ && stretchPrimed_) {
        // fed input not yet heard: the stretcher's pre-roll plus the FIFO (at the playback rate)
        const Stretcher& st = *st_;
        p -= stretchLead_ + (st.fifoCount - st.fifoPos) * effectiveRate();
        // The feed wrapped at the loop end but what is heard hasn't yet.
        if (loopOn_ && p < loopS_ && readPos_ >= loopS_ && readPos_ < loopE_) p += loopE_ - loopS_;
    }
    return std::clamp(p, 0.0, static_cast<double>(current_->length - 1));
}

void Deck::renderVarispeed(float* outL, float* outR, int frames, const float* targets, bool playing,
                           float& blockPeak) {
    const TrackData& tr = *current_;
    const int64_t last = tr.length - 1;
    const float playTarget = playing ? 1.0f : 0.0f;
    const double step = effectiveRate() * tr.sampleRate / outputRate_;
    const int n = tr.numStems;
    const float k = smoothCoef_;

    for (int i = 0; i < frames; ++i) {
        if (readPos_ >= static_cast<double>(last)) {
            readPos_ = static_cast<double>(last);
            curPlay_ = 0.0f;
            playing_.store(false, std::memory_order_relaxed);
            break;
        }
        curPlay_ += (playTarget - curPlay_) * k;
        for (int s = 0; s < n; ++s) curStemGain_[s] += (targets[s] - curStemGain_[s]) * k;
        float l, r;
        frameAt(readPos_, l, r);
        if (xfLeft_ > 0) {  // just wrapped: fade the old tail out, the loop start in
            float ol, orr;
            frameAt(xfPos_, ol, orr);
            const float w = static_cast<float>(xfLeft_) / kLoopXfade;
            l = l * (1.0f - w) + ol * w;
            r = r * (1.0f - w) + orr * w;
            xfPos_ += step;
            --xfLeft_;
        }
        l *= curPlay_ * kInt16ToFloat;
        r *= curPlay_ * kInt16ToFloat;
        outL[i] += l;
        outR[i] += r;
        blockPeak = std::max(blockPeak, std::max(std::fabs(l), std::fabs(r)));

        advance(readPos_, step);
        if (!playing && curPlay_ < 1e-4f) {  // fade-out finished
            curPlay_ = 0.0f;
            break;
        }
    }
}

void Deck::renderScratch(float* outL, float* outR, int frames, const float* targets, float& blockPeak) {
    const TrackData& tr = *current_;
    const double last = static_cast<double>(tr.length - 2);  // keep idx + 1 in range
    const double toOut = tr.sampleRate / outputRate_;
    const double target = scratchVel_.load(std::memory_order_relaxed);
    const int n = tr.numStems;
    const float k = smoothCoef_;
    for (int i = 0; i < frames; ++i) {
        curScratchVel_ += (target - curScratchVel_) * scratchCoef_;
        if (readPos_ < 0.0) readPos_ = 0.0;
        if (readPos_ > last) readPos_ = last;
        const int64_t idx = static_cast<int64_t>(readPos_);
        const float frac = static_cast<float>(readPos_ - static_cast<double>(idx));
        // Fade out near standstill: a record held still is silent, not a DC level.
        const float g = static_cast<float>(std::min(1.0, std::fabs(curScratchVel_) / 0.15));
        float l = 0.0f, r = 0.0f;
        for (int s = 0; s < n; ++s) {
            curStemGain_[s] += (targets[s] - curStemGain_[s]) * k;
            const int16_t* p = tr.pcm[s].data() + 2 * idx;
            l += curStemGain_[s] * (static_cast<float>(p[0]) + frac * static_cast<float>(p[2] - p[0]));
            r += curStemGain_[s] * (static_cast<float>(p[1]) + frac * static_cast<float>(p[3] - p[1]));
        }
        l *= g * kInt16ToFloat;
        r *= g * kInt16ToFloat;
        outL[i] += l;
        outR[i] += r;
        blockPeak = std::max(blockPeak, std::max(std::fabs(l), std::fabs(r)));
        readPos_ += curScratchVel_ * toOut;
    }
    if (readPos_ < 0.0) readPos_ = 0.0;
    if (readPos_ > last) readPos_ = last;
}

void Deck::mixInput(float* inL, float* inR, int count, const float* targets) {
    const TrackData& tr = *current_;
    const int n = tr.numStems;
    const float k = smoothCoef_;
    for (int i = 0; i < count; ++i) {
        for (int s = 0; s < n; ++s) curStemGain_[s] += (targets[s] - curStemGain_[s]) * k;
        float l, r;
        frameAt(readPos_, l, r);
        if (xfLeft_ > 0) {  // loop wrap: crossfade (before the stretcher)
            float ol, orr;
            frameAt(xfPos_, ol, orr);
            const float w = static_cast<float>(xfLeft_) / kLoopXfade;
            l = l * (1.0f - w) + ol * w;
            r = r * (1.0f - w) + orr * w;
            xfPos_ += 1.0;
            --xfLeft_;
        }
        inL[i] = l * kInt16ToFloat;
        inR[i] = r * kInt16ToFloat;
        advance(readPos_, 1.0);
    }
}

void Deck::renderKeylock(float* outL, float* outR, int frames, const float* targets, bool playing,
                         float& blockPeak) {
    const TrackData& tr = *current_;
    Stretcher& st = *st_;
    const double last = static_cast<double>(tr.length - 1);
    const double rate = effectiveRate();
    const float semis = transpose_.load(std::memory_order_relaxed);
    if (st.trackRate != tr.sampleRate || curTranspose_ != semis) {
        // A non-44.1 kHz track needs transposing back to its own pitch; a key
        // change (transpose_) comes on top.
        st.trackRate = tr.sampleRate;
        curTranspose_ = semis;
        st.s.setTransposeFactor(static_cast<float>(tr.sampleRate / Stretcher::kRate * std::pow(2.0, semis / 12.0)));
    }
    // track frames consumed per stretched frame; stretched frames per output frame
    const double inPerFrame = rate * tr.sampleRate / Stretcher::kRate;
    const double step = Stretcher::kRate / outputRate_;
    float* in[2] = {st.inL.data(), st.inR.data()};
    if (!stretchPrimed_) {
        // Pre-roll so the next stretched sample is exactly readPos_.
        const int len = std::min(Stretcher::kMaxInput, st.s.outputSeekLength(static_cast<float>(inPerFrame)));
        mixInput(st.inL.data(), st.inR.data(), len, targets);
        st.s.outputSeek(in, len);
        stretchLead_ = len;
        stretchAcc_ = 0.0;
        st.fifoCount = 0;
        st.fifoPos = 0;
        stretchPrimed_ = true;
    }

    // Enough stretched frames for this block (+1 for interpolation).
    const int need = static_cast<int>(st.fifoPos + frames * step) + 2;
    while (st.fifoCount < need && st.fifoCount + Stretcher::kChunk <= Stretcher::kFifo) {
        stretchAcc_ += Stretcher::kChunk * inPerFrame;
        const int n = std::min(static_cast<int>(stretchAcc_), Stretcher::kMaxInput);
        stretchAcc_ -= n;
        mixInput(st.inL.data(), st.inR.data(), n, targets);
        float* out[2] = {st.fifoL.data() + st.fifoCount, st.fifoR.data() + st.fifoCount};
        st.s.process(in, n, out, Stretcher::kChunk);
        st.fifoCount += Stretcher::kChunk;
    }
    stretchLead_ = st.s.outputSeekLength(static_cast<float>(inPerFrame));

    const float playTarget = playing ? 1.0f : 0.0f;
    const float k = smoothCoef_;
    for (int i = 0; i < frames; ++i) {
        const int idx = static_cast<int>(st.fifoPos);
        if (idx + 1 >= st.fifoCount) break;  // FIFO ran dry (only at absurd rates)
        const float frac = static_cast<float>(st.fifoPos - idx);
        curPlay_ += (playTarget - curPlay_) * k;
        const float l = (st.fifoL[idx] + frac * (st.fifoL[idx + 1] - st.fifoL[idx])) * curPlay_;
        const float r = (st.fifoR[idx] + frac * (st.fifoR[idx + 1] - st.fifoR[idx])) * curPlay_;
        outL[i] += l;
        outR[i] += r;
        blockPeak = std::max(blockPeak, std::max(std::fabs(l), std::fabs(r)));
        st.fifoPos += step;
    }
    // Drop consumed frames.
    const int used = std::min(static_cast<int>(st.fifoPos), st.fifoCount);
    if (used > 0) {
        std::copy(st.fifoL.begin() + used, st.fifoL.begin() + st.fifoCount, st.fifoL.begin());
        std::copy(st.fifoR.begin() + used, st.fifoR.begin() + st.fifoCount, st.fifoR.begin());
        st.fifoCount -= used;
        st.fifoPos -= used;
    }

    if (heardPos() >= last) {  // reached the end
        readPos_ = last;
        stretchPrimed_ = false;
        curPlay_ = 0.0f;
        playing_.store(false, std::memory_order_relaxed);
    }
}

// ============================================================ StemEngine

StemEngine::StemEngine(double outputSampleRate) { setOutputSampleRate(outputSampleRate); }

void StemEngine::setOutputSampleRate(double outputSampleRate) {
    outputRate_ = outputSampleRate > 0 ? outputSampleRate : 48000.0;
    for (auto& d : decks_) d.prepare(outputSampleRate);
    smoothCoef_ = smoothingCoef(outputSampleRate > 0 ? outputSampleRate : 48000.0);
}

void StemEngine::collectGarbage() {
    for (auto& d : decks_) d.collectGarbage();
}

// SYNC. The follower (deck with sync on) matches the other deck's tempo:
//   its speed = other's beats per second * own seconds per beat,
// and stays on the beat: the phase difference (in beats) is pulled to zero
// over ~1 s with at most 3 % extra speed (keylock keeps the pitch). Tracks
// detected at half / double tempo (e.g. 87 vs 174) are matched beat to 2 beats.
// Starting play or pressing SYNC jumps straight onto the beat instead.
void StemEngine::updateSync(double blockSeconds) {
    (void)blockSeconds;
    for (int f = 0; f < kNumDecks; ++f) {
        Deck& F = decks_[f];
        if (!F.sync_.load(std::memory_order_relaxed)) {
            F.syncTarget_ = 1.0f;
            continue;
        }
        Deck& M = decks_[1 - f];
        const Deck::BeatState fs = F.beatState();
        const Deck::BeatState ms = M.beatState();
        // Two decks on SYNC: deck A leads.
        const bool otherLeads = !(M.sync_.load(std::memory_order_relaxed) && f == 0);
        if (!fs.ok || !ms.ok || !otherLeads || fs.period <= 0 || ms.period <= 0 || fs.baseRate <= 0) {
            F.syncTarget_ = 1.0f;
            continue;
        }
        // The leader's rate without any SYNC of its own.
        const double tempoM = ms.effRate / ms.period;  // leader beats per real second
        // q = leader beats per follower beat (0.5, 1 or 2), whichever needs the least change.
        double q = 1, bestDev = 1e9;
        for (double cand : {0.5, 1.0, 2.0}) {
            const double r = tempoM * fs.period / cand / fs.baseRate;
            const double dev = std::fabs(std::log(r));
            if (dev < bestDev) { bestDev = dev; q = cand; }
        }
        const double ratio = tempoM * fs.period / q / fs.baseRate;
        if (!std::isfinite(ratio) || ratio < 0.5 || ratio > 2.0) {
            F.syncTarget_ = 1.0f;
            continue;
        }
        if (!ms.playing) {
            // Nothing to line up with yet: tempo only, jump when both play.
            F.applySync(ratio, -1);
            continue;
        }
        double e = fs.phase * q - ms.phase;  // follower ahead > 0 (leader beats)
        e -= std::round(e);
        if (!fs.playing) {
            F.applySync(ratio, -1);
            continue;
        }
        if (F.syncSnap_.exchange(false, std::memory_order_acq_rel) && std::fabs(e) > 0.02) {
            double target = fs.posSec - e / q * fs.period;  // follower track seconds
            if (target < 0) target += fs.period / q;             // one leader beat later instead
            F.applySync(ratio, std::max(0.0, target));
            continue;
        }
        const double tau = 1.0;  // seconds to pull the phase in
        const double delta = std::clamp(-e / (tempoM * tau), -0.03, 0.03);
        F.applySync(ratio * (1.0 + delta), -1);
    }
    for (auto& d : decks_) {
        const Deck::BeatState s = d.beatState();
        d.bpmNow_.store(s.ok ? static_cast<float>(60.0 / s.period * s.effRate) : 0.0f, std::memory_order_relaxed);
    }
}

void StemEngine::render(float* outL, float* outR, int frames) {
    int done = 0;
    while (done < frames) {
        const int n = std::min(kBlock, frames - done);
        updateSync(n / outputRate_);
        for (int d = 0; d < kNumDecks; ++d) {
            std::fill_n(bufL_[d].data(), n, 0.0f);
            std::fill_n(bufR_[d].data(), n, 0.0f);
            decks_[d].render(bufL_[d].data(), bufR_[d].data(), n);
        }
        const float x = crossfader_.load(std::memory_order_relaxed);
        const float tA = std::cos(x * kHalfPi);
        const float tB = std::sin(x * kHalfPi);
        const float tM = master_.load(std::memory_order_relaxed);
        const float k = smoothCoef_;
        for (int i = 0; i < n; ++i) {
            curXA_ += (tA - curXA_) * k;
            curXB_ += (tB - curXB_) * k;
            curMaster_ += (tM - curMaster_) * k;
            const float l = curMaster_ * (curXA_ * bufL_[0][i] + curXB_ * bufL_[1][i]);
            const float r = curMaster_ * (curXA_ * bufR_[0][i] + curXB_ * bufR_[1][i]);
            outL[done + i] = std::clamp(l, -1.0f, 1.0f);
            outR[done + i] = std::clamp(r, -1.0f, 1.0f);
        }
        done += n;
    }
}

void StemEngine::renderInterleaved(float* out, int frames) {
    int done = 0;
    while (done < frames) {
        const int n = std::min(kBlock, frames - done);
        render(tmpL_.data(), tmpR_.data(), n);
        for (int i = 0; i < n; ++i) {
            out[2 * (done + i)] = tmpL_[i];
            out[2 * (done + i) + 1] = tmpR_[i];
        }
        done += n;
    }
}

}  // namespace stemdj
