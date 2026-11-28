package com.example.stemdj

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DeckStatus { Empty, Separating, Loading, Ready, Error }

data class DeckUi(
    val title: String = "",
    val key: String? = null,          // song key (cache)
    val uri: Uri? = null,
    val engine: Engine? = null,       // engine that produced the loaded stems
    val sepSeconds: Float? = null,    // separation time, null = loaded from cache
    val engineInfo: String = "",      // ONNX/NPU load report of the separation
    val status: DeckStatus = DeckStatus.Empty,
    val stage: String = "",
    val progress: Float = 0f,
    val error: String? = null,
    val position: Float = 0f,
    val duration: Float = 0f,
    val playing: Boolean = false,
    val peak: Float = 0f,
    val muted: List<Boolean> = List(4) { false },
    val solo: List<Boolean> = List(4) { false },
    val volume: Float = 1f,
    val tempo: Float = 1f,
)

/** State of the "測試 NPU" button (runs every config in NPU_CONFIGS in an isolated process). */
data class NpuTest(
    val running: Boolean = false,
    val progress: String = "",
    val lines: List<String> = emptyList(),  // one summary line per tried config
    val details: String = "",               // full probe reports, for "複製診斷"
    val ok: Boolean? = null,                // null = not run yet
)

data class DjUiState(
    val decks: List<DeckUi> = List(2) { DeckUi() },
    val crossfader: Float = 0.5f,
    val engine: Engine = Engine.ONNX,
    val npuTest: NpuTest = NpuTest(),
)

class DjViewModel(app: Application) : AndroidViewModel(app) {

    private val h = (app as StemDJApp).native
    private val repo = (app as StemDJApp).repo
    private val _state = MutableStateFlow(
        DjUiState(engine = Settings.engine(app).let { if (it.available) it else Engine.ONNX })
    )
    val state: StateFlow<DjUiState> = _state

    init {
        // Poll playback state ~30x/s. Cheap: one JNI call per deck.
        viewModelScope.launch {
            val buf = FloatArray(5)
            var tick = 0
            while (isActive) {
                for (d in 0..1) {
                    NativeBridge.getDeckState(h, d, buf)
                    updateDeck(d) { it.copy(position = buf[0], duration = buf[1], playing = buf[2] > 0.5f, peak = buf[3]) }
                }
                if (++tick % 30 == 0) NativeBridge.collectGarbage(h)
                delay(33)
            }
        }
        // React to separation progress for whatever track each deck is waiting on.
        viewModelScope.launch {
            SeparationStatus.states.collect { states ->
                for (d in 0..1) {
                    val deck = _state.value.decks[d]
                    if (deck.status != DeckStatus.Separating) continue
                    val key = deck.key ?: continue
                    val engine = deck.engine ?: continue
                    when (val s = states[StemRepository.statusKey(key, engine)]) {
                        is SepState.Running -> updateDeck(d) { it.copy(stage = s.stage, progress = s.progress) }
                        is SepState.Done -> {
                            updateDeck(d) { it.copy(engineInfo = s.engineInfo) }
                            loadDeck(d, key, engine, s.seconds)
                        }
                        is SepState.Failed -> updateDeck(d) { it.copy(status = DeckStatus.Error, error = s.message) }
                        null -> {}
                    }
                }
            }
        }
    }

