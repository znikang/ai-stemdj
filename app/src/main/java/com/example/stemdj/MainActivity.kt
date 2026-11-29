package com.example.stemdj

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val native get() = (application as StemDJApp).native
    private val vm: DjViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        val crashReport = CrashReporter.pendingReport(this)?.let { report ->
            // Don't keep crashing: if the NPU was in use, fall back to the CPU engine.
            val e = Settings.engine(this)
            if (report.contains("NPU") && e.isNpu) {
                Settings.setEngine(this, e.withRuntime(1) ?: Engine.ONNX)
                report + "\n（上次當機時正在用 NPU，已自動切回 ONNX (CPU)）"
            } else report
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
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

    // MVP: audio runs while the app is visible. Background playback would need
    // its own foreground service (type mediaPlayback).
    override fun onStart() {
        super.onStart()
        NativeBridge.start(native)
    }

    override fun onStop() {
        NativeBridge.stop(native)
        super.onStop()
    }
}

private val STEM_LABELS = listOf("鼓", "貝斯", "其他", "人聲", "吉他", "鋼琴")
private val STEM_COLORS = listOf(
    Color(0xFFE5484D), Color(0xFF3E63DD), Color(0xFF30A46C), Color(0xFFF5A524), Color(0xFF8E4EC6), Color(0xFF12A594),
)

/** Pads per row: 4 stems in one row, 6 stems in two rows of 3. */
private fun padRows(n: Int) = (0 until n).chunked(if (n > 4) 3 else 4)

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

    val pickers = (0..1).map { deck ->
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                // Keep read access so the service can decode after the picker closes.
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                vm.importTrack(deck, uri)
            }
        }
    }

    LaunchedEffect(Unit) {
        vm.messages.collect { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
    }

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "StemDJ · ${(context.applicationContext as StemDJApp).versionLabel}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            EngineSelector(state, vm)
            state.decks.forEachIndexed { i, deck ->
                DeckCard(i, deck, state.engine, vm, onImport = { pickers[i].launch(arrayOf("audio/*")) })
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
}

@Composable
private fun EngineSelector(state: DjUiState, vm: DjViewModel) {
    val current = state.engine
    val onSelect: (Engine) -> Unit = vm::setEngine
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("分軌引擎", style = MaterialTheme.typography.titleSmall)
            // Model (4 / 6 stems) x runtime (NPU / ONNX CPU / demucs.cpp).
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("模型", style = MaterialTheme.typography.labelMedium)
                for (n in listOf(4, 6)) {
                    val target = current.withStems(n) ?: Engine.of(1, n)
                    FilterChip(
                        selected = current.stems == n, onClick = { target?.let(onSelect) },
                        enabled = target?.available == true,
                        label = { Text(if (n == 4) "4 軌" else "6 軌（+吉他、鋼琴）") },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("執行", style = MaterialTheme.typography.labelMedium)
                for (rt in listOf(2, 1, 0)) {
                    val e = current.withRuntime(rt)
                    FilterChip(
                        selected = e == current, onClick = { e?.let(onSelect) },
                        enabled = e?.available == true,
                        label = { Text(Engine.of(rt, 4)?.runtimeLabel ?: "") },
                    )
                }
            }
            if (current.stems == 6) {
                Text("6 軌模型（htdemucs_6s）：吉他還不錯，鋼琴會有不少串音；demucs.cpp 只支援 4 軌。",
                    style = MaterialTheme.typography.bodySmall)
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
private fun DeckCard(index: Int, d: DeckUi, current: Engine, vm: DjViewModel, onImport: () -> Unit) {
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
                TextButton(onClick = onImport, enabled = d.status != DeckStatus.Separating) { Text("匯入") }
            }

            when (d.status) {
                DeckStatus.Empty -> Text("匯入一首歌，會自動分成 鼓 / 貝斯 / 其他 / 人聲 四軌", style = MaterialTheme.typography.bodySmall)
                DeckStatus.Separating -> {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${d.stage} ${(d.progress * 100).toInt()}%", Modifier.weight(1f))
                        TextButton(onClick = vm::cancelSeparation) { Text("取消") }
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
        else -> "目前混音：" + audible.joinToString("+") { STEM_LABELS[it] }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("匯出 Deck ${if (index == 0) "A" else "B"}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val ctx = LocalContext.current
                var mp3 by remember { mutableStateOf(Settings.exportMp3(ctx)) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("格式", style = MaterialTheme.typography.labelMedium)
                    FilterChip(selected = mp3, onClick = { mp3 = true; Settings.setExportMp3(ctx, true) },
                        label = { Text("MP3 320k") })
                    FilterChip(selected = !mp3, onClick = { mp3 = false; Settings.setExportMp3(ctx, false) },
                        label = { Text("WAV 無損") })
                }
                Text("存到「音樂/StemDJ」資料夾，點一軌就存一軌", style = MaterialTheme.typography.bodySmall)
                for (row in padRows(d.stems)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (s in row) {
                        Button(
                            onClick = { vm.export(index, listOf(s)) }, enabled = !busy,
                            modifier = Modifier.weight(1f).height(52.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = STEM_COLORS[s]),
                        ) { Text(STEM_LABELS[s], maxLines = 1) }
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

@Composable
private fun DeckControls(i: Int, d: DeckUi, vm: DjViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { vm.togglePlay(i) }) { Text(if (d.playing) "暫停" else "播放") }
        Spacer(Modifier.width(12.dp))
        Text("${fmt(d.position)} / ${fmt(d.duration)}", Modifier.weight(1f))
        LinearProgressIndicator(progress = { d.peak.coerceIn(0f, 1f) }, modifier = Modifier.width(60.dp).height(6.dp))
    }
    Slider(
        value = if (d.duration > 0) (d.position / d.duration).coerceIn(0f, 1f) else 0f,
        onValueChange = { vm.seek(i, it) },
    )

    // Stem pads: tap to mute/unmute. Lit = audible. 6 stems: two rows of 3.
    for (row in padRows(d.stems)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in row) {
                val on = !d.muted[s]
                val mod = Modifier.weight(1f).height(56.dp)
                if (on) {
                    Button(
                        onClick = { vm.toggleMute(i, s) }, modifier = mod,
                        colors = ButtonDefaults.buttonColors(containerColor = STEM_COLORS[s]),
                    ) { Text(STEM_LABELS[s], maxLines = 1) }
                } else {
                    OutlinedButton(onClick = { vm.toggleMute(i, s) }, modifier = mod) { Text(STEM_LABELS[s], maxLines = 1) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in row) {
                FilterChip(
                    selected = d.solo[s], onClick = { vm.toggleSolo(i, s) },
                    label = { Text("Solo") }, modifier = Modifier.weight(1f),
                )
            }
        }
    }

    Text("音量", style = MaterialTheme.typography.labelMedium)
    Slider(value = d.volume, onValueChange = { vm.setVolume(i, it) }, valueRange = 0f..1f)
    // Tempo range like a CDJ: ±8 / ±16 / ±50 %. Keylock on: time-stretch keeps
    // the pitch; off: varispeed (pitch follows tempo, like a turntable).
    var range by remember { mutableStateOf(0.08f) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "Tempo ${String.format(Locale.US, "%+.1f", (d.tempo - 1f) * 100)}%",
            style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f),
        )
        FilterChip(
            selected = d.keylock, onClick = { vm.setKeylock(i, !d.keylock) },
            label = { Text("Keylock") },
        )
        TextButton(onClick = { vm.setTempo(i, 1f) }) { Text("歸零") }
    }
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

private fun fmt(sec: Float): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
