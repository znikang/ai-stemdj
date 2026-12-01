// MP3 encoding for stem export (LAME). Kotlin feeds interleaved 16-bit
// stereo PCM in chunks and writes the returned MP3 bytes to the file.
#include <jni.h>
#include <lame.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#include "WavIO.h"

namespace {
struct Mp3Enc {
    lame_t lame = nullptr;
    std::vector<unsigned char> buf;
};
// 16-bit WAV -> MP3 file (CBR), atomically (tmp + rename). "" or an error message.
// Stems are kept as MP3 on the phone; the same code as the karaoke app's Mp3File.cpp.
std::string encodeFile(const std::string& wavPath, const std::string& mp3Path, int kbps) {
    std::vector<int16_t> pcm;
    int64_t frames = 0;
    double sr = 0;
    std::string err;
    if (!stemdj::readWavAsInt16Stereo(wavPath, pcm, frames, sr, &err)) return "讀不了 " + wavPath + ": " + err;
    lame_t lame = lame_init();
    if (!lame) return "MP3 編碼器無法啟動";
    lame_set_in_samplerate(lame, static_cast<int>(sr + 0.5));
    lame_set_out_samplerate(lame, static_cast<int>(sr + 0.5));
    lame_set_num_channels(lame, 2);
    lame_set_brate(lame, kbps);
    lame_set_VBR(lame, vbr_off);
    lame_set_quality(lame, 3);
    if (lame_init_params(lame) < 0) {
        lame_close(lame);
        return "MP3 參數錯誤";
    }
    const std::string tmp = mp3Path + ".part";
    FILE* f = std::fopen(tmp.c_str(), "wb");
    if (!f) {
        lame_close(lame);
        return "寫不了 " + tmp;
    }
    constexpr int kChunk = 8192;
    std::vector<unsigned char> out(static_cast<size_t>(1.25 * kChunk) + 7200);
    bool ok = true;
    for (int64_t pos = 0; pos < frames && ok; pos += kChunk) {
        const int n = static_cast<int>(std::min<int64_t>(kChunk, frames - pos));
        const int w = lame_encode_buffer_interleaved(lame, pcm.data() + 2 * pos, n, out.data(), static_cast<int>(out.size()));
        ok = w >= 0 && std::fwrite(out.data(), 1, static_cast<size_t>(w), f) == static_cast<size_t>(w);
    }
    if (ok) {
        const int w = lame_encode_flush(lame, out.data(), static_cast<int>(out.size()));
        ok = w >= 0 && std::fwrite(out.data(), 1, static_cast<size_t>(w), f) == static_cast<size_t>(w);
    }
    if (ok) {  // Xing/LAME tag: encoder delay and padding, so decoders trim them
        std::vector<unsigned char> tag(2880);
        const size_t t = lame_get_lametag_frame(lame, tag.data(), tag.size());
        if (t > 0 && t <= tag.size() && std::fseek(f, 0, SEEK_SET) == 0) ok = std::fwrite(tag.data(), 1, t, f) == t;
    }
    lame_close(lame);
    if (std::fclose(f) != 0 || !ok || std::rename(tmp.c_str(), mp3Path.c_str()) != 0) {
        std::remove(tmp.c_str());
        return "寫不了 " + mp3Path;
    }
    return {};
}

jbyteArray toJava(JNIEnv* env, const unsigned char* p, int n) {
    jbyteArray a = env->NewByteArray(n > 0 ? n : 0);
    if (a && n > 0) env->SetByteArrayRegion(a, 0, n, reinterpret_cast<const jbyte*>(p));
    return a;
}
}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_stemdj_NativeBridge_mp3Open(JNIEnv*, jobject, jint sampleRate, jint kbps) {
    auto* e = new Mp3Enc();
    e->lame = lame_init();
    if (!e->lame) { delete e; return 0; }
    lame_set_in_samplerate(e->lame, sampleRate);
    lame_set_out_samplerate(e->lame, sampleRate);
    lame_set_num_channels(e->lame, 2);
    lame_set_brate(e->lame, kbps);
    lame_set_VBR(e->lame, vbr_off);
    lame_set_quality(e->lame, 2);  // 2 = high quality, still fast
    if (lame_init_params(e->lame) < 0) { lame_close(e->lame); delete e; return 0; }
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_stemdj_NativeBridge_mp3Encode(JNIEnv* env, jobject, jlong h, jshortArray pcm, jint frames) {
    auto* e = reinterpret_cast<Mp3Enc*>(h);
    if (!e || frames <= 0) return env->NewByteArray(0);
    const size_t need = static_cast<size_t>(1.25 * frames) + 7200;
    if (e->buf.size() < need) e->buf.resize(need);
    jshort* p = env->GetShortArrayElements(pcm, nullptr);
    const int n = lame_encode_buffer_interleaved(e->lame, p, frames, e->buf.data(), static_cast<int>(e->buf.size()));
    env->ReleaseShortArrayElements(pcm, p, JNI_ABORT);
    if (n < 0) return nullptr;
    return toJava(env, e->buf.data(), n);
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_stemdj_NativeBridge_mp3Finish(JNIEnv* env, jobject, jlong h) {
    auto* e = reinterpret_cast<Mp3Enc*>(h);
    if (!e) return env->NewByteArray(0);
    if (e->buf.size() < 7200) e->buf.resize(7200);
    const int n = lame_encode_flush(e->lame, e->buf.data(), static_cast<int>(e->buf.size()));
    return toJava(env, e->buf.data(), n < 0 ? 0 : n);
}

JNIEXPORT void JNICALL
Java_com_example_stemdj_NativeBridge_mp3Close(JNIEnv*, jobject, jlong h) {
    auto* e = reinterpret_cast<Mp3Enc*>(h);
    if (!e) return;
    lame_close(e->lame);
    delete e;
}

JNIEXPORT jstring JNICALL
Java_com_example_stemdj_NativeBridge_mp3EncodeFile(JNIEnv* env, jobject, jstring wav, jstring mp3, jint kbps) {
    const char* w = env->GetStringUTFChars(wav, nullptr);
    const char* m = env->GetStringUTFChars(mp3, nullptr);
    std::string err;
    try {
        err = encodeFile(w, m, kbps);
    } catch (const std::bad_alloc&) {
        err = "記憶體不足";
    }
    env->ReleaseStringUTFChars(wav, w);
    env->ReleaseStringUTFChars(mp3, m);
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

}  // extern "C"
