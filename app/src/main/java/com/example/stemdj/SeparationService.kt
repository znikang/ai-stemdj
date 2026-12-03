package com.example.stemdj

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface SepState {
    data class Running(val stage: String, val progress: Float) : SepState
    data class Done(val seconds: Float, val engineInfo: String = "") : SepState
    data class Failed(val message: String) : SepState
}

/** Separation progress per track key, observed by the UI. */
object SeparationStatus {
    private val _states = MutableStateFlow<Map<String, SepState>>(emptyMap())
    val states: StateFlow<Map<String, SepState>> = _states
    fun set(key: String, s: SepState) = _states.update { it + (key to s) }
}

/**
 * Runs separation as a foreground service so it keeps going when the user
 * leaves the app (otherwise Android kills it within minutes). Jobs run one
 * at a time in the order they were queued.
 */
class SeparationService : Service() {

    /** [key] is the status key (song key + engine). */
    private data class Job(val uri: Uri, val songKey: String, val key: String, val title: String, val engine: Engine)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<Job>(Channel.UNLIMITED)
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var currentKey: String? = null
    private val queuedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cancelledKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastStartId = 0
    private val pending = AtomicInteger(0)  // touched by main + worker threads
    private var lastNotifiedPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        scope.launch {
            for (job in queue) {
                queuedKeys.remove(job.key)
                if (cancelledKeys.remove(job.key)) { finishOne(); continue }  // stopped while waiting
                runJob(job)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent != null && (intent.action == ACTION_CANCEL || intent.action == ACTION_CANCEL_ALL)) {
            val only = intent.getStringExtra(EXTRA_STATUS_KEY)
            val waiting = if (intent.action == ACTION_CANCEL_ALL) queuedKeys.toList()
                else listOfNotNull(only?.takeIf { it != currentKey && it in queuedKeys })
            for (k in waiting) {
                cancelledKeys.add(k)
                SeparationStatus.set(k, SepState.Failed("已取消"))
            }
            if (intent.action == ACTION_CANCEL_ALL || only == null || only == currentKey) {
                cancelRequested.set(true)
                NativeBridge.cancelSeparation(StemDJApp.instance.native)
            }
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        // Must call startForeground promptly after startForegroundService().
        val foreground = goForeground(buildNotification("準備中…", 0f))
        val uri = intent?.data
        val songKey = intent?.getStringExtra(EXTRA_KEY)
        val engine = intent?.getStringExtra(EXTRA_ENGINE)
            ?.let { runCatching { Engine.valueOf(it) }.getOrNull() } ?: Engine.ONNX
        val key = songKey?.let { StemRepository.statusKey(it, engine) }
        if (!foreground) {
            key?.let { SeparationStatus.set(it, SepState.Failed("系統不允許背景分軌服務")) }
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (uri == null || songKey == null || key == null) {
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending.incrementAndGet()
        cancelledKeys.remove(key)  // queued again after being stopped
        queuedKeys.add(key)
        SeparationStatus.set(key, SepState.Running("排隊中", 0f))
        queue.trySend(Job(uri, songKey, key, intent.getStringExtra(EXTRA_TITLE) ?: "", engine))
        return START_NOT_STICKY
    }

    private fun runJob(job: Job) {
        val app = StemDJApp.instance
        val repo = app.repo
        cancelRequested.set(false)
        currentKey = job.key
        lastNotifiedPct = -1
        val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StemDJ:separation")
        wakeLock.acquire(60 * 60 * 1000L) // safety timeout: 1 h
        val t0 = SystemClock.elapsedRealtime()

        fun report(stage: String, p: Float) {
            SeparationStatus.set(job.key, SepState.Running(stage, p))
            val pct = (p * 100).toInt()
            if (pct != lastNotifiedPct) { // notifications are rate-limited by the system
                lastNotifiedPct = pct
                CrashReporter.breadcrumb(this, "${job.title}（${job.engine.label}）：$stage $pct%")
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification("${job.title}：$stage $pct%", p))
            }
        }

        try {
            report(if (job.engine.isNpu) "NPU 準備模型（第一次要編譯，可能需要幾分鐘）" else "載入模型", 0f)
            val model = repo.ensureModel(job.engine)
            val npuConfig = if (job.engine.isNpu) Settings.npuConfig(this, job.engine) ?: "" else ""
            if (cancelRequested.get()) throw CancellationException()
            NativeBridge.loadModel(app.native, job.engine.id, model.path, npuConfig)?.let { error(it) }
            val engineInfo = if (job.engine == Engine.DEMUCS_CPP) "" else NativeBridge.engineInfo(app.native)
            // Say where it actually runs: the NPU engine may have fallen back to the CPU.
            val separatingLabel = when {
                !job.engine.isNpu -> "分軌中"
                engineInfo.startsWith("NPU") -> "分軌中 · NPU"
                else -> "分軌中 · CPU（NPU 無法使用）"
            }

            // Straight from the picked file (an older version's kept copy if there is one),
            // decoded into memory: no copy, no WAV.
            val input = repo.sourceFile(job.songKey)?.let(android.net.Uri::fromFile) ?: job.uri
            val stems = AudioDecoder.decodeToPcm(this, input, { cancelRequested.get() }) { p ->
                report("解碼", 0.05f * p)
            }.use { pcm ->
                if (cancelRequested.get()) throw CancellationException()
                val hs = NativeBridge.separatePcm(app.native, job.engine.id, pcm.handle, ProgressListener { p ->
                    report(separatingLabel, 0.05f + 0.9f * p)
                })
                hs?.map { Pcm(it) } ?: when (val err = NativeBridge.lastError(app.native) ?: "分軌失敗") {
                    "cancelled" -> throw CancellationException()
                    "out of memory" -> error("記憶體不足")
                    else -> error(err)
                }
            }
            try {
                // Each stem straight from memory to AAC (written aside, then renamed: a half-written
                // file never looks like a finished separation).
                val outDir = repo.stemDir(job.songKey, job.engine).apply { mkdirs() }
                for ((i, s) in stems.withIndex()) {
                    if (cancelRequested.get()) throw CancellationException()
                    report("壓縮存檔", 0.95f + 0.05f * i / stems.size)
                    val name = StemRepository.STEM_NAMES[i]
                    val tmp = File(outDir, "$name.m4a.part")
                    AacFile.encodePcm(s, tmp, StemRepository.BITRATE)
                    // Older formats of this stem go (stemFiles would pick them first).
                    for (ext in listOf("wav", "mp3")) File(outDir, "$name.$ext").delete()
                    val dst = File(outDir, "$name.m4a")
                    dst.delete()
                    if (!tmp.renameTo(dst)) error("存不了 $name")
                    s.close()
                }
            } finally {
                stems.forEach { it.close() }
                repo.stemDir(job.songKey, job.engine).listFiles()?.forEach { if (it.name.endsWith(".part")) it.delete() }
            }
            SeparationStatus.set(job.key, SepState.Done((SystemClock.elapsedRealtime() - t0) / 1000f, engineInfo))
        } catch (e: CancellationException) {
            SeparationStatus.set(job.key, SepState.Failed("已取消"))
        } catch (e: Exception) {
            SeparationStatus.set(job.key, SepState.Failed(e.message ?: e.javaClass.simpleName))
        } finally {
            currentKey = null
            CrashReporter.clearBreadcrumb(this)
            if (wakeLock.isHeld) wakeLock.release()
            finishOne()
        }
    }

    private fun finishOne() {
        if (pending.decrementAndGet() <= 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId) // no-op if a newer job arrived meanwhile
        }
    }

    // Android 15+: mediaProcessing services get a time budget (6 h/day).
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelRequested.set(true)
        NativeBridge.cancelSeparation(StemDJApp.instance.native)
        stopSelf()
    }

