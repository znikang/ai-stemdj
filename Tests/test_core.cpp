// Core tests. Build: see Tests/run_tests.sh
#include <atomic>
#include <cmath>
#include <cstdio>
#include <filesystem>
#include <random>
#include <thread>
#include <vector>

#include "BeatTracker.h"
#include "Resampler.h"
#include "Separator.h"
#include "StemEngine.h"
#include "WavIO.h"

using namespace stemdj;

static int g_failed = 0;
#define CHECK(cond)                                                         \
    do {                                                                    \
        if (!(cond)) {                                                      \
            std::printf("  FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond);   \
            ++g_failed;                                                     \
        }                                                                   \
    } while (0)

static constexpr double kPi = 3.14159265358979323846;

// Track where stem s is a sine at a distinct frequency, amplitude 0.25.
static std::unique_ptr<TrackData> makeSineTrack(double sr, double seconds) {
    auto t = std::make_unique<TrackData>();
    t->sampleRate = sr;
    t->length = static_cast<int64_t>(sr * seconds);
    t->numStems = 4;
    const double freqs[4] = {110, 220, 440, 880};
    for (int s = 0; s < 4; ++s) {
        t->pcm[s].resize(t->length * 2);
        for (int64_t i = 0; i < t->length; ++i) {
            int16_t v = static_cast<int16_t>(0.25 * 32767 * std::sin(2 * kPi * freqs[s] * i / sr));
            t->pcm[s][2 * i] = v;
            t->pcm[s][2 * i + 1] = v;
        }
    }
    return t;
}

static double rms(const std::vector<float>& v, size_t from = 0) {
    double a = 0;
    for (size_t i = from; i < v.size(); ++i) a += v[i] * v[i];
    return std::sqrt(a / std::max<size_t>(1, v.size() - from));
}

// Hann-windowed correlation: amplitude of frequency f in x[from:].
// The window suppresses leakage from the other test tones.
static double toneAmp(const std::vector<float>& x, double f, double sr, size_t from) {
    double re = 0, im = 0, wsum = 0;
    const double n = static_cast<double>(x.size() - from);
    for (size_t i = from; i < x.size(); ++i) {
        const double w = 0.5 - 0.5 * std::cos(2 * kPi * (i - from) / (n - 1));
        re += w * x[i] * std::cos(2 * kPi * f * i / sr);
        im += w * x[i] * std::sin(2 * kPi * f * i / sr);
        wsum += w;
    }
    return 2 * std::sqrt(re * re + im * im) / wsum;
}

static void renderSeconds(StemEngine& e, double sr, double sec, std::vector<float>& L,
                          std::vector<float>& R) {
    const int n = static_cast<int>(sr * sec);
    L.assign(n, 0);
    R.assign(n, 0);
    for (int done = 0; done < n;) {
        int b = std::min(192, n - done);  // odd-ish block size like real devices
        e.render(L.data() + done, R.data() + done, b);
        done += b;
    }
}

static void testEngineBasics() {
    std::puts("engine basics");
    const double sr = 48000;
    StemEngine e(sr);
    e.setCrossfader(0.0f);  // deck A only
    e.setMasterGain(1.0f);
    std::vector<float> L, R;

    renderSeconds(e, sr, 0.1, L, R);
    CHECK(rms(L) == 0.0);  // nothing loaded

    e.deck(0).loadTrack(makeSineTrack(44100, 3.0));
    renderSeconds(e, sr, 0.05, L, R);  // pick up track
    CHECK(e.deck(0).isLoaded());
    CHECK(std::fabs(e.deck(0).durationSeconds() - 3.0) < 1e-6);
    CHECK(rms(L) == 0.0);  // loaded but paused

    e.deck(0).setPlaying(true);
    renderSeconds(e, sr, 0.5, L, R);
    const size_t settle = static_cast<size_t>(sr * 0.05);
    for (double f : {110.0, 220.0, 440.0, 880.0}) CHECK(std::fabs(toneAmp(L, f, sr, settle) - 0.25) < 0.01);

    // Mute vocals (880 Hz) and drums (110 Hz).
    e.deck(0).setStemMute(kVocals, true);
    e.deck(0).setStemMute(kDrums, true);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(toneAmp(L, 880, sr, settle) < 0.002);
    CHECK(toneAmp(L, 110, sr, settle) < 0.002);
    CHECK(std::fabs(toneAmp(L, 220, sr, settle) - 0.25) < 0.01);

    // Solo bass overrides everything else.
    e.deck(0).setStemMute(kVocals, false);
    e.deck(0).setStemMute(kDrums, false);
    e.deck(0).setStemSolo(kBass, true);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(toneAmp(L, 220, sr, settle) - 0.25) < 0.01);
    CHECK(toneAmp(L, 440, sr, settle) < 0.002);
    e.deck(0).setStemSolo(kBass, false);

    // Stem gain.
    e.deck(0).setStemGain(kOther, 0.5f);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(toneAmp(L, 440, sr, settle) - 0.125) < 0.01);

    // Crossfader fully to B -> deck A silent.
    e.setCrossfader(1.0f);
    renderSeconds(e, sr, 0.2, L, R);
    CHECK(rms(L, settle) < 1e-4);
    e.setCrossfader(0.0f);

    // Position advances at real time (44.1k track on 48k output).
    e.deck(0).seekSeconds(1.0);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(e.deck(0).positionSeconds() - 1.5) < 0.01);

    // Rate 2x.
    e.deck(0).setRate(2.0f);
    const double before = e.deck(0).positionSeconds();
    renderSeconds(e, sr, 0.25, L, R);
    CHECK(std::fabs(e.deck(0).positionSeconds() - before - 0.5) < 0.01);
    e.deck(0).setRate(1.0f);

    // Runs off the end -> stops by itself.
    e.deck(0).seekSeconds(2.9);
    renderSeconds(e, sr, 0.3, L, R);
    CHECK(!e.deck(0).isPlaying());
    CHECK(rms(L, L.size() - 1000) < 1e-6);
}

