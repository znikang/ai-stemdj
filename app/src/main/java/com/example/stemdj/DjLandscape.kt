package com.example.stemdj

import androidx.compose.foundation.Canvas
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

/** Stem pads are narrow (3 + solo per row): the default 24 dp padding clipped 2-character labels. */
private val PAD_PADDING = androidx.compose.foundation.layout.PaddingValues(horizontal = 2.dp)

/** One platter turn = 1.8 s of audio (33 1/3 rpm), like a real record. */
private const val SECONDS_PER_TURN = 1.8f
private val DECK_ACCENT = listOf(Color(0xFF5B8CFF), Color(0xFF4CC38A))

/**
 * Unfolded Fold in landscape: Deck A on the left, Deck B on the right (mirrored),
 * mixer in the middle. Tempo faders and CUE sit on the outer edges, in reach of
 * the thumbs holding the phone.
 */
@Composable
fun DjLandscape(state: DjUiState, vm: DjViewModel, onImport: (Int) -> Unit) {
    Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DeckPanel(0, state.decks[0], state.engine, vm, mirrored = false, onImport = { onImport(0) }, modifier = Modifier.weight(1f).fillMaxHeight())
        MixerPanel(state, vm, Modifier.width(150.dp).fillMaxHeight())
        DeckPanel(1, state.decks[1], state.engine, vm, mirrored = true, onImport = { onImport(1) }, modifier = Modifier.weight(1f).fillMaxHeight())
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
                      onImport: () -> Unit, modifier: Modifier) {
    Card(modifier, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Header: letter, title, remaining time, import.
            MirrorRow(mirrored, Modifier.fillMaxWidth(), 10,
                { Text(if (i == 0) "A" else "B", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = DECK_ACCENT[i]) },
                {
                    Column(Modifier.weight(1f)) {
                        Text(d.title.ifEmpty { "（空）" }, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                            textAlign = if (mirrored) TextAlign.End else TextAlign.Start, modifier = Modifier.fillMaxWidth())
                        Text(d.engine?.label.orEmpty(), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                            textAlign = if (mirrored) TextAlign.End else TextAlign.Start, modifier = Modifier.fillMaxWidth())
                    }
                },
                { if (d.status == DeckStatus.Ready) Text("-" + fmt((d.duration - d.position).coerceAtLeast(0f)), style = MaterialTheme.typography.titleLarge) },
                { TextButton(onClick = onImport, enabled = d.status != DeckStatus.Separating) { Text("匯入") } },
            )
            when (d.status) {
                DeckStatus.Empty -> Text("按「匯入」選一首歌", color = MaterialTheme.colorScheme.onSurfaceVariant)
                DeckStatus.Separating -> {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${d.stage} ${(d.progress * 100).toInt()}%")
                    TextButton(onClick = { vm.cancelSeparation() }) { Text("取消") }
                }
                DeckStatus.Loading -> { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(d.stage) }
                DeckStatus.Error -> Text("錯誤：${d.error}", color = MaterialTheme.colorScheme.error)
                DeckStatus.Ready -> ReadyDeck(i, d, current, vm, mirrored)
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ReadyDeck(i: Int, d: DeckUi, current: Engine, vm: DjViewModel, mirrored: Boolean) {
    Slider(
        value = if (d.duration > 0) (d.position / d.duration).coerceIn(0f, 1f) else 0f,
        onValueChange = { vm.seek(i, it) },
    )
    LyricsBar(i, d, vm)

    // Tempo fader (outer edge) + jog wheel.
    var range by remember { mutableStateOf(0.08f) }
    var scratchMode by remember { mutableStateOf(true) }
    MirrorRow(mirrored, Modifier.fillMaxWidth().weight(1f), 12,
        {
            // Kept short so the fader gets the height: on the unfolded inner screen in
            // landscape the deck only has ~170 dp left here.
            Column(Modifier.width(76.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // Tap the readout to go back to 0 %.
                Text(String.format(Locale.US, "%+.1f%%", (d.tempo - 1f) * 100), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.clickable { vm.setTempo(i, 1f) }.padding(vertical = 2.dp))
                // CDJ convention: towards you (down) = faster.
                VerticalFader(
                    value = d.tempo.coerceIn(1f - range, 1f + range), valueRange = (1f - range)..(1f + range),
                    onValueChange = { vm.setTempo(i, it) }, topIsMax = false,
                    description = "Deck ${if (i == 0) "A" else "B"} 速度",
                    modifier = Modifier.width(52.dp).weight(1f),
                    centerMark = true,
                )
                OutlinedButton(
                    onClick = {
                        range = when (range) { 0.08f -> 0.16f; 0.16f -> 0.5f; else -> 0.08f }
                        val c = d.tempo.coerceIn(1f - range, 1f + range)
                        if (c != d.tempo) vm.setTempo(i, c)
                    },
                    modifier = Modifier.height(36.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                ) { Text("±${(range * 100).toInt()}%") }
            }
        },
        {
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
                // Square that fits the space left (height first): a full-width square
                // was taller than the space and drew over the lyrics and the chips.
                JogWheel(i, d, vm, scratchMode, Modifier.weight(1f).aspectRatio(1f, matchHeightConstraintsFirst = true))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = d.keylock, onClick = { vm.setKeylock(i, !d.keylock) }, label = { Text("Keylock") })
                    FilterChip(selected = scratchMode, onClick = { scratchMode = true }, label = { Text("刮盤") })
                    FilterChip(selected = !scratchMode, onClick = { scratchMode = false }, label = { Text("微調") })
                }
            }
        },
    )

    // Stem pads (3 per row) with a small solo button each.
    for (row in (0 until d.stems).chunked(3)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in row) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val on = !d.muted[s]
                    val mod = Modifier.weight(1f).height(52.dp)
                    if (on) {
                        Button(onClick = { vm.toggleMute(i, s) }, modifier = mod, shape = RoundedCornerShape(12.dp),
                            contentPadding = PAD_PADDING,
                            colors = ButtonDefaults.buttonColors(containerColor = STEM_COLORS[s])) { Text(STEM_LABELS[s], maxLines = 1, softWrap = false) }
                    } else {
                        OutlinedButton(onClick = { vm.toggleMute(i, s) }, modifier = mod, shape = RoundedCornerShape(12.dp),
                            contentPadding = PAD_PADDING) {
                            Text(STEM_LABELS[s], maxLines = 1, softWrap = false)
                        }
                    }
                    FilterChip(selected = d.solo[s], onClick = { vm.toggleSolo(i, s) }, label = { Text("S") },
                        modifier = Modifier.height(52.dp))
                }
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

    // CUE outside, PLAY inside.
    MirrorRow(mirrored, Modifier.fillMaxWidth(), 10,
        {
            OutlinedButton(onClick = { vm.cue(i) }, modifier = Modifier.weight(1f).height(64.dp), shape = RoundedCornerShape(16.dp)) {
                Text("CUE", style = MaterialTheme.typography.titleMedium, color = Color(0xFFF5A524))
            }
        },
        {
            Button(onClick = { vm.togglePlay(i) }, modifier = Modifier.weight(1f).height(64.dp), shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DECK_ACCENT[i])) {
                Text(if (d.playing) "暫停" else "播放", style = MaterialTheme.typography.titleMedium, color = Color(0xFF0F1115))
            }
        },
    )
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
