package com.example.stemdj

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val TAB_NAMES = listOf("DJ", "曲庫", "Mac", "設定")

/** Tab switcher: a bottom bar on the folded phone, a compact row on top when unfolded. */
@Composable
fun TabBar(selected: Int, onSelect: (Int) -> Unit, compact: Boolean, modifier: Modifier = Modifier) {
    Surface(modifier, tonalElevation = if (compact) 0.dp else 3.dp, shape = if (compact) RoundedCornerShape(999.dp) else RoundedCornerShape(0.dp)) {
        Row(
            // Bottom bar: Android 15+ draws the app under the gesture/nav bar, so keep the
            // buttons above it (the bar's background still runs to the screen edge).
            (if (compact) Modifier else Modifier.navigationBarsPadding())
                .padding(if (compact) 4.dp else 6.dp).let { if (compact) it else it.fillMaxWidth() },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TAB_NAMES.forEachIndexed { i, name ->
                val m = if (compact) Modifier.height(40.dp) else Modifier.weight(1f).height(52.dp)
                if (i == selected) {
                    Button(onClick = { onSelect(i) }, modifier = m, shape = RoundedCornerShape(999.dp)) { Text(name) }
                } else {
                    TextButton(onClick = { onSelect(i) }, modifier = m, shape = RoundedCornerShape(999.dp)) { Text(name) }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 曲庫

@Composable
fun LibraryTab(vm: DjViewModel, onImport: (Int) -> Unit, onLoaded: () -> Unit) {
    val songs by vm.library.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshLibrary() }
    var toDelete by remember { mutableStateOf<LibrarySong?>(null) }
    val fmtDate = remember { SimpleDateFormat("M/d HH:mm", Locale.getDefault()) }
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("曲庫", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { onImport(0) }) { Text("匯入到 A") }
            OutlinedButton(onClick = { onImport(1) }) { Text("匯入到 B") }
        }
        val state by vm.state.collectAsStateWithLifecycle()
        val macPaired = vm.mac.pairedName
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("匯入時用", style = MaterialTheme.typography.labelMedium)
            FilterChip(selected = !state.useMac, onClick = { vm.setUseMac(false) }, label = { Text("手機（4 軌）") })
            FilterChip(selected = state.useMac, onClick = { vm.setUseMac(true) }, enabled = macPaired != null,
                label = { Text(if (macPaired != null) "Mac（6 軌）" else "Mac（未配對）") })
        }
        // Separations on this phone (running + waiting), with one button to stop them all.
        val sep by SeparationStatus.states.collectAsStateWithLifecycle()
        val busy = sep.values.count { it is SepState.Running }
        if (busy > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (busy > 1) "手機分軌中，還有 ${busy - 1} 首排隊" else "手機分軌中",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { vm.stopAllSeparations() }) { Text("全部停止") }
            }
        }
        if (songs.isEmpty()) {
            Text("還沒有分好的歌。按「匯入到 A／B」選一首，分完就會出現在這裡。",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(songs, key = { it.key }) { s ->
                var engine by remember(s.key) { mutableStateOf(s.engines.first()) }
                Card(shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(s.name.substringBeforeLast('.'), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                                Text(fmtDate.format(Date(s.added)), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { toDelete = s }) { Text("刪除") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            // Versions this song has; tap to choose which one to load.
                            for (e in s.engines) {
                                FilterChip(selected = e == engine, onClick = { engine = e },
                                    label = { Text("${e.label} · ${e.stems} 軌") })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.loadFromLibrary(0, s, engine); onLoaded() }, modifier = Modifier.weight(1f)) { Text("放到 A") }
                            Button(onClick = { vm.loadFromLibrary(1, s, engine); onLoaded() }, modifier = Modifier.weight(1f)) { Text("放到 B") }
                        }
                    }
                }
            }
        }
    }
    toDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("刪除「${s.name.substringBeforeLast('.')}」？") },
            text = { Text("會刪掉這首歌所有分好的軌和歌詞（原始音樂檔不會動）。") },
            confirmButton = { TextButton(onClick = { vm.deleteSong(s); toDelete = null }) { Text("刪除") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("取消") } },
        )
    }
}

// ------------------------------------------------------------------ Mac

