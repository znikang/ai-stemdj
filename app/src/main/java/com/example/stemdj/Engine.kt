package com.example.stemdj

import android.content.Context
import android.os.Build

/** Separation engines the user can switch between (same htdemucs model, different runtimes). */
enum class Engine(val id: Int, val label: String, val modelAsset: String, val dirName: String) {
    // Split into 8 parts (htdemucs_parts.txt lists them): the NPU compiles each
    // part separately; the whole graph ran out of memory during NPU compilation.
    NPU(2, "NPU", "htdemucs_parts.txt", "npu"),
    ONNX(1, "ONNX (CPU)", "htdemucs_parts.txt", "onnx"),
    DEMUCS_CPP(0, "demucs.cpp", "ggml-model-htdemucs-4s-f16.bin", "demucscpp");

    /** NPU needs a Qualcomm Snapdragon (Hexagon) chip and an arm64 build. */
    val available: Boolean
        get() = this != NPU || (isSnapdragon() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")

    companion object {
        fun isSnapdragon(): Boolean =
            (Build.VERSION.SDK_INT >= 31 && Build.SOC_MANUFACTURER.equals("QTI", ignoreCase = true)) ||
                Build.HARDWARE.startsWith("qcom", ignoreCase = true)
    }
}

object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun engine(c: Context): Engine =
        runCatching { Engine.valueOf(prefs(c).getString("engine", null) ?: Engine.ONNX.name) }
            .getOrDefault(Engine.ONNX)

    fun setEngine(c: Context, e: Engine) = prefs(c).edit().putString("engine", e.name).apply()

    /** QNN options that passed "測試 NPU" on this phone, or null if none yet. */
    fun npuConfig(c: Context): String? = prefs(c).getString("npuConfig", null)

    fun setNpuConfig(c: Context, cfg: String?) = prefs(c).edit().putString("npuConfig", cfg).apply()

    /** Per-part probe results "<nParts>:<ok parts>", reused by the quick NPU test. */
    fun npuPartResults(c: Context): String? = prefs(c).getString("npuPartResults", null)

    fun setNpuPartResults(c: Context, v: String?) = prefs(c).edit().putString("npuPartResults", v).apply()

    /** Export format: true = MP3 320 kbps, false = WAV. */
    fun exportMp3(c: Context): Boolean = prefs(c).getBoolean("exportMp3", true)

    fun setExportMp3(c: Context, v: Boolean) = prefs(c).edit().putBoolean("exportMp3", v).apply()

    /** RoFormer per-part NPU results "<nParts>:<ok parts>". */
    fun roformerParts(c: Context): String? = prefs(c).getString("roformerParts", null)

    fun setRoformerParts(c: Context, v: String?) = prefs(c).edit().putString("roformerParts", v).apply()
}
