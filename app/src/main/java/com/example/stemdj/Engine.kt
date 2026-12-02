package com.example.stemdj

import android.content.Context
import android.os.Build

/**
 * Separation engine on the phone: htdemucs (4 stems) on one of three runtimes.
 * 6 stems (BS-RoFormer SW) are made on the Mac; htdemucs_6s was dropped
 * (too much leaks / goes missing).
 * [id] is the native runtime (0 demucs.cpp, 1 ONNX CPU, 2 ONNX + NPU).
 * Split models (*_parts.txt): the NPU compiles each part separately; whole
 * graphs ran out of memory during NPU compilation.
 */
enum class Engine(val id: Int, val label: String, val modelAsset: String, val dirName: String, val stems: Int = 4) {
    NPU(2, "NPU", "htdemucs_parts.txt", "npu"),
    ONNX(1, "ONNX (CPU)", "htdemucs_parts.txt", "onnx"),
    DEMUCS_CPP(0, "demucs.cpp", "ggml-model-htdemucs-4s-f16.bin", "demucscpp"),
    // Separated on the paired Mac (BS-RoFormer SW, 6 stems), see MacClient.
    MAC(3, "Mac RoFormer", "", "mac", 6),
    ;

    val isMac: Boolean get() = id == 3

    val isNpu: Boolean get() = id == 2

    /** Short runtime name for the selector. */
    val runtimeLabel: String get() = when (id) { 2 -> "NPU"; 1 -> "ONNX (CPU)"; else -> "demucs.cpp" }

    /** NPU needs a Qualcomm Snapdragon (Hexagon) chip and an arm64 build. */
    val available: Boolean
        get() = !isNpu || (isSnapdragon() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")

    /** Same model, other runtime / same runtime, other model (null if that combination doesn't exist). */
    fun withRuntime(runtime: Int): Engine? = of(runtime, stems)
    fun withStems(n: Int): Engine? = of(id, n)

    companion object {
        fun of(runtime: Int, stems: Int): Engine? = entries.firstOrNull { it.id == runtime && it.stems == stems }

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

    // NPU results are per model (4-stem keys kept from older builds).
    private fun npuKey(base: String, e: Engine) = if (e.stems == 6) "${base}6" else base

    /** QNN options that passed "測試 NPU" on this phone for [e]'s model, or null if none yet. */
    fun npuConfig(c: Context, e: Engine = Engine.NPU): String? = prefs(c).getString(npuKey("npuConfig", e), null)

    fun setNpuConfig(c: Context, cfg: String?, e: Engine = Engine.NPU) =
        prefs(c).edit().putString(npuKey("npuConfig", e), cfg).apply()

    /** Per-part probe results "<nParts>:<ok parts>", reused by the quick NPU test. */
    fun npuPartResults(c: Context, e: Engine = Engine.NPU): String? =
        prefs(c).getString(npuKey("npuPartResults", e), null)

    fun setNpuPartResults(c: Context, v: String?, e: Engine = Engine.NPU) =
        prefs(c).edit().putString(npuKey("npuPartResults", e), v).apply()

    /** 匯出格式 (default AAC, as the songs are kept). Older builds stored just "MP3 or WAV". */
    fun exportFormat(c: Context): ExportFormat {
        val p = prefs(c)
        p.getString("exportFormat", null)?.let { name -> ExportFormat.entries.firstOrNull { it.name == name }?.let { return it } }
        return if (p.contains("exportMp3") && !p.getBoolean("exportMp3", true)) ExportFormat.WAV else ExportFormat.AAC
    }
    fun setExportFormat(c: Context, f: ExportFormat) = prefs(c).edit().putString("exportFormat", f.name).apply()

    /** After separating on the phone, time the lyrics to the vocals (SenseVoice). */
    fun autoLyrics(c: Context): Boolean = prefs(c).getBoolean("autoLyrics", true)

    fun setAutoLyrics(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoLyrics", v).apply()

    /** Start separating as soon as a song is imported (it plays as-is meanwhile). */
    fun autoSeparate(c: Context): Boolean = prefs(c).getBoolean("autoSeparate", true)

    fun setAutoSeparate(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoSeparate", v).apply()

    /** RoFormer per-part NPU results "<nParts>:<ok parts>". */
    fun roformerParts(c: Context): String? = prefs(c).getString("roformerParts", null)

    fun setRoformerParts(c: Context, v: String?) = prefs(c).edit().putString("roformerParts", v).apply()
}
