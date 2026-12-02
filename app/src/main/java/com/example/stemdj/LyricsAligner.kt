package com.example.stemdj

import android.os.Build
import java.text.Normalizer

/** A word (or token) Whisper heard, seconds. */
data class HeardWord(val text: String, val start: Double, val end: Double)

/** One Whisper segment: its text and timed words. */
data class HeardSegment(val text: String, val words: List<HeardWord>)

/** A lyric line with per-unit timing (ms). */
data class AlignedLine(val timeMs: Long, val text: String, val words: List<LyricWord>)

/**
 * Lines up lyric text with what Whisper heard in the vocals (edit-distance DP
 * over units: each CJK character, each Latin word). Same algorithm as the Mac
 * and iPhone apps (LyricsAligner.swift).
 */
object LyricsAligner {
    private val s2t by lazy {
        if (Build.VERSION.SDK_INT >= 29) runCatching { android.icu.text.Transliterator.getInstance("Traditional-Simplified") }.getOrNull()
        else null
    }

    /** Matching key: NFKC, lower case, katakana -> hiragana, traditional -> simplified. */
    fun normalize(s: String): String {
        var t = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
        t = buildString(t.length) { for (c in t) append(if (c in 'ァ'..'ヶ') c - 0x60 else c) }
        s2t?.let { t = it.transliterate(t) }
        return t
    }

    fun isCJK(c: Char): Boolean {
        val v = c.code
        return v in 0x3040..0x30FF || v in 0x3400..0x4DBF || v in 0x4E00..0x9FFF ||
            v in 0xF900..0xFAFF || v in 0xAC00..0xD7AF || v in 0xFF66..0xFF9D
    }