static void testNoClicks() {
    std::puts("no clicks on pause / mute");
    const double sr = 48000;
    StemEngine e(sr);
    e.setCrossfader(0.0f);
    e.setMasterGain(1.0f);
    e.deck(0).loadTrack(makeSineTrack(48000, 2.0));
    std::vector<float> L, R;
    renderSeconds(e, sr, 0.01, L, R);
    e.deck(0).setPlaying(true);
    renderSeconds(e, sr, 0.2, L, R);

    std::vector<float> all;
    auto grab = [&](double s) {
        renderSeconds(e, sr, s, L, R);
        all.insert(all.end(), L.begin(), L.end());
    };
    grab(0.1);
    e.deck(0).setStemMute(kVocals, true);  // abrupt mute request
    grab(0.1);
    e.deck(0).setPlaying(false);  // abrupt pause
    grab(0.1);
    float maxJump = 0;
    for (size_t i = 1; i < all.size(); ++i) maxJump = std::max(maxJump, std::fabs(all[i] - all[i - 1]));
    // Sum of sines' max slope per sample is ~0.13; a hard cut would be up to ~1.0.
    CHECK(maxJump < 0.2f);
    CHECK(rms(L, L.size() / 2) == 0.0);  // fully silent after fade
}

// ---------------------------------------------------------------- separation

// Mock "model": stem s = input * (s+1)/10. Exactly linear, so crossfading
// identical overlapping outputs must reproduce the signal perfectly.
struct MockBackend : SeparatorBackend {
    std::atomic<int> calls{0};
    std::atomic<int64_t> maxLen{0};
    int sleepMsPerStem = 0;
    int numStems() const override { return 4; }
    void process(const float* L, const float* R, int64_t n, float* out,
                 const std::function<void(float)>& progress) override {
        ++calls;
        int64_t m = maxLen.load();
        while (n > m && !maxLen.compare_exchange_weak(m, n)) {}
        for (int s = 0; s < 4; ++s) {
            const float g = (s + 1) / 10.0f;
            for (int64_t i = 0; i < n; ++i) {
                out[(s * 2 + 0) * n + i] = L[i] * g;
                out[(s * 2 + 1) * n + i] = R[i] * g;
            }
            if (sleepMsPerStem) std::this_thread::sleep_for(std::chrono::milliseconds(sleepMsPerStem));
            progress((s + 1) / 4.0f);
        }
    }
};

static int maxErrVsLinear(const TrackData& t, const std::vector<float>& L, const std::vector<float>& R) {
    int maxErr = 0;
    for (int s = 0; s < 4; ++s)
        for (int64_t i = 0; i < t.length; ++i) {
            const int expL = static_cast<int>(std::lrint(L[i] * (s + 1) / 10.0f * 32767));
            const int expR = static_cast<int>(std::lrint(R[i] * (s + 1) / 10.0f * 32767));
            maxErr = std::max(maxErr, std::abs(t.pcm[s][2 * i] - expL));
            maxErr = std::max(maxErr, std::abs(t.pcm[s][2 * i + 1] - expR));
        }
    return maxErr;
}

