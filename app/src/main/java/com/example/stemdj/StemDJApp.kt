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
        CrashReporter.install(this)
        repo = StemRepository(this)
        val qnnCache = java.io.File(filesDir, "qnn").apply { mkdirs() }
        NativeBridge.setPaths(native, qnnCache.path, applicationInfo.nativeLibraryDir)
    }

    /** e.g. "build 16 (a1b2c3d)" */
    val versionLabel: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
    }

    companion object {
        lateinit var instance: StemDJApp
            private set
    }
}
