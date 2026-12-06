package com.example.stemdj

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val native get() = (application as StemDJApp).native
    private val vm: DjViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 返回 on the decks: go to the background like 主畫面 does, instead of closing the
        // screen while the audio (which lives in the app, not the screen) keeps playing.
        // Registered before the UI, so dialogs / sheets still close first on 返回.
        onBackPressedDispatcher.addCallback(this) { moveTaskToBack(true) }
        val crashReport = CrashReporter.pendingReport(this)?.let { report ->
            // Don't keep crashing: if the NPU was in use, fall back to the CPU engine.
            val e = Settings.engine(this)
            if (report.contains("NPU") && e.isNpu) {
                Settings.setEngine(this, e.withRuntime(1) ?: Engine.ONNX)
                report + "\n（上次當機時正在用 NPU，已自動切回 ONNX (CPU)）"
            } else report
        }
        setContent {
            MaterialTheme(colorScheme = StemDjColors) {
                DjScreen(vm)
                var report by remember { mutableStateOf(crashReport) }
                report?.let { text -> CrashDialog(text) { report = null } }
            }
        }
        handleDebugImport(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugImport(intent)
    }

    /**
     * Debug builds only: `adb shell am start -n com.example.stemdj/.MainActivity --es debug_import song.mp3 [--es debug_engine ONNX]`
     * imports files/song.mp3 into Deck A. Used by the automated emulator test.
     */
    private fun handleDebugImport(intent: Intent?) {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (intent?.getBooleanExtra("debug_npu_test", false) == true) {
            vm.testNpu()  // --ez debug_npu_test true
            return
        }
        val name = intent?.getStringExtra("debug_import") ?: return
        // optional: --es debug_engine ONNX|DEMUCS_CPP
        val engine = intent?.getStringExtra("debug_engine")
            ?.let { runCatching { Engine.valueOf(it) }.getOrNull() } ?: vm.state.value.engine
        // CI: exercise the in-process NPU -> CPU fallback without running the probe first.
        if (engine.isNpu && Settings.npuConfig(this, engine) == null) Settings.setNpuConfig(this, NPU_CONFIGS[0], engine)
        vm.importTrack(0, Uri.fromFile(File(filesDir, name)), engine)
    }

    // Audio keeps running in the background while a deck plays (PlaybackService
    // keeps the process alive); it is only closed here when nothing plays.
    override fun onStart() {
        super.onStart()
        PlaybackControl.appVisible = true
        NativeBridge.start(native)
        vm.onAppShown()
    }

    override fun onStop() {
        PlaybackControl.appVisible = false
        vm.onAppHidden()
        if (vm.state.value.decks.none { it.playing }) NativeBridge.stop(native)
        super.onStop()
    }
}

internal val STEM_LABELS = listOf("鼓", "貝斯", "其他", "人聲", "吉他", "鋼琴")
internal val STEM_COLORS = listOf(
    Color(0xFFE5484D), Color(0xFF3E63DD), Color(0xFF30A46C), Color(0xFFF5A524), Color(0xFF8E4EC6), Color(0xFF12A594),
)

/** Colour of track [s]: its kind's, guitar 2 a lighter shade of guitar 1. */
internal fun DeckUi.color(s: Int): Color {
    val c = STEM_COLORS[kind(s)]
    return if (split && s == StemRepository.GUITAR + 1) androidx.compose.ui.graphics.lerp(c, Color.White, 0.35f) else c
}

/** Pads per row: 4 stems in one row, 6 or 7 stems in rows of 3. */
internal fun padRows(n: Int) = (0 until n).chunked(if (n > 4) 3 else 4)

@Composable
private fun CrashDialog(text: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("上次 app 意外結束") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("請按「複製」，把內容貼給開發者：", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(text)) }) { Text("複製") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
    )
}