static void testChunkedSeparation() {
    std::puts("chunked separation");
    const int64_t n = static_cast<int64_t>(44100 * 3.7);
    std::vector<float> L(n), R(n);
    std::mt19937 rng(1);
    std::uniform_real_distribution<float> d(-0.9f, 0.9f);
    for (int64_t i = 0; i < n; ++i) { L[i] = d(rng); R[i] = d(rng); }

    MockBackend mock;
    SeparateOptions opt{1.0, 0.25};
    float lastP = -1;
    bool monotonic = true;
    auto t = separate(mock, L.data(), R.data(), n, opt,
                      [&](float p) { monotonic &= p >= lastP; lastP = p; }, nullptr);
    CHECK(t != nullptr);
    CHECK(t->length == n);
    CHECK(mock.calls == 4);  // windows start at 0,1,2,3 s; only the 4th reaches the end
    CHECK(mock.maxLen <= static_cast<int64_t>(44100 * 1.25) + 1);
    CHECK(monotonic);
    CHECK(lastP == 1.0f);
    CHECK(maxErrVsLinear(*t, L, R) <= 1);  // only rounding

    // Parallel: 3 threads, windows shrink to ~n/3 (min 0.5 s here), result identical.
    {
        MockBackend mp;
        mp.sleepMsPerStem = 2;
        SeparateOptions popt{1.0, 0.25, 3, 0.5};
        lastP = -1;
        monotonic = true;
        auto tp = separate(mp, L.data(), R.data(), n, popt,
                           [&](float p) { monotonic &= p >= lastP; lastP = p; }, nullptr);
        CHECK(tp != nullptr);
        CHECK(mp.calls >= 3);
        CHECK(monotonic && lastP == 1.0f);
        if (tp) CHECK(maxErrVsLinear(*tp, L, R) <= 1);
    }

    // Short input (shorter than one window).
    MockBackend m2;
    auto t2 = separate(m2, L.data(), R.data(), 1000, opt, nullptr, nullptr);
    CHECK(t2 && t2->length == 1000 && m2.calls == 1);

    // Cancellation requested from the progress callback mid-way (1 and 3 threads).
    for (int threads : {1, 3}) {
        std::atomic<bool> cancel{false};
        MockBackend m3;
        m3.sleepMsPerStem = 60;
        SeparateOptions copt{1.0, 0.25, threads, 0.5};
        bool threw = false;
        try {
            separate(m3, L.data(), R.data(), n, copt, [&](float p) { if (p > 0.05f) cancel = true; }, &cancel);
        } catch (const Cancelled&) {
            threw = true;
        }
        CHECK(threw);
        CHECK(m3.calls < 4);
    }

    // A progress callback that throws must not leave threads running.
    {
        MockBackend m4;
        m4.sleepMsPerStem = 10;
        bool threw = false;
        try {
            separate(m4, L.data(), R.data(), n, SeparateOptions{1.0, 0.25, 3, 0.5},
                     [&](float p) { if (p > 0.2f) throw std::runtime_error("ui gone"); }, nullptr);
        } catch (const std::runtime_error&) {
            threw = true;
        }
        CHECK(threw);
    }
}

static void testResampler() {
    std::puts("resampler");
    const double inSr = 48000, outSr = 44100;
    std::vector<float> x(48000);
    for (size_t i = 0; i < x.size(); ++i) x[i] = 0.5f * std::sin(2 * kPi * 1000 * i / inSr);
    auto y = resample(x.data(), x.size(), inSr, outSr);
    CHECK(std::llabs(static_cast<long long>(y.size()) - 44100) <= 1);
    std::vector<float> mid(y.begin() + 1000, y.end() - 1000);
    CHECK(std::fabs(toneAmp(mid, 1000, outSr, 0) - 0.5) < 0.005);

    // A tone above the new Nyquist (23 kHz) must be removed, not aliased.
    for (size_t i = 0; i < x.size(); ++i) x[i] = 0.5f * std::sin(2 * kPi * 23000 * i / inSr);
    y = resample(x.data(), x.size(), inSr, outSr);
    std::vector<float> mid2(y.begin() + 1000, y.end() - 1000);
    CHECK(rms(mid2) < 0.01);
}

static void testWavAndPipeline() {
    std::puts("wav io + file pipeline");
    namespace fs = std::filesystem;
    const fs::path dir = fs::temp_directory_path() / "stemdj_test";
    fs::remove_all(dir);
    fs::create_directories(dir);

    // Round trip int16 stereo.
    std::vector<int16_t> pcm(2000);
    for (size_t i = 0; i < pcm.size(); ++i) pcm[i] = static_cast<int16_t>((i * 37) % 65536 - 32768);
    CHECK(writeWav16Stereo((dir / "a.wav").string(), pcm.data(), 1000, 44100));
    std::vector<int16_t> back;
    int64_t frames = 0;
    double sr = 0;
    CHECK(readWavAsInt16Stereo((dir / "a.wav").string(), back, frames, sr));
    CHECK(frames == 1000 && sr == 44100 && back == pcm);
    AudioBuffer buf;
    CHECK(readWav((dir / "a.wav").string(), buf));
    CHECK(buf.channels.size() == 2 && buf.frames() == 1000);
    CHECK(std::fabs(buf.channels[1][0] - pcm[1] / 32768.0f) < 1e-6);

    // Mono 48 kHz input -> separateWavFile -> 4 stereo 44.1k stems -> loadStemFiles.
    // Write a mono 16-bit WAV by hand (our writer is stereo-only).
    {
        const int n = 48000 * 2;
        std::vector<int16_t> mono(n);
        for (int i = 0; i < n; ++i) mono[i] = static_cast<int16_t>(10000 * std::sin(2 * kPi * 440 * i / 48000.0));
        FILE* f = std::fopen((dir / "mono.wav").string().c_str(), "wb");
        auto w32 = [&](uint32_t v) { std::fwrite(&v, 4, 1, f); };
        auto w16 = [&](uint16_t v) { std::fwrite(&v, 2, 1, f); };
        std::fwrite("RIFF", 1, 4, f); w32(36 + n * 2); std::fwrite("WAVEfmt ", 1, 8, f);
        w32(16); w16(1); w16(1); w32(48000); w32(96000); w16(2); w16(16);
        std::fwrite("LIST", 1, 4, f); w32(4); std::fwrite("INFO", 1, 4, f);  // junk chunk to skip
        std::fwrite("data", 1, 4, f); w32(n * 2);
        std::fwrite(mono.data(), 2, n, f);
        std::fclose(f);
    }
    MockBackend mock;
    std::string err = separateWavFile(mock, (dir / "mono.wav").string(), dir.string(),
                                      SeparateOptions{0.5, 0.1}, nullptr, nullptr);
    CHECK(err.empty());
    std::string paths[4];
    for (int s = 0; s < 4; ++s) {
        paths[s] = (dir / (std::string(kStemNames[s]) + ".wav")).string();
        CHECK(fs::exists(paths[s]));
        CHECK(!fs::exists(paths[s] + ".tmp"));
    }
    auto track = loadStemFiles(paths, 4, &err);
    CHECK(track != nullptr);
    if (track) {
        CHECK(track->sampleRate == 44100);
        CHECK(std::llabs(track->length - 88200) <= 1);
        // vocals stem = 0.4 * input; check level of the 440 Hz tone (L channel).
        std::vector<float> v(track->length);
        for (int64_t i = 0; i < track->length; ++i) v[i] = track->pcm[3][2 * i] / 32768.0f;
        CHECK(std::fabs(toneAmp(v, 440, 44100, 2000) - 0.4 * 10000 / 32768.0) < 0.003);
    }
    std::string bad = "/nonexistent/x.wav";
    CHECK(loadStemFiles(&bad, 1, &err) == nullptr && !err.empty());
    fs::remove_all(dir);
}

