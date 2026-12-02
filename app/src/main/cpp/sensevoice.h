// SenseVoice-Small (FunAudioLLM, the sherpa-onnx int8 export): fast, non-autoregressive
// speech recognition for Chinese, English, Japanese, Korean and Cantonese, with a time
// per token. An alternative to Whisper for timing lyrics (one encoder pass per chunk
// instead of Whisper's token-by-token decoding).
#pragma once

#include <atomic>
#include <memory>
#include <string>
#include <vector>

namespace sv {

// Kaldi-compatible 80-bin log-mel fbank of 16 kHz audio (25 ms Hamming frames every
// 10 ms, as sherpa-onnx computes it for SenseVoice). Samples in -1..1. -> frames x 80.
std::vector<float> fbank(const float* pcm, size_t n, int* frames);

// Low frame rate (7 frames stacked every 6) and the model's CMVN. -> out frames x 560.
std::vector<float> lfrCmvn(const std::vector<float>& fb, int frames, const std::vector<float>& negMean,
                           const std::vector<float>& invStd, int window, int shift, int* outFrames);

// Greedy CTC over logits (T x vocab) -> tokens with their start times (s). The first
// four frames are the prompt (language, emotion, event, ITN) and are skipped.
struct Token { std::string text; double start; };
std::vector<Token> ctcGreedy(const float* logits, int frames, int vocab, const std::vector<std::string>& tokens,
                             double offsetSec);

// Tokens -> the JSON whisper_jni gives: [{"text": "...", "words": [{"w","s","e"}]}],
// a segment per stretch of singing (split at gaps over a second).
std::string toJson(const std::vector<Token>& toks);

// Where to cut long audio: chunks of at most maxSec, each ending at the quietest
// 200 ms in its last third; silent chunks are skipped. -> [start, end) sample pairs.
std::vector<std::pair<size_t, size_t>> chunks(const float* pcm, size_t n, double maxSec);

class Model {
public:
    // model.int8.onnx and tokens.txt of the sherpa-onnx export. Throws on failure.
    Model(const std::string& modelPath, const std::string& tokensPath, int threads);
    ~Model();
    // 16 kHz mono -> JSON (see toJson). lang: "zh", "ja", "en", "ko", "yue" or "" (auto).
    // Stops (returns "") when *abort becomes true.
    // *progress (if given) goes 0..100 as the chunks are done.
    std::string transcribe(const float* pcm, size_t n, const std::string& lang, const std::atomic<bool>* abort,
                           std::atomic<int>* progress = nullptr);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace sv
