package com.example.stemdj

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.min

/**
 * In place of the stem pads while the deck plays the original file: how the
 * separation is going, and 「分軌」 / 「切換到分軌」.
 */
@Composable
internal fun MixOnlyBar(i: Int, d: DeckUi, vm: DjViewModel, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outline, shape).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("原曲（還沒分軌）", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            val sub = when {
                d.stemsReady -> "分軌好了"
                d.sepRunning -> "${d.stage} ${(d.progress * 100).toInt()}%"
                d.stage.isNotEmpty() -> d.stage
                else -> "可以直接放；要用分軌鍵再按「分軌」"
            }
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (d.sepRunning) androidx.compose.material3.LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth().height(3.dp))
        }
        when {
            d.stemsReady -> Button(onClick = { vm.switchToStems(i) }, modifier = Modifier.height(44.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DECK_ACCENT[i])) { Text("切換到分軌", color = Color(0xFF0F1115)) }
            !d.sepRunning -> OutlinedButton(onClick = { vm.startSeparation(i) }, modifier = Modifier.height(44.dp)) { Text("分軌") }
            else -> OutlinedButton(onClick = { vm.stopSeparation(i) }, modifier = Modifier.height(44.dp)) { Text("停止") }
        }
    }
}

/** Stem pads are narrow (3 + solo per row): the default 24 dp padding clipped 2-character labels. */
private val PAD_PADDING = androidx.compose.foundation.layout.PaddingValues(horizontal = 2.dp)

/** One platter turn = 1.8 s of audio (33 1/3 rpm), like a real record. */
private const val SECONDS_PER_TURN = 1.8f
internal val DECK_ACCENT = listOf(Color(0xFF5B8CFF), Color(0xFF4CC38A))

/**
 * Unfolded Fold in landscape: Deck A on the left, Deck B on the right (mirrored),
 * mixer in the middle. Tempo faders and CUE sit on the outer edges, in reach of
 * the thumbs holding the phone.
 */
@Composable
fun DjLandscape(state: DjUiState, vm: DjViewModel, onImport: (Int, Boolean) -> Unit) {
    Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DeckPanel(0, state.decks[0], state.engine, vm, mirrored = false, onImport = { onImport(0, it) }, modifier = Modifier.weight(1f).fillMaxHeight())
        MixerPanel(state, vm, Modifier.width(150.dp).fillMaxHeight())
        DeckPanel(1, state.decks[1], state.engine, vm, mirrored = true, onImport = { onImport(1, it) }, modifier = Modifier.weight(1f).fillMaxHeight())
    }
}

/** Puts [items] left-to-right, or right-to-left for the mirrored deck. */
@Composable
private fun MirrorRow(mirrored: Boolean, modifier: Modifier = Modifier, gap: Int = 10,
                      vararg items: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap.dp), verticalAlignment = Alignment.CenterVertically) {
        val list = if (mirrored) items.reversed() else items.toList()
        for (item in list) item()
    }
}

@Composable
private fun DeckPanel(i: Int, d: DeckUi, current: Engine, vm: DjViewModel, mirrored: Boolean,
                      onImport: (Boolean) -> Unit, modifier: Modifier) {
    Card(modifier, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Header (one line): letter, title, remaining time, import.
            MirrorRow(mirrored, Modifier.fillMaxWidth().height(44.dp), 8,
                { Text(if (i == 0) "A" else "B", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = DECK_ACCENT[i]) },
                {
                    Text(d.title.ifEmpty { "（空）" }, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = if (mirrored) TextAlign.End else TextAlign.Start, modifier = Modifier.weight(1f))
                },
                { if (d.status == DeckStatus.Ready) Text("-" + fmt((d.duration - d.position).coerceAtLeast(0f)), style = MaterialTheme.typography.titleLarge) },
                {
                    ImportButton(vm, enabled = d.status != DeckStatus.Separating, outlined = true, onImport = onImport)
                },
            )
            when (d.status) {
                DeckStatus.Empty -> Text("按「匯入」選一首歌，或到「曲庫」挑", color = MaterialTheme.colorScheme.onSurfaceVariant)
                DeckStatus.Separating -> {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${d.stage} ${(d.progress * 100).toInt()}%")
                    TextButton(onClick = { vm.stopSeparation(i) }) { Text("停止") }
                }
                DeckStatus.Loading -> { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(d.stage) }
                DeckStatus.Error -> Text("錯誤：${d.error}", color = MaterialTheme.colorScheme.error)
                DeckStatus.Ready -> ReadyDeck(i, d, current, vm, mirrored)
            }
        }
    }
}

