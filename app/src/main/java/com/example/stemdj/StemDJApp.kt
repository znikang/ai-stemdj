package com.example.stemdj

import android.app.Application

/** Owns the single native engine shared by the UI and the separation service. */
class StemDJApp : Application() {
    val native: Long by lazy { NativeBridge.create() }
    lateinit var repo: StemRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        // The NPU probe runs in its own process; only the main process reports crashes.
        if (isMainProcess()) CrashReporter.install(this)
        repo = StemRepository(this)
        val qnnCache = java.io.File(filesDir, "qnn").apply { mkdirs() }
        NativeBridge.setPaths(native, qnnCache.path, applicationInfo.nativeLibraryDir)
        if (isMainProcess()) Thread { removeDroppedModels() }.start()
    }

    /**
     * htdemucs_6s was dropped: free its model copy and the stems it made (~120 MB + per
     * song). Whisper was replaced by SenseVoice: free its model (~550 MB).
     */
    private fun removeDroppedModels() {
        runCatching { SenseVoice.removeWhisper(this) }
        runCatching {
            java.io.File(filesDir, "models").listFiles { f -> f.name.startsWith("htdemucs_6s") }?.forEach { it.delete() }
            java.io.File(filesDir, "stems").listFiles()?.forEach { song ->
                for (d in listOf("npu6", "onnx6")) java.io.File(song, d).takeIf { it.isDirectory }?.deleteRecursively()
            }
        }
    }

    private fun isMainProcess(): Boolean =
        android.os.Build.VERSION.SDK_INT < 28 || Application.getProcessName() == packageName

    /** e.g. "build 16 (a1b2c3d)" */
    val versionLabel: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
    }

    companion object {
        lateinit var instance: StemDJApp
            private set
    }
}
