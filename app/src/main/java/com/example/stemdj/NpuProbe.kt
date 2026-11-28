package com.example.stemdj

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Pseudo-config: run the tiny Conv+Add model (is the NPU reachable at all?). */
const val NPU_TINY = "TINY"
const val NPU_TINY_ASSET = "tiny_npu_check.onnx"
const val ROFORMER_MANIFEST = "roformer_parts.txt"

/**
 * QNN provider options tried by "測試 NPU", most conservative first. The
 * aggressive graph optimisation (mode 3) crashed the DSP on a Galaxy Z Fold 8,
 * so it is tried last. The first configuration that works is saved.
 */
val NPU_CONFIGS = listOf(
    "htp_performance_mode=burst;enable_htp_fp16_precision=1",
    "htp_performance_mode=burst;enable_htp_fp16_precision=1;enable_htp_spill_fill_buffer=1",
    "htp_performance_mode=high_performance;enable_htp_fp16_precision=1;vtcm_mb=8",
    "htp_performance_mode=burst;enable_htp_fp16_precision=1;htp_graph_finalization_optimization_mode=3",
)

/**
 * Runs one NPU probe in the separate ":npuprobe" process (see the manifest).
 * Qualcomm's FastRPC library aborts the whole process when the DSP side fails,
 * so isolating it keeps the app alive. The process kills itself after each
 * probe so every configuration starts from a clean DSP session.
 */
class NpuProbeService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("npu-probe").apply { start() }
        messenger = Messenger(Handler(thread.looper) { msg -> handle(msg); true })
    }

    private fun handle(msg: Message) {
        if (msg.what != MSG_PROBE) return
        val replyTo = msg.replyTo ?: return
        val config = msg.data.getString(KEY_CONFIG) ?: ""
        val result = try {
            val app = application as StemDJApp
            if (config == NPU_TINY) {
                NativeBridge.probeTiny(app.native, app.repo.ensureAsset(NPU_TINY_ASSET).path)
            } else {
                val model = if (config.contains("stemdj_model=roformer")) app.repo.ensureManifest(ROFORMER_MANIFEST).path
                            else if (config.contains("stemdj_model=6s")) app.repo.ensureModel(Engine.NPU6).path
                            else app.repo.ensureModel(Engine.NPU).path
                NativeBridge.probeNpu(app.native, model, config)
            }
        } catch (e: Exception) {
            "RESULT error=${e.message ?: e.javaClass.simpleName}"
        }
        val reply = Message.obtain(null, MSG_RESULT).apply {
            data = Bundle().apply { putString(KEY_RESULT, result.take(60_000)) }
        }
        runCatching { replyTo.send(reply) }
        Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 300)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    companion object {
        const val MSG_PROBE = 1
        const val MSG_RESULT = 2
        const val KEY_CONFIG = "config"
        const val KEY_RESULT = "result"
    }
}

object NpuProber {
    /** Returns the probe report; first line starts with "RESULT" ("RESULT crash" if the process died). */
    suspend fun probe(context: Context, config: String, timeoutMs: Long = 10 * 60_000L): String =
        withContext(Dispatchers.Main) {
            // The previous probe process schedules its own exit right after
            // replying. Binding before it is gone would run this probe inside
            // it and get it killed mid-way ("reason 2"), so wait until it's gone.
            awaitNoProbeProcess(context)
            val result = CompletableDeferred<String>()
            val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
                if (msg.what == NpuProbeService.MSG_RESULT) {
                    result.complete(msg.data.getString(NpuProbeService.KEY_RESULT) ?: "RESULT error=empty")
                }
                true
            })
            var sent = false
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
                    if (sent) return  // auto-reconnect after the process exits: don't probe twice
                    sent = true
                    try {
                        binder.linkToDeath({ result.complete("RESULT crash") }, 0)
                        Messenger(binder).send(Message.obtain(null, NpuProbeService.MSG_PROBE).apply {
                            replyTo = replies
                            data = Bundle().apply { putString(NpuProbeService.KEY_CONFIG, config) }
                        })
                    } catch (e: RemoteException) {
                        result.complete("RESULT crash")
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    result.complete("RESULT crash")
                }
            }
            val intent = Intent(context, NpuProbeService::class.java)
            val started = System.currentTimeMillis()
            if (!context.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                return@withContext "RESULT error=bind failed"
            }
            val report = try {
                withTimeoutOrNull(timeoutMs) { result.await() }
                    ?: ("RESULT error=timeout after ${timeoutMs / 60_000} min").also { killProbeProcess(context) }
            } finally {
                runCatching { context.unbindService(conn) }
            }
            if (report.startsWith("RESULT crash") || report.startsWith("RESULT error=timeout")) {
                delay(1500)  // let the system record the exit reason
                report + "\n" + crashDetails(context, started)
            } else {
                report
            }
        }

    private fun probePids(context: Context): List<Int> {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        return am.runningAppProcesses?.filter { it.processName.endsWith(":npuprobe") }?.map { it.pid } ?: emptyList()
    }

    private suspend fun awaitNoProbeProcess(context: Context) {
        repeat(30) {  // up to 3 s for it to exit by itself
            if (probePids(context).isEmpty()) return
            delay(100)
        }
        killProbeProcess(context)
        repeat(30) {
            if (probePids(context).isEmpty()) return
            delay(100)
        }
    }

    /** A hung probe (e.g. NPU compile that never finishes) is killed so the next one starts fresh. */
    private fun killProbeProcess(context: Context) {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        am.runningAppProcesses?.filter { it.processName.endsWith(":npuprobe") }
            ?.forEach { Process.killProcess(it.pid) }
    }

    /** Last lines of the running/last probe's log (files/qnn/probe_log.txt). */
    fun probeLogTail(context: Context, lines: Int): List<String> {
        val log = java.io.File(java.io.File(context.filesDir, "qnn"), "probe_log.txt")
        return if (log.exists()) runCatching { log.readLines().takeLast(lines) }.getOrDefault(emptyList()) else emptyList()
    }

    /** The probe's current step, e.g. "part 3/8: creating session …". */
    fun currentStep(context: Context): String? =
        probeLogTail(context, 400).lastOrNull { it.startsWith("[stemdj]") }?.removePrefix("[stemdj] ")

    /** What we know about a crashed probe: its load log and the native crash record. */
    private fun crashDetails(context: Context, since: Long): String {
        val sb = StringBuilder()
        val log = java.io.File(java.io.File(context.filesDir, "qnn"), "probe_log.txt")
        currentStep(context)?.let { sb.append("最後步驟：").append(it).append("\n") }
        if (log.exists()) {
            sb.append("--- probe log (last 30) ---\n").append(log.readLines().takeLast(30).joinToString("\n")).append("\n")
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                .firstOrNull { it.processName.endsWith(":npuprobe") && it.timestamp >= since - 1000 }
            if (info != null) {
                sb.append("--- exit: reason ${info.reason}, ${info.description} ---\n")
                CrashReporter.nativeCrashSummary(info)?.let { sb.append(it).append("\n") }
            }
        }
        return sb.toString()
    }
}
