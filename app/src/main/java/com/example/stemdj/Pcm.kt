package com.example.stemdj

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decoded audio in native memory (pcm_jni.cpp): 16-bit stereo at [rate]. What a song is
 * decoded into to play, separate or analyse — no WAV file in between, and not on the
 * Java heap (a 4-minute song is ~40 MB). Close it when done.
 */
class Pcm(val handle: Long) : Closeable {
    val frames: Long get() = NativeBridge.pcmFrames(handle)
    val rate: Int get() = NativeBridge.pcmRate(handle)

    private val open = java.util.concurrent.atomic.AtomicBoolean(true)

    /** Frees the memory; a second call does nothing. */
    override fun close() { if (open.getAndSet(false)) NativeBridge.pcmFree(handle) }

    /**
     * Mono floats, every [factor] frames averaged (the analyses: vocal activity, pitch),
     * read in chunks.
     */
    fun mono(factor: Int = 1): FloatArray {
        val f = factor.coerceAtLeast(1)
        val total = frames
        val out = FloatArray((total / f).toInt())
        val chunk = 8192 * f
        val buf = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.LITTLE_ENDIAN)
        val scale = 1f / (32768f * 2 * f)
        var from = 0L
        var o = 0
        while (o < out.size) {
            val got = NativeBridge.pcmRead(handle, from, chunk, buf)
            if (got <= 0) break
            val sb = buf.asShortBuffer()
            val n = got / f
            for (k in 0 until n) {
                if (o >= out.size) break
                var s = 0f
                val base = k * f * 2
                for (j in 0 until f * 2) s += sb.get(base + j)
                out[o++] = s * scale
            }
            from += got
        }
        return out
    }

    companion object {
        fun create(): Pcm = Pcm(NativeBridge.pcmNew().also { if (it == 0L) throw OutOfMemoryError("記憶體不足") })
    }
}
