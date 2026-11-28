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
    }

    companion object {
        lateinit var instance: StemDJApp
            private set
    }
}