// Hammers the lock-free handoff: audio thread renders non-stop while the
// control thread loads tracks, flips params and collects garbage.
// Run under -fsanitize=thread to catch races, -fsanitize=address for leaks.
static void testKeylock() {
    std::puts("keylock (tempo without pitch change)");
    const double sr = 48000;
    StemEngine e(sr);
    e.setCrossfader(0.0f);
    e.setMasterGain(1.0f);
    std::vector<float> L, R;
    Deck& d = e.deck(0);
    d.loadTrack(makeSineTrack(44100, 8.0));
    renderSeconds(e, sr, 0.02, L, R);
    // Only the 440 Hz stem, so the pitch check is clean.
    d.setStemSolo(kOther, true);

    // Varispeed at +8 %: 440 Hz moves to 475.2 Hz.
    d.setRate(1.08f);
    d.setPlaying(true);
    renderSeconds(e, sr, 0.6, L, R);
    const size_t settle = static_cast<size_t>(sr * 0.1);
    CHECK(toneAmp(L, 475.2, sr, settle) > 0.2);
    CHECK(toneAmp(L, 440, sr, settle) < 0.03);

    // Keylock at +8 %: pitch stays at 440 Hz.
    d.setKeylock(true);
    renderSeconds(e, sr, 1.0, L, R);
    const size_t settle2 = static_cast<size_t>(sr * 0.3);
    std::printf("  keylock 440 Hz amp %.3f, 475 Hz amp %.3f\n", toneAmp(L, 440, sr, settle2), toneAmp(L, 475.2, sr, settle2));
    CHECK(toneAmp(L, 440, sr, settle2) > 0.22);
    CHECK(toneAmp(L, 475.2, sr, settle2) < 0.03);
    for (float v : L) CHECK(std::isfinite(v));

    // Time still runs at 1.08x.
    d.seekSeconds(1.0);
    renderSeconds(e, sr, 1.0, L, R);
    std::printf("  position after 1 s at 1.08x from 1.0: %.3f\n", d.positionSeconds());
    CHECK(std::fabs(d.positionSeconds() - 2.08) < 0.03);

    // Pause keeps the audible position; resume continues from it.
    d.setPlaying(false);
    renderSeconds(e, sr, 0.1, L, R);
    const double paused = d.positionSeconds();
    renderSeconds(e, sr, 0.3, L, R);
    CHECK(std::fabs(d.positionSeconds() - paused) < 1e-6);
    CHECK(rms(L) < 1e-6);
    d.setPlaying(true);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(d.positionSeconds() - (paused + 0.54)) < 0.03);
    CHECK(toneAmp(L, 440, sr, static_cast<size_t>(sr * 0.1)) > 0.15);

    // Turning keylock off continues from the same place.
    const double before = d.positionSeconds();
    d.setKeylock(false);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(d.positionSeconds() - (before + 0.54)) < 0.03);

    // Runs off the end with keylock -> stops by itself.
    d.setKeylock(true);
    d.seekSeconds(7.8);
    renderSeconds(e, sr, 0.6, L, R);
    CHECK(!d.isPlaying());
}

