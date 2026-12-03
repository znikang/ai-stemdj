package com.example.stemdj

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A 16-bit PCM WAV, or audio in native memory (Pcm), -> AAC-LC in an .m4a, with Android's own encoder
 * (MediaCodec + MediaMuxer): how songs are kept on the phone. Shared with the
 * karaoke app (scripts/sync_core.sh there).
 */
object AacFile {

    private class WavInfo(val sampleRate: Int, val channels: Int, val dataOffset: Long, val dataBytes: Long)

    private fun readHeader(wav: File): WavInfo {
        RandomAccessFile(wav, "r").use { f ->
            val head = ByteArray(12)
            f.readFully(head)
            if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") throw IOException("不是 WAV 檔")
            var rate = 0
            var channels = 0
            var bits = 0
            val chunk = ByteArray(8)
            while (f.filePointer + 8 <= f.length()) {
                f.readFully(chunk)
                val id = String(chunk, 0, 4)
                val size = ByteBuffer.wrap(chunk, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (id == "fmt ") {
                    val fmt = ByteArray(16)
                    f.readFully(fmt)
                    val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    if (b.short.toInt() != 1) throw IOException("WAV 不是 PCM")
                    channels = b.short.toInt()
                    rate = b.int
                    b.int; b.short
                    bits = b.short.toInt()
                    f.seek(f.filePointer + size - 16 + (size and 1))
                } else if (id == "data") {
                    if (bits != 16 || channels !in 1..2 || rate <= 0) throw IOException("只支援 16-bit 單聲道／立體聲 WAV")
                    val bytes = minOf(size, f.length() - f.filePointer)
                    return WavInfo(rate, channels, f.filePointer, bytes)
                } else {
                    f.seek(f.filePointer + size + (size and 1))
                }
            }
        }
        throw IOException("WAV 裡沒有聲音資料")
    }

    /** [wav] -> [out] (.m4a, AAC-LC [bitrate] bit/s), written to a .part file first. Blocking (seconds). */
    fun encodeWav(wav: File, out: File, bitrate: Int = 256_000) {
        val w = readHeader(wav)
        val bytesPerFrame = 2 * w.channels
        BufferedInputStream(FileInputStream(wav), 1 shl 16).use { input ->
            var toSkip = w.dataOffset
            while (toSkip > 0) {
                val k = input.skip(toSkip)
                if (k <= 0) throw IOException("WAV 讀不到聲音資料")
                toSkip -= k
            }
            var left = w.dataBytes - w.dataBytes % bytesPerFrame
            val chunk = ByteArray(64 * 1024)
            encode(w.sampleRate, w.channels, out, bitrate) { buf ->
                var want = minOf(buf.remaining().toLong(), left, chunk.size.toLong()).toInt()
                want -= want % bytesPerFrame
                var n = 0
                while (n < want) {
                    val r = input.read(chunk, n, want - n)
                    if (r < 0) break
                    n += r
                }
                n -= n % bytesPerFrame
                if (n > 0) {
                    buf.put(chunk, 0, n)
                    left -= n
                }
                n
            }
        }
    }

    /**
     * Audio in native memory -> [out] (.m4a): the encoder's input buffers are filled
     * straight from it (no WAV in between). Blocking (seconds).
     */
    fun encodePcm(pcm: Pcm, out: File, bitrate: Int = 256_000) {
        val total = pcm.frames
        var from = 0L
        encode(pcm.rate, 2, out, bitrate) { buf ->
            // pcmRead writes at the buffer's start; the encoder buffer is cleared, position 0.
            val frames = (buf.remaining() / 4).coerceAtMost(16_384)
            if (from >= total || frames <= 0) return@encode 0
            val dst = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
            val got = NativeBridge.pcmRead(pcm.handle, from, frames, dst)
            from += got
            buf.position(buf.position() + got * 4)
            got * 4
        }
    }

    /** 16-bit PCM from [fill] (bytes put into the buffer, 0 = the end) -> AAC-LC .m4a via a .part file. */
    private fun encode(sampleRate: Int, channels: Int, out: File, bitrate: Int, fill: (ByteBuffer) -> Int) {
        val bytesPerFrame = 2 * channels
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val tmp = File(out.parentFile, out.name + ".part")
        tmp.delete()
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxing = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val mx = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            var track = -1
            var frames = 0L
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        buf.clear()
                        val n = fill(buf)
                        val pts = frames * 1_000_000L / sampleRate
                        if (n <= 0) {
                            codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, pts, 0)
                            frames += n / bytesPerFrame
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = mx.addTrack(codec.outputFormat)
                        mx.start()
                        muxing = true
                    }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            mx.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IOException("AAC 編碼失敗：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            try { codec.stop() } catch (_: IllegalStateException) {}
            codec.release()
            try { if (muxing) muxer?.stop() } catch (_: IllegalStateException) {}
            muxer?.release()
        }
        if (!tmp.renameTo(out)) {
            tmp.delete()
            throw IOException("存不了 ${out.name}")
        }
    }
}
