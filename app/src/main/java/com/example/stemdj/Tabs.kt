package com.example.stemdj

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val TAB_NAMES = listOf("DJ", "曲庫", "Mac", "設定")

/** Tab switcher: a bottom bar on the folded phone, a compact row on top when unfolded. */
@Composable
fun TabBar(selected: Int, onSelect: (Int) -> Unit, compact: Boolean, modifier: Modifier = Modifier) {
    Surface(modifier, tonalElevation = if (compact) 0.dp else 3.dp, shape = if (compact) RoundedCornerShape(999.dp) else RoundedCornerShape(0.dp)) {
        Row(
            Modifier.padding(if (compact) 4.dp else 6.dp).let { if (compact) it else it.fillMaxWidth() },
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
fun MacTab() {
    Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Mac", style = MaterialTheme.typography.headlineSmall)
        Card(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Mac 連線還在開發中", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "完成後：Mac 打開 StemDJ、在同一個 Wi‑Fi，這裡會自動找到它，第一次輸入 Mac 上顯示的 4 位數字配對。" +
                        "之後在曲庫匯入時選「Mac RoFormer」，歌會傳給 Mac 用 BS-RoFormer SW 分成 6 軌，再自動傳回來。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("現在可以先在 Mac app 分好、用匯出功能存檔。", color = MaterialTheme.colorScheme.onSurfaceVariant)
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
