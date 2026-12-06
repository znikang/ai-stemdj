package com.example.stemdj

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DeckStatus { Empty, Separating, Loading, Ready, Error }

/** Number of stems of the loaded track (4 for htdemucs; 6 for Mac-made BS-RoFormer stems later). */
val DeckUi.stems: Int get() = (engine?.stems ?: 4) + if (split) 1 else 0

/** Kind of track [s] (its icon and colour: STEM_LABELS order); guitar 1 and 2 are both guitars. */
fun DeckUi.kind(s: Int): Int = if (split && s > StemRepository.GUITAR) s - 1 else s

/** Name of track [s]. */
fun DeckUi.label(s: Int): String = when {
    split && s == StemRepository.GUITAR -> "吉他1"
    split && s == StemRepository.GUITAR + 1 -> "吉他2"
    else -> STEM_LABELS.getOrElse(kind(s)) { "" }
}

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
    val muted: List<Boolean> = List(7) { false },
    val solo: List<Boolean> = List(7) { false },
    val split: Boolean = false,       // guitar as 吉他1 / 吉他2 (the Mac split it by panning): 7 tracks
    val volume: Float = 1f,
    val tempo: Float = 1f,
    val keylock: Boolean = true,
    val cue: Float = 0f,              // CUE point, seconds
    val loopStart: Float = -1f,       // loop playing now (seconds), -1 = none
    val loopEnd: Float = -1f,
    val loopBeats: Int = 0,           // size chosen in the LOOP row (beats)
    val beats: List<Double> = emptyList(),  // beat grid (seconds), from the drums
    val downbeat: Int = 0,            // first beat that starts a bar
    val trackBpm: Float = 0f,         // average tempo of the song at 1x
    val bpm: Float = 0f,              // tempo heard now
    val sync: Boolean = false,        // SYNC on: follows the other deck
    // Playing the original file (one track) until the stems exist.
    val mixOnly: Boolean = false,
    val sepRunning: Boolean = false,  // separation of this song in progress (mixOnly)
    val stemsReady: Boolean = false,  // separated while the original played: tap to switch
    val lyricsTiming: Boolean = false, // SenseVoice on the phone is timing the lyrics
    val tags: SongTags? = null,       // title/artist used for the lyrics search
    val lyrics: SongLyrics? = null,
    val lyricsStatus: String = "",    // "搜尋歌詞中…", "找不到歌詞", errors; "" when lyrics are shown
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
    val useMac: Boolean = false,          // 曲庫: import with the Mac instead of the phone engine
    val macJobs: List<MacJob> = emptyList(),
)

class DjViewModel(app: Application) : AndroidViewModel(app) {

    private val h = (app as StemDJApp).native
    private val repo = (app as StemDJApp).repo
    private val _state = MutableStateFlow(
        DjUiState(engine = Settings.engine(app).let { if (it.available) it else Engine.ONNX })
    )
    val state: StateFlow<DjUiState> = _state

    private var playbackService = false  // PlaybackService running
    private var lastAnyPlaying = false
    private var idleHiddenSince = 0L     // elapsedRealtime when it went quiet in the background (0 = not)

