package com.example.stemdj

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Makes crashes visible to the user so they can be reported:
 *  - Java/Kotlin crashes: stack trace written to files/last_crash.txt
 *  - Native crashes / OOM kills (Android 11+): read from ApplicationExitInfo
 *  - Breadcrumb of what the app was doing (e.g. "分軌 35%") when it died
 * On the next launch, pendingReport() returns a text the UI shows with a copy button.
 */
object CrashReporter {
    private const val CRASH_FILE = "last_crash.txt"
    private const val STAGE_FILE = "last_stage.txt"
    private const val SEEN_FILE = "crash_seen.txt"

    fun install(ctx: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                // Write + fsync: the process is about to die.
                File(ctx.filesDir, CRASH_FILE).outputStream().use { out ->
                    // The version that crashed (the report is shown by the next run, which
                    // may be a newer install).
                    val v = (ctx.applicationContext as? StemDJApp)?.versionLabel ?: "?"
                    out.write("當掉的版本：$v\nJava crash (thread ${t.name}):\n${e.stackTraceToString()}".toByteArray())
                    out.fd.sync()
                }
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** Records the current step; cleared when the step finishes normally. */
    fun breadcrumb(ctx: Context, stage: String) {
        runCatching { File(ctx.filesDir, STAGE_FILE).writeText(stage) }
    }

    fun clearBreadcrumb(ctx: Context) {
        File(ctx.filesDir, STAGE_FILE).delete()
    }

    /** Report about the previous run if it ended abnormally and hasn't been shown yet. */
    fun pendingReport(ctx: Context): String? {
        val dir = ctx.filesDir
        val seenFile = File(dir, SEEN_FILE)
        val seen = runCatching { seenFile.readText().trim().toLong() }.getOrDefault(0L)
        val sb = StringBuilder()

        if (Build.VERSION.SDK_INT >= 30) {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
                .firstOrNull { it.timestamp > seen && it.reason in ABNORMAL && it.processName == ctx.packageName }
            if (info != null) {
                seenFile.writeText(info.timestamp.toString())
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(info.timestamp))
                sb.append("時間：$time\n")
                sb.append("原因：${reasonName(info.reason)}\n")
                info.description?.let { sb.append("說明：$it\n") }
                sb.append("記憶體 (PSS)：${info.pss / 1024} MB\n")
                if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && Build.VERSION.SDK_INT >= 31) {
                    nativeCrashSummary(info)?.let { sb.append("\n原生當機紀錄：\n").append(it).append("\n") }
                }
                if (info.reason == ApplicationExitInfo.REASON_CRASH && !File(dir, CRASH_FILE).exists()) {
                    sb.append("（沒有抓到 Java 堆疊）\n")
                }
            }
        }

        val crash = File(dir, CRASH_FILE)
        if (crash.exists()) {
            sb.append("\n").append(crash.readLines().take(40).joinToString("\n")).append("\n")
            crash.delete()
        }

        val stage = File(dir, STAGE_FILE)
        // Reinstalled / force-stopped while working (e.g. build_local.sh --install
        // during a separation): not a crash, don't report it.
        if (stage.exists() && sb.isEmpty() && Build.VERSION.SDK_INT >= 30) {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val last = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull()
            if (last != null && last.reason in setOf(ApplicationExitInfo.REASON_PACKAGE_UPDATED,
                    ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED)) {
                stage.delete()
            }
        }
        if (stage.exists()) {
            // A job never finished: either it crashed, or the system killed it.
            if (sb.isEmpty()) sb.append("上次的工作沒有正常結束（可能被系統終止）\n")
            sb.append("\n當時正在：${stage.readText()}\n")
            stage.delete()
        }

        if (sb.isEmpty()) return null
        // Trail of the last ONNX/NPU model load (written line by line, survives crashes).
        val ortLog = File(File(dir, "qnn"), "ort_log.txt")
        if (ortLog.exists() && System.currentTimeMillis() - ortLog.lastModified() < 60 * 60 * 1000L) {
            val tail = ortLog.readLines().takeLast(25)
            sb.append("\nONNX/NPU 載入紀錄（最後 ${tail.size} 行）：\n").append(tail.joinToString("\n")).append("\n")
        }
        sb.append("\n現在的版本：${(ctx.applicationContext as? StemDJApp)?.versionLabel ?: "?"}\n")
        sb.append("裝置：${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})，${Build.SUPPORTED_ABIS.firstOrNull()}\n")
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        sb.append("RAM：${mem.totalMem / (1024 * 1024)} MB\n")
        return sb.toString()
    }

    /**
     * The native tombstone is a protobuf; instead of a full parser, pull out the
     * readable strings that matter: signal/abort text and backtrace libraries/symbols.
     */
    fun nativeCrashSummary(info: ApplicationExitInfo): String? {
        if (Build.VERSION.SDK_INT < 31) return null
        val bytes = runCatching { info.traceInputStream?.use { it.readBytes() } }.getOrNull() ?: return null
        val strings = mutableListOf<String>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.length >= 5) strings += cur.toString()
            cur.setLength(0)
        }
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) cur.append(c.toChar()) else flush()
        }
        flush()
        val interesting = Regex("SIG[A-Z]+|[Aa]bort|signal|fault|Cause|\\.so|terminat|exception|assert|qnn|Qnn|QNN|onnx|stemdj")
        return strings.filter { interesting.containsMatchIn(it) }
            .map { it.take(160) }
            .distinct()
            .take(45)
            .joinToString("\n")
            .ifEmpty { null }
    }

    private val ABNORMAL = if (Build.VERSION.SDK_INT >= 30) setOf(
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    ) else emptySet()

    private fun reasonName(r: Int): String = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "Java/Kotlin 例外 (CRASH)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生程式當掉 (CRASH_NATIVE)"
        ApplicationExitInfo.REASON_ANR -> "沒有回應 (ANR)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "記憶體不足被系統終止 (LOW_MEMORY)"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "資源使用過量 (EXCESSIVE_RESOURCE_USAGE)"
        ApplicationExitInfo.REASON_SIGNALED -> "被訊號終止 (SIGNALED)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失敗"
        else -> "代碼 $r"
    }
}