static void testTranspose() {
    std::puts("transpose (key change without tempo change)");
    const double sr = 48000;
    StemEngine e(sr);
    e.setCrossfader(0.0f);
    e.setMasterGain(1.0f);
    std::vector<float> L, R;
    Deck& d = e.deck(0);
    d.loadTrack(makeSineTrack(44100, 8.0));
    renderSeconds(e, sr, 0.02, L, R);
    d.setStemSolo(kOther, true);  // 440 Hz only
    d.setPlaying(true);

    // +2 semitones, keylock off: 440 Hz -> 493.9 Hz, time at 1x.
    d.setTransposeSemitones(2.0f);
    d.seekSeconds(1.0);
    renderSeconds(e, sr, 1.0, L, R);
    const size_t settle = static_cast<size_t>(sr * 0.3);
    const double up = 440.0 * std::pow(2.0, 2.0 / 12.0);
    std::printf("  +2: %.1f Hz amp %.3f, 440 Hz amp %.3f, pos %.3f\n", up, toneAmp(L, up, sr, settle),
                toneAmp(L, 440, sr, settle), d.positionSeconds());
    CHECK(toneAmp(L, up, sr, settle) > 0.2);
    CHECK(toneAmp(L, 440, sr, settle) < 0.03);
    CHECK(std::fabs(d.positionSeconds() - 2.0) < 0.03);

    // -3 semitones while playing, plus 1.1x tempo (keylock on): pitch -3, time 1.1x.
    d.setTransposeSemitones(-3.0f);
    d.setKeylock(true);
    d.setRate(1.1f);
    d.seekSeconds(3.0);
    renderSeconds(e, sr, 1.0, L, R);
    const double down = 440.0 * std::pow(2.0, -3.0 / 12.0);
    std::printf("  -3 at 1.1x: %.1f Hz amp %.3f, 440 Hz amp %.3f, pos %.3f\n", down, toneAmp(L, down, sr, settle),
                toneAmp(L, 440, sr, settle), d.positionSeconds());
    // Pitching down with the cheaper preset spreads a little energy: dominant, not exact.
    CHECK(toneAmp(L, down, sr, settle) > 0.15);
    CHECK(toneAmp(L, 440, sr, settle) < 0.03);
    CHECK(std::fabs(d.positionSeconds() - 4.1) < 0.03);
    for (float v : L) CHECK(std::isfinite(v));

    // Back to 0 with keylock off: plain playback again, same place.
    d.setKeylock(false);
    d.setRate(1.0f);
    d.setTransposeSemitones(0.0f);
    const double before = d.positionSeconds();
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(toneAmp(L, 440, sr, static_cast<size_t>(sr * 0.1)) > 0.2);
    CHECK(std::fabs(d.positionSeconds() - (before + 0.5)) < 0.03);
}

static void testScratch() {
    std::puts("scratch + pitch bend");
    const double sr = 48000;
    StemEngine e(sr);
    e.setCrossfader(0.0f);
    e.setMasterGain(1.0f);
    std::vector<float> L, R;
    Deck& d = e.deck(0);
    d.loadTrack(makeSineTrack(44100, 8.0));
    renderSeconds(e, sr, 0.02, L, R);
    d.setStemSolo(kOther, true);  // 440 Hz only
    d.setKeylock(true);
    d.seekSeconds(4.0);
    d.setPlaying(true);
    renderSeconds(e, sr, 0.5, L, R);

    // Hand on the platter, held still: position stops, (almost) silence.
    d.setScratchVelocity(0.0f);
    d.setScratch(true);
    renderSeconds(e, sr, 0.1, L, R);  // speed ramps down (~8 ms)
    const double held = d.positionSeconds();
    renderSeconds(e, sr, 0.3, L, R);
    CHECK(std::fabs(d.positionSeconds() - held) < 1e-3);
    CHECK(rms(L, L.size() / 2) < 1e-3);

    // Pull back at normal speed: position goes backwards, pitch is the original 440 Hz.
    d.setScratchVelocity(-1.0f);
    renderSeconds(e, sr, 0.5, L, R);
    std::printf("  backwards 0.5 s: %.3f -> %.3f\n", held, d.positionSeconds());
    CHECK(std::fabs(d.positionSeconds() - (held - 0.5)) < 0.02);
    CHECK(toneAmp(L, 440, sr, static_cast<size_t>(sr * 0.05)) > 0.2);

    // Push forward at double speed: one octave up, twice the distance.
    const double p0 = d.positionSeconds();
    d.setScratchVelocity(2.0f);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(std::fabs(d.positionSeconds() - (p0 + 1.0)) < 0.03);
    CHECK(toneAmp(L, 880, sr, static_cast<size_t>(sr * 0.05)) > 0.2);
    for (float v : L) CHECK(std::isfinite(v));

    // Let go: keeps playing at 1x with keylock (440 Hz, time 1x).
    d.setScratch(false);
    const double p1 = d.positionSeconds();
    renderSeconds(e, sr, 1.0, L, R);
    CHECK(std::fabs(d.positionSeconds() - (p1 + 1.0)) < 0.03);
    CHECK(toneAmp(L, 440, sr, static_cast<size_t>(sr * 0.3)) > 0.2);

    // Scratching a paused deck makes sound; letting go stays paused and silent.
    d.setPlaying(false);
    renderSeconds(e, sr, 0.1, L, R);
    d.setScratchVelocity(1.0f);
    d.setScratch(true);
    const double p2 = d.positionSeconds();
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(d.positionSeconds() > p2 + 0.4);
    CHECK(rms(L, L.size() / 2) > 0.1);
    d.setScratch(false);
    renderSeconds(e, sr, 0.3, L, R);
    CHECK(rms(L) < 1e-6);
    CHECK(!d.isPlaying());

    // Can't go before the start.
    d.seekSeconds(0.1);
    renderSeconds(e, sr, 0.02, L, R);
    d.setScratchVelocity(-3.0f);
    d.setScratch(true);
    renderSeconds(e, sr, 0.5, L, R);
    CHECK(d.positionSeconds() >= 0.0 && d.positionSeconds() < 0.01);
    d.setScratch(false);

    // Pitch bend: 1.1x for one second moves 1.1 s (keylock on).
    d.setPlaying(true);
    d.seekSeconds(2.0);
    renderSeconds(e, sr, 0.2, L, R);
    const double p3 = d.positionSeconds();
    d.setBend(1.1f);
    renderSeconds(e, sr, 1.0, L, R);
    std::printf("  bend 1.1x for 1 s: +%.3f\n", d.positionSeconds() - p3);
    CHECK(std::fabs(d.positionSeconds() - p3 - 1.1) < 0.03);
    d.setBend(1.0f);
}

