// Oboe output stream that pulls audio from StemEngine.
#pragma once

#include <cstring>  // must precede Oboe: FullDuplexStream.h uses memset
#include <oboe/Oboe.h>

#include <memory>
#include <mutex>

#include "StemEngine.h"

namespace stemdj {

class AudioPlayer : public oboe::AudioStreamDataCallback,
                    public oboe::AudioStreamErrorCallback {
public:
    AudioPlayer();
    ~AudioPlayer() override;

    // Opens a low-latency float stereo stream. The engine lives as long as the
    // player, so pointers to it stay valid across device changes.
    bool start();
    void stop();

    StemEngine* engine() { return engine_.get(); }

    // Seconds between rendering a frame and it leaving the speaker (buffers, DAC,
    // Bluetooth), from the stream's timestamps, smoothed. 0 until the device has
    // said (or when it can't). Control thread only.
    double outputLatency();
    int sampleRate() const { return sampleRate_; }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override;
    // Device changed (headphones unplugged, BT connected): reopen.
    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

private:
    bool openStream();

    std::mutex lock_;  // control thread only, never taken in onAudioReady
    std::shared_ptr<oboe::AudioStream> stream_;
    std::unique_ptr<StemEngine> engine_;
    int sampleRate_;
    bool wantRunning_ = false;  // guarded by lock_; stops reopen after an explicit stop()
    double latency_ = 0;        // guarded by lock_; see outputLatency()
};

}  // namespace stemdj
