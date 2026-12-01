#include "AudioPlayer.h"

#include <android/log.h>

#define LOG_TAG "StemDJ"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace stemdj {

AudioPlayer::AudioPlayer() : engine_(std::make_unique<StemEngine>(48000.0)), sampleRate_(48000) {}

AudioPlayer::~AudioPlayer() { stop(); }

bool AudioPlayer::openStream() {
    latency_ = 0;  // a new device (e.g. Bluetooth): measure again
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    oboe::Result r = b.openStream(stream_);
    if (r != oboe::Result::OK) {
        LOGE("openStream failed: %s", oboe::convertToText(r));
        return false;
    }
    const int sr = stream_->getSampleRate();
    if (sr != sampleRate_) {
        // Safe: the stream is not started yet, so render() is not running.
        // The engine object (and loaded tracks) survive device changes.
        engine_->setOutputSampleRate(sr);
        sampleRate_ = sr;
    }
    // Two bursts of buffering: low latency while surviving scheduling jitter.
    stream_->setBufferSizeInFrames(stream_->getFramesPerBurst() * 2);
    LOGI("stream open: %d Hz, burst %d, %s", sr, stream_->getFramesPerBurst(),
         stream_->getSharingMode() == oboe::SharingMode::Exclusive ? "exclusive" : "shared");
    return stream_->requestStart() == oboe::Result::OK;
}

double AudioPlayer::outputLatency() {
    std::lock_guard<std::mutex> g(lock_);
    if (!stream_) return latency_;
    auto r = stream_->calculateLatencyMillis();  // fails until frames are flowing
    if (r) {
        const double s = r.value() / 1000.0;
        if (s > 0 && s < 1.0) latency_ = latency_ <= 0 ? s : latency_ * 0.9 + s * 0.1;
    }
    return latency_;
}

bool AudioPlayer::start() {
    std::lock_guard<std::mutex> g(lock_);
    wantRunning_ = true;
    if (stream_) return true;
    return openStream();
}

void AudioPlayer::stop() {
    std::lock_guard<std::mutex> g(lock_);
    wantRunning_ = false;
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
}

oboe::DataCallbackResult AudioPlayer::onAudioReady(oboe::AudioStream*, void* audioData,
                                                   int32_t numFrames) {
    auto* out = static_cast<float*>(audioData);
    engine_->renderInterleaved(out, numFrames);
    return oboe::DataCallbackResult::Continue;
}

void AudioPlayer::onErrorAfterClose(oboe::AudioStream*, oboe::Result error) {
    LOGI("stream closed (%s), reopening", oboe::convertToText(error));
    std::lock_guard<std::mutex> g(lock_);
    stream_.reset();
    if (wantRunning_) openStream();
}

}  // namespace stemdj