// Synthetic drum track: kick on even beats, snare on odd, hats on eighths.
// Tempo goes linearly from bpm0 to bpm1; jitter (s) mimics a live drummer.
static std::vector<float> drumTrack(double sr, double secs, double bpm0, double bpm1, double jitter,
                                    std::vector<double>& truth, bool hats = true) {
    std::vector<float> x(static_cast<size_t>(sr * secs), 0.f);
    std::mt19937 rng(7);
    std::normal_distribution<float> nd(0, 1);
    std::normal_distribution<double> jd(0, 1);
    auto add = [&](double at, int type) {
        const size_t s0 = static_cast<size_t>(at * sr);
        for (size_t i = 0; i < static_cast<size_t>(0.25 * sr) && s0 + i < x.size(); ++i) {
            const double t = i / sr;
            float v = 0;
            if (type == 0) v = 0.9f * std::exp(-t * 18) * std::sin(2 * kPi * (55 + 60 * std::exp(-t * 40)) * t);
            if (type == 1) v = 0.5f * std::exp(-t * 25) * nd(rng) + 0.3f * std::exp(-t * 20) * std::sin(2 * kPi * 190 * t);
            if (type == 2) v = 0.15f * std::exp(-t * 90) * nd(rng);
            x[s0 + i] += v;
        }
    };
    int k = 0;
    for (double t = 0.5; t < secs - 0.5; ++k) {
        const double tj = t + jitter * jd(rng);
        truth.push_back(tj);
        const double P = 60.0 / (bpm0 + (bpm1 - bpm0) * t / secs);
        add(tj, k % 2 ? 1 : 0);
        if (hats) {
            add(tj, 2);
            add(tj + P / 2, 2);
        }
        t += P;
    }
    return x;
}

static void testBeatTracker() {
    std::printf("testBeatTracker\n");
    struct Case { double sr, b0, b1, jitter, maxErrMs; bool hats; };
    // no hats: soft kick between loud snares must not halve the tempo
    for (const Case c : {Case{44100, 128, 128, 0, 8, true}, Case{48000, 90, 90, 0, 8, true},
                         Case{44100, 118, 126, 0.012, 15, true}, Case{44100, 126, 126, 0, 8, false}}) {
        std::vector<double> truth;
        const auto x = drumTrack(c.sr, 40, c.b0, c.b1, c.jitter, truth, c.hats);
        const BeatInfo r = trackBeats(x.data(), static_cast<int64_t>(x.size()), c.sr);
        CHECK(std::fabs(r.bpm - 0.5 * (c.b0 + c.b1)) < 1.0);
        int miss = 0;
        double worst = 0;
        for (double tb : truth) {
            if (tb < 2 || tb > 38) continue;
            double best = 1e9;
            for (double d : r.beats) best = std::min(best, std::fabs(d - tb));
            if (best > 0.07) ++miss; else worst = std::max(worst, best);
        }
        CHECK(miss == 0);
        CHECK(worst * 1000 < c.maxErrMs);
        BeatGrid g{r.beats, r.downbeat};
        CHECK(g.valid());
        const double mid = r.beats[r.beats.size() / 2];
        CHECK(std::fabs(g.phaseAt(mid) - static_cast<double>(r.beats.size() / 2)) < 1e-9);
        CHECK(std::fabs(60.0 / g.periodAt(mid) - 0.5 * (c.b0 + c.b1)) < 6.0);
    }
    // silence: no beats
    std::vector<float> quiet(44100 * 10, 0.f);
    CHECK(trackBeats(quiet.data(), static_cast<int64_t>(quiet.size()), 44100).beats.empty());
}


static std::vector<double> evenGrid(double bpm, double offset, double secs) {
    std::vector<double> g;
    for (double t = offset; t < secs; t += 60.0 / bpm) g.push_back(t);
    return g;
}

// Beat error of deck b against deck a (ms), both on even grids.
static double beatOffsetMs(const Deck& a, double bpmA, double offA, const Deck& b, double bpmB, double offB) {
    const double pa = (a.positionSeconds() - offA) * bpmA / 60.0;
    const double pb = (b.positionSeconds() - offB) * bpmB / 60.0;
    double e = pb - pa;
    e -= std::round(e);
    return e * 60.0 / bpmA * 1000.0;  // in A's (= heard) time
}