    override fun onDestroy() {
        cancelRequested.set(true)
        NativeBridge.cancelSeparation(StemDJApp.instance.native)
        queue.close()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Returns false if the system refused every foreground-service type.
     *
     * dataSync is tried first: mediaProcessing was rejected as "type none" on
     * Android 16/17 (Galaxy Z Fold 8) and crashed the app. Any refusal is
     * caught so the job fails gracefully instead of taking the app down.
     */
    private fun goForeground(n: Notification): Boolean {
        val types = when {
            Build.VERSION.SDK_INT >= 35 -> listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
            )
            Build.VERSION.SDK_INT >= 29 -> listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> listOf(0)
        }
        for (type in types) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
                return true
            } catch (e: RuntimeException) {
                Log.w("StemDJ", "startForeground(type=$type) refused", e)
            }
        }
        return false
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "分軌進度", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String, progress: Float): Notification {
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, SeparationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancelAll = PendingIntent.getService(
            this, 2,
            Intent(this, SeparationService::class.java).setAction(ACTION_CANCEL_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val waiting = queuedKeys.size
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (waiting > 0) "StemDJ 分軌（還有 $waiting 首排隊）" else "StemDJ 分軌")
            .setContentText(text)
            .setProgress(100, (progress * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "取消這首", cancel)
            .apply { if (waiting > 0) addAction(0, "全部停止", cancelAll) }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "separation"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_CANCEL = "com.example.stemdj.CANCEL"
        private const val ACTION_CANCEL_ALL = "com.example.stemdj.CANCEL_ALL"
        private const val EXTRA_STATUS_KEY = "status_key"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ENGINE = "engine"

        /** [key] is the song key; the status is published under statusKey(key, engine). */
        fun enqueue(context: Context, uri: Uri, key: String, title: String, engine: Engine) {
            val i = Intent(context, SeparationService::class.java)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_ENGINE, engine.name)
            ContextCompat.startForegroundService(context, i)
        }

        fun cancelCurrent(context: Context) {
            context.startService(Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL))
        }

        /** Stops one song: removed from the queue if it is waiting, cancelled if it is running. */
        fun cancel(context: Context, songKey: String, engine: Engine) {
            context.startService(Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL)
                .putExtra(EXTRA_STATUS_KEY, StemRepository.statusKey(songKey, engine)))
        }

        /** Stops the running song and empties the queue. */
        fun cancelAll(context: Context) {
            context.startService(Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL_ALL))
        }
    }
}
