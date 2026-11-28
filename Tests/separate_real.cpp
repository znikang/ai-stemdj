// End-to-end separation with the real htdemucs model (run in CI).
// usage: separate_real <model> <input.wav> <outdir> [threads] [maxChunk] [minChunk] [cpp|onnx]
// Exit code 0 = stems written, finite, and summing back to roughly the input.
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <sys/resource.h>
#include <memory>
#include <string>
#include <thread>

#include "DemucsBackend.h"
#ifdef STEMDJ_WITH_ONNX
#include "OnnxBackend.h"
#endif
#include "Separator.h"
#include "WavIO.h"

using namespace stemdj;

int main(int argc, char** argv) {
    if (argc < 4) {
        std::fprintf(stderr, "usage: %s model.bin input.wav outdir\n", argv[0]);
        return 1;
    }
    const int threads = argc > 4 ? std::atoi(argv[4]) : 1;
    const std::string engine = argc > 7 ? argv[7] : "cpp";
    std::unique_ptr<SeparatorBackend> owned;
    if (engine == "onnx") {
#ifdef STEMDJ_WITH_ONNX
        auto b = std::make_unique<OnnxBackend>();
        std::string err;
        const int intra = static_cast<int>(std::thread::hardware_concurrency());
        const bool arena = std::getenv("STEMDJ_ORT_ARENA") != nullptr;  // old default, for comparison
        std::printf("onnx: %s\n", arena ? "arena (default ORT allocator)" : "low-memory");
        if (!b->load(argv[1], intra, &err, !arena)) {
            std::fprintf(stderr, "onnx model load failed: %s\n", err.c_str());
            return 2;
        }
        owned = std::move(b);
#else
        std::fprintf(stderr, "built without ONNX\n");
        return 2;
#endif
    } else {
        auto b = std::make_unique<DemucsBackend>();
        if (!b->load(argv[1])) {
            std::fprintf(stderr, "model load failed\n");
            return 2;
        }
        b->setIntraOpThreads(threads > 1 ? 1 : 4);
        owned = std::move(b);
    }
    SeparatorBackend& backend = *owned;
    std::printf("engine %s, model loaded: %d stems\n", engine.c_str(), backend.numStems());

    // Short chunks so even a short clip exercises the chunk crossfade path.
    const double maxChunk = argc > 5 ? std::atof(argv[5]) : 12.0;
    const double minChunk = argc > 6 ? std::atof(argv[6]) : 6.0;
    SeparateOptions opt{maxChunk, 2.0, threads, minChunk};
    std::printf("threads: %d\n", threads);
    int lastDecile = -1;
    const auto t0 = std::chrono::steady_clock::now();
    const std::string err = separateWavFile(backend, argv[2], argv[3], opt, [&](float p) {
        const int d = static_cast<int>(p * 10);
        if (d != lastDecile) { lastDecile = d; std::printf("progress %d%%\n", d * 10); std::fflush(stdout); }
    }, nullptr);
    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    if (!err.empty()) {
        std::fprintf(stderr, "separation failed: %s\n", err.c_str());
        return 3;
    }

    AudioBuffer in;
    if (!readWav(argv[2], in) || in.sampleRate != 44100 || in.channels.size() != 2) {
        std::fprintf(stderr, "validation expects a 44.1 kHz stereo input\n");
        return 4;
    }
    const int64_t n = in.frames();
    rusage ru{};
    getrusage(RUSAGE_SELF, &ru);
    std::printf("[%s] separated %.1f s of audio in %.1f s (%.2fx realtime), threads=%d, peak RSS %.0f MB\n",
                engine.c_str(), n / 44100.0, secs, (n / 44100.0) / secs, threads, ru.ru_maxrss / 1024.0);

    double eIn = 0, eRes = 0;
    std::vector<AudioBuffer> stems(4);
    for (int s = 0; s < 4; ++s) {
        const std::string path = std::string(argv[3]) + "/" + kStemNames[s] + ".wav";
        if (!readWav(path, stems[s]) || stems[s].frames() != n) {
            std::fprintf(stderr, "bad stem %s\n", path.c_str());
            return 5;
        }
        double e = 0;
        for (const auto& ch : stems[s].channels)
            for (float v : ch) {
                if (!std::isfinite(v)) { std::fprintf(stderr, "non-finite sample in %s\n", kStemNames[s]); return 6; }
                e += v * v;
            }
        std::printf("  %-6s rms %.4f\n", kStemNames[s], std::sqrt(e / (2.0 * n)));
    }
    for (int c = 0; c < 2; ++c)
        for (int64_t i = 0; i < n; ++i) {
            double sum = 0;
            for (int s = 0; s < 4; ++s) sum += stems[s].channels[c][i];
            const double x = in.channels[c][i];
            eIn += x * x;
            eRes += (x - sum) * (x - sum);
        }
    const double db = 10 * std::log10((eRes + 1e-12) / (eIn + 1e-12));
    std::printf("stems-sum residual vs input: %.1f dB\n", db);
    if (db > -10.0) {
        std::fprintf(stderr, "stems do not add back up to the input\n");
        return 7;
    }
    std::puts("OK");
    return 0;
}