    /**
     * Tries each NPU configuration in the isolated :npuprobe process (a crash
     * there doesn't take the app down) and saves the first one that runs on
     * the NPU. Stops at the first success.
     */
    fun testNpu() {
        if (_state.value.npuTest.running) return
        _state.update { it.copy(npuTest = NpuTest(running = true, progress = "準備模型…")) }
        viewModelScope.launch {
            val app = getApplication<StemDJApp>()
            val lines = mutableListOf<String>()
            val details = StringBuilder()
            var chosen: String? = null
            try {
                withContext(Dispatchers.IO) {  // copy once, before probing
                    repo.ensureModel(Engine.NPU)
                    repo.ensureAsset(NPU_TINY_ASSET)
                }
                // 1) Is the NPU reachable at all? (tiny Conv+Add model, NPU only)
                _state.update { it.copy(npuTest = it.npuTest.copy(progress = "檢查 NPU 能不能用（迷你模型）…")) }
                val tiny = withLiveStatus("檢查 NPU 能不能用（迷你模型）") {
                    NpuProber.probe(app, NPU_TINY, timeoutMs = 3 * 60_000L)
                }
                lines += "迷你模型：" + summarizeProbe(tiny)
                details.append("=== 迷你模型\n").append(tiny).append("\n")
                val tinyOk = tiny.startsWith("RESULT npu=1")
                // 2) The real model with each configuration (only if the NPU works at all).
                for ((i, cfg) in NPU_CONFIGS.withIndex()) {
                    if (!tinyOk) break
                    _state.update { it.copy(npuTest = it.npuTest.copy(lines = lines.toList())) }
                    val report = withLiveStatus("測試設定 ${i + 1}/${NPU_CONFIGS.size}") {
                        NpuProber.probe(app, cfg, timeoutMs = 15 * 60_000L)
                    }
                    lines += "設定 ${i + 1}：" + summarizeProbe(report)
                    details.append("=== 設定 ${i + 1}: $cfg\n").append(report).append("\n")
                    if (report.startsWith("RESULT npu=1")) {
                        chosen = cfg
                        break
                    }
                }
            } catch (e: Exception) {
                lines += "錯誤：${e.message ?: e.javaClass.simpleName}"
            }
            if (chosen != null) Settings.setNpuConfig(app, chosen)
            android.util.Log.i("StemDJ", "NPU test done: ok=${chosen != null} | " + lines.joinToString(" | "))
            _state.update {
                it.copy(npuTest = NpuTest(
                    running = false,
                    progress = if (chosen != null) "✓ 找到可用的 NPU 設定，已儲存" else "✗ 沒有可用的 NPU 設定",
                    lines = lines.toList(), details = details.toString(), ok = chosen != null,
                ))
            }
        }
    }

    /** Runs [block] while showing elapsed time and the probe's current step every 2 s. */
    private suspend fun <T> withLiveStatus(title: String, block: suspend () -> T): T = coroutineScope {
        val app = getApplication<StemDJApp>()
        val start = android.os.SystemClock.elapsedRealtime()
        val ticker = launch {
            while (true) {
                val secs = (android.os.SystemClock.elapsedRealtime() - start) / 1000
                val step = withContext(Dispatchers.IO) { NpuProber.currentStep(app) }
                _state.update {
                    it.copy(npuTest = it.npuTest.copy(
                        progress = "$title… 已 ${secs / 60} 分 ${secs % 60} 秒" + (step?.let { s -> "\n目前：$s" } ?: ""),
                    ))
                }
                delay(2000)
            }
        }
        try {
            block()
        } finally {
            ticker.cancel()
        }
    }

    /** Diagnostics text for "複製診斷", available while the test is still running. */
    fun npuDiagnostics(): String {
        val app = getApplication<StemDJApp>()
        val t = _state.value.npuTest
        val dev = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"
        val sb = StringBuilder("版本：${app.versionLabel}\n裝置：$dev\n")
        if (t.running) sb.append("（測試進行中）\n").append(t.progress).append("\n")
        sb.append(t.lines.joinToString("\n")).append("\n\n").append(t.details)
        if (t.running) {
            sb.append("\n--- probe log (last 40) ---\n").append(NpuProber.probeLogTail(app, 40).joinToString("\n"))
        }
        return sb.toString()
    }

    private fun summarizeProbe(report: String): String {
        val first = report.lineSequence().firstOrNull().orEmpty()
        fun num(key: String) = Regex("$key=([0-9.]+)").find(first)?.groupValues?.get(1)?.toFloatOrNull()
        return when {
            first.startsWith("RESULT crash") -> "當機（NPU 底層中止）"
            first.startsWith("RESULT error") -> "失敗：" + first.removePrefix("RESULT error=").take(80)
            first.startsWith("RESULT npu=0") -> "NPU 沒啟用（改用 CPU）"
            first.startsWith("RESULT npu=1 tiny") -> "✓ NPU 可以執行"
            first.startsWith("RESULT npu=1") -> {
                val infer = num("infer")
                val speed = infer?.let { if (it > 0f) " ≈ %.1f 倍即時".format(10f / it) else "" } ?: ""
                "✓ NPU 可用：編譯 ${num("load")} 秒，10 秒音訊花 $infer 秒$speed"
            }
            else -> first.take(80)
        }
    }

    fun setEngine(e: Engine) {
        if (!e.available) return
        Settings.setEngine(getApplication(), e)
        _state.update { it.copy(engine = e) }
    }