@Composable
fun DjScreen(vm: DjViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    // What the deck's 匯入 menu chose for the file being picked (null = the setting).
    val pickSeparate = remember { arrayOfNulls<Boolean>(2) }
    val pickers = (0..1).map { deck ->
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                // Keep read access so the service can decode after the picker closes.
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                vm.importTrack(deck, uri, separate = pickSeparate[deck])
            }
        }
    }

    LaunchedEffect(Unit) {
        vm.messages.collect { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
    }

    // Screen stays on while a deck plays (no dimming / locking mid-set).
    val view = androidx.compose.ui.platform.LocalView.current
    val anyPlaying = state.decks.any { it.playing }
    androidx.compose.runtime.DisposableEffect(anyPlaying) {
        view.keepScreenOn = anyPlaying
        onDispose { view.keepScreenOn = false }
    }

    // Unfolded Fold (inner screen is ~square, either way up): two-handed DJ layout.
    val conf = androidx.compose.ui.platform.LocalConfiguration.current
    val wide = conf.screenWidthDp >= 600
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }
    val importTo: (Int) -> Unit = { deck -> pickSeparate[deck] = null; pickers[deck].launch(arrayOf("audio/*")) }
    val importWith: (Int, Boolean) -> Unit = { deck, sep -> pickSeparate[deck] = sep; pickers[deck].launch(arrayOf("audio/*")) }

    Scaffold(
        bottomBar = {
            if (!wide) Column {
                if (tab != 0) MiniPlayer(state, vm, onOpen = { tab = 0 })
                TabBar(tab, { tab = it }, compact = false)
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (wide) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TabBar(tab, { tab = it }, compact = true)
                    Spacer(Modifier.width(16.dp))
                    if (tab == 0) {
                        // Lyrics of the deck the audience hears (saves a row in each deck).
                        val onAir = onAirDeck(state)
                        if (onAir != null) {
                            Text(if (onAir == 0) "A" else "B", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                color = DECK_ACCENT[onAir], modifier = Modifier.padding(end = 8.dp))
                            Box(Modifier.weight(1f)) { LyricsBar(onAir, state.decks[onAir], vm) }
                        } else Spacer(Modifier.weight(1f))
                    } else {
                        Spacer(Modifier.weight(1f))
                        Text(
                            "StemDJ · ${(context.applicationContext as StemDJApp).versionLabel}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> if (wide) DjLandscape(state, vm, importWith) else DjPortrait(state, vm, importWith)
                    1 -> LibraryTab(vm, importTo, onLoaded = { tab = 0 })
                    2 -> MacTab(state, vm)
                    else -> SettingsTab(state, vm)
                }
            }
            // Unfolded: the bar sits under the page (the tabs are at the top).
            if (wide && tab != 0) MiniPlayer(state, vm, onOpen = { tab = 0 })
        }
    }
}

/**
 * Graphite dark theme. The Material default is lavender, which clashed with the
 * deck colours (blue / green) and the six stem colours: here the chrome stays
 * neutral (white / grey) and colour only means a deck or a stem.
 */
internal val StemDjColors = darkColorScheme(
    primary = Color(0xFFE9EBEE), onPrimary = Color(0xFF0F1115),
    primaryContainer = Color(0xFF2B3038), onPrimaryContainer = Color(0xFFE9EBEE),
    secondary = Color(0xFFB9BEC6), onSecondary = Color(0xFF0F1115),
    secondaryContainer = Color(0xFF2B3038), onSecondaryContainer = Color(0xFFE9EBEE),
    tertiary = Color(0xFFF5A524), onTertiary = Color(0xFF0F1115),
    background = Color(0xFF0B0D10), onBackground = Color(0xFFE9EBEE),
    surface = Color(0xFF0B0D10), onSurface = Color(0xFFE9EBEE),
    surfaceVariant = Color(0xFF1E2228), onSurfaceVariant = Color(0xFF9AA1AB),
    surfaceContainerLowest = Color(0xFF08090B), surfaceContainerLow = Color(0xFF121418),
    surfaceContainer = Color(0xFF15181C), surfaceContainerHigh = Color(0xFF181B20),
    surfaceContainerHighest = Color(0xFF1A1D22),
    surfaceTint = Color(0xFF0B0D10),
    outline = Color(0xFF3A404A), outlineVariant = Color(0xFF2A2F37),
)

/**
 * The deck you hear: the playing one, or, when both play, the one the
 * crossfader leans to. Falls back to any loaded deck.
 */
