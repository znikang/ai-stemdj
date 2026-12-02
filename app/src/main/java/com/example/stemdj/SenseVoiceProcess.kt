package com.example.stemdj

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * SenseVoice-Small (sherpa-onnx's int8 export, our own fbank + CTC in sensevoice.cpp):
 * what listens to the vocals for the lyrics timing. zh / en / ja / ko / yue; in the
 * Mac's model comparisons it was the most accurate on average and many times faster
 * than Whisper (which it replaced here).
 */
object SenseVoice {
    private const val ARCHIVE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
        "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
    const val LABEL = "SenseVoice"
    const val DOWNLOAD_MB = 160

    fun dir(c: Context) = File(c.filesDir, "sensevoice")
    fun modelFile(c: Context) = File(dir(c), "model.int8.onnx")
    fun tokensFile(c: Context) = File(dir(c), "tokens.txt")
    fun ready(c: Context) = modelFile(c).length() > 100_000_000 && tokensFile(c).length() > 100_000

    /** The official archive (GitHub, ~160 MB): only the model and its tokens are kept. */
    fun download(c: Context, onProgress: (Float) -> Unit) {
        val d = dir(c).apply { mkdirs() }
        val conn = URL(ARCHIVE).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode != 200) throw IOException("下載 SenseVoice 失敗（HTTP ${conn.responseCode}）")
            val total = conn.contentLengthLong
            var got = 0L
            var last = 0L
            val counting = object : java.io.FilterInputStream(conn.inputStream) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) {
                        got += it
                        if (total > 0 && got - last > 4_000_000) { last = got; onProgress(got.toFloat() / total) }
                    }
                }
            }
            TarArchiveInputStream(BZip2CompressorInputStream(counting.buffered(1 shl 16))).use { tar ->
                while (true) {
                    val e = tar.nextEntry ?: break
                    val name = e.name.substringAfterLast('/')
                    if (name != "model.int8.onnx" && name != "tokens.txt") continue
                    val part = File(d, "$name.part")
                    part.outputStream().use { tar.copyTo(it, 256 * 1024) }
                    if (!part.renameTo(File(d, name))) throw IOException("存不了 SenseVoice")
                }
            }
        } finally {
            conn.disconnect()
        }
        if (!ready(c)) throw IOException("SenseVoice 檔案不完整")
    }

    /** Frees the Whisper model this app used before (~550 MB). */
    fun removeWhisper(c: Context) {
        File(c.filesDir, "whisper").deleteRecursively()
    }

    /** PhoneLyrics' recognizer: SenseVoice in the :asr process (SenseVoiceProcess). */
    fun asr(c: Context) = object : PhoneLyrics.Asr {
        override val label = LABEL
        override val sizeMb = DOWNLOAD_MB
        override val ready get() = ready(c)
        override fun download(onProgress: (Float) -> Unit) = download(c, onProgress)
        override fun transcribe(wav: File, language: String?): String = SenseVoiceProcess.transcribe(c, wav, language)
        override fun release() {}
    }
}

/**
 * SenseVoice in its own process (":asr"): leaving the screen ends the process
 * ([kill]), so the CPU stops at once and the decks play on.
 */
object SenseVoiceProcess {
    private const val PROCESS_SUFFIX = ":asr"

    /**
     * Blocking (background thread): the transcription's JSON for [wav] (see
     * sensevoice_jni.cpp), run in the :asr process. Throws if it fails or the process was ended.
     */
    fun transcribe(context: Context, wav: File, language: String?): String {
        val dir = File(context.cacheDir, "asr").apply { mkdirs() }
        val id = SystemClock.elapsedRealtimeNanos().toString()
        val out = File(dir, "$id.json")
        val err = File(dir, "$id.err")
        context.startService(
            Intent(context, SenseVoiceService::class.java)
                .putExtra(SenseVoiceService.EXTRA_WAV, wav.path)
                .putExtra(SenseVoiceService.EXTRA_LANG, language)
                .putExtra(SenseVoiceService.EXTRA_OUT, out.path)
                .putExtra(SenseVoiceService.EXTRA_ERR, err.path),
        )
        val started = SystemClock.elapsedRealtime()
        var seen = false
        try {
            while (true) {
                if (out.isFile) return out.readText()
                if (err.isFile) throw IOException(err.readText().ifBlank { "SenseVoice 聽寫失敗" })
                Thread.sleep(300)
                val alive = pid(context) != null
                if (alive) seen = true
                // Ended (left the screen / killed) without an answer.
                if (!alive && (seen || SystemClock.elapsedRealtime() - started > 15_000)) {
                    if (out.isFile) return out.readText()
                    throw IOException("SenseVoice 中斷")
                }
            }
        } finally {
            out.delete()
            err.delete()
        }
    }

    /** Ends the :asr process, if running (its transcription stops at once). */
    fun kill(context: Context) {
        pid(context)?.let {
            Log.i("StemDJ", "ending the SenseVoice process $it")
            Process.killProcess(it)
        }
    }

    private fun pid(context: Context): Int? =
        context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .firstOrNull { it.processName == context.packageName + PROCESS_SUFFIX }?.pid
}

/** The :asr process's side: one transcription per start, the answer written to a file. */
class SenseVoiceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wav = intent?.getStringExtra(EXTRA_WAV)
        val out = intent?.getStringExtra(EXTRA_OUT)?.let(::File)
        val err = intent?.getStringExtra(EXTRA_ERR)?.let(::File)
        if (wav == null || out == null || err == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // SenseVoice knows these; anything else: let it detect the language.
        val lang = intent.getStringExtra(EXTRA_LANG)?.takeIf { it in setOf("zh", "en", "ja", "ko", "yue") } ?: ""
        Thread({
            try {
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                val h = NativeBridge.senseVoiceInit(SenseVoice.modelFile(this).path, SenseVoice.tokensFile(this).path, threads)
                if (h == 0L) throw IOException("SenseVoice 模型載入失敗")
                try {
                    val bytes = NativeBridge.senseVoiceTranscribeWav(h, wav, lang) ?: throw IOException("SenseVoice 聽寫失敗")
                    val tmp = File(out.path + ".part")
                    tmp.writeBytes(bytes)
                    tmp.renameTo(out)
                } finally {
                    NativeBridge.senseVoiceFree(h)
                }
            } catch (e: Throwable) {
                runCatching { err.writeText(e.message ?: e.javaClass.simpleName) }
            } finally {
                stopSelf(startId)
            }
        }, "SenseVoice").start()
        return START_NOT_STICKY
    }

    companion object {
        const val EXTRA_WAV = "wav"
        const val EXTRA_LANG = "lang"
        const val EXTRA_OUT = "out"
        const val EXTRA_ERR = "err"
    }
}
