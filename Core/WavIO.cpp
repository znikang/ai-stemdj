#include "WavIO.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>

namespace stemdj {

namespace {

struct FileCloser {
    void operator()(FILE* f) const { if (f) std::fclose(f); }
};
using FilePtr = std::unique_ptr<FILE, FileCloser>;

bool fail(std::string* error, const std::string& msg) {
    if (error) *error = msg;
    return false;
}

uint16_t rd16(const uint8_t* p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
void wr16(uint8_t* p, uint16_t v) { p[0] = v & 0xff; p[1] = (v >> 8) & 0xff; }
void wr32(uint8_t* p, uint32_t v) {
    for (int i = 0; i < 4; ++i) p[i] = (v >> (8 * i)) & 0xff;
}

struct WavFormat {
    int format = 0;  // 1 = PCM, 3 = float
    int channels = 0;
    int sampleRate = 0;
    int bits = 0;
    int blockAlign = 0;
};

// Parses headers, leaves file positioned at the start of the data chunk.
bool openWav(const std::string& path, FilePtr& f, WavFormat& fmt, uint64_t& dataBytes,
             std::string* error) {
    f.reset(std::fopen(path.c_str(), "rb"));
    if (!f) return fail(error, "cannot open " + path);
    uint8_t hdr[12];
    if (std::fread(hdr, 1, 12, f.get()) != 12 || std::memcmp(hdr, "RIFF", 4) != 0 ||
        std::memcmp(hdr + 8, "WAVE", 4) != 0)
        return fail(error, "not a RIFF/WAVE file");

    bool haveFmt = false;
    for (;;) {
        uint8_t ch[8];
        if (std::fread(ch, 1, 8, f.get()) != 8) return fail(error, "no data chunk");
        uint32_t size = rd32(ch + 4);
        if (std::memcmp(ch, "fmt ", 4) == 0) {
            std::vector<uint8_t> b(size);
            if (size < 16 || std::fread(b.data(), 1, size, f.get()) != size)
                return fail(error, "bad fmt chunk");
            fmt.format = rd16(&b[0]);
            fmt.channels = rd16(&b[2]);
            fmt.sampleRate = static_cast<int>(rd32(&b[4]));
            fmt.blockAlign = rd16(&b[12]);
            fmt.bits = rd16(&b[14]);
            if (fmt.format == 0xFFFE && size >= 26) fmt.format = rd16(&b[24]);  // extensible
            haveFmt = true;
            if (size & 1) std::fseek(f.get(), 1, SEEK_CUR);
        } else if (std::memcmp(ch, "data", 4) == 0) {
            if (!haveFmt) return fail(error, "data before fmt");
            dataBytes = size;
            // Some streaming writers leave size = 0 or 0xFFFFFFFF: use rest of file.
            if (size == 0 || size == 0xFFFFFFFFu) {
                long pos = std::ftell(f.get());
                std::fseek(f.get(), 0, SEEK_END);
                dataBytes = static_cast<uint64_t>(std::ftell(f.get()) - pos);
                std::fseek(f.get(), pos, SEEK_SET);
            }
            break;
        } else {
            std::fseek(f.get(), static_cast<long>(size + (size & 1)), SEEK_CUR);
        }
    }
    if (fmt.channels < 1 || fmt.sampleRate <= 0 || fmt.blockAlign <= 0)
        return fail(error, "invalid format");
    const bool okPcm = fmt.format == 1 && (fmt.bits == 16 || fmt.bits == 24 || fmt.bits == 32);
    const bool okFloat = fmt.format == 3 && fmt.bits == 32;
    if (!okPcm && !okFloat) return fail(error, "unsupported sample format");
    return true;
}

}  // namespace

bool readWav(const std::string& path, AudioBuffer& out, std::string* error) {
    FilePtr f;
    WavFormat fmt;
    uint64_t dataBytes = 0;
    if (!openWav(path, f, fmt, dataBytes, error)) return false;

    const int64_t frames = static_cast<int64_t>(dataBytes / fmt.blockAlign);
    out.sampleRate = fmt.sampleRate;
    out.channels.assign(fmt.channels, std::vector<float>(frames));

    const int bps = fmt.bits / 8;
    constexpr int64_t kChunkFrames = 16384;
    std::vector<uint8_t> raw(kChunkFrames * fmt.blockAlign);
    int64_t done = 0;
    while (done < frames) {
        const int64_t want = std::min(kChunkFrames, frames - done);
        const size_t got = std::fread(raw.data(), fmt.blockAlign, want, f.get());
        for (size_t i = 0; i < got; ++i) {
            const uint8_t* fr = raw.data() + i * fmt.blockAlign;
            for (int c = 0; c < fmt.channels; ++c) {
                const uint8_t* p = fr + c * bps;
                float v = 0.0f;
                if (fmt.format == 3) {
                    uint32_t u = rd32(p);
                    std::memcpy(&v, &u, 4);
                } else if (bps == 2) {
                    v = static_cast<int16_t>(rd16(p)) / 32768.0f;
                } else if (bps == 3) {
                    int32_t s = (p[0] << 8) | (p[1] << 16) | (p[2] << 24);
                    v = static_cast<float>(s >> 8) / 8388608.0f;
                } else {
                    v = static_cast<float>(static_cast<int32_t>(rd32(p))) / 2147483648.0f;
                }
                out.channels[c][done + i] = v;
            }
        }
        if (static_cast<int64_t>(got) < want) {  // truncated file
            for (auto& ch : out.channels) ch.resize(done + got);
            break;
        }
        done += want;
    }
    return true;
}

bool writeWav16Stereo(const std::string& path, const int16_t* interleaved, int64_t frames,
                      int sampleRate, std::string* error) {
    const uint64_t dataBytes = static_cast<uint64_t>(frames) * 4;
    if (dataBytes > 0xFFFFFFFFull - 36) return fail(error, "file too large for WAV");
    FilePtr f(std::fopen(path.c_str(), "wb"));
    if (!f) return fail(error, "cannot create " + path);
    uint8_t h[44];
    std::memcpy(h, "RIFF", 4);
    wr32(h + 4, static_cast<uint32_t>(36 + dataBytes));
    std::memcpy(h + 8, "WAVEfmt ", 8);
    wr32(h + 16, 16);
    wr16(h + 20, 1);
    wr16(h + 22, 2);
    wr32(h + 24, static_cast<uint32_t>(sampleRate));
    wr32(h + 28, static_cast<uint32_t>(sampleRate * 4));
    wr16(h + 32, 4);
    wr16(h + 34, 16);
    std::memcpy(h + 36, "data", 4);
    wr32(h + 40, static_cast<uint32_t>(dataBytes));
    if (std::fwrite(h, 1, 44, f.get()) != 44) return fail(error, "write failed");
    // int16 little-endian on every Android/desktop target we care about.
    if (std::fwrite(interleaved, 4, frames, f.get()) != static_cast<size_t>(frames))
        return fail(error, "write failed");
    return true;
}

bool readWavAsInt16Stereo(const std::string& path, std::vector<int16_t>& interleaved,
                          int64_t& frames, double& sampleRate, std::string* error) {
    {
        FilePtr f;
        WavFormat fmt;
        uint64_t dataBytes = 0;
        if (!openWav(path, f, fmt, dataBytes, error)) return false;
        if (fmt.format == 1 && fmt.bits == 16 && fmt.channels == 2) {
            frames = static_cast<int64_t>(dataBytes / 4);
            interleaved.resize(static_cast<size_t>(frames) * 2);
            const size_t got = std::fread(interleaved.data(), 4, frames, f.get());
            frames = static_cast<int64_t>(got);
            interleaved.resize(got * 2);
            sampleRate = fmt.sampleRate;
            return true;
        }
    }
    AudioBuffer buf;
    if (!readWav(path, buf, error)) return false;
    frames = buf.frames();
    sampleRate = buf.sampleRate;
    interleaved.resize(static_cast<size_t>(frames) * 2);
    const auto& L = buf.channels[0];
    const auto& R = buf.channels.size() > 1 ? buf.channels[1] : buf.channels[0];
    for (int64_t i = 0; i < frames; ++i) {
        interleaved[2 * i] = static_cast<int16_t>(std::lrint(std::clamp(L[i], -1.0f, 1.0f) * 32767.0f));
        interleaved[2 * i + 1] = static_cast<int16_t>(std::lrint(std::clamp(R[i], -1.0f, 1.0f) * 32767.0f));
    }
    return true;
}

}  // namespace stemdj
