// SenseVoice-Small for word-timed lyrics (see sensevoice.h): the same JSON as
// whisper_jni.cpp, so PhoneLyrics can use either.
#include <jni.h>

#include <atomic>
#include <string>
#include <vector>

#include "Resampler.h"
#include "WavIO.h"
#include "sensevoice.h"

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_example_stemdj_NativeBridge_##name

namespace {

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

std::atomic<bool> gAbort{false};
std::atomic<int> gProgress{0};

}  // namespace

// model.int8.onnx + tokens.txt -> handle (0 on failure).
FN(jlong, senseVoiceInit)(JNIEnv* env, jobject, jstring jmodel, jstring jtokens, jint threads) {
    try {
        gAbort.store(false);
        return reinterpret_cast<jlong>(new sv::Model(jstr(env, jmodel), jstr(env, jtokens), threads));
    } catch (const std::exception&) {
        return 0;
    }
}

FN(void, senseVoiceFree)(JNIEnv*, jobject, jlong h) { delete reinterpret_cast<sv::Model*>(h); }

FN(void, senseVoiceCancel)(JNIEnv*, jobject) { gAbort.store(true); }

// How far the running transcription is, 0..100.
FN(jint, senseVoiceProgress)(JNIEnv*, jobject) { return gProgress.load(); }

// A WAV (any rate / channels) -> JSON like whisperTranscribeWav, or null on failure.
// UTF-8 bytes (not NewStringUTF: its "modified UTF-8" aborts on 4-byte characters).
FN(jbyteArray, senseVoiceTranscribeWav)(JNIEnv* env, jobject, jlong h, jstring jwav, jstring jlang) {
    auto* m = reinterpret_cast<sv::Model*>(h);
    if (!m) return nullptr;
    stemdj::AudioBuffer buf;
    if (!stemdj::readWav(jstr(env, jwav), buf) || buf.channels.empty()) return nullptr;
    const int64_t n = buf.frames();
    std::vector<float> mono(static_cast<size_t>(n), 0.f);
    const float g = 1.0f / static_cast<float>(buf.channels.size());
    for (const auto& ch : buf.channels)
        for (int64_t i = 0; i < n; ++i) mono[i] += g * ch[i];
    buf.channels.clear();
    std::vector<float> pcm = buf.sampleRate == 16000
        ? std::move(mono) : stemdj::resample(mono.data(), n, buf.sampleRate, 16000);
    try {
        const std::string json = m->transcribe(pcm.data(), pcm.size(), jstr(env, jlang), &gAbort, &gProgress);
        if (gAbort.load()) return nullptr;
        jbyteArray out = env->NewByteArray(static_cast<jsize>(json.size()));
        if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(json.size()), reinterpret_cast<const jbyte*>(json.data()));
        return out;
    } catch (const std::exception&) {
        return nullptr;
    }
}