internal fun onAirDeck(state: DjUiState): Int? {
    val ready = state.decks.indices.filter { state.decks[it].status == DeckStatus.Ready }
    val playing = ready.filter { state.decks[it].playing }
    return when {
        playing.size == 1 -> playing[0]
        playing.size == 2 -> if (state.crossfader <= 0.5f) 0 else 1
        else -> ready.firstOrNull()
    }
}

/**
 * "Now playing" bar on the other tabs, like a music player: each loaded deck's
 * title, progress and play / pause. Tap it to go back to the decks.
 */
@Composable
internal fun MiniPlayer(state: DjUiState, vm: DjViewModel, onOpen: () -> Unit) {
    val ready = (0..1).filter { state.decks[it].status == DeckStatus.Ready }
    if (ready.isEmpty()) return
    androidx.compose.material3.Surface(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clickable(onClick = onOpen),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        tonalElevation = 6.dp,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            for (d in ready) {
                val s = state.decks[d]
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (d == 0) "A" else "B", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = DECK_ACCENT[d])
                    Column(Modifier.weight(1f)) {
                        Text(s.title.substringBeforeLast('.'), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                        LinearProgressIndicator(
                            progress = { if (s.duration > 0) (s.position / s.duration).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth().height(3.dp), color = DECK_ACCENT[d],
                        )
                    }
                    Text("-" + fmt((s.duration - s.position).coerceAtLeast(0f)), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    androidx.compose.material3.FilledTonalIconButton(onClick = { vm.togglePlay(d) }, modifier = Modifier.size(44.dp)) {
                        Text(if (s.playing) "❚❚" else "▶", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

/** Folded phone: the two decks stacked, crossfader below. */
@Composable
private fun DjPortrait(state: DjUiState, vm: DjViewModel, importTo: (Int, Boolean) -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.decks.forEachIndexed { i, deck ->
            DeckCard(i, deck, state.engine, vm, onImport = { importTo(i, it) })
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("A"); Text("Crossfader"); Text("B")
                }
                Slider(value = state.crossfader, onValueChange = vm::setCrossfader)
                TextButton(onClick = { vm.setCrossfader(0.5f) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text("置中")
                }
            }
        }
    }
}

@Composable
internal fun EngineSelector(state: DjUiState, vm: DjViewModel) {
    val current = state.engine
    val onSelect: (Engine) -> Unit = vm::setEngine
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("分軌引擎", style = MaterialTheme.typography.titleSmall)
            // Runtime for the 4-stem model (6 stems come from the Mac).
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (rt in listOf(2, 1, 0)) {
                    val e = current.withRuntime(rt)
                    FilterChip(
                        selected = e == current, onClick = { e?.let(onSelect) },
                        enabled = e?.available == true,
                        label = { Text(Engine.of(rt, 4)?.runtimeLabel ?: "") },
                    )
                }
            }
            if (!Engine.NPU.available) {
                Text("這支手機不是 Snapdragon，無法使用 NPU。", style = MaterialTheme.typography.bodySmall)
            } else if (current.isNpu) {
                Text(
                    "NPU 第一次會先編譯模型（可能要幾分鐘），之後就快了；不支援的部分會自動用 CPU 算。",
                    style = MaterialTheme.typography.bodySmall,
                )
                val t = state.npuTest
                val saved = Settings.npuConfig(LocalContext.current, current)
                // Keep the screen on during the (long) test so the phone doesn't sleep.
                val view = androidx.compose.ui.platform.LocalView.current
                androidx.compose.runtime.DisposableEffect(t.running) {
                    view.keepScreenOn = t.running
                    onDispose { view.keepScreenOn = false }
                }
                val hasPartResults = Settings.npuPartResults(LocalContext.current, current) != null
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { vm.testNpu(full = false) }, enabled = !t.running) {
                        Text(if (hasPartResults) "測試 NPU（快速）" else "測試 NPU")
                    }
                    if (hasPartResults) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { vm.testNpu(full = true) }, enabled = !t.running) { Text("完整重測") }
                    }
                }
                if (vm.hasRoformer()) {
                    OutlinedButton(onClick = { vm.testRoformer() }, enabled = !t.running) {
                        Text("測試 RoFormer（6 軌，約 15–30 分鐘）")
                    }
                }
                if (t.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (t.progress.isNotEmpty()) Text(t.progress, style = MaterialTheme.typography.bodySmall)
                for (line in t.lines) Text(line, style = MaterialTheme.typography.bodySmall)
                if (t.running || t.details.isNotEmpty()) {
                    // Also while running: if the test hangs, this is how we find out where.
                    val clipboard = LocalClipboardManager.current
                    TextButton(onClick = { clipboard.setText(AnnotatedString(vm.npuDiagnostics())) }) {
                        Text("複製診斷")
                    }
                }
                if (t.ok == null && saved != null) {
                    Text("已儲存可用的 NPU 設定。", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(
                "新匯入的歌會用選取的引擎分軌；兩個引擎的結果分開快取，可以互相比較。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun DeckCard(index: Int, d: DeckUi, current: Engine, vm: DjViewModel, onImport: (Boolean) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Deck ${if (index == 0) "A" else "B"}", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(8.dp))
                Text(
                    d.title.ifEmpty { "（未載入）" }, Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (d.status == DeckStatus.Ready) {
                    var showExport by remember { mutableStateOf(false) }
                    TextButton(onClick = { showExport = true }) { Text("匯出") }
                    if (showExport) ExportDialog(index, d, vm) { showExport = false }
                }
                ImportButton(vm, enabled = d.status != DeckStatus.Separating, outlined = false, onImport = onImport)
            }

            when (d.status) {
                DeckStatus.Empty -> Text("匯入一首歌，會自動分成 鼓 / 貝斯 / 其他 / 人聲 四軌", style = MaterialTheme.typography.bodySmall)
                DeckStatus.Separating -> {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${d.stage} ${(d.progress * 100).toInt()}%", Modifier.weight(1f))
                        TextButton(onClick = { vm.stopSeparation(index) }) { Text("停止") }
                    }
                    Text("可以離開 app，分軌會在背景繼續", style = MaterialTheme.typography.bodySmall)
                }
                DeckStatus.Loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(d.stage)
                }
                DeckStatus.Error -> Text("錯誤：${d.error}", color = MaterialTheme.colorScheme.error)
                DeckStatus.Ready -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${d.engine?.label ?: ""} · " +
                                (d.sepSeconds?.let { "分軌耗時 ${fmt(it)}" } ?: "已快取"),
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                        )
                        val uri = d.uri
                        if (uri != null && d.engine != current) {
                            TextButton(onClick = { vm.importTrack(index, uri, current) }) {
                                Text("用 ${current.label} 分軌")
                            }
                        }
                    }
                    if (d.engine?.isNpu == true && d.engineInfo.isNotEmpty()) NpuInfo(d.engineInfo)
                    DeckControls(index, d, vm)
                }
            }
        }
    }
}