    init {
        for (d in 0..1) NativeBridge.setKeylock(h, d, _state.value.decks[d].keylock)
        // Poll playback state ~30x/s. Cheap: one JNI call per deck.
        viewModelScope.launch {
            val buf = FloatArray(9)
            var tick = 0
            while (isActive) {
                for (d in 0..1) {
                    NativeBridge.getDeckState(h, d, buf)
                    updateDeck(d) {
                        it.copy(position = buf[0], duration = buf[1], playing = buf[2] > 0.5f, peak = buf[3], bpm = buf[5],
                            loopStart = buf[7], loopEnd = buf[8], loopBeats = if (buf[7] < 0f) 0 else it.loopBeats)
                    }
                    // SYNC moved the speed: move the tempo fader there, so it shows what plays.
                    val dk = _state.value.decks[d]
                    if (tick % 15 == 0 && dk.sync && kotlin.math.abs(buf[6] - 1f) > 0.004f) {
                        val r = (dk.tempo * buf[6]).coerceIn(0.5f, 1.5f)
                        NativeBridge.setRate(h, d, r)
                        updateDeck(d) { it.copy(tempo = r) }
                    }
                }
                // Media player for Android: notification / lock screen controls, and the
                // process kept alive while playing in the background.
                val st = _state.value
                val anyPlaying = st.decks.any { it.playing }
                val onAir = onAirDeck(st)
                if (onAir == null) {
                    if (playbackService) { PlaybackService.stop(getApplication()); playbackService = false }
                } else if (anyPlaying != lastAnyPlaying || tick % 30 == 0) {
                    val dk = st.decks[onAir]
                    if (anyPlaying || playbackService) {
                        PlaybackService.update(getApplication(), PlaybackService.State(
                            title = dk.title.substringBeforeLast('.'),
                            subtitle = "StemDJ · Deck ${if (onAir == 0) "A" else "B"}" +
                                (dk.lyrics?.artistName?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                            durationMs = (dk.duration * 1000).toLong(), positionMs = (dk.position * 1000).toLong(),
                            playing = anyPlaying, speed = dk.tempo))
                        playbackService = true
                    }
                }
                lastAnyPlaying = anyPlaying
                // Paused in the background for 10 s: close the audio output — a low-latency stream
                // wakes the CPU every few ms even with silence. Play from the notification /
                // headset opens it again (on screen it stays open, for an instant cue).
                val hidden = !PlaybackControl.appVisible
                val now = android.os.SystemClock.elapsedRealtime()
                if (hidden && !anyPlaying) {
                    if (idleHiddenSince == 0L) idleHiddenSince = now
                    else if (idleHiddenSince > 0L && now - idleHiddenSince > 10_000) {
                        NativeBridge.stop(h)
                        idleHiddenSince = -1L  // closed; until something plays or the app shows
                    }
                } else {
                    idleHiddenSince = 0L
                }
                if (++tick % 30 == 0) NativeBridge.collectGarbage(h)
                // ~30/s only for the screen; in the background just for the notification and SYNC.
                delay(
                    when {
                        !hidden -> 33L
                        anyPlaying -> 100L
                        else -> 1_000L
                    },
                )
            }
        }
        // React to separation progress for whatever track each deck is waiting on.
        viewModelScope.launch {
            SeparationStatus.states.collect { states ->
                for (d in 0..1) {
                    val deck = _state.value.decks[d]
                    val mixOnly = deck.mixOnly && deck.sepRunning
                    if (deck.status != DeckStatus.Separating && !mixOnly) continue
                    val key = deck.key ?: continue
                    val engine = deck.engine ?: continue
                    when (val s = states[StemRepository.statusKey(key, engine)]) {
                        is SepState.Running -> updateDeck(d) { it.copy(stage = s.stage, progress = s.progress) }
                        is SepState.Done -> {
                            updateDeck(d) { it.copy(engineInfo = s.engineInfo) }
                            if (mixOnly) stemsArrived(d, key, engine, s.seconds) else loadDeck(d, key, engine, s.seconds)
                        }
                        is SepState.Failed ->
                            if (mixOnly) updateDeck(d) {
                                it.copy(sepRunning = false, stage = if (s.message == "已取消") "已停止分軌" else "分軌失敗：${s.message}")
                            }
                            else updateDeck(d) { it.copy(status = DeckStatus.Error, error = s.message) }
                        null -> {}
                    }
                }
            }
        }
    }

    /**
     * NPU test, every step in the isolated :npuprobe process (a crash there
     * doesn't take the app down):
     *  1. tiny model: is the NPU reachable at all?
     *  2. each part of the split model on its own: which parts can the NPU compile?
     *  3. hybrid run (those parts on the NPU, the rest on the CPU) + a CPU-only
     *     run of the same 10 s for comparison.
     * The hybrid plan is saved and used for NPU separation.
     */
    fun testNpu(full: Boolean = false) {
        if (_state.value.npuTest.running) return
        // Test the model of the selected NPU engine (4 or 6 stems).
        val eng = _state.value.engine.let { if (it.isNpu) it else Engine.NPU }
        _state.update { it.copy(npuTest = NpuTest(running = true, progress = "準備模型…")) }
        viewModelScope.launch {
            val app = getApplication<StemDJApp>()
            val lines = mutableListOf<String>()
            val details = StringBuilder()
            var chosen: String? = null
            fun publish() = _state.update {
                it.copy(npuTest = it.npuTest.copy(lines = lines.toList(), details = details.toString()))
            }
            suspend fun step(title: String, label: String, cfg: String, timeoutMs: Long): String {
                val r = withLiveStatus(title) { NpuProber.probe(app, cfg, timeoutMs) }
                lines += "$label：" + summarizeProbe(r)
                details.append("=== $label: $cfg\n").append(r).append("\n")
                publish()
                return r
            }
            try {
                val manifest = withContext(Dispatchers.IO) {
                    repo.ensureAsset(NPU_TINY_ASSET)
                    repo.ensureModel(eng)
                }
                val nParts = withContext(Dispatchers.IO) { manifest.readLines().count { it.startsWith("part ") } }

                val tiny = step("檢查 NPU 能不能用（迷你模型）", "迷你模型", NPU_TINY, 3 * 60_000L)
                if (tiny.startsWith("RESULT npu=1")) {
                    val base = NPU_CONFIGS[0]
                    // Per-part results are slow to get (minutes per part) and only
                    // depend on the model + QNN, so reuse them unless asked not to.
                    // Galaxy Z Fold 8 per-part results from build 32 (15 parts, QNN 2.52), so
                    // the first quick test on that phone skips the 20-minute part scan.
                    if (eng == Engine.NPU && Settings.npuPartResults(app, eng) == null && android.os.Build.MODEL == "SM-F9710" && nParts == 15) {
                        Settings.setNpuPartResults(app, "15:4,5,6,7,8,9,10", eng)
                    }
                    val saved = Settings.npuPartResults(app, eng)?.split(":")
                    val okParts = mutableListOf<Int>()
                    if (!full && saved != null && saved.size == 2 && saved[0].toIntOrNull() == nParts) {
                        val known = saved[1].split(",").mapNotNull { it.toIntOrNull() }
                        lines += "沿用上次逐塊結果：第 ${known.joinToString("、") { "${it + 1}" }} 塊可上 NPU"
                        publish()
                        // Compile + cache each of those parts in its own process: the
                        // hybrid run then only loads cached graphs (compiling several
                        // in one process runs out of memory inside QNN).
                        for (i in known) {
                            val r = step("編譯並快取第 ${i + 1} 塊", "第 ${i + 1} 塊（編譯快取）",
                                "$base;stemdj_only_part=$i", 10 * 60_000L)
                            if (r.startsWith("RESULT npu=1")) okParts += i
                        }
                    } else {
                        for (i in 0 until nParts) {
                            val r = step("逐塊測試：第 ${i + 1}/$nParts 塊", "第 ${i + 1} 塊",
                                "$base;stemdj_only_part=$i", 10 * 60_000L)
                            if (r.startsWith("RESULT npu=1")) okParts += i
                        }
                        Settings.setNpuPartResults(app, "$nParts:${okParts.joinToString(",")}", eng)
                    }
                    if (okParts.isNotEmpty()) {
                        val plan = "$base;stemdj_npu_parts=${okParts.joinToString(",")}"
                        val hybrid = step("混合模式整體測試（最多 ${okParts.size}/$nParts 塊用 NPU）",
                            "混合模式", plan, 15 * 60_000L)
                        step("CPU 對照測試", "CPU 對照", "$base;stemdj_npu_parts=-1", 10 * 60_000L)
                        if (hybrid.startsWith("RESULT npu=1")) {
                            // Drop parts that didn't fit next to the others, so the
                            // saved plan loads (and caches) cleanly next time.
                            val fell = Regex("fell back to CPU:([ 0-9]+)").find(hybrid)?.groupValues?.get(1)
                                ?.trim()?.split(" ")?.mapNotNull { it.toIntOrNull() }.orEmpty()
                            val final = okParts - fell.toSet()
                            if (final.isNotEmpty()) chosen = "$base;stemdj_npu_parts=${final.joinToString(",")}"
                        }
                    }
                }
            } catch (e: Exception) {
                lines += "錯誤：${e.message ?: e.javaClass.simpleName}"
            }
            if (chosen != null) Settings.setNpuConfig(app, chosen, eng)
            android.util.Log.i("StemDJ", "NPU test done: ok=${chosen != null} | " + lines.joinToString(" | "))
            _state.update {
                it.copy(npuTest = NpuTest(
                    running = false,
                    progress = if (chosen != null) "✓ 已儲存 NPU 混合模式設定" else "✗ 沒有可用的 NPU 設定",
                    lines = lines.toList(), details = details.toString(), ok = chosen != null,
                ))
            }
        }
    }

    /**
     * BS-RoFormer SW feasibility test: every part is compiled for the NPU and
     * run once in its own probe process; a few representative parts are also
     * timed on the CPU. Estimates the time per chunk for NPU+CPU vs CPU only.
     */
    fun testRoformer() {
        if (_state.value.npuTest.running) return
        _state.update { it.copy(npuTest = NpuTest(running = true, progress = "準備 RoFormer 模型（第一次要複製約 350 MB）…")) }
        viewModelScope.launch {
            val app = getApplication<StemDJApp>()
            val lines = mutableListOf<String>()
            val details = StringBuilder()
            fun publish() = _state.update {
                it.copy(npuTest = it.npuTest.copy(lines = lines.toList(), details = details.toString()))
            }
            fun num(r: String, key: String) =
                Regex("$key=([0-9.]+)").find(r.lineSequence().first())?.groupValues?.get(1)?.toFloatOrNull()
            suspend fun run(title: String, cfg: String, timeoutMs: Long): String {
                val r = withLiveStatus(title) { NpuProber.probe(app, cfg, timeoutMs) }
                details.append("=== $title: $cfg\n").append(r.take(4000)).append("\n")
                return r
            }
            try {
                val manifest = withContext(Dispatchers.IO) { repo.ensureManifest(ROFORMER_MANIFEST, "RoFormer") }
                val info = withContext(Dispatchers.IO) { manifest.readLines() }
                val nParts = info.count { it.startsWith("part ") }
                val frames = info.firstOrNull { it.startsWith("frames ") }?.substringAfter(' ')?.trim()?.toIntOrNull() ?: 512
                val hop = info.firstOrNull { it.startsWith("stft ") }?.split(" ")?.getOrNull(2)?.toIntOrNull() ?: 512
                val chunkSec = (frames - 1) * hop / 44100f
                val stems = info.firstOrNull { it.startsWith("stems ") }?.split(" ")?.drop(1).orEmpty()
                val depth = nParts - 1 - stems.size
                fun kind(i: Int) = when { i == 0 -> "輸入"; i <= depth -> "層 $i"; else -> "遮罩 ${stems.getOrElse(i - depth - 1) { "?" }}" }
                lines += "RoFormer：$nParts 塊（${depth} 層 transformer、${stems.size} 個遮罩頭），每段 %.1f 秒音訊".format(chunkSec)
                publish()

                val base = NPU_CONFIGS[0] + ";stemdj_model=roformer;stemdj_bench=1"
                // CPU reference: input, one layer, one head (the others are identical in size).
                val cpuBase = "stemdj_model=roformer;stemdj_bench=1;stemdj_cpu=1"
                val cpuTime = FloatArray(nParts) { -1f }
                for ((i, label) in listOf(0 to "輸入", 1 to "一層", depth + 1 to "一個遮罩頭")) {
                    val r = run("CPU 計時：$label", "$cpuBase;stemdj_only_part=$i", 5 * 60_000L)
                    val t = num(r, "run")
                    lines += "CPU $label：" + (t?.let { "%.2f 秒".format(it) } ?: summarizeProbe(r))
                    publish()
                    if (t != null) cpuTime[i] = t
                }
                val cpuLayer = cpuTime[1]
                val cpuHead = cpuTime[depth + 1]
                fun cpuEst(i: Int) = when { i == 0 -> cpuTime[0]; i <= depth -> cpuLayer; else -> cpuHead }
                val cpuTotal = (0 until nParts).sumOf { cpuEst(it).toDouble() }.toFloat()

                var npuTotal = 0f
                var onNpu = 0
                for (i in 0 until nParts) {
                    val r = run("NPU 第 ${i + 1}/$nParts 塊（${kind(i)}）", "$base;stemdj_only_part=$i", 8 * 60_000L)
                    val t = num(r, "run")
                    if (r.startsWith("RESULT npu=1") && t != null) {
                        onNpu++
                        npuTotal += t
                        lines += "NPU 第 ${i + 1} 塊（${kind(i)}）：✓ 編譯 ${num(r, "load")} 秒，執行 %.3f 秒".format(t)
                    } else {
                        npuTotal += maxOf(0f, cpuEst(i))
                        lines += "NPU 第 ${i + 1} 塊（${kind(i)}）：" + summarizeProbe(r) + "（改用 CPU）"
                    }
                    publish()
                }
                val overlap = 1.25f  // chunks overlap ~20 %
                fun rt(t: Float) = if (t > 0f) chunkSec / (t * overlap) else 0f
                lines += "── 估計每段 %.1f 秒音訊：".format(chunkSec)
                lines += "純 CPU：%.1f 秒（≈ %.2f 倍即時）".format(cpuTotal, rt(cpuTotal))
                lines += "NPU $onNpu/$nParts 塊 + 其餘 CPU：%.1f 秒（≈ %.2f 倍即時）".format(npuTotal, rt(npuTotal))
                if (onNpu > 0) {
                    val okParts = (0 until nParts).filter { i -> lines.any { it.startsWith("NPU 第 ${i + 1} 塊") && it.contains("✓") } }
                    Settings.setRoformerParts(app, "$nParts:${okParts.joinToString(",")}")
                }
            } catch (e: Exception) {
                lines += "錯誤：${e.message ?: e.javaClass.simpleName}"
            }
            android.util.Log.i("StemDJ", "RoFormer test done | " + lines.joinToString(" | "))
            _state.update {
                it.copy(npuTest = NpuTest(running = false, progress = "RoFormer 測試完成",
                    lines = lines.toList(), details = details.toString(), ok = it.npuTest.ok))
            }
        }
    }

    fun hasRoformer(): Boolean = repo.hasAsset(ROFORMER_MANIFEST)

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
            first.startsWith("RESULT npu=0") -> {
                val infer = num("infer")
                "CPU 執行：10 秒音訊花 $infer 秒" +
                    (infer?.let { if (it > 0f) "（≈ %.1f 倍即時）".format(10f / it) else "" } ?: "")
            }
            first.startsWith("RESULT npu=1 tiny") -> "✓ NPU 可以執行"
            first.startsWith("RESULT npu=1 part=") -> "✓ NPU 可以編譯（${num("load")} 秒）"
            first.startsWith("RESULT npu=1") -> {
                val parts = Regex("NPU parts: ([0-9]+/[0-9]+)").find(report)?.groupValues?.get(1)
                val infer = num("infer")
                val speed = infer?.let { if (it > 0f) " ≈ %.1f 倍即時".format(10f / it) else "" } ?: ""
                "✓ NPU" + (parts?.let { "（$it 塊）" } ?: "") + "：載入 ${num("load")} 秒，10 秒音訊花 $infer 秒$speed"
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
    fun setUseMac(on: Boolean) = _state.update { it.copy(useMac = on) }

    /** [separate]: split after loading (false = just play the original; null = the setting). */
    fun importTrack(deck: Int, uri: Uri, engineArg: Engine? = null, separate: Boolean? = null) {
        val engine = engineArg ?: if (_state.value.useMac) Engine.MAC else _state.value.engine
        // NPU not set up yet: the song still plays, it just isn't separated automatically.
        val npuMissing = engine.isNpu && Settings.npuConfig(getApplication(), engine) == null
        NativeBridge.setPlaying(h, deck, false)
        updateDeck(deck) { DeckUi(status = DeckStatus.Loading, stage = "讀取檔案", uri = uri, engine = engine) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val key = repo.keyFor(uri)
                val title = repo.displayName(uri)
                runCatching { repo.saveMeta(key, title, uri) }
                // No copy of the picked file: it is read where it is (the permission is kept).
                updateDeck(deck) { it.copy(title = title, key = key) }
                fetchLyrics(deck, key, uri, title)
                if (repo.isSeparated(key, engine)) {
                    loadDeck(deck, key, engine, null) // cached: instant
                } else {
                    // Play the original right away; separate in the background (or on request).
                    loadMix(deck, key, uri)
                    if (npuMissing) {
                        updateDeckIf(deck, key) { it.copy(stage = "NPU 還沒設定：到「設定」按「測試 NPU」，或換 CPU / Mac 再按「分軌」") }
                    } else if (separate ?: Settings.autoSeparate(getApplication())) startSeparation(deck)
                }
            } catch (e: Exception) {
                updateDeck(deck) { it.copy(status = DeckStatus.Error, error = e.message ?: "無法讀取檔案") }
            }
        }
    }

    /**
     * LOOP: [beats] beats from the beat nearest the playhead, on the beat grid.
     * Another size resizes the loop from the same start; the lit size again exits.
     */
    fun loop(deck: Int, beats: Int) {
        val d = _state.value.decks[deck]
        if (d.loopStart >= 0f && d.loopBeats == beats) {
            NativeBridge.clearLoop(h, deck)
            updateDeck(deck) { it.copy(loopBeats = 0, loopStart = -1f, loopEnd = -1f) }
            return
        }
        if (NativeBridge.loopBeats(h, deck, beats.toDouble())) updateDeck(deck) { it.copy(loopBeats = beats) }
        else messages.tryEmit("這首的節拍還沒分析好，等一下再按 LOOP")
    }

    fun exitLoop(deck: Int) {
        NativeBridge.clearLoop(h, deck)
        updateDeck(deck) { it.copy(loopBeats = 0, loopStart = -1f, loopEnd = -1f) }
    }

    /** Stops this deck's separation, whether it is waiting in the queue or running. It keeps playing the original. */
    fun stopSeparation(deck: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val engine = d.engine ?: return
        if (engine.isMac) stopMacJob(key)
        else SeparationService.cancel(getApplication(), key, engine)
        updateDeckIf(deck, key) {
            if (it.mixOnly) it.copy(sepRunning = false, stage = "已停止分軌")
            else DeckUi()  // nothing to play without the stems
        }
    }

    /** Stops every separation on this phone (running + queued) and the Mac jobs started from here. */
    fun stopAllSeparations() {
        SeparationService.cancelAll(getApplication())
        for (k in macRuns.keys.toList()) stopMacJob(k)
        for (d in 0..1) updateDeck(d) {
            when {
                it.mixOnly && it.sepRunning -> it.copy(sepRunning = false, stage = "已停止分軌")
                it.status == DeckStatus.Separating -> DeckUi()
                else -> it
            }
        }
    }

    /** Decodes the original (the kept source.<ext>) and puts it on the deck as one track. */
    private suspend fun loadMix(deck: Int, key: String, uri: Uri) {
        updateDeckIf(deck, key) { it.copy(status = DeckStatus.Loading, stage = "讀取原曲") }
        // Decoded straight into memory from the picked file (no WAV, no copy).
        val wav = try {
            repo.originalPcm(key, uri) { p -> updateDeckIf(deck, key) { it.copy(stage = "讀取原曲 ${(p * 100).toInt()}%") } }
        } catch (e: Throwable) {
            updateDeckIf(deck, key) { it.copy(status = DeckStatus.Error, error = e.message ?: "讀不了原曲") }
            return
        } ?: run {
            updateDeckIf(deck, key) { it.copy(status = DeckStatus.Error, error = "找不到原曲") }
            return
        }
        val err = NativeBridge.loadStemsPcm(h, deck, longArrayOf(wav.handle))
        if (_state.value.decks[deck].key != key || err != null) {
            wav.close()
            if (err != null) updateDeckIf(deck, key) { it.copy(status = DeckStatus.Error, error = err) }
            return
        }
        for (s in 0 until 7) {
            NativeBridge.setStemMute(h, deck, s, false)
            NativeBridge.setStemSolo(h, deck, s, false)
        }
        NativeBridge.setRate(h, deck, 1f)
        NativeBridge.setSync(h, deck, false)
        updateDeckIf(deck, key) {
            it.copy(status = DeckStatus.Ready, mixOnly = true, stemsReady = false, sepRunning = false, stage = "",
                muted = List(7) { false }, solo = List(7) { false }, split = false, tempo = 1f, sync = false,
                beats = emptyList(), trackBpm = 0f, bpm = 0f)
        }
        // Beats from the full mix meanwhile (SYNC works before the stems exist); then it is freed.
        loadBeats(deck, key, _state.value.decks[deck].engine ?: Engine.ONNX, mix = true, wav = wav)
    }

    /** Separates the song on this deck (it keeps playing the original meanwhile). */
    fun startSeparation(deck: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val uri = d.uri ?: return
        // The engine chosen now (the setting may have changed since the import).
        val engine = if (_state.value.useMac) Engine.MAC else _state.value.engine
        if (engine.isNpu && Settings.npuConfig(getApplication(), engine) == null) {
            updateDeck(deck) { it.copy(stage = "NPU 還沒設定：到「設定」按「測試 NPU」，或換 CPU / Mac") }
            return
        }
        if (repo.isSeparated(key, engine)) {  // e.g. separated meanwhile from the library
            updateDeck(deck) { it.copy(engine = engine) }
            stemsArrived(deck, key, engine, null)
            return
        }
        updateDeck(deck) { it.copy(engine = engine) }
        updateDeck(deck) { it.copy(sepRunning = true, stage = "排隊中", progress = 0f) }
        if (engine.isMac) separateOnMac(deck, key, uri, d.title)
        else SeparationService.enqueue(getApplication(), uri, key, d.title, engine)
    }

    /** Stems done while the original was on the deck: switch now if paused, else offer it. */
    private fun stemsArrived(deck: Int, key: String, engine: Engine, seconds: Float?) {
        val d = _state.value.decks[deck]
        if (d.key != key) return
        if (d.playing) updateDeck(deck) { it.copy(sepRunning = false, stemsReady = true, stage = "", sepSeconds = seconds) }
        else loadDeck(deck, key, engine, seconds, resumeAt = d.position, resume = false)
    }

    /** Swap the original for the stems at the same place (tap 「切換到分軌」). */
    fun switchToStems(deck: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val engine = d.engine ?: return
        loadDeck(deck, key, engine, d.sepSeconds, resumeAt = d.position, resume = d.playing)
    }

    // -------------------------------------------------------------------- Mac

    val mac = MacClient(app)
    init { mac.startDiscovery() }

    init {
        // Songs from before compressed storage (WAV stems, mix.wav): AAC, one by one in the background.
        viewModelScope.launch(Dispatchers.IO) {
            repo.cleanCache()
            kotlinx.coroutines.delay(20_000)
            var n = 0
            for (key in repo.keysWithWavs()) {
                val busy = macRuns.containsKey(key) || SeparationStatus.states.value.any { (k, v) ->
                    v is SepState.Running && k.startsWith("$key/")
                }
                if (busy) continue
                runCatching { repo.compress(key) }.onSuccess { n++ }
            }
            if (n > 0) {
                refreshLibrary()
                messages.tryEmit("已把 $n 首歌改存成 AAC（省空間）")
            }
        }
    }

    init {
        // Notification / lock screen / headset play-pause: the deck you hear.
        PlaybackControl.setPlaying = { on ->
            viewModelScope.launch {
                val st = _state.value
                val d = onAirDeck(st) ?: return@launch
                if (on) {
                    NativeBridge.start(h)  // audio may have been closed in the background
                    NativeBridge.setPlaying(h, d, true)
                }
                else for (k in 0..1) if (st.decks[k].playing) NativeBridge.setPlaying(h, k, false)
            }
        }
    }

    override fun onCleared() {
        PlaybackControl.setPlaying = null
        PlaybackService.stop(getApplication())
        mac.stopDiscovery()
        super.onCleared()
    }

    /** Pairs with the code shown on the Mac; returns an error text or null. */
    // ------------------------------------------------------------ Mac library

    private val _macSongs = MutableStateFlow<List<MacSong>>(emptyList())
    val macSongs: StateFlow<List<MacSong>> = _macSongs
    private val _macSongsStatus = MutableStateFlow("")
    val macSongsStatus: StateFlow<String> = _macSongsStatus
    private val _onPhone = MutableStateFlow<Set<String>>(emptySet())
    /** Mac song ids already downloaded to this phone. */
    val onPhone: StateFlow<Set<String>> = _onPhone

    fun refreshMacSongs() {
        viewModelScope.launch(Dispatchers.IO) {
            _onPhone.value = repo.macIds()
            _macSongsStatus.value = "讀取 Mac 曲庫…"
            _macSongsStatus.value = try {
                _macSongs.value = mac.listSongs()
                if (_macSongs.value.isEmpty()) "Mac 的曲庫是空的（把歌拖進 Mac 版 StemDJ）" else ""
            } catch (e: Exception) {
                "讀不到 Mac 曲庫：${e.message ?: "連線失敗"}"
            }
        }
    }

    /** Downloads a song the Mac already separated: 6 stems + lyrics, nothing uploaded. */
    fun downloadFromMac(s: MacSong) {
        val key = "mac-" + s.id
        val title = s.title
        viewModelScope.launch(Dispatchers.IO) {
            try {
                mac.download(s.id, repo.stemDir(key, Engine.MAC)) { stage, p -> setMacJob(MacJob(key, title, stage, p)) }
                runCatching { repo.compress(key) }  // only an older Mac sends WAVs
                repo.saveMeta(key, title, null)
                setMacJob(MacJob(key, title, "已下載到手機曲庫", 1f, done = true))
                _onPhone.value = repo.macIds()
                refreshLibrary()
                pollMacLyrics(key, s.id)
            } catch (e: Exception) {
                setMacJob(MacJob(key, title, "失敗", 0f, error = e.message ?: "下載失敗"))
            }
        }
    }

    /** Stops a song in the Mac's queue (or the one it is separating). */
    fun stopMacSong(s: MacSong) {
        macRuns.remove("mac-" + s.id)?.job?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { mac.cancelJob(s.id) }
            delay(500)
            refreshMacSongs()
        }
    }

