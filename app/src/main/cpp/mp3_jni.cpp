// MP3 encoding for stem export (LAME). Kotlin feeds interleaved 16-bit
// stereo PCM in chunks and writes the returned MP3 bytes to the file.
#include <jni.h>
#include <lame.h>
#include <vector>

namespace {
struct Mp3Enc {
    lame_t lame = nullptr;
    std::vector<unsigned char> buf;
};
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

}  // extern "C"