@Composable
private fun NpuInfo(info: String) {
    val clipboard = LocalClipboardManager.current
    val npuOn = info.startsWith("NPU")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (npuOn) "✓ NPU 已啟用" else "✗ NPU 無法使用，這次改用 CPU",
            style = MaterialTheme.typography.bodySmall,
            color = if (npuOn) Color(0xFF30A46C) else MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        val version = StemDJApp.instance.versionLabel
        val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"
        TextButton(onClick = { clipboard.setText(AnnotatedString("版本：$version\n裝置：$device\n$info")) }) {
            Text("複製診斷")
        }
    }
}

/** Tap a stem to save it on its own; or all four; or what is audible right now as one file. */
@Composable
private fun ExportDialog(index: Int, d: DeckUi, vm: DjViewModel, onDismiss: () -> Unit) {
    val busy by vm.exporting.collectAsStateWithLifecycle()
    val anySolo = d.solo.any { it }
    val audible = (0 until d.stems).filter { if (anySolo) d.solo[it] else !d.muted[it] }
    val mixLabel = when {
        audible.isEmpty() -> "目前混音（全部靜音中）"
        audible.size == d.stems -> "目前混音（${d.stems} 軌全開）"
        else -> "目前混音：" + audible.joinToString("+") { d.label(it) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("匯出 Deck ${if (index == 0) "A" else "B"}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val ctx = LocalContext.current
                var format by remember { mutableStateOf(Settings.exportFormat(ctx)) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("格式", style = MaterialTheme.typography.labelMedium)
                    for (f in ExportFormat.entries) {
                        FilterChip(selected = format == f, onClick = { format = f; Settings.setExportFormat(ctx, f) },
                            label = { Text(f.label) })
                    }
                }
                Text("存到「音樂/StemDJ」資料夾，點一軌就存一軌", style = MaterialTheme.typography.bodySmall)
                for (row in padRows(d.stems)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (s in row) {
                        Button(
                            onClick = { vm.export(index, listOf(s)) }, enabled = !busy,
                            modifier = Modifier.weight(1f).height(52.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = d.color(s)),
                        ) { Text(d.label(s), maxLines = 1) }
                    }
                }
                OutlinedButton(onClick = { vm.export(index, (0 until d.stems).toList()) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("全部 ${d.stems} 軌")
                }
                OutlinedButton(
                    onClick = { vm.export(index, emptyList(), mix = true) },
                    enabled = !busy && audible.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                ) { Text(mixLabel) }
                Text("例：把人聲關掉再按「目前混音」＝伴奏", style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
    )
}

/**
 * 匯入 on a deck: pick a file to just play (no separation; 「分軌」 later), or to
 * play and separate in the background.
 */
@Composable
internal fun ImportButton(vm: DjViewModel, enabled: Boolean, outlined: Boolean, onImport: (Boolean) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val state by vm.state.collectAsStateWithLifecycle()
    Box {
        if (outlined) OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.height(44.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp)) { Text("匯入") }
        else TextButton(onClick = { open = true }, enabled = enabled) { Text("匯入") }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text("只播原曲（不分軌）") },
                onClick = { open = false; onImport(false) },
            )
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(if (state.useMac) "匯入並分軌（Mac 6 軌）" else "匯入並分軌（手機 ${state.engine.stems} 軌）") },
                onClick = { open = false; onImport(true) },
            )
        }
    }
}