/**
 * Laid out for thumbs on the unfolded screen (~330 × 490 dp per deck): every
 * control at least 44 dp tall, lyrics moved to the top bar, solo on long-press
 * of a stem pad instead of 6 tiny S buttons.
 */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ReadyDeck(i: Int, d: DeckUi, current: Engine, vm: DjViewModel, mirrored: Boolean) {
    // Position: tap or drag anywhere on the bar (taller than a slider's thumb).
    SeekBar(d, DECK_ACCENT[i], onSeek = { vm.seek(i, it) }, modifier = Modifier.fillMaxWidth().height(28.dp))

    var range by remember { mutableStateOf(0.08f) }
    var scratchMode by remember { mutableStateOf(true) }
    MirrorRow(mirrored, Modifier.fillMaxWidth().weight(1f), 10,
        {
            // Tempo (outer edge, under the thumb). Tap the readout to go back to 0 %.
            Column(Modifier.width(64.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.fillMaxWidth().height(44.dp).clickable { vm.setTempo(i, 1f) },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    // Tempo heard now (BPM) and the fader offset.
                    Text(if (d.bpm > 0) String.format(Locale.US, "%.1f", d.bpm) else "—", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold)
                    Text(String.format(Locale.US, "%+.1f%%", (d.tempo - 1f) * 100), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // CDJ convention: towards you (down) = faster.
                VerticalFader(
                    value = d.tempo.coerceIn(1f - range, 1f + range), valueRange = (1f - range)..(1f + range),
                    onValueChange = { vm.setTempo(i, it) }, topIsMax = false,
                    description = "Deck ${if (i == 0) "A" else "B"} 速度",
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    centerMark = true,
                )
                OutlinedButton(
                    onClick = {
                        range = when (range) { 0.08f -> 0.16f; 0.16f -> 0.5f; else -> 0.08f }
                        val c = d.tempo.coerceIn(1f - range, 1f + range)
                        if (c != d.tempo) vm.setTempo(i, c)
                    },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                ) { Text("±${(range * 100).toInt()}%") }
            }
        },
        {
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Square that fits the space left (height first).
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    JogWheel(i, d, vm, scratchMode, Modifier.aspectRatio(1f, matchHeightConstraintsFirst = true))
                }
                Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ToggleBox(if (scratchMode) "刮盤" else "微調", scratchMode, Modifier.weight(1f)) { scratchMode = !scratchMode }
                    ToggleBox("Keylock", d.keylock, Modifier.weight(1f)) { vm.setKeylock(i, !d.keylock) }
                    // SYNC: follow the other deck's tempo and beat (needs the beat grid).
                    ToggleBox(if (d.beats.isEmpty()) "SYNC…" else "SYNC", d.sync, Modifier.weight(1f), accent = DECK_ACCENT[i]) {
                        if (d.beats.isNotEmpty()) vm.setSync(i, !d.sync)
                    }
                }
            }
        },
    )

    // Stem pads with icons, all in one row: tap = mute / unmute, long-press = solo.
    if (d.mixOnly) MixOnlyBar(i, d, vm, Modifier.fillMaxWidth().height(52.dp))
    else Row(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (s in 0 until d.stems) StemPad(i, s, d, vm, Modifier.weight(1f).fillMaxHeight())
    }

    LoopRow(i, d, vm, Modifier.fillMaxWidth().height(44.dp))

    // CUE outside, PLAY inside.
    MirrorRow(mirrored, Modifier.fillMaxWidth(), 10,
        {
            OutlinedButton(onClick = { vm.cue(i) }, modifier = Modifier.weight(1f).height(60.dp), shape = RoundedCornerShape(16.dp)) {
                Text("CUE", style = MaterialTheme.typography.titleMedium, color = Color(0xFFF5A524))
            }
        },
        {
            Button(onClick = { vm.togglePlay(i) }, modifier = Modifier.weight(1f).height(60.dp), shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DECK_ACCENT[i])) {
                Text(if (d.playing) "暫停" else "播放", style = MaterialTheme.typography.titleMedium, color = Color(0xFF0F1115))
            }
        },
    )
}