    /** Imports [uri] into [deck], separating with [engine] (default: the selected one). */
    fun importTrack(deck: Int, uri: Uri, engine: Engine = _state.value.engine) {
        if (engine == Engine.NPU && Settings.npuConfig(getApplication()) == null) {
            updateDeck(deck) {
                DeckUi(status = DeckStatus.Error, error = "請先在上方按「測試 NPU」，找到可用的設定後再用 NPU 分軌")
            }
            return
        }
        NativeBridge.setPlaying(h, deck, false)
        updateDeck(deck) { DeckUi(status = DeckStatus.Loading, stage = "讀取檔案", uri = uri, engine = engine) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val key = repo.keyFor(uri)
                val title = repo.displayName(uri)
                updateDeck(deck) { it.copy(title = title, key = key) }
                if (repo.isSeparated(key, engine)) {
                    loadDeck(deck, key, engine, null) // cached: instant
                } else {
                    updateDeck(deck) { it.copy(status = DeckStatus.Separating, stage = "排隊中", progress = 0f) }
                    SeparationService.enqueue(getApplication(), uri, key, title, engine)
                }
            } catch (e: Exception) {
                updateDeck(deck) { it.copy(status = DeckStatus.Error, error = e.message ?: "無法讀取檔案") }
            }
        }
    }

    fun cancelSeparation() = SeparationService.cancelCurrent(getApplication())

    private fun loadDeck(deck: Int, key: String, engine: Engine, sepSeconds: Float?) {
        updateDeck(deck) { it.copy(status = DeckStatus.Loading, stage = "載入 stems", sepSeconds = sepSeconds) }
        viewModelScope.launch(Dispatchers.IO) {
            val paths = repo.stemFiles(key, engine).map { it.path }.toTypedArray()
            val app = getApplication<StemDJApp>()
            CrashReporter.breadcrumb(app, "載入 stems 到 Deck ${'A' + deck}")
            val err = try {
                NativeBridge.loadStems(h, deck, paths)
            } finally {
                CrashReporter.clearBreadcrumb(app)
            }
            val now = _state.value.decks[deck]
            if (now.key != key || now.engine != engine) return@launch // user picked another song meanwhile
            if (err == null) {
                for (s in 0..3) {
                    NativeBridge.setStemMute(h, deck, s, false)
                    NativeBridge.setStemSolo(h, deck, s, false)
                }
                NativeBridge.setRate(h, deck, 1f)
                updateDeck(deck) {
                    it.copy(status = DeckStatus.Ready, muted = List(4) { false }, solo = List(4) { false }, tempo = 1f)
                }
            } else {
                updateDeck(deck) { it.copy(status = DeckStatus.Error, error = err) }
            }
        }
    }

    // ---------------------------------------------------------------- controls

    fun togglePlay(deck: Int) = NativeBridge.setPlaying(h, deck, !_state.value.decks[deck].playing)

    fun seek(deck: Int, fraction: Float) {
        val d = _state.value.decks[deck]
        NativeBridge.seek(h, deck, (fraction * d.duration).toDouble())
    }

    fun toggleMute(deck: Int, stem: Int) {
        val m = !_state.value.decks[deck].muted[stem]
        NativeBridge.setStemMute(h, deck, stem, m)
        updateDeck(deck) { it.copy(muted = it.muted.toMutableList().also { l -> l[stem] = m }) }
    }

    fun toggleSolo(deck: Int, stem: Int) {
        val v = !_state.value.decks[deck].solo[stem]
        NativeBridge.setStemSolo(h, deck, stem, v)
        updateDeck(deck) { it.copy(solo = it.solo.toMutableList().also { l -> l[stem] = v }) }
    }

    fun setVolume(deck: Int, v: Float) {
        NativeBridge.setDeckGain(h, deck, v)
        updateDeck(deck) { it.copy(volume = v) }
    }

    fun setTempo(deck: Int, t: Float) {
        NativeBridge.setRate(h, deck, t)
        updateDeck(deck) { it.copy(tempo = t) }
    }

    fun setCrossfader(x: Float) {
        NativeBridge.setCrossfader(h, x)
        _state.update { it.copy(crossfader = x) }
    }

    private inline fun updateDeck(i: Int, crossinline f: (DeckUi) -> DeckUi) =
        _state.update { s -> s.copy(decks = s.decks.toMutableList().also { it[i] = f(it[i]) }) }
}