/** Current + next lyric line, following the deck's position (track time, so tempo and keylock don't matter). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun LyricsBar(i: Int, d: DeckUi, vm: DjViewModel) {
    var open by remember { mutableStateOf(false) }
    val l = d.lyrics
    Row(
        Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            when {
                l != null && l.hasSync -> {
                    val now = (d.position * 1000).toLong()
                    val idx = l.lineAt(now)
                    val cur = l.synced.getOrNull(idx)?.text?.ifBlank { "♪" } ?: "♪"
                    val next = l.synced.getOrNull(idx + 1)?.text.orEmpty()
                    if (idx >= 0 && cur != "♪") {
                        Text(karaoke(l.sungPieces(idx, now), MaterialTheme.colorScheme.onSurfaceVariant,
                            DECK_ACCENT[i % 2]), style = MaterialTheme.typography.titleMedium, maxLines = 2)
                    } else {
                        Text(cur, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                    }
                    if (next.isNotBlank()) Text(next, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                l != null -> Text("有歌詞，但沒有時間軸（點這裡看全文）", style = MaterialTheme.typography.bodySmall)
                d.lyricsStatus.isNotEmpty() -> Text(d.lyricsStatus, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> Text("歌詞", style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("歌詞", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
    if (open) LyricsDialog(i, d, vm) { open = false }
}

/** The current line with the sung part filling in, character by character (blended mid-character). */
internal fun karaoke(pieces: List<Pair<String, Float>>, rest: androidx.compose.ui.graphics.Color, sung: androidx.compose.ui.graphics.Color) =
    androidx.compose.ui.text.buildAnnotatedString {
        for ((c, p) in pieces) {
            pushStyle(androidx.compose.ui.text.SpanStyle(color = androidx.compose.ui.graphics.lerp(rest, sung, p)))
            append(c)
            pop()
        }
    }

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LyricsDialog(i: Int, d: DeckUi, vm: DjViewModel, onDismiss: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var title by remember { mutableStateOf(d.tags?.title ?: d.title.substringBeforeLast('.')) }
    var artist by remember { mutableStateOf(d.tags?.artist.orEmpty()) }
    var heardLine by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var hits by remember { mutableStateOf<List<LrcLib.Hit>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var searchMode by remember { mutableStateOf(d.lyrics == null) }
    val l = d.lyrics
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (searchMode) "搜尋歌詞（LRCLIB）" else "${l?.trackName} · ${l?.artistName}", maxLines = 2) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (d.lyricsTiming || d.lyricsStatus.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (d.lyricsTiming) androidx.compose.material3.CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
                        Text(d.lyricsStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!searchMode && l != null) {
                    Text("來源：${l.source}" + if (l.hasWords) "（逐字）" else "（逐行）", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (searchMode) {
                    OutlinedTextField(title, { title = it }, label = { Text("歌名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(artist, { artist = it }, label = { Text("歌手（可以空白）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = {
                            searching = true; err = null
                            scope.launch {
                                try { hits = vm.searchLyrics(title, artist, d.duration.toDouble()) }
                                catch (e: Exception) { err = e.message ?: "網路錯誤" }
                                searching = false
                            }
                        },
                        enabled = title.isNotBlank() && !searching,
                    ) { Text(if (searching) "搜尋中…" else "搜尋") }
                    OutlinedTextField(heardLine, { heardLine = it }, label = { Text("不知道歌名？打一句聽到的歌詞") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(
                        onClick = {
                            searching = true; err = null
                            scope.launch {
                                try {
                                    hits = vm.searchLyricsByLine(heardLine, d.duration.toDouble())
                                } catch (e: Exception) { err = e.message ?: "網路錯誤" }
                                searching = false
                            }
                        },
                        enabled = heardLine.isNotBlank() && !searching,
                    ) { Text("用歌詞找歌") }
                    err?.let { Text("搜尋失敗：$it", color = MaterialTheme.colorScheme.error) }
                    hits?.let { list ->
                        if (list.isEmpty()) Text("沒找到。試試只填歌名，或換成原文歌名。")
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(list.size) { k ->
                                val h = list[k]
                                Column(Modifier.fillMaxWidth().clickable {
                                    // Found by a heard line: the hit's own title/artist are the song's tags.
                                    val byLine = heardLine.isNotBlank()
                                    vm.pickLyrics(i, h, if (byLine) h.trackName else title, if (byLine) h.artistName else artist)
                                    onDismiss()
                                }.padding(vertical = 8.dp)) {
                                    Text("${h.trackName} · ${h.artistName}", style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                                    Text(
                                        "${fmt(h.durationSec.toFloat())}" + (if (d.duration > 0) "（這首 ${fmt(d.duration)}）" else "") +
                                            " · " + if (h.synced != null) "有時間軸" else "純文字",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                } else if (l != null) {
                    if (l.hasSync) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("時間微調 ${"%+.1f".format(l.offsetMs / 1000.0)} 秒", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = { vm.shiftLyrics(i, -100) }) { Text("早 0.1") }
                            OutlinedButton(onClick = { vm.shiftLyrics(i, 100) }) { Text("晚 0.1") }
                        }
                        val cur = l.lineAt((d.position * 1000).toLong())
                        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                        androidx.compose.runtime.LaunchedEffect(cur) { if (cur > 2) listState.animateScrollToItem(cur - 2) }
                        val anchored = l.anchors.map { it.first }.toSet()
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 360.dp), state = listState) {
                            items(l.synced.size) { k ->
                                val line = l.synced[k]
                                val mark = if (k in anchored) "◆ " else ""
                                val now = (d.position * 1000).toLong()
                                Text(
                                    if (k == cur && line.text.isNotBlank())
                                        androidx.compose.ui.text.AnnotatedString(mark) + karaoke(l.sungPieces(k, now),
                                            MaterialTheme.colorScheme.onSurfaceVariant, DECK_ACCENT[i % 2])
                                    else androidx.compose.ui.text.AnnotatedString(mark + line.text.ifBlank { "♪" }),
                                    modifier = Modifier.fillMaxWidth()
                                        .combinedClickable(
                                            onClick = { if (d.duration > 0) vm.seek(i, (l.timeOf(k) / 1000f / d.duration).coerceIn(0f, 1f)) },
                                            onLongClick = { vm.anchorLyric(i, k) },
                                        )
                                        .padding(vertical = 4.dp),
                                    style = if (k == cur) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        Text("點一句跳到那裡；聽到某句開始唱時「長按」它，就把這句對準到現在（演唱會版等，對幾句就好）。",
                            style = MaterialTheme.typography.bodySmall)
                        if (l.anchors.isNotEmpty()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("已對準 ${l.anchors.size} 句（◆）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { vm.clearLyricAnchors(i) }) { Text("清除對準") }
                            }
                        }
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 400.dp)) {
                            item { Text(l.plain) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
        dismissButton = {
            Row {
                if (d.status == DeckStatus.Ready && !d.lyricsTiming) {
                    TextButton(onClick = { vm.timeLyrics(i) }) { Text("手機自動對時間") }
                }
                if (!searchMode) TextButton(onClick = { searchMode = true }) { Text("換一個版本") }
                if (l != null) TextButton(onClick = { vm.clearLyrics(i); onDismiss() }) { Text("移除") }
            }
        },
    )
}

@Composable
private fun DeckControls(i: Int, d: DeckUi, vm: DjViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { vm.togglePlay(i) }) { Text(if (d.playing) "暫停" else "播放") }
        Spacer(Modifier.width(12.dp))
        Text("${fmt(d.position)} / ${fmt(d.duration)}", Modifier.weight(1f))
        LinearProgressIndicator(progress = { d.peak.coerceIn(0f, 1f) }, modifier = Modifier.width(60.dp).height(6.dp))
    }
    SeekBar(d, DECK_ACCENT[i], onSeek = { vm.seek(i, it) }, modifier = Modifier.fillMaxWidth().height(32.dp))
    LyricsBar(i, d, vm)

    // Stem pads: tap = mute / unmute, long-press = solo. Lit = audible.
    if (d.mixOnly) {
        MixOnlyBar(i, d, vm, Modifier.fillMaxWidth().height(60.dp))
    } else {
        Text("點一下靜音，長按獨奏", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in 0 until d.stems) StemPad(i, s, d, vm, Modifier.weight(1f).fillMaxHeight())
        }
    }

    Text("音量", style = MaterialTheme.typography.labelMedium)
    Slider(value = d.volume, onValueChange = { vm.setVolume(i, it) }, valueRange = 0f..1f)
    // Tempo range like a CDJ: ±8 / ±16 / ±50 %. Keylock on: time-stretch keeps
    // the pitch; off: varispeed (pitch follows tempo, like a turntable).
    var range by remember { mutableStateOf(0.08f) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            (if (d.bpm > 0) String.format(Locale.US, "%.1f BPM  ", d.bpm) else "") +
                "Tempo ${String.format(Locale.US, "%+.1f", (d.tempo - 1f) * 100)}%",
            style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { vm.setTempo(i, 1f) }) { Text("歸零") }
    }
    Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ToggleBox("Keylock", d.keylock, Modifier.weight(1f)) { vm.setKeylock(i, !d.keylock) }
        ToggleBox(if (d.beats.isEmpty()) "SYNC（分析拍點中）" else "SYNC 對拍", d.sync, Modifier.weight(1f), accent = DECK_ACCENT[i]) {
            if (d.beats.isNotEmpty()) vm.setSync(i, !d.sync)
        }
    }
    LoopRow(i, d, vm, Modifier.fillMaxWidth().height(44.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (d.keylock) "變速不變調" else "黑膠式變速（音高跟著變）",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        for (r in listOf(0.08f, 0.16f, 0.5f)) {
            FilterChip(
                selected = range == r,
                onClick = {
                    range = r
                    val clamped = d.tempo.coerceIn(1f - r, 1f + r)
                    if (clamped != d.tempo) vm.setTempo(i, clamped)
                },
                label = { Text("±${(r * 100).toInt()}") },
            )
        }
    }
    Slider(value = d.tempo.coerceIn(1f - range, 1f + range), onValueChange = { vm.setTempo(i, it) },
        valueRange = (1f - range)..(1f + range))
}

internal fun fmt(sec: Float): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