static void testSync() {
    std::puts("sync");
    for (bool keylock : {false, true}) {
        const double sr = 48000;
        StemEngine e(sr);
        e.setMasterGain(1.0f);
        std::vector<float> L, R;
        Deck& a = e.deck(0);
        Deck& b = e.deck(1);
        a.loadTrack(makeSineTrack(44100, 30.0));
        b.loadTrack(makeSineTrack(44100, 30.0));
        renderSeconds(e, sr, 0.02, L, R);
        a.setBeatGrid(evenGrid(128, 0.10, 30), 0);
        b.setBeatGrid(evenGrid(120, 0.37, 30), 0);
        a.setKeylock(keylock);
        b.setKeylock(keylock);
        a.setPlaying(true);
        renderSeconds(e, sr, 1.0, L, R);
        // B: SYNC on, then start at an arbitrary place.
        b.setSync(true);
        b.seekSeconds(3.21);
        renderSeconds(e, sr, 0.1, L, R);
        b.setPlaying(true);
        renderSeconds(e, sr, 0.5, L, R);
        const double first = beatOffsetMs(a, 128, 0.10, b, 120, 0.37);
        renderSeconds(e, sr, 5.0, L, R);
        const double later = beatOffsetMs(a, 128, 0.10, b, 120, 0.37);
        std::printf("  keylock %d: bpm A %.2f B %.2f  offset after start %+.1f ms, after 5 s %+.1f ms\n",
                    keylock, a.currentBpm(), b.currentBpm(), first, later);
        CHECK(std::fabs(b.currentBpm() - 128.0f) < 0.5f);
        CHECK(std::fabs(first) < 15.0);
        CHECK(std::fabs(later) < 10.0);

        // Leader speeds up: follower follows.
        a.setRate(1.04f);
        renderSeconds(e, sr, 4.0, L, R);
        const double afterChange = beatOffsetMs(a, 128, 0.10, b, 120, 0.37);
        std::printf("  leader at 1.04x: B %.2f bpm, offset %+.1f ms\n", b.currentBpm(), afterChange);
        CHECK(std::fabs(b.currentBpm() - 128.0f * 1.04f) < 0.6f);
        CHECK(std::fabs(afterChange) < 10.0);

        // SYNC off: back to the plain rate.
        b.setSync(false);
        renderSeconds(e, sr, 0.2, L, R);
        CHECK(std::fabs(b.syncFactor() - 1.0f) < 1e-3f);
    }
    // Live follower: its own tempo drifts 116 -> 126 BPM; SYNC keeps it on A's beat.
    {
        const double sr = 48000;
        StemEngine e(sr);
        std::vector<float> L, R;
        Deck& a = e.deck(0);
        Deck& b = e.deck(1);
        a.loadTrack(makeSineTrack(44100, 30.0));
        b.loadTrack(makeSineTrack(44100, 30.0));
        renderSeconds(e, sr, 0.02, L, R);
        a.setBeatGrid(evenGrid(124, 0.0, 30), 0);
        std::vector<double> drift;
        for (double t = 0.3; t < 30; t += 60.0 / (116 + 10 * t / 30)) drift.push_back(t);
        b.setBeatGrid(drift, 0);
        b.setKeylock(true);
        a.setPlaying(true);
        b.setSync(true);
        b.setPlaying(true);
        double worst = 0;
        for (int k = 0; k < 20; ++k) {
            renderSeconds(e, sr, 0.5, L, R);
            if (k < 2) continue;
            BeatGrid g{drift, 0};
            double ph = g.phaseAt(b.positionSeconds()) - a.positionSeconds() * 124 / 60.0;
            ph -= std::round(ph);
            worst = std::max(worst, std::fabs(ph) * 60.0 / 124 * 1000);
        }
        std::printf("  drifting follower: worst offset %.1f ms\n", worst);
        CHECK(worst < 15.0);
    }
    // Half tempo: 87 vs 174 locks beat-to-2-beats instead of doubling the speed.
    {
        const double sr = 48000;
        StemEngine e(sr);
        std::vector<float> L, R;
        Deck& a = e.deck(0);
        Deck& b = e.deck(1);
        a.loadTrack(makeSineTrack(44100, 20.0));
        b.loadTrack(makeSineTrack(44100, 20.0));
        renderSeconds(e, sr, 0.02, L, R);
        a.setBeatGrid(evenGrid(174, 0.0, 20), 0);
        b.setBeatGrid(evenGrid(86, 0.2, 20), 0);
        a.setPlaying(true);
        b.setSync(true);
        b.setPlaying(true);
        renderSeconds(e, sr, 3.0, L, R);
        std::printf("  174 vs 86: B %.2f bpm (factor %.3f)\n", b.currentBpm(), b.syncFactor());
        CHECK(std::fabs(b.syncFactor() - 87.0f / 86.0f) < 0.02f);
    }
}