/** Big on/off box (the Material chips are only 32 dp tall). */
@Composable
internal fun ToggleBox(label: String, on: Boolean, modifier: Modifier, accent: Color? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .fillMaxHeight()
            .clip(shape)
            .background(if (on) accent ?: MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .border(1.dp, if (on) Color.Transparent else MaterialTheme.colorScheme.outline, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge,
            color = if (on) (if (accent != null) Color(0xFF0F1115) else MaterialTheme.colorScheme.onSecondaryContainer)
                    else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** LOOP sizes in beats and how they are shown (4 beats = 1 bar). */
private val LOOP_SIZES = listOf(1 to "1拍", 2 to "½", 4 to "1", 8 to "2", 16 to "4", 32 to "8", 64 to "16")

/**
 * LOOP: loops 1 beat … 16 bars from the beat nearest the playhead, on the beat
 * grid. Another size resizes it; the lit one again (or ✕) exits.
 */
@Composable
internal fun LoopRow(i: Int, d: DeckUi, vm: DjViewModel, modifier: Modifier) {
    val on = d.loopStart >= 0f
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("LOOP", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                color = if (on) DECK_ACCENT[i] else MaterialTheme.colorScheme.onSurfaceVariant)
            Text("小節", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for ((beats, label) in LOOP_SIZES) {
            ToggleBox(label, on && d.loopBeats == beats, Modifier.weight(1f), accent = DECK_ACCENT[i]) {
                vm.loop(i, beats)
            }
        }
        if (on) ToggleBox("✕", false, Modifier.width(40.dp)) { vm.exitLoop(i) }
    }
}

/** Stem pad (icon): tap mutes / unmutes, long-press solos (white frame + S badge). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun StemPad(i: Int, s: Int, d: DeckUi, vm: DjViewModel, modifier: Modifier) {
    val on = !d.muted[s]
    val solo = d.solo[s]
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .clip(shape)
            .background(if (on) STEM_COLORS[s] else STEM_COLORS[s].copy(alpha = 0.18f))
            .border(if (solo) 3.dp else 1.dp, if (solo) Color.White else STEM_COLORS[s].copy(alpha = if (on) 0f else 0.7f), shape)
            .combinedClickable(
                onClick = { vm.toggleMute(i, s) },
                onLongClick = {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    vm.toggleSolo(i, s)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        StemIcon(s, if (on) Color(0xFF0F1115) else STEM_COLORS[s], Modifier.size(26.dp))
        // Solo badge in the corner.
        if (solo) Box(
            Modifier.align(Alignment.TopEnd).padding(3.dp).size(16.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .background(Color.White),
            contentAlignment = Alignment.Center,
        ) { Text("S", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF0F1115)) }
    }
}

/** Progress bar you can tap or drag along to jump; played part in the deck colour. */
@Composable
internal fun SeekBar(d: DeckUi, accent: Color, onSeek: (Float) -> Unit, modifier: Modifier) {
    val seek by rememberUpdatedState(onSeek)
    Canvas(
        modifier
            .semantics { contentDescription = "播放位置" }
            .pointerInput(Unit) { detectTapGestures { seek((it.x / size.width).coerceIn(0f, 1f)) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ -> change.consume(); seek((change.position.x / size.width).coerceIn(0f, 1f)) }
            },
    ) {
        if (size.width < 2f || size.height < 2f) return@Canvas
        val f = if (d.duration > 0) (d.position / d.duration).coerceIn(0f, 1f) else 0f
        val barH = size.height * 0.45f
        val top = (size.height - barH) / 2f
        drawRoundRect(Color(0xFF2C313B), topLeft = Offset(0f, top), size = Size(size.width, barH), cornerRadius = CornerRadius(barH / 2, barH / 2))
        drawRoundRect(accent.copy(alpha = 0.8f), topLeft = Offset(0f, top), size = Size(size.width * f, barH), cornerRadius = CornerRadius(barH / 2, barH / 2))
        // Bar lines from the beat grid (every 4 beats; brighter every 16).
        if (d.duration > 0 && d.beats.isNotEmpty()) {
            var k = d.downbeat
            while (k < d.beats.size) {
                val x = size.width * (d.beats[k] / d.duration).toFloat()
                val phrase = ((k - d.downbeat) / 4) % 4 == 0
                drawRect(Color.White.copy(alpha = if (phrase) 0.35f else 0.12f), topLeft = Offset(x, top - 3f),
                    size = Size(if (phrase) 2f else 1f, barH + 6f))
                k += 4
            }
        }
        // Loop region
        if (d.duration > 0 && d.loopStart >= 0f && d.loopEnd > d.loopStart) {
            val x0 = size.width * (d.loopStart / d.duration).coerceIn(0f, 1f)
            val x1 = size.width * (d.loopEnd / d.duration).coerceIn(0f, 1f)
            drawRect(Color(0xFF30A46C).copy(alpha = 0.35f), topLeft = Offset(x0, 0f), size = Size((x1 - x0).coerceAtLeast(2f), size.height))
            drawRect(Color(0xFF30A46C), topLeft = Offset(x0, 0f), size = Size(2f, size.height))
            drawRect(Color(0xFF30A46C), topLeft = Offset(x1 - 2f, 0f), size = Size(2f, size.height))
        }
        drawRect(Color.White, topLeft = Offset(size.width * f - 2f, 0f), size = Size(4f, size.height))
        // CUE point
        if (d.duration > 0 && d.cue > 0f) {
            val x = size.width * (d.cue / d.duration).coerceIn(0f, 1f)
            drawRect(Color(0xFFF5A524), topLeft = Offset(x - 1.5f, 0f), size = Size(3f, size.height))
        }
    }
}

/**
 * Touch platter. Scratch mode: the record stops under the finger and follows
 * it (backwards too); let go and it plays on. Nudge mode: turning speeds up or
 * slows down for as long as you turn, to line up the beats.
 */
@Composable
private fun JogWheel(i: Int, d: DeckUi, vm: DjViewModel, scratchMode: Boolean, modifier: Modifier) {
    var touching by remember { mutableStateOf(false) }
    val accent = DECK_ACCENT[i]
    val angle = (d.position / SECONDS_PER_TURN * 360f) % 360f
    Canvas(
        modifier
            .aspectRatio(1f)
            .semantics { contentDescription = "Deck ${if (i == 0) "A" else "B"} 轉盤" }
            .pointerInput(scratchMode) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val c = Offset(size.width / 2f, size.height / 2f)
                    fun angleOf(p: Offset) = atan2(p.y - c.y, p.x - c.x)
                    var lastA = angleOf(down.position)
                    var lastT = down.uptimeMillis
                    var v = 0f
                    touching = true
                    if (scratchMode) vm.scratchStart(i)
                    while (true) {
                        val ev = withTimeoutOrNull(40) { awaitPointerEvent() }
                        if (ev == null) {  // finger resting: the record stands still / no nudge
                            v = 0f
                            if (scratchMode) vm.scratchVelocity(i, 0f) else vm.bend(i, 1f)
                            continue
                        }
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        val a = angleOf(ch.position)
                        var da = a - lastA
                        if (da > PI) da -= (2 * PI).toFloat()
                        if (da < -PI) da += (2 * PI).toFloat()
                        val dt = (ch.uptimeMillis - lastT).coerceAtLeast(1L) / 1000f
                        // clockwise = forwards; one turn = SECONDS_PER_TURN of audio
                        val raw = (da / (2 * PI).toFloat()) * SECONDS_PER_TURN / dt
                        v = 0.5f * v + 0.5f * raw
                        if (scratchMode) vm.scratchVelocity(i, v)
                        else vm.bend(i, 1f + (v * 0.05f).coerceIn(-0.15f, 0.15f))
                        ch.consume()
                        lastA = a
                        lastT = ch.uptimeMillis
                    }
                    touching = false
                    if (scratchMode) vm.scratchEnd(i) else vm.bend(i, 1f)
                }
            },
    ) {
        val r = min(size.width, size.height) / 2f
        val c = center
        drawCircle(Color(0xFF232730), r, c)
        if (touching) drawCircle(accent, r - 2f, c, style = Stroke(width = 6f))
        val platter = r * 0.9f
        drawCircle(Color(0xFF14161B), platter, c)
        var g = platter * 0.95f
        while (g > platter * 0.4f) {
            drawCircle(Color(0xFF20242C), g, c, style = Stroke(width = 1.5f))
            g -= platter * 0.06f
        }
        rotate(angle, c) {
            drawRoundRect(Color(0xFFF1F2F4), topLeft = Offset(c.x - 3f, c.y - platter + 6f), size = Size(6f, platter * 0.22f),
                cornerRadius = CornerRadius(3f, 3f))
        }
        drawCircle(accent, platter * 0.32f, c)
        drawCircle(Color(0xFF0F1115), platter * 0.04f, c)
    }
}

@Composable
private fun MixerPanel(state: DjUiState, vm: DjViewModel, modifier: Modifier) {
    Card(modifier, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxSize().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("混音", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (i in 0..1) {
                    val d = state.decks[i]
                    Column(Modifier.fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            LevelMeter(d.peak, Modifier.width(6.dp).fillMaxHeight())
                            VerticalFader(
                                value = d.volume, valueRange = 0f..1f, onValueChange = { vm.setVolume(i, it) },
                                topIsMax = true, description = "Deck ${if (i == 0) "A" else "B"} 音量",
                                modifier = Modifier.width(40.dp).fillMaxHeight(),
                            )
                        }
                        Text(if (i == 0) "A" else "B", fontWeight = FontWeight.Bold, color = DECK_ACCENT[i])
                    }
                }
            }
            Text("Crossfader", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(value = state.crossfader, onValueChange = vm::setCrossfader)
            TextButton(onClick = { vm.setCrossfader(0.5f) }) { Text("置中") }
        }
    }
}

