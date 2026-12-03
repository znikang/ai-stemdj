// NativeBridge.pcm*: decoded audio in native memory (Pcm.h), filled by the decoder
// straight from MediaCodec's buffers and read back in chunks (AAC encoding, analyses).
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <new>
#include <string>
#include <vector>

#include "Pcm.h"
#include "Resampler.h"
#include "WavIO.h"

using namespace karaoke;

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_example_stemdj_NativeBridge_##name

FN(jlong, pcmNew)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new (std::nothrow) Pcm()); }

FN(void, pcmFree)(JNIEnv*, jobject, jlong h) { delete P(h); }

// Room for about [frames] frames (from the file's duration), so the decoder doesn't regrow it.
FN(void, pcmReserve)(JNIEnv*, jobject, jlong h, jlong frames) {
    try {
        if (frames > 0 && frames < (1LL << 31)) P(h)->data.reserve(static_cast<size_t>(frames) * 2);
    } catch (const std::bad_alloc&) {
    }
}

// Appends [bytes] bytes at [offset] of the direct buffer [buf]: decoder output, [channels]
// interleaved at [rate], 16-bit or float. False when out of memory.
FN(jboolean, pcmAppend)(JNIEnv* env, jobject, jlong h, jobject buf, jint offset, jint bytes, jint rate, jint channels,
                        jboolean isFloat) {
    Pcm* p = P(h);
    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(buf));
    if (!p || !base || bytes <= 0 || channels <= 0) return JNI_TRUE;
    if (p->data.empty() && rate > 0) p->rate = rate;
    const int sample = isFloat ? 4 : 2;
    const int64_t n = bytes / (sample * channels);
    try {
        const size_t at = p->data.size();
        p->data.resize(at + static_cast<size_t>(n) * 2);
        int16_t* out = p->data.data() + at;
        const uint8_t* in = base + offset;
        auto get = [&](int64_t i, int c) -> int16_t {
            if (isFloat) {
                float v;
                std::memcpy(&v, in + (i * channels + c) * 4, 4);
                return static_cast<int16_t>(std::lrint(std::clamp(v, -1.0f, 1.0f) * 32767.0f));
            }
            int16_t v;
            std::memcpy(&v, in + (i * channels + c) * 2, 2);
            return v;
        };
        for (int64_t i = 0; i < n; ++i) {
            out[2 * i] = get(i, 0);
            out[2 * i + 1] = get(i, channels > 1 ? 1 : 0);
        }
    } catch (const std::bad_alloc&) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

FN(jlong, pcmFrames)(JNIEnv*, jobject, jlong h) { return P(h) ? P(h)->frames() : 0; }

FN(jint, pcmRate)(JNIEnv*, jobject, jlong h) { return P(h) ? static_cast<jint>(P(h)->rate + 0.5) : 0; }

// Frames [from, from + count) as 16-bit stereo into the direct buffer [dst] (from its
// position 0): for the AAC encoder's input and the analyses. Returns the frames copied.
FN(jint, pcmRead)(JNIEnv* env, jobject, jlong h, jlong from, jint count, jobject dst) {
    Pcm* p = P(h);
    auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(dst));
    if (!p || !out || from < 0 || count <= 0) return 0;
    const jlong cap = env->GetDirectBufferCapacity(dst) / 4;
    const int64_t n = std::max<int64_t>(0, std::min<int64_t>({static_cast<int64_t>(count), cap, p->frames() - from}));
    if (n > 0) std::memcpy(out, p->data.data() + from * 2, static_cast<size_t>(n) * 4);
    return static_cast<jint>(n);
}

// A small 16 kHz mono WAV of it (what the lyrics recognizers read): ~2 MB a minute
// instead of a full-rate stereo WAV. Null or an error message.
FN(jstring, pcmWriteWav16kMono)(JNIEnv* env, jobject, jlong h, jstring jpath) {
    Pcm* p = P(h);
    if (!p || p->frames() == 0) return env->NewStringUTF("沒有聲音");
    const char* c = env->GetStringUTFChars(jpath, nullptr);
    const std::string path(c);
    env->ReleaseStringUTFChars(jpath, c);
    try {
        const int64_t n = p->frames();
        std::vector<float> mono(static_cast<size_t>(n));
        for (int64_t i = 0; i < n; ++i) mono[i] = (p->data[2 * i] + p->data[2 * i + 1]) * (0.5f / 32768.0f);
        std::vector<float> m16 = p->rate == 16000 ? std::move(mono) : stemdj::resample(mono.data(), n, p->rate, 16000);
        // Written as stereo-of-mono 16-bit (WavIO's writer); every reader downmixes it back.
        std::vector<int16_t> st(m16.size() * 2);
        for (size_t i = 0; i < m16.size(); ++i) st[2 * i] = st[2 * i + 1] = static_cast<int16_t>(std::lrint(std::clamp(m16[i], -1.0f, 1.0f) * 32767.0f));
        std::string err;
        if (!stemdj::writeWav16Stereo(path, st.data(), static_cast<int64_t>(m16.size()), 16000, &err))
            return env->NewStringUTF(err.empty() ? "寫不了" : err.c_str());
    } catch (const std::bad_alloc&) {
        return env->NewStringUTF("記憶體不足");
    }
    return nullptr;
}
