#include "StemEngine.h"

#include <algorithm>
#include <cmath>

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

Deck::Deck() {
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
}

void Deck::loadTrack(std::unique_ptr<TrackData> track) {
    if (!track) return;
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

    // 2. Seek.
    const double seek = seekRequest_.exchange(-1.0, std::memory_order_acq_rel);
    if (seek >= 0.0) readPos_ = std::min(seek * tr.sampleRate, static_cast<double>(last));

    const bool playing = playing_.load(std::memory_order_relaxed);
    if (!playing && curPlay_ < 1e-4f) {
        curPlay_ = 0.0f;
        peak_.store(peak_.load(std::memory_order_relaxed) * 0.9f, std::memory_order_relaxed);
        return;
    }

    float targets[kMaxStems];
    computeTargets(targets);
    const float playTarget = playing ? 1.0f : 0.0f;
    const double step = rate_.load(std::memory_order_relaxed) * tr.sampleRate / outputRate_;
    const int n = tr.numStems;
    const float k = smoothCoef_;
    float blockPeak = 0.0f;

    for (int i = 0; i < frames; ++i) {
        if (readPos_ >= static_cast<double>(last)) {
            readPos_ = static_cast<double>(last);
            curPlay_ = 0.0f;
            playing_.store(false, std::memory_order_relaxed);
            break;
        }
        const int64_t idx = static_cast<int64_t>(readPos_);
        const float frac = static_cast<float>(readPos_ - static_cast<double>(idx));

        curPlay_ += (playTarget - curPlay_) * k;
        float l = 0.0f, r = 0.0f;
        for (int s = 0; s < n; ++s) {
            curStemGain_[s] += (targets[s] - curStemGain_[s]) * k;
            const int16_t* p = tr.pcm[s].data() + 2 * idx;
            const float sl = static_cast<float>(p[0]) + frac * static_cast<float>(p[2] - p[0]);
            const float sr = static_cast<float>(p[1]) + frac * static_cast<float>(p[3] - p[1]);
            l += curStemGain_[s] * sl;
            r += curStemGain_[s] * sr;
        }
        l *= curPlay_ * kInt16ToFloat;
        r *= curPlay_ * kInt16ToFloat;
        outL[i] += l;
        outR[i] += r;
        blockPeak = std::max(blockPeak, std::max(std::fabs(l), std::fabs(r)));

        readPos_ += step;
        if (!playing && curPlay_ < 1e-4f) {  // fade-out finished
            curPlay_ = 0.0f;
            break;
        }
    }

    positionSec_.store(readPos_ / tr.sampleRate, std::memory_order_relaxed);
    const float decayed = peak_.load(std::memory_order_relaxed) * 0.9f;
    peak_.store(std::max(decayed, blockPeak), std::memory_order_relaxed);
}

// ============================================================ StemEngine

StemEngine::StemEngine(double outputSampleRate) { setOutputSampleRate(outputSampleRate); }

void StemEngine::setOutputSampleRate(double outputSampleRate) {
    for (auto& d : decks_) d.prepare(outputSampleRate);
    smoothCoef_ = smoothingCoef(outputSampleRate > 0 ? outputSampleRate : 48000.0);
}

void StemEngine::collectGarbage() {
    for (auto& d : decks_) d.collectGarbage();
}

void StemEngine::render(float* outL, float* outR, int frames) {
    int done = 0;
    while (done < frames) {
        const int n = std::min(kBlock, frames - done);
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