static void testLoop() {
    std::puts("loop");
    for (bool keylock : {false, true}) {
        const double sr = 48000;
        StemEngine e(sr);
        e.setCrossfader(0.0f);
        e.setMasterGain(1.0f);
        std::vector<float> L, R;
        Deck& a = e.deck(0);
        a.loadTrack(makeSineTrack(44100, 30.0));
        renderSeconds(e, sr, 0.02, L, R);
        CHECK(!a.loopBeats(4));  // no beats yet
        a.setBeatGrid(evenGrid(120, 0.0, 30), 0);
        a.setKeylock(keylock);
        a.setPlaying(true);
        renderSeconds(e, sr, 2.1, L, R);
        CHECK(a.loopBeats(4));  // 4 beats from the nearest beat (2.0 s) = 2.0 .. 4.0
        renderSeconds(e, sr, 0.05, L, R);
        CHECK(std::fabs(a.loopStartSec() - 2.0) < 1e-3 && std::fabs(a.loopEndSec() - 4.0) < 1e-3);
        double lo = 1e9, hi = -1e9;
        float maxJump = 0;
        float prev = L.back();
        for (int k = 0; k < 200; ++k) {  // 10 s in 50 ms steps
            renderSeconds(e, sr, 0.05, L, R);
            lo = std::min(lo, a.positionSeconds());
            hi = std::max(hi, a.positionSeconds());
            if (k > 2)
                for (float v : L) { maxJump = std::max(maxJump, std::fabs(v - prev)); prev = v; }
            else prev = L.back();
        }
        std::printf("  keylock %d: 10 s in a 2-4 s loop, position %.3f .. %.3f, max step %.3f\n", keylock, lo, hi, maxJump);
        CHECK(lo >= 1.95 && hi < 4.05);
        CHECK(a.isPlaying());
        CHECK(maxJump < 0.2f);  // crossfaded wrap: no click
        // Resize from the same start.
        CHECK(a.loopBeats(2));
        renderSeconds(e, sr, 3.0, L, R);
        CHECK(std::fabs(a.loopEndSec() - 3.0) < 1e-3);
        CHECK(a.positionSeconds() >= 1.95 && a.positionSeconds() < 3.05);
        // Jumping out leaves the loop.
        a.seekSeconds(10.0);
        renderSeconds(e, sr, 1.0, L, R);
        CHECK(a.loopStartSec() < 0);
        CHECK(a.positionSeconds() > 10.5);
        // A loop behind the playhead: jump into it.
        a.setLoop(1.0, 2.0);
        renderSeconds(e, sr, 0.5, L, R);
        CHECK(a.positionSeconds() >= 0.95 && a.positionSeconds() < 2.05);
        a.clearLoop();
        renderSeconds(e, sr, 3.0, L, R);
        CHECK(a.loopStartSec() < 0 && a.positionSeconds() > 3.0);
    }
}

static void testThreadStress() {
    std::puts("thread stress");
    StemEngine e(48000);
    std::atomic<bool> stop{false};
    std::atomic<long> blocks{0};
    std::thread audio([&] {
        std::vector<float> L(256), R(256);
        while (!stop) {
            e.render(L.data(), R.data(), 256);
            ++blocks;
        }
    });
    std::mt19937 rng(7);
    for (int i = 0; i < 300; ++i) {
        const int d = i % 2;
        if (i % 3 == 0) e.deck(d).loadTrack(makeSineTrack(44100, 0.05 + (rng() % 10) * 0.01));
        e.deck(d).setPlaying(rng() % 2);
        e.deck(d).setStemMute(rng() % 4, rng() % 2);
        e.deck(d).setStemSolo(rng() % 4, rng() % 2);
        e.deck(d).setStemGain(rng() % 4, (rng() % 100) / 50.0f);
        e.deck(d).seekSeconds((rng() % 100) / 1000.0);
        e.deck(d).setRate(0.5f + (rng() % 100) / 100.0f);
        e.deck(d).setKeylock(rng() % 2);
        e.deck(d).setScratch(rng() % 3 == 0);
        e.deck(d).setScratchVelocity((static_cast<int>(rng() % 200) - 100) / 25.0f);
        e.deck(d).setBend(0.9f + (rng() % 20) / 100.0f);
        if (i % 5 == 0) e.deck(d).setBeatGrid(evenGrid(100 + rng() % 60, 0.0, 1.0), 0);
        e.deck(d).setSync(rng() % 2);
        if (i % 3 == 0) e.deck(d).loopBeats(1 + rng() % 8);
        if (i % 7 == 0) e.deck(d).clearLoop();
        (void)e.deck(d).currentBpm();
        e.setCrossfader((rng() % 100) / 100.0f);
        (void)e.deck(d).positionSeconds();
        (void)e.deck(d).peak();
        e.collectGarbage();
        std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    stop = true;
    audio.join();
    e.collectGarbage();
    CHECK(blocks > 100);
}

int main() {
    testBeatTracker();
    testSync();
    testLoop();
    testEngineBasics();
    testNoClicks();
    testKeylock();
    testTranspose();
    testScratch();
    testChunkedSeparation();
    testResampler();
    testWavAndPipeline();
    testThreadStress();
    if (g_failed) {
        std::printf("\n%d check(s) FAILED\n", g_failed);
        return 1;
    }
    std::puts("\nALL TESTS PASSED");
    return 0;
}
