package com.example.stemdj

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Whisper in its own process (":whisper"): whisper.cpp does not stop reliably
 * mid-pass when asked, and in the main process it can't be killed without
 * stopping the music. Here, leaving the screen ends the process ([kill]): the
 * CPU stops at once and the decks play on.
 */
object WhisperProcess {
    private const val PROCESS_SUFFIX = ":whisper"

    /**
     * Blocking (background thread): Whisper's JSON for [wav] (see whisper_jni.cpp),
     * run in the :whisper process. Throws if it fails or the process was ended.
     */
    fun transcribe(context: Context, wav: File, language: String?, model: File): String {
        val dir = File(context.cacheDir, "whisper").apply { mkdirs() }
        val id = SystemClock.elapsedRealtimeNanos().toString()
        val out = File(dir, "$id.json")
        val err = File(dir, "$id.err")
        context.startService(
            Intent(context, WhisperService::class.java)
                .putExtra(WhisperService.EXTRA_WAV, wav.path)
                .putExtra(WhisperService.EXTRA_LANG, language)
                .putExtra(WhisperService.EXTRA_MODEL, model.path)
                .putExtra(WhisperService.EXTRA_OUT, out.path)
                .putExtra(WhisperService.EXTRA_ERR, err.path),
        )
        val started = SystemClock.elapsedRealtime()
        var seen = false
        try {
            while (true) {
                if (out.isFile) return out.readText()
                if (err.isFile) throw IOException(err.readText().ifBlank { "Whisper 聽寫失敗" })
                Thread.sleep(300)
                val alive = pid(context) != null
                if (alive) seen = true
                // Ended (left the screen / killed) without an answer.
                if (!alive && (seen || SystemClock.elapsedRealtime() - started > 15_000)) {
                    if (out.isFile) return out.readText()
                    throw IOException("Whisper 中斷")
                }
            }
        } finally {
            out.delete()
            err.delete()
        }
    }

    /** Ends the :whisper process, if running (its Whisper stops at once). */
    fun kill(context: Context) {
        pid(context)?.let {
            Log.i("StemDJ", "ending the Whisper process $it")
            Process.killProcess(it)
        }
    }

    private fun pid(context: Context): Int? =
        context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .firstOrNull { it.processName == context.packageName + PROCESS_SUFFIX }?.pid
}

/** The :whisper process's side: one transcription per start, the answer written to a file. */
class WhisperService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wav = intent?.getStringExtra(EXTRA_WAV)
        val model = intent?.getStringExtra(EXTRA_MODEL)
        val out = intent?.getStringExtra(EXTRA_OUT)?.let(::File)
        val err = intent?.getStringExtra(EXTRA_ERR)?.let(::File)
        if (wav == null || model == null || out == null || err == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val lang = intent.getStringExtra(EXTRA_LANG)
        Thread({
            try {
                val ctx = NativeBridge.whisperInit(model)
                if (ctx == 0L) throw IOException("Whisper 模型載入失敗")
                try {
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                    val json = NativeBridge.whisperTranscribeWav(ctx, wav, lang, threads) ?: throw IOException("Whisper 聽寫失敗")
                    val tmp = File(out.path + ".part")
                    tmp.writeText(json)
                    tmp.renameTo(out)
                } finally {
                    NativeBridge.whisperFree(ctx)  // the ~1 GB goes back right away
                }
            } catch (e: Throwable) {
                runCatching { err.writeText(e.message ?: e.javaClass.simpleName) }
            } finally {
                stopSelf(startId)
            }
        }, "Whisper").start()
        return START_NOT_STICKY
    }

    companion object {
        const val EXTRA_WAV = "wav"
        const val EXTRA_LANG = "lang"
        const val EXTRA_MODEL = "model"
        const val EXTRA_OUT = "out"
        const val EXTRA_ERR = "err"
    }
}