    fun requestMacSeparate(s: MacSong) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { mac.requestSeparate(s.id) }
            delay(500)
            refreshMacSongs()
        }
    }

    suspend fun pairMac(m: MacService, code: String): String? = withContext(Dispatchers.IO) {
        try { mac.pair(m, code); null } catch (e: Exception) { e.message ?: "配對失敗" }
    }

    private fun setMacJob(job: MacJob) = _state.update { s ->
        s.copy(macJobs = (s.macJobs.filterNot { it.key == job.key } + job).takeLast(20))
    }

    /** Mac separations started from this phone: song key -> (coroutine, Mac job id once uploaded). */
    private class MacRun(val job: kotlinx.coroutines.Job) { @Volatile var macId: String? = null }
    private val macRuns = java.util.concurrent.ConcurrentHashMap<String, MacRun>()

    private fun stopMacJob(key: String) {
        val run = macRuns.remove(key) ?: return
        run.job.cancel()
        // Tell the Mac too (takes it out of its queue / stops it).
        run.macId?.let { id -> viewModelScope.launch(Dispatchers.IO) { runCatching { mac.cancelJob(id) } } }
    }

    /** Upload -> BS-RoFormer SW on the Mac -> download the 6 stems -> load the deck. */
    private fun separateOnMac(deck: Int, key: String, uri: Uri, title: String) {
        macRuns.remove(key)?.job?.cancel()
        lateinit var run: MacRun
        val job = viewModelScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val t0 = System.nanoTime()
            try {
                val macId = mac.separate(uri, title, repo.stemDir(key, Engine.MAC), onJobId = { run.macId = it }) { stage, p ->
                    ensureActive()  // stopped: abort the upload / wait right here
                    setMacJob(MacJob(key, title, stage, p))
                    updateDeckIf(deck, key) {
                        if (it.mixOnly) it.copy(stage = stage, progress = p)
                        else it.copy(status = DeckStatus.Separating, stage = stage, progress = p)
                    }
                }
                runCatching { repo.compress(key) }  // only an older Mac sends WAVs
                pollMacLyrics(key, macId)
                setMacJob(MacJob(key, title, "完成，已加入曲庫", 1f, done = true))
                val secs = (System.nanoTime() - t0) / 1e9f
                val now = _state.value.decks[deck]
                if (now.key == key) {
                    if (now.mixOnly) stemsArrived(deck, key, Engine.MAC, secs) else loadDeck(deck, key, Engine.MAC, secs)
                }
                refreshLibrary()
            } catch (e: kotlinx.coroutines.CancellationException) {
                setMacJob(MacJob(key, title, "已停止", 0f, error = ""))
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Mac 連線失敗"
                setMacJob(MacJob(key, title, "失敗", 0f, error = msg))
                updateDeckIf(deck, key) {
                    if (it.mixOnly) it.copy(sepRunning = false, stage = "分軌失敗：$msg")
                    else it.copy(status = DeckStatus.Error, error = msg)
                }
            }
        }
        run = MacRun(job)
        macRuns[key] = run
        job.invokeOnCompletion { macRuns.remove(key, run) }
        job.start()
    }

    // ---------------------------------------------------------------- library

    private val _library = MutableStateFlow<List<LibrarySong>>(emptyList())
    val library: StateFlow<List<LibrarySong>> = _library

    fun refreshLibrary() {
        viewModelScope.launch(Dispatchers.IO) { _library.value = repo.listSongs() }
    }

    /** Loads already separated stems of a library song onto a deck. */
    fun loadFromLibrary(deck: Int, song: LibrarySong, engine: Engine) {
        NativeBridge.setPlaying(h, deck, false)
        updateDeck(deck) {
            DeckUi(status = DeckStatus.Loading, stage = "載入 stems", title = song.name, key = song.key, uri = song.uri, engine = engine)
        }
        fetchLyrics(deck, song.key, song.uri ?: Uri.EMPTY, song.name)
        loadDeck(deck, song.key, engine, null)
        // Separated on the Mac but its word-timed lyrics never arrived (Mac was busy or off).
        if (engine.isMac) viewModelScope.launch(Dispatchers.IO) {
            val id = runCatching { java.io.File(repo.stemDir(song.key, Engine.MAC), "mac_id").readText().trim() }.getOrNull()
            if (!id.isNullOrEmpty() && lyricsStore.load(song.key)?.hasWords != true) pollMacLyrics(song.key, id)
        }
    }

    fun deleteSong(song: LibrarySong) {
        for (d in 0..1) if (_state.value.decks[d].key == song.key) {
            NativeBridge.setPlaying(h, d, false)
            updateDeck(d) { DeckUi() }
        }
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteSong(song.key)
            _library.value = repo.listSongs()
        }
    }

    // ----------------------------------------------------------------- lyrics

    private val lyricsStore by lazy { LyricsStore(getApplication()) }

    /** Saved lyrics, else tags -> LRCLIB. Runs alongside separation. */
    private fun fetchLyrics(deck: Int, key: String, uri: Uri, fileName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            lyricsStore.load(key)?.let { l ->
                updateDeckIf(deck, key) { it.copy(lyrics = l, lyricsStatus = "", tags = lyricsStore.loadTags(key)) }
                return@launch
            }
            val tags = lyricsStore.loadTags(key) ?: readSongTags(getApplication(), uri, fileName).also { lyricsStore.saveTags(key, it) }
            updateDeckIf(deck, key) { it.copy(tags = tags, lyrics = null, lyricsStatus = "搜尋歌詞中…") }
            val status = try {
                val hit = LrcLib.find(tags)
                if (hit != null) {
                    val l = hit.toLyrics()
                    lyricsStore.save(key, l)
                    updateDeckIf(deck, key) { it.copy(lyrics = l) }
                    ""
                } else "找不到歌詞（可以手動搜尋）"
            } catch (e: Exception) {
                "歌詞搜尋失敗：${e.message ?: "網路錯誤"}"
            }
            updateDeckIf(deck, key) { it.copy(lyricsStatus = status) }
        }
    }

    /**
     * Waits for the Mac's lyrics (LRCLIB text lined up to the vocals by Whisper,
     * per word) and uses them instead of the phone's line-timed LRCLIB result.
     */
    private fun pollMacLyrics(key: String, id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 20 * 60_000L  // first run downloads Whisper
            while (isActive && System.currentTimeMillis() < deadline) {
                when (val r = mac.lyrics(id)) {
                    is MacClient.MacLyrics.Ready -> { useMacLyrics(key, r.json); return@launch }
                    MacClient.MacLyrics.Pending -> forDecksWith(key) {
                        if (it.lyrics == null) it.copy(lyricsStatus = "Mac 正在用人聲對歌詞時間…") else it
                    }
                    else -> return@launch
                }
                delay(5000)
            }
        }
    }

    private fun useMacLyrics(key: String, json: String) {
        val l = SongLyrics.fromMac(json) ?: return
        val old = lyricsStore.load(key)
        // Aligned = LRCLIB text with this recording's timing: always better. Heard-only
        // text (may have typos) or plain LRCLIB timing only when there was nothing.
        val use = l.source == "Mac 對齊" || old == null || (!old.hasSync && l.hasSync)
        if (!use) {
            forDecksWith(key) { if (it.lyrics == null) it.copy(lyricsStatus = "") else it }
            return
        }
        lyricsStore.save(key, l)
        forDecksWith(key) { it.copy(lyrics = l, lyricsStatus = "") }
    }

    private fun forDecksWith(key: String, f: (DeckUi) -> DeckUi) {
        for (d in 0..1) updateDeckIf(d, key, f)
    }

    // ---------------------------------------------- lyrics timed on the phone

    // SenseVoice in its own process: leaving the screen ends it (SenseVoiceProcess.kill), the decks play on.
    private val phoneLyrics by lazy { PhoneLyrics(getApplication(), SenseVoice.asr(getApplication())) }

    /** Word timing from this recording: SenseVoice on the vocals stem, or the original. */
    fun timeLyrics(deck: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        if (d.lyricsTiming) return
        // Listening keeps the CPU busy: only while the app is on screen.
        if (!PlaybackControl.appVisible) {
            pausedLyrics += key
            forDecksWith(key) { it.copy(lyricsStatus = LYRICS_PAUSED) }
            return
        }
        val engine = d.engine
        val vocals = if (!d.mixOnly && engine != null) repo.stemFiles(key, engine).getOrNull(3)?.takeIf { it.exists() } else null
        if (vocals == null && repo.sourceFile(key) == null && d.uri == null &&
            !java.io.File(repo.songDir(key), "mix.wav").exists()) return
        val current = d.lyrics
        val tags = d.tags ?: SongTags(d.title.substringBeforeLast('.'), "", "", d.duration.toDouble())
        forDecksWith(key) { it.copy(lyricsTiming = true, lyricsStatus = "手機對歌詞時間中…") }
        listenKeys += key  // before the work starts: leaving the screen from now on stops it
        viewModelScope.launch(Dispatchers.IO) {
            var wav: StemRepository.Wav? = null
            val result = try {
                // The vocals (or the original) decoded into memory, then a small 16 kHz mono WAV
                // of them for the recognizer (deleted after).
                val pcm = if (vocals != null) AudioDecoder.decodeToPcm(getApplication(), vocals) else repo.originalPcm(key, d.uri)
                val w = pcm?.use { repo.lyricsWav(it) } ?: error("找不到人聲")
                wav = w
                phoneLyrics.make(w.file, current, tags) { s -> forDecksWith(key) { it.copy(lyricsStatus = s) } }
            } catch (e: Exception) {
                if (key !in pausedLyrics) forDecksWith(key) { it.copy(lyricsStatus = "對時間失敗：${e.message ?: "錯誤"}") }
                null
            } finally {
                listenKeys -= key
                wav?.done()
                phoneLyrics.release()
            }
            if (result != null) pausedLyrics -= key  // finished before the stop reached it
            if (key in pausedLyrics) {  // stopped: the app left the screen; again when it is back
                forDecksWith(key) { it.copy(lyricsTiming = false, lyricsStatus = LYRICS_PAUSED) }
                return@launch
            }
            if (result != null) {
                lyricsStore.save(key, result)
                forDecksWith(key) { it.copy(lyrics = result, lyricsStatus = "", lyricsTiming = false) }
            } else {
                forDecksWith(key) {
                    it.copy(lyricsTiming = false, lyricsStatus = if (it.lyricsStatus.startsWith("對時間失敗")) it.lyricsStatus
                        else if (current != null) "" else "找不到歌詞，人聲也聽不出字")
                }
            }
        }
    }

    private val LYRICS_PAUSED = "回到 App 時再對歌詞時間"

    /** Songs whose lyrics timing waits for the app to be on screen again. */
    private val pausedLyrics = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Songs being timed now. */
    private val listenKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private var stopAway: kotlinx.coroutines.Job? = null

    /**
     * The screen's onStop: a running transcription gets two more minutes (a short look at another
     * app must not restart it), then it is stopped (not run on in the background).
     */
    fun onAppHidden() {
        if (listenKeys.isEmpty()) return
        stopAway?.cancel()
        stopAway = viewModelScope.launch {
            kotlinx.coroutines.delay(120_000)
            if (PlaybackControl.appVisible || listenKeys.isEmpty()) return@launch
            pausedLyrics += listenKeys
            SenseVoiceProcess.kill(getApplication())
        }
    }

    /** The screen's onStart: the stop is off; timing set aside while away starts again. */
    fun onAppShown() {
        stopAway?.cancel()
        stopAway = null
        if (pausedLyrics.isEmpty()) return
        val keys = pausedLyrics.toSet()
        pausedLyrics.clear()
        for (k in keys) {
            val deck = _state.value.decks.indexOfFirst { it.key == k }
            if (deck >= 0) timeLyrics(deck) else forDecksWith(k) { it.copy(lyricsStatus = "") }
        }
    }

    /** Manual search from the lyrics dialog. */
    suspend fun searchLyrics(title: String, artist: String, durationSec: Double): List<LrcLib.Hit> =
        withContext(Dispatchers.IO) {
            val hits = LrcLib.search(title, artist).ifEmpty { if (artist.isNotBlank()) LrcLib.search("$artist $title") else emptyList() }
            LrcLib.rank(hits, durationSec)
        }

    /** "I only know a line": Genius finds the song, LRCLIB has the lyrics. */
    suspend fun searchLyricsByLine(line: String, durationSec: Double): List<LrcLib.Hit> =
        withContext(Dispatchers.IO) {
            val songs = GeniusLookup.songsWithLine(line).take(5)
            val hits = songs.flatMap { (t, a) -> runCatching { LrcLib.search(t, a) }.getOrDefault(emptyList()) }
            LrcLib.rank(hits.distinctBy { it.id }, durationSec)
        }

    fun pickLyrics(deck: Int, hit: LrcLib.Hit, title: String, artist: String) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val l = hit.toLyrics()
        val tags = (d.tags ?: SongTags("", "", "", d.duration.toDouble())).copy(title = title, artist = artist)
        viewModelScope.launch(Dispatchers.IO) {
            lyricsStore.save(key, l)
            lyricsStore.saveTags(key, tags)
        }
        updateDeck(deck) { it.copy(lyrics = l, lyricsStatus = "", tags = tags) }
    }

    fun clearLyrics(deck: Int) {
        val key = _state.value.decks[deck].key ?: return
        viewModelScope.launch(Dispatchers.IO) { lyricsStore.clear(key) }
        updateDeck(deck) { it.copy(lyrics = null, lyricsStatus = "已移除歌詞") }
    }

    /** + = lyrics appear later. Saved with the song. */
    fun shiftLyrics(deck: Int, deltaMs: Long) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val l = d.lyrics?.let { it.copy(offsetMs = it.offsetMs + deltaMs) } ?: return
        viewModelScope.launch(Dispatchers.IO) { lyricsStore.save(key, l) }
        updateDeck(deck) { it.copy(lyrics = l) }
    }

    /** "This line starts now": pins line [index] to the current position. */
    fun anchorLyric(deck: Int, index: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val l = d.lyrics?.takeIf { it.hasSync && index in it.synced.indices }?.withAnchor(index, (d.position * 1000).toLong()) ?: return
        viewModelScope.launch(Dispatchers.IO) { lyricsStore.save(key, l) }
        updateDeck(deck) { it.copy(lyrics = l) }
    }

    fun clearLyricAnchors(deck: Int) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val l = d.lyrics?.copy(anchors = emptyList()) ?: return
        viewModelScope.launch(Dispatchers.IO) { lyricsStore.save(key, l) }
        updateDeck(deck) { it.copy(lyrics = l) }
    }

    private fun updateDeckIf(deck: Int, key: String, f: (DeckUi) -> DeckUi) {
        updateDeck(deck) { if (it.key == key) f(it) else it }
    }

    /**
     * Beat grid from the drums stem (beats.json next to the stems), or of the
     * original ([mix]: beats_mix.json). Worked out from [wav] (in memory) when not
     * cached; [wav] is freed afterwards.
     */
    private fun loadBeats(deck: Int, key: String, engine: Engine, mix: Boolean, wav: Pcm?) {
        viewModelScope.launch(Dispatchers.IO) {
            val cache = if (mix) java.io.File(repo.songDir(key), "beats_mix.json") else java.io.File(repo.stemDir(key, engine), "beats.json")
            var downbeat = 0
            var bpm = 0f
            var beats: DoubleArray? = null
            try {
                runCatching {
                    val o = org.json.JSONObject(cache.readText())
                    val a = o.getJSONArray("beats")
                    beats = DoubleArray(a.length()) { a.getDouble(it) }
                    downbeat = o.optInt("downbeat")
                    bpm = o.optDouble("bpm").toFloat()
                }
                if (beats == null) {
                    val drums = wav ?: return@launch
                    val r = NativeBridge.analyzeBeatsPcm(drums.handle) ?: return@launch
                    downbeat = r[0].toInt()
                    bpm = r[1].toFloat()
                    beats = r.copyOfRange(2, r.size)
                    runCatching {
                        cache.writeText(org.json.JSONObject().put("downbeat", downbeat).put("bpm", bpm.toDouble())
                            .put("beats", org.json.JSONArray(beats!!.map { Math.round(it * 10000) / 10000.0 })).toString())
                    }
                }
            } finally {
                wav?.close()
            }
            val b = beats ?: return@launch
            val now = _state.value.decks[deck]
            if (now.key != key || now.engine != engine || now.mixOnly != mix) return@launch
            NativeBridge.setBeatGrid(h, deck, b, downbeat)
            updateDeck(deck) { it.copy(beats = b.toList(), downbeat = downbeat, trackBpm = bpm) }
        }
    }

    /** SYNC on / off. Only one deck follows: turning it on here turns it off on the other. */
    fun setSync(deck: Int, on: Boolean) {
        if (on) {
            val other = 1 - deck
            NativeBridge.setSync(h, other, false)
            updateDeck(other) { it.copy(sync = false) }
        }
        NativeBridge.setSync(h, deck, on)
        updateDeck(deck) { it.copy(sync = on) }
    }

    /**
     * Loads the stems. resumeAt: replacing the original on the same deck: carry on
     * at that place, with the same tempo, playing again if `resume`.
     */
    private fun loadDeck(deck: Int, key: String, engine: Engine, sepSeconds: Float?,
                         resumeAt: Float? = null, resume: Boolean = false) {
        val keepTempo = if (resumeAt != null) _state.value.decks[deck].tempo else 1f
        // Switching the original for the stems mid-loop: keep looping.
        val keepLoop = _state.value.decks[deck].takeIf { resumeAt != null && it.loopStart >= 0f }
        val t0 = android.os.SystemClock.elapsedRealtime()
        if (resumeAt == null) updateDeck(deck) { it.copy(status = DeckStatus.Loading, stage = "載入 stems", sepSeconds = sepSeconds) }
        else updateDeck(deck) { it.copy(stage = "切換到分軌…", sepSeconds = sepSeconds) }
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<StemDJApp>()
            // Stems are kept as AAC: decoded straight into memory (all at once) for the load.
            val files = repo.trackFiles(key, engine)
            val split = files.size > engine.stems
            val wavs = try {
                repo.asPcms(files)
            } catch (e: Throwable) {
                updateDeck(deck) { it.copy(status = DeckStatus.Error, error = e.message ?: "解碼分軌失敗") }
                return@launch
            }
            CrashReporter.breadcrumb(app, "載入 stems 到 Deck ${'A' + deck}")
            val err = try {
                NativeBridge.loadStemsPcm(h, deck, wavs.map { it.handle }.toLongArray())
            } finally {
                CrashReporter.clearBreadcrumb(app)
                wavs.drop(1).forEach { it.close() }  // the drums wait for the beat grid
            }
            val drums = wavs.first()
            val now = _state.value.decks[deck]
            if (now.key != key || now.engine != engine) { drums.close(); return@launch } // user picked another song meanwhile
            if (err == null) {
                for (s in 0 until 7) {
                    NativeBridge.setStemMute(h, deck, s, false)
                    NativeBridge.setStemSolo(h, deck, s, false)
                }
                NativeBridge.setRate(h, deck, keepTempo)
                NativeBridge.setSync(h, deck, false)
                if (resumeAt != null) {
                    // Where the original would be by now (the load took a moment).
                    val elapsed = if (resume) (android.os.SystemClock.elapsedRealtime() - t0) / 1000f * keepTempo else 0f
                    NativeBridge.seek(h, deck, (resumeAt + elapsed).toDouble())
                    keepLoop?.let { NativeBridge.setLoop(h, deck, it.loopStart.toDouble(), it.loopEnd.toDouble()) }
                    if (resume) NativeBridge.setPlaying(h, deck, true)
                }
                updateDeck(deck) {
                    it.copy(status = DeckStatus.Ready, muted = List(7) { false }, solo = List(7) { false }, split = split, tempo = keepTempo,
                        sync = false, beats = emptyList(), trackBpm = 0f, bpm = 0f,
                        mixOnly = false, stemsReady = false, sepRunning = false, stage = "")
                }
                loadBeats(deck, key, engine, mix = false, wav = drums)
                // Fresh separation on the phone: time the lyrics to the vocals.
                val now2 = _state.value.decks[deck]
                if (sepSeconds != null && !engine.isMac && Settings.autoLyrics(getApplication()) &&
                    now2.lyrics?.hasWords != true) timeLyrics(deck)
            } else {
                drums.close()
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

    // ------------------------------------------------------------ jog wheel

    /** Hand lands on the platter: the record stops under it until it moves. */
    fun scratchStart(deck: Int) {
        NativeBridge.setScratchVelocity(h, deck, 0f)
        NativeBridge.setScratch(h, deck, true)
    }

    fun scratchVelocity(deck: Int, v: Float) = NativeBridge.setScratchVelocity(h, deck, v)

    fun scratchEnd(deck: Int) = NativeBridge.setScratch(h, deck, false)

    fun bend(deck: Int, b: Float) = NativeBridge.setBend(h, deck, b)

    /** CDJ-style CUE: paused -> set the cue here; playing -> jump back to the cue and pause. */
    fun cue(deck: Int) {
        val d = _state.value.decks[deck]
        if (d.playing) {
            NativeBridge.setPlaying(h, deck, false)
            NativeBridge.seek(h, deck, d.cue.toDouble())
        } else {
            updateDeck(deck) { it.copy(cue = it.position) }
        }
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

    // ----------------------------------------------------------------- export

    /** One-shot messages for a Toast (export results). */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private val _exporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = _exporting

    /** `which` = stem indices to save as separate files; `mix` = save what is audible now as one file. */
    fun export(deck: Int, which: List<Int>, mix: Boolean = false) {
        val d = _state.value.decks[deck]
        val key = d.key ?: return
        val engine = d.engine ?: return
        if (_exporting.value) return
        _exporting.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<StemDJApp>()
            var wavs: List<StemRepository.Wav> = emptyList()
            val msg = try {
                wavs = repo.asWavs(repo.trackFiles(key, engine))  // the exporter reads WAVs
                val files = wavs.map { it.file }
                val labels = files.indices.map { d.label(it) }
                val format = Settings.exportFormat(app)
                val where = if (mix) StemExporter.exportMix(app, files, d.title, d.muted, d.solo, format, labels)
                            else StemExporter.exportStems(app, files, d.title, which, format, labels)
                "已存到 $where"
            } catch (e: Exception) {
                "匯出失敗：${e.message ?: e.javaClass.simpleName}"
            } finally {
                wavs.forEach { it.done() }
                _exporting.value = false
            }
            messages.tryEmit(msg)
        }
    }

    fun setVolume(deck: Int, v: Float) {
        NativeBridge.setDeckGain(h, deck, v)
        updateDeck(deck) { it.copy(volume = v) }
    }

    fun setKeylock(deck: Int, on: Boolean) {
        NativeBridge.setKeylock(h, deck, on)
        updateDeck(deck) { it.copy(keylock = on) }
    }

    /** Tempo fader / reset / range: the hand takes over, SYNC goes off. */
    fun setTempo(deck: Int, t: Float) {
        if (_state.value.decks[deck].sync) {
            NativeBridge.setSync(h, deck, false)
            updateDeck(deck) { it.copy(sync = false) }
        }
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
