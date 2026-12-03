package com.example.stemdj

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/**
 * Decodes any audio Android can play (MP3, AAC/M4A, FLAC, OGG, WAV...): into native
 * memory ([decodeToPcm], what the app uses) or, where a file is still needed, to a
 * 16-bit WAV at the file's own rate/channels. Resampling happens in C++.
 */
object AudioDecoder {

    fun decodeToWav(
        context: Context,
        uri: Uri,
        out: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("檔案裡沒有音訊")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

            var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            // AAC / MP3 start with the encoder's priming samples; the file says how many (when it does).
            val delayFrames = if (inFormat.containsKey("encoder-delay")) inFormat.getInteger("encoder-delay").coerceIn(0, 1 shl 16) else 0
            var skipBytes = -1L  // set once the output channels are known

            val c = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(inFormat, null, null, 0)
            c.start()

            var dataBytes = 0L
            BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { os ->
                os.write(ByteArray(44)) // header patched at the end
                val info = MediaCodec.BufferInfo()
                var scratch = ByteArray(64 * 1024)
                var inputDone = false
                var outputDone = false
                var lastReported = -1

                while (!outputDone) {
                    if (isCancelled()) throw CancellationException()

                    if (!inputDone) {
                        val inIdx = c.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = c.getInputBuffer(inIdx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                c.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx >= 0 -> {
                            val buf = c.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            // 16-bit output is never larger than the decoded input (float -> half size).
                            if (scratch.size < info.size) scratch = ByteArray(info.size)
                            if (skipBytes < 0) skipBytes = delayFrames.toLong() * channels * 2
                            val written = writePcm16(buf, encoding, scratch, os, skipBytes)
                            skipBytes = maxOf(0L, skipBytes - written.second)
                            dataBytes += written.first
                            c.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                            if (durationUs > 0) {
                                val pct = (info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 100)
                                if (pct != lastReported) { lastReported = pct; onProgress(pct / 100f) }
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = c.outputFormat
                            sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                }
            }
            if (dataBytes == 0L) throw IllegalStateException("解碼失敗：沒有音訊資料")
            writeHeader(out, sampleRate, channels, dataBytes)
        } finally {
            try { codec?.stop() } catch (_: IllegalStateException) {}
            codec?.release()
            extractor.release()
        }
    }

    /**
     * Decodes [uri] straight into native memory (Pcm): MediaCodec's output buffers go to
     * C++ as they are, no WAV file and no copy on the Java heap. 16-bit stereo at the
     * file's own rate (the engine and the separator resample as they need).
     */
    fun decodeToPcm(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
    ): Pcm {
        val pcm = Pcm.create()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var ok = false
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("檔案裡沒有音訊")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            if (durationUs > 0) NativeBridge.pcmReserve(pcm.handle, durationUs * sampleRate / 1_000_000 + sampleRate)
            // AAC / MP3 start with the encoder's priming samples; the file says how many (when it does).
            val delayFrames = if (inFormat.containsKey("encoder-delay")) inFormat.getInteger("encoder-delay").coerceIn(0, 1 shl 16) else 0
            var skipBytes = -1L

            val c = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(inFormat, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastReported = -1
            var got = 0L
            while (!outputDone) {
                if (isCancelled()) throw CancellationException()
                if (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val buf = c.getOutputBuffer(outIdx)!!
                        val isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT
                        val sample = if (isFloat) 4 else 2
                        if (skipBytes < 0) skipBytes = delayFrames.toLong() * channels * sample
                        val skip = minOf(skipBytes, info.size.toLong()).toInt()
                        skipBytes -= skip
                        val bytes = info.size - skip
                        if (bytes > 0) {
                            val ok2 = if (buf.isDirect) {
                                NativeBridge.pcmAppend(pcm.handle, buf, info.offset + skip, bytes, sampleRate, channels, isFloat)
                            } else {
                                val d = ByteBuffer.allocateDirect(bytes)
                                buf.position(info.offset + skip)
                                buf.limit(info.offset + info.size)
                                d.put(buf)
                                NativeBridge.pcmAppend(pcm.handle, d, 0, bytes, sampleRate, channels, isFloat)
                            }
                            if (!ok2) throw OutOfMemoryError("記憶體不足")
                            got += bytes
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        if (durationUs > 0) {
                            val pct = (info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 100)
                            if (pct != lastReported) { lastReported = pct; onProgress(pct / 100f) }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                }
            }
            if (got == 0L) throw IllegalStateException("解碼失敗：沒有音訊資料")
            ok = true
            return pcm
        } finally {
            try { codec?.stop() } catch (_: IllegalStateException) {}
            codec?.release()
            extractor.release()
            if (!ok) pcm.close()
        }
    }

    /** A file decoded into memory (see [decodeToPcm]). */
    fun decodeToPcm(context: Context, file: File): Pcm = decodeToPcm(context, Uri.fromFile(file))

    /**
     * Writes the buffer as 16-bit LE PCM, converting from float if needed, leaving
     * out its first [skip] bytes (priming). Returns (bytes written, bytes skipped).
     */
    private fun writePcm16(buf: ByteBuffer, encoding: Int, scratch: ByteArray, os: BufferedOutputStream, skip: Long): Pair<Int, Int> {
        val n = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val count = fb.remaining()
            for (i in 0 until count) {
                val v = (fb.get(i).coerceIn(-1f, 1f) * 32767f).roundToInt()
                scratch[2 * i] = v.toByte()
                scratch[2 * i + 1] = (v shr 8).toByte()
            }
            2 * count
        } else {
            val count = buf.remaining()
            buf.get(scratch, 0, count)
            count
        }
        val skipped = minOf(skip, n.toLong()).toInt()
        os.write(scratch, skipped, n - skipped)
        return (n - skipped) to skipped
    }

    private fun writeHeader(file: File, sampleRate: Int, channels: Int, dataBytes: Long) {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt())
        h.put("WAVEfmt ".toByteArray()).putInt(16)
        h.putShort(1).putShort(channels.toShort()).putInt(sampleRate)
        h.putInt(sampleRate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        h.put("data".toByteArray()).putInt(dataBytes.toInt())
        RandomAccessFile(file, "rw").use { it.seek(0); it.write(h.array()) }
    }
}
