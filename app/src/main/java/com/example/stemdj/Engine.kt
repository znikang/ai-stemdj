package com.example.stemdj

import android.content.Context

/** Separation engines the user can switch between (same htdemucs model, different runtimes). */
enum class Engine(val id: Int, val label: String, val modelAsset: String, val dirName: String) {
    ONNX(1, "ONNX Runtime", "htdemucs.onnx", "onnx"),
    DEMUCS_CPP(0, "demucs.cpp", "ggml-model-htdemucs-4s-f16.bin", "demucscpp"),
}

object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun engine(c: Context): Engine =
        runCatching { Engine.valueOf(prefs(c).getString("engine", null) ?: Engine.ONNX.name) }
            .getOrDefault(Engine.ONNX)

    fun setEngine(c: Context, e: Engine) = prefs(c).edit().putString("engine", e.name).apply()
}
