// whisper.cpp (MIT) for word-timed lyrics on the phone: the separated vocals
// are transcribed with token timestamps; Kotlin aligns the lyrics to them
// (same method as the Mac / iPhone apps, which use WhisperKit).
#include <atomic>
#include <jni.h>

#include <algorithm>
#include <cstdio>
#include <string>
#include <thread>
#include <vector>

#include "Resampler.h"
#include "WavIO.h"
#include "whisper.h"

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_example_stemdj_NativeBridge_##name

namespace {

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

void jsonEscape(std::string& out, const char* s) {
    for (; *s; ++s) {
        const unsigned char c = static_cast<unsigned char>(*s);
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char b[8];
                    std::snprintf(b, sizeof b, "\\u%04x", c);
                    out += b;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
}

}  // namespace

FN(jlong, whisperInit)(JNIEnv* env, jobject, jstring jpath) {
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context* ctx = whisper_init_from_file_with_params(jstr(env, jpath).c_str(), cp);
    return reinterpret_cast<jlong>(ctx);
}

FN(void, whisperFree)(JNIEnv*, jobject, jlong h) {
    if (h) whisper_free(reinterpret_cast<whisper_context*>(h));
}

// Set by whisperCancel(): the running transcription stops at its next step.
static std::atomic<bool> gAbort{false};

// Stops a transcription running on another thread (e.g. the app left the screen),
// or the next one: it stays set (a stop that comes while the model is still
// loading must not be lost) until whisperResetCancel().
FN(void, whisperCancel)(JNIEnv*, jobject) { gAbort.store(true); }
FN(void, whisperResetCancel)(JNIEnv*, jobject) { gAbort.store(false); }

// Progress of the running transcription, 0..100 (whisper.cpp's progress callback).
static std::atomic<int> gProgress{0};
FN(jint, whisperProgress)(JNIEnv*, jobject) { return gProgress.load(); }

// Transcribes a WAV (any rate / channels) -> JSON:
//   [{"text": "...", "words": [{"w": "...", "s": sec, "e": sec}, ...]}, ...]
// "words" are Whisper's tokens with their times (merged into words for Latin
// text). language: "zh", "ja", "en"... or null to detect. null on failure.
FN(jstring, whisperTranscribeWav)(JNIEnv* env, jobject, jlong h, jstring jwav, jstring jlang, jint threads) {
    auto* ctx = reinterpret_cast<whisper_context*>(h);
    if (!ctx) return nullptr;
    stemdj::AudioBuffer buf;
    if (!stemdj::readWav(jstr(env, jwav), buf) || buf.channels.empty()) return nullptr;
    const int64_t n = buf.frames();
    std::vector<float> mono(static_cast<size_t>(n), 0.f);
    const float g = 1.0f / static_cast<float>(buf.channels.size());
    for (const auto& ch : buf.channels)
        for (int64_t i = 0; i < n; ++i) mono[i] += g * ch[i];
    buf.channels.clear();
    std::vector<float> pcm = buf.sampleRate == WHISPER_SAMPLE_RATE
        ? std::move(mono) : stemdj::resample(mono.data(), n, buf.sampleRate, WHISPER_SAMPLE_RATE);

    const std::string lang = jstr(env, jlang);
    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    // whisperCancel() stops it between steps (null comes back, as on a failure).
    p.abort_callback = [](void*) -> bool { return gAbort.load(); };
    p.abort_callback_user_data = nullptr;
    p.encoder_begin_callback = [](whisper_context*, whisper_state*, void*) -> bool { return !gAbort.load(); };
    p.encoder_begin_callback_user_data = nullptr;
    gProgress.store(0);
    p.progress_callback = [](whisper_context*, whisper_state*, int progress, void*) { gProgress.store(progress); };
    p.progress_callback_user_data = nullptr;
    p.n_threads = std::max(1, static_cast<int>(threads));
    p.language = lang.empty() ? "auto" : lang.c_str();
    p.detect_language = false;
    p.translate = false;
    p.token_timestamps = true;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.suppress_blank = true;
    if (whisper_full(ctx, p, pcm.data(), static_cast<int>(pcm.size())) != 0) return nullptr;

    const whisper_token eot = whisper_token_eot(ctx);
    std::string out = "[";
    const int segs = whisper_full_n_segments(ctx);
    for (int i = 0; i < segs; ++i) {
        if (i) out += ",";
        out += "{\"text\":\"";
        jsonEscape(out, whisper_full_get_segment_text(ctx, i));
        out += "\",\"words\":[";
        bool first = true;
        const int toks = whisper_full_n_tokens(ctx, i);
        for (int k = 0; k < toks; ++k) {
            const whisper_token_data d = whisper_full_get_token_data(ctx, i, k);
            if (d.id >= eot) continue;  // special tokens: timestamps, language, ...
            const char* t = whisper_full_get_token_text(ctx, i, k);
            if (!t || !*t) continue;
            char times[64];
            std::snprintf(times, sizeof times, "\",\"s\":%.2f,\"e\":%.2f}", d.t0 / 100.0, d.t1 / 100.0);
            out += first ? "{\"w\":\"" : ",{\"w\":\"";
            first = false;
            jsonEscape(out, t);
            out += times;
        }
        out += "]}";
    }
    out += "]";
    return env->NewStringUTF(out.c_str());
}