@Composable
private fun LevelMeter(peak: Float, modifier: Modifier) {
    Canvas(modifier) {
        drawRoundRect(Color(0xFF14161B), cornerRadius = CornerRadius(3f, 3f))
        val h = size.height * peak.coerceIn(0f, 1f)
        drawRoundRect(if (peak > 0.95f) Color(0xFFE5484D) else Color(0xFF30A46C),
            topLeft = Offset(0f, size.height - h), size = Size(size.width, h), cornerRadius = CornerRadius(3f, 3f))
    }
}

/** Vertical fader: drag or tap. [topIsMax] = false puts the maximum at the bottom (CDJ pitch fader). */
@Composable
private fun VerticalFader(
    value: Float, valueRange: ClosedFloatingPointRange<Float>, onValueChange: (Float) -> Unit,
    topIsMax: Boolean, description: String, modifier: Modifier, centerMark: Boolean = false,
) {
    var height by remember { mutableStateOf(1f) }
    val onChange by rememberUpdatedState(onValueChange)
    val range by rememberUpdatedState(valueRange)
    fun toValue(y: Float): Float {
        val f = (y / height).coerceIn(0f, 1f)
        val t = if (topIsMax) 1f - f else f
        return range.start + t * (range.endInclusive - range.start)
    }
    val span = valueRange.endInclusive - valueRange.start
    val t = if (span > 0) (value - valueRange.start) / span else 0.5f
    val frac = if (topIsMax) 1f - t else t
    Canvas(
        modifier
            .onSizeChanged { height = it.height.toFloat().coerceAtLeast(1f) }
            .semantics { contentDescription = description }
            .pointerInput(topIsMax) { detectTapGestures { onChange(toValue(it.y)) } }
            .pointerInput(topIsMax) {
                detectVerticalDragGestures { change, _ -> change.consume(); onChange(toValue(change.position.y)) }
            },
    ) {
        // The layout can squeeze a fader to (almost) nothing, e.g. for a frame while the
        // window resizes: shrink the thumb with it instead of crashing on an empty range.
        if (size.height < 4f || size.width < 4f) return@Canvas
        drawRoundRect(Color(0xFF14161B), cornerRadius = CornerRadius(24f, 24f))
        drawRect(Color(0xFF2C313B), topLeft = Offset(size.width / 2f - 1.5f, 16f), size = Size(3f, (size.height - 32f).coerceAtLeast(0f)))
        if (centerMark) drawRect(Color(0xFF3A404C), topLeft = Offset(8f, size.height / 2f - 1f), size = Size(size.width - 16f, 2f))
        val thumbH = minOf(56f, size.height / 3f)
        val y = (frac.coerceIn(0f, 1f) * size.height).coerceIn(thumbH / 2f, size.height - thumbH / 2f)
        drawRoundRect(Color(0xFFF1F2F4), topLeft = Offset(4f, y - thumbH / 2f), size = Size(size.width - 8f, thumbH),
            cornerRadius = CornerRadius(14f, 14f))
    }
}
