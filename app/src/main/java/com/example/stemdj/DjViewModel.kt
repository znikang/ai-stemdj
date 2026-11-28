package com.example.stemdj

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

/** Result of the "測試 NPU" button. */
data class NpuTest(val running: Boolean = false, val result: String? = null)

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

    /** Loads the model with the NPU engine (no song needed) and reports whether the NPU is used. */
    fun testNpu() {
        if (_state.value.npuTest.running) return
        _state.update { it.copy(npuTest = NpuTest(running = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<StemDJApp>()
            CrashReporter.breadcrumb(app, "測試 NPU")
            val result = try {
                val model = repo.ensureModel(Engine.NPU)
                NativeBridge.loadModel(h, Engine.NPU.id, model.path)?.let { "CPU\n載入失敗：$it" }
                    ?: NativeBridge.engineInfo(h)
            } catch (e: Exception) {
                "CPU\n錯誤：${e.message ?: e.javaClass.simpleName}"
            } finally {
                CrashReporter.clearBreadcrumb(app)
            }
            _state.update { it.copy(npuTest = NpuTest(running = false, result = result)) }
        }
    }

    fun setEngine(e: Engine) {
        if (!e.available) return
        Settings.setEngine(getApplication(), e)
        _state.update { it.copy(engine = e) }
    }

    /** Imports [uri] into [deck], separating with [engine] (default: the selected one). */
    fun importTrack(deck: Int, uri: Uri, engine: Engine = _state.value.engine) {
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