    /** (display, key) units: each CJK character, each Latin / number word. */
    fun units(text: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val memo = HashMap<String, String>()
        fun key(u: String) = memo.getOrPut(u) { normalize(u) }
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) { out += word.toString() to key(word.toString()); word.clear() }
        }
        for (c in text) {
            when {
                isCJK(c) -> { flush(); out += c.toString() to key(c.toString()) }
                c.isLetterOrDigit() || c == '\'' -> word.append(c)
                else -> flush()
            }
        }
        flush()
        return out
    }

    class Result(val lines: List<AlignedLine>, val matched: Double)

    /** Per line: heard start minus LRC start (s), null for a line not heard. */
    private fun lineOffsets(count: Int, lrcTimes: List<Long>, heardStart: (Int) -> Double?): Array<Double?> =
        Array(count) { li -> heardStart(li)?.minus(lrcTimes[li] / 1000.0) }

    /**
     * Per line, the offset most heard lines around it agree on (within 1 s): the
     * lines up to 4 away, or the 3 nearest heard on each side when there are fewer.
     * A few wrongly matched lines (a chorus matched to another repeat) are outvoted.
     */
    fun localOffsets(off: Array<Double?>): DoubleArray {
        val heard = off.indices.filter { off[it] != null }
        if (heard.isEmpty()) return DoubleArray(off.size)
        return DoubleArray(off.size) { li ->
            var near = heard.filter { kotlin.math.abs(it - li) <= 4 }
            if (near.size < 3) near = heard.sortedBy { kotlin.math.abs(it - li) }.take(6)
            val v = near.map { off[it]!! }
            val best = v.maxByOrNull { c -> v.count { kotlin.math.abs(it - c) <= 1.0 } }!!
            val agree = v.filter { kotlin.math.abs(it - best) <= 1.0 }.sorted()
            agree[agree.size / 2]
        }
    }

    /**
     * Offsets for every line: heard lines keep theirs; an unheard line takes the
     * previous heard line's, unless the biggest LRC gap between those two heard
     * lines comes before it (a solo / MC that is longer or shorter live): then
     * the next heard line's.
     */
    fun fillOffsets(off: Array<Double?>, lrcTimes: List<Long>): DoubleArray {
        val heard = off.indices.filter { off[it] != null }
        if (heard.isEmpty()) return DoubleArray(off.size)
        return DoubleArray(off.size) { li ->
            off[li] ?: run {
                val p = heard.lastOrNull { it < li }
                val q = heard.firstOrNull { it > li }
                when {
                    p == null -> off[q!!]!!
                    q == null -> off[p]!!
                    kotlin.math.abs(off[p]!! - off[q]!!) <= 1.0 -> off[p]!!
                    else -> {
                        val gapAt = (p until q).maxByOrNull { lrcTimes[it + 1] - lrcTimes[it] }!!
                        if (gapAt < li) off[q]!! else off[p]!!
                    }
                }
            }
        }
    }

    /** Per line: its earliest unit time, null when none. */
    private fun heardLineStart(unitLine: List<Int>, matched: Array<Double?>, count: Int): Array<Double?> {
        val out = arrayOfNulls<Double>(count)
        for (k in unitLine.indices) {
            val t = matched[k] ?: continue
            val li = unitLine[k]
            if (out[li] == null || t < out[li]!!) out[li] = t
        }
        return out
    }

    /**
     * Line starts from the LRC: each line at its LRC time plus the offset the heard
     * lines around it agree on (localOffsets), not at its own heard start. When the
     * LRC fits the recording its times are better than any one recognised line
     * (a misheard first word, a stray match pulls a line 1-2 s off); a stretch the
     * recording shifts as a whole (a live solo, an LRC that drifts) still moves,
     * because several neighbours agree on it. Each line's units move with it.
     */
    private fun snapToLrc(unitLine: List<Int>, times: Array<Double?>, lrcTimes: List<Long>, count: Int, heardStart: Array<Double?>) {
        val off = Array(count) { li -> heardStart[li]?.minus(lrcTimes[li] / 1000.0) }
        if (off.count { it != null } < 3) return
        val local = localOffsets(off)
        // heard lines: what their neighbours agree on; unheard: a neighbour's (fillOffsets
        // keeps them on their side of a solo)
        val smooth = fillOffsets(Array(count) { if (off[it] != null) local[it] else null }, lrcTimes)
        val target = DoubleArray(count) { lrcTimes[it] / 1000.0 + smooth[it] }
        val first = IntArray(count) { -1 }
        for (k in unitLine.indices) if (first[unitLine[k]] < 0) first[unitLine[k]] = k
        for (li in 0 until count) {
            val f = first[li]
            if (f < 0) continue
            val delta = target[li] - times[f]!!
            for (k in unitLine.indices) if (unitLine[k] == li) times[k] = times[k]!! + delta
        }
        // A line must end before the next one starts: squeeze its tail.
        for (li in 0 until count) {
            val nextStart = (li + 1 until count).firstOrNull { first[it] >= 0 }?.let { target[it] } ?: continue
            val idx = unitLine.indices.filter { unitLine[it] == li }
            if (idx.isEmpty()) continue
            val start = times[idx.first()]!!
            val end = times[idx.last()]!!
            val room = nextStart - 0.1 - start
            if (end - start > room && room > 0) {
                val scale = room / (end - start)
                for (k in idx) times[k] = start + (times[k]!! - start) * scale
            }
        }
    }

    fun align(lines: List<String>, lrcTimes: List<Long>?, heard: List<HeardWord>): Result {
        data class LU(val disp: String, val key: String, val line: Int)
        data class HU(val key: String, val t: Double, val d: Double)
        val lu = lines.flatMapIndexed { li, l -> units(l).map { LU(it.first, it.second, li) } }
        val heardUnits = heard.flatMap { w ->
            val us = units(w.text)
            if (us.isEmpty()) emptyList() else {
                val step = maxOf(0.01, (w.end - w.start) / us.size)
                us.mapIndexed { k, u -> HU(u.second, w.start + k * step, step) }
            }
        }
        // Whisper sometimes stamps a run of words with (nearly) the same time: tokens
        // squeezed at the end of a segment. They carry no real timing; matching them
        // piles whole lines onto one instant. Leave them out.
        val keep = BooleanArray(heardUnits.size) { true }
        var a = 0
        while (a < heardUnits.size) {
            var e = a
            while (e + 1 < heardUnits.size && heardUnits[e + 1].t - heardUnits[e].t < 0.04) e++
            if (e - a + 1 >= 3) for (x in a..e) keep[x] = false
            a = e + 1
        }
        val hu = heardUnits.filterIndexed { k, _ -> keep[k] }
        val n = lu.size
        val m = hu.size

        // Edit-distance alignment of lyric units to heard units. `allowed` (lyric
        // unit, heard time) limits where a unit may match.
        class Match(val times: Array<Double?>, val durs: Array<Double?>, val count: Int)
        fun match(allowed: ((Int, Double) -> Boolean)?): Match {
            val times = arrayOfNulls<Double>(n)
            val durs = arrayOfNulls<Double>(n)
            var count = 0
            if (n == 0 || m == 0) return Match(times, durs, 0)
            fun same(i: Int, j: Int) = lu[i].key == hu[j].key && (allowed == null || allowed(i, hu[j].t))
            val w = m + 1
            val cost = IntArray((n + 1) * w)
            val dir = ByteArray((n + 1) * w)  // 0 diag, 1 up (skip lyric), 2 left (skip heard)
            for (i in 1..n) { cost[i * w] = i; dir[i * w] = 1 }
            for (j in 1..m) { cost[j] = j; dir[j] = 2 }
            for (i in 1..n) for (j in 1..m) {
                val d = cost[(i - 1) * w + j - 1] + if (same(i - 1, j - 1)) 0 else 1
                val u = cost[(i - 1) * w + j] + 1
                val l = cost[i * w + j - 1] + 1
                // Ties go to skipping the lyric unit: a heard unit then matches the
                // earliest lyric unit it can (not a later repeat of the same word).
                if (u <= d && u <= l) { cost[i * w + j] = u; dir[i * w + j] = 1 }
                else if (d <= l) { cost[i * w + j] = d; dir[i * w + j] = 0 }
                else { cost[i * w + j] = l; dir[i * w + j] = 2 }
            }
            var i = n
            var j = m
            while (i > 0 && j > 0) {
                when (dir[i * w + j].toInt()) {
                    0 -> {
                        if (same(i - 1, j - 1)) { times[i - 1] = hu[j - 1].t; durs[i - 1] = hu[j - 1].d; count++ }
                        i--; j--
                    }
                    1 -> i--
                    else -> j--
                }
            }
            return Match(times, durs, count)
        }

        var r = match(null)
        // With LRC line times, match again with each unit kept near its line's slot:
        // repeated lyrics (a chorus) can otherwise match the wrong repeat. The slots
        // move by the offset between the LRC and this recording — not one offset for
        // the whole song: a live version's solo, MC or extended intro shifts everything
        // after it. So each line uses the offset its neighbours agree on (see localOffsets).
        val hasLrc = lrcTimes != null && lrcTimes.size >= lines.size
        var lineOff = DoubleArray(lines.size)
        if (hasLrc) {
            val first = localOffsets(lineOffsets(lines.size, lrcTimes!!) { li -> (0 until n).filter { lu[it].line == li }.mapNotNull { r.times[it] }.minOrNull() })
            r = match { k, t ->
                val li = lu[k].line
                val off = first[li]
                val start = lrcTimes[li] / 1000.0 + off
                val end = (if (li + 1 < lrcTimes.size) lrcTimes[li + 1] / 1000.0 else lrcTimes[li] / 1000.0 + 20) + off
                t >= start - 4 && t <= end + 4
            }
            // The final offsets: each heard line its own; an unheard one takes a neighbour's
            // (the one on its side of the biggest LRC gap between them: where a solo is).
            val heardOff = lineOffsets(lines.size, lrcTimes) { li -> (0 until n).filter { lu[it].line == li }.mapNotNull { r.times[it] }.minOrNull() }
            lineOff = fillOffsets(heardOff, lrcTimes)
        }
        val times = r.times
        val durs = r.durs
        val matched = r.count

        // Unmatched units: a line with no match at all goes to its LRC time (when
        // there is one), its characters spread over the time it has (see pace);
        // otherwise between matched neighbours (staying next to their own line across
        // a pause), else spread evenly.
        val known = times.indices.filter { times[it] != null }
        val matchedLines = known.map { lu[it].line }.toSet()
        // Seconds per unit for an unheard line starting at [start]: the time until the
        // next heard unit / the next line's LRC time (minus a short gap), shared by its
        // units — 0.15..0.6 s each, so it neither races ahead of a slow song (a fixed
        // 0.25 s did) nor crawls through an instrumental break.
        fun pace(line: Int, start: Double, q: Int?): Double {
            val count = lu.count { it.line == line }.coerceAtLeast(1)
            var room = Double.MAX_VALUE
            if (q != null) room = times[q]!! - start
            if (lrcTimes != null && line + 1 < lrcTimes.size && line + 1 < lineOff.size) room = minOf(room, lrcTimes[line + 1] / 1000.0 + lineOff[line + 1] - start)
            return if (room == Double.MAX_VALUE) 0.3 else ((room - 0.3) / count).coerceIn(0.15, 0.6)
        }
        for (k in 0 until n) {
            if (times[k] != null) continue
            val p = known.lastOrNull { it < k }
            val q = known.firstOrNull { it > k }
            times[k] = when {
                lrcTimes != null && lu[k].line < lrcTimes.size && lu[k].line !in matchedLines -> {
                    val first = lu.indexOfFirst { it.line == lu[k].line }
                    val before = known.lastOrNull { it < first }
                    var start = lrcTimes[lu[k].line] / 1000.0 + lineOff[lu[k].line]
                    if (before != null) start = maxOf(start, times[before]!! + 0.05)
                    var t = start + pace(lu[k].line, start, q) * (k - first)
                    if (q != null) t = minOf(t, times[q]!! - 0.05)
                    maxOf(0.0, t)
                }
                p != null && q != null -> {
                    val tp = times[p]!!
                    val tq = times[q]!!
                    val lerp = tp + (tq - tp) * (k - p) / (q - p)
                    val sameP = lu[p].line == lu[k].line
                    val sameQ = lu[q].line == lu[k].line
                    when {
                        sameP && !sameQ -> minOf(lerp, tp + 0.3 * (k - p))
                        sameQ && !sameP -> maxOf(lerp, tq - 0.3 * (q - k))
                        else -> lerp
                    }
                }
                lrcTimes != null && lu[k].line < lrcTimes.size -> {
                    val first = lu.indexOfFirst { it.line == lu[k].line }
                    val start = lrcTimes[lu[k].line] / 1000.0 + (lineOff.getOrNull(lu[k].line) ?: 0.0)
                    start + pace(lu[k].line, start, q) * (k - first)
                }
                p != null -> times[p]!! + 0.3 * (k - p)
                q != null -> maxOf(0.0, times[q]!! - 0.3 * (q - k))
                else -> 0.3 * k
            }
        }
        for (k in 1 until n) if (times[k]!! < times[k - 1]!!) times[k] = times[k - 1]
        if (hasLrc) {
            // Each line's start as placed (its leading unheard units filled in), for the
            // lines that were heard at all; unheard ones get a neighbour's offset.
            val start = heardLineStart(lu.map { it.line }, times, lines.size)
            for (li in start.indices) if (li !in matchedLines) start[li] = null
            snapToLrc(lu.map { it.line }, times, lrcTimes!!, lines.size, start)
        }

        val out = mutableListOf<AlignedLine>()
        for ((li, text) in lines.withIndex()) {
            val idx = lu.indices.filter { lu[it].line == li }
            if (idx.isEmpty()) {
                val t = lrcTimes?.getOrNull(li) ?: (out.lastOrNull()?.timeMs?.plus(2000) ?: 0L)
                out += AlignedLine(t, text, emptyList())
                continue
            }
            val words = idx.mapIndexed { pos, k ->
                val t = times[k]!!
                val nextT = if (pos + 1 < idx.size) times[idx[pos + 1]]!! else t + (durs[k] ?: 0.3)
                val d = minOf(maxOf(0.05, nextT - t), maxOf(0.05, durs[k] ?: 0.6) * 3)
                LyricWord((t * 1000).toLong(), (d * 1000).toLong(), lu[k].disp)
            }
            out += AlignedLine(words.first().timeMs, text, words)
        }
        return Result(out, if (n > 0) matched.toDouble() / n else 0.0)
    }

    /** Lines straight from what Whisper heard (no lyrics anywhere). */
    fun linesFromWhisper(segments: List<HeardSegment>): List<AlignedLine> = segments.mapNotNull { s ->
        val text = s.text.trim()
        val first = s.words.firstOrNull() ?: return@mapNotNull null
        if (text.isEmpty()) return@mapNotNull null
        AlignedLine((first.start * 1000).toLong(), text, s.words.map {
            LyricWord((it.start * 1000).toLong(), (maxOf(0.05, it.end - it.start) * 1000).toLong(), it.text.trim())
        })
    }

    /** 0…1: how much of `a` also appears, in order, in `b`. */
    fun similarity(a: String, b: String): Double {
        val ua = units(a).map { it.second }
        val ub = units(b).map { it.second }
        if (ua.isEmpty() || ub.isEmpty()) return 0.0
        var prev = IntArray(ub.size + 1)
        for (x in ua) {
            val cur = IntArray(ub.size + 1)
            for ((j, y) in ub.withIndex()) cur[j + 1] = if (x == y) prev[j] + 1 else maxOf(prev[j + 1], cur[j])
            prev = cur
        }
        return prev[ub.size].toDouble() / ua.size
    }

    /** Main language of a lyrics text (kana -> ja, hangul -> ko, han -> zh, else en); null: detect. */
    fun language(text: String): String? {
        var kana = 0; var hangul = 0; var han = 0; var latin = 0
        for (c in text) {
            when (c.code) {
                in 0x3040..0x30FF -> kana++
                in 0xAC00..0xD7AF -> hangul++
                in 0x4E00..0x9FFF, in 0x3400..0x4DBF -> han++
                in 0x41..0x5A, in 0x61..0x7A -> latin++
            }
        }
        val cjk = kana + hangul + han
        if (cjk == 0) return if (latin > 0) "en" else null
        if (kana * 10 >= cjk) return "ja"
        if (hangul > han) return "ko"
        return if (cjk * 3 >= latin) "zh" else "en"
    }
}