@Composable
fun MacTab(state: DjUiState, vm: DjViewModel) {
    val found by vm.mac.found.collectAsStateWithLifecycle()
    var version by remember { mutableStateOf(0) }  // bump after pairing changes (prefs are not observable)
    val paired = remember(version) { vm.mac.pairedName }
    var pairing by remember { mutableStateOf<MacService?>(null) }
    LaunchedEffect(Unit) { vm.mac.startDiscovery() }
    Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Mac", style = MaterialTheme.typography.headlineSmall)
        Card(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (paired != null) {
                    val online = found.any { it.name == paired }
                    Text("已配對：$paired", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (online) "● 在線上（同一個 Wi‑Fi）· BS-RoFormer SW 6 軌" else "○ 目前找不到（Mac 要開著 StemDJ、在同一個 Wi‑Fi）",
                        color = if (online) androidx.compose.ui.graphics.Color(0xFF30A46C) else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("在「曲庫」選「匯入時用：Mac」，或 DJ 頁匯入前先選好。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { vm.mac.forget(); version++ }) { Text("取消配對") }
                } else {
                    Text("配對 Mac", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Mac 打開 StemDJ → 工具列的「手機連線」會顯示 4 位數字。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (found.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.material3.CircularProgressIndicator(Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                            Text("正在找同一個 Wi‑Fi 上的 Mac…")
                        }
                    }
                    for (m in found) {
                        OutlinedButton(onClick = { pairing = m }, modifier = Modifier.fillMaxWidth()) { Text("配對「${m.name}」") }
                    }
                }
            }
        }
        if (paired != null) MacLibrary(state, vm, online = found.any { it.name == paired })
        if (state.macJobs.isNotEmpty()) {
            Text("傳輸紀錄", style = MaterialTheme.typography.titleSmall)
            for (j in state.macJobs.reversed()) {
                Card(shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(j.title.substringBeforeLast('.'), style = MaterialTheme.typography.titleSmall, maxLines = 1, modifier = Modifier.weight(1f))
                            Text(j.stage, style = MaterialTheme.typography.bodySmall,
                                color = if (j.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!j.error.isNullOrEmpty()) Text(j.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        else if (!j.done) androidx.compose.material3.LinearProgressIndicator(progress = { j.progress }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
    pairing?.let { m ->
        var code by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text("配對「${m.name}」") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("輸入 Mac 上顯示的 4 位數字")
                    androidx.compose.material3.OutlinedTextField(
                        code, { code = it.filter(Char::isDigit).take(4) }, singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                    )
                    err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = code.length == 4 && !busy, onClick = {
                    busy = true
                    scope.launch {
                        err = vm.pairMac(m, code)
                        busy = false
                        if (err == null) { pairing = null; version++ }
                    }
                }) { Text(if (busy) "配對中…" else "配對") }
            },
            dismissButton = { TextButton(onClick = { pairing = null }) { Text("取消") } },
        )
    }
}

/**
 * The Mac's own library: songs dragged into StemDJ for Mac. Separated ones
 * download straight to this phone (6 stems + lyrics), nothing is uploaded.
 */
@Composable
private fun MacLibrary(state: DjUiState, vm: DjViewModel, online: Boolean) {
    val songs by vm.macSongs.collectAsStateWithLifecycle()
    val status by vm.macSongsStatus.collectAsStateWithLifecycle()
    val onPhone by vm.onPhone.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    LaunchedEffect(online) { if (online) vm.refreshMacSongs() }
    Card(shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Mac 曲庫", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.refreshMacSongs() }, enabled = online) { Text("重新整理") }
            }
            Text("Mac 上分好的歌，點「下載」只拿 6 軌和歌詞，不用上傳。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!online) Text("Mac 不在線上（要開著 StemDJ、在同一個 Wi‑Fi）", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (songs.size > 8) {
                androidx.compose.material3.OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("搜尋") },
                    modifier = Modifier.fillMaxWidth())
            }
            val shown = songs.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }
            for (s in shown) {
                val key = "mac-" + s.id
                val job = state.macJobs.firstOrNull { it.key == key && !it.done && it.error == null }
                Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        val info = listOfNotNull(
                            s.bpm?.let { String.format(Locale.US, "%.0f BPM", it) },
                            if (s.duration > 0) fmt(s.duration.toFloat()) else null,
                            when (s.status) {
                                "done" -> "6 軌" + if (s.lyrics == "ready") " · 有歌詞" else ""
                                "separating" -> "Mac 分軌中 ${(s.progress * 100).toInt()}%"
                                "queued" -> "Mac 排隊中"
                                "failed" -> "分軌失敗"
                                else -> s.status
                            },
                        ).joinToString(" · ")
                        Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    when {
                        job != null -> Text("${(job.progress * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
                        s.id in onPhone -> Text("✓ 已在手機", style = MaterialTheme.typography.labelLarge,
                            color = androidx.compose.ui.graphics.Color(0xFF30A46C))
                        s.done -> Button(onClick = { vm.downloadFromMac(s) }, enabled = online, modifier = Modifier.height(44.dp)) { Text("下載") }
                        s.status == "failed" -> OutlinedButton(onClick = { vm.requestMacSeparate(s) }, enabled = online) { Text("重分") }
                        s.status == "queued" || s.status == "separating" ->
                            OutlinedButton(onClick = { vm.stopMacSong(s) }, enabled = online) { Text("停止") }
                        else -> {}
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 設定

@Composable
fun SettingsTab(state: DjUiState, vm: DjViewModel) {
    val context = LocalContext.current
    var mp3 by remember { mutableStateOf(Settings.exportMp3(context)) }
    Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("設定", style = MaterialTheme.typography.headlineSmall)
        EngineSelector(state, vm)
        Card(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("匯入", style = MaterialTheme.typography.titleSmall)
                var auto by remember { mutableStateOf(Settings.autoSeparate(context)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("匯入後自動分軌")
                        Text("不管開不開，匯入後原曲都可以馬上放；分好會出現「切換到分軌」。", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.material3.Switch(checked = auto, onCheckedChange = { auto = it; Settings.setAutoSeparate(context, it) })
                }
                var autoLyr by remember { mutableStateOf(Settings.autoLyrics(context)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("手機分完自動對歌詞時間")
                        Text("Whisper 聽人聲軌逐字對齊（第一次下載約 550 MB，一首約 1–2 分鐘）。Mac 分的歌由 Mac 對好。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.material3.Switch(checked = autoLyr, onCheckedChange = { autoLyr = it; Settings.setAutoLyrics(context, it) })
                }
                androidx.compose.material3.HorizontalDivider()
                Text("匯出格式", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mp3, onClick = { mp3 = true; Settings.setExportMp3(context, true) }, label = { Text("MP3 320k") })
                    FilterChip(selected = !mp3, onClick = { mp3 = false; Settings.setExportMp3(context, false) }, label = { Text("WAV 無損") })
                }
                Text("存到：音樂 / StemDJ / 歌名", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Card(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("版本：${(context.applicationContext as StemDJApp).versionLabel}")
                Text("裝置：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
