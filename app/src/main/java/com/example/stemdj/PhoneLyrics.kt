package com.example.stemdj

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.io.IOException

/**
 * Word-timed lyrics on the phone (SenseVoice on the CPU), the same steps as the
 * Mac / iPhone apps:
 *   1. LRCLIB lyrics (already found, or by the song's tags)
 *   2. the recognizer listens to the separated vocals -> words with times
 *   3. the lyric text is aligned to what was heard -> per-word timing that
 *      fits this recording (live / edited versions too)
 *   4. no lyrics / wrong song: heard lines -> Genius -> LRCLIB
 *   5. still nothing: the recognised text itself
 */
class PhoneLyrics(
    private val context: Context,
    /** The recognizer (StemDJ: SenseVoice in its own process, see SenseVoiceProcess). */
    private val asr: Asr,
) {
    /** A speech recognizer giving JSON [{"text", "words": [{"w", "s", "e"}]}] (see sensevoice_jni.cpp). */
    interface Asr {
        val label: String
        val sizeMb: Int
        val ready: Boolean
        fun download(onProgress: (Float) -> Unit)
        fun transcribe(wav: File, language: String?): String
        fun release()
        /** How far a running transcribe is, 0..100, or -1 when it can't tell. */
        fun progress(): Int = -1
    }

    /** How much of the lyrics the last make() matched to what was heard (0..1), and the seconds it listened. */
    var lastMatched = 0.0
        private set
    var lastListenSeconds = 0.0
        private set

    private val lock = Any()

    /** The recognizer on a WAV (the vocals stem, or the mix). Blocking: background thread. */
    fun transcribe(wav: File, language: String?): List<HeardSegment> = synchronized(lock) {
        val json = asr.transcribe(wav, language)
        val a = JSONArray(json)
        val special = Regex("<\\|[^|]*\\|>|\\[_[A-Z]+_?\\d*\\]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val wa = o.getJSONArray("words")
            // Tokens -> words: a token starting with a space starts a new Latin word.
            val words = mutableListOf<HeardWord>()
            for (k in 0 until wa.length()) {
                val w = wa.getJSONObject(k)
                val raw = w.getString("w").replace(special, "")
                if (raw.isBlank()) continue
                val s = w.getDouble("s")
                val e = w.getDouble("e")
                val prev = words.lastOrNull()
                val cjk = raw.trim().firstOrNull()?.let(LyricsAligner::isCJK) ?: false
                if (prev != null && !raw.startsWith(" ") && !cjk && prev.text.lastOrNull()?.let(LyricsAligner::isCJK) == false) {
                    words[words.size - 1] = HeardWord(prev.text + raw, prev.start, e)
                } else {
                    words += HeardWord(raw.trim(), s, e)
                }
            }
            val text = o.getString("text").replace(special, "").trim()
            if (text.isEmpty() || words.isEmpty()) null else HeardSegment(text, words)
        }
    }

    /**
     * What was sung. One language for the whole song, except lyrics that mix it with
     * English lines (a Japanese song with an English chorus...): heard in both, and
     * each LRC line takes the words of its own language — forced to Japanese, the
     * English comes out as katakana and matches nothing.
     */
    private fun listen(wav: File, lines: List<String>, times: List<Long>?, status: (String) -> Unit): List<HeardSegment> {
        val main = LyricsAligner.language(lines.joinToString(" "))
        val english = lines.map { LyricsAligner.language(it) == "en" }
        val mixed = main != null && main != "en" && times != null && times.size == lines.size &&
            english.count { it } >= 2 && english.count { !it } >= 2
        val heard = transcribe(wav, main)
        if (!mixed) return heard
        status("${asr.label} 再聽英文段落…")
        val heardEn = transcribe(wav, "en")
        val starts = times!!.map { it / 1000.0 }
        // The line sung at t (the LRC line that started last; a little early counts).
        fun englishAt(t: Double): Boolean {
            val i = starts.indexOfLast { it <= t + 0.3 }
            return i >= 0 && english[i]
        }
        fun keep(segs: List<HeardSegment>, en: Boolean) = segs.mapNotNull { seg ->
            val w = seg.words.filter { englishAt(it.start) == en }
            if (w.isEmpty()) null
            else HeardSegment(if (w.size == seg.words.size) seg.text else w.joinToString(" ") { it.text }, w)
        }
        return (keep(heard, false) + keep(heardEn, true)).sortedBy { it.words.first().start }
    }

    /** Frees the model. */
    fun release() = synchronized(lock) { asr.release() }

    /**
     * Lyrics for `wav` with word timing, or null. `current`: lyrics already on the
     * song (kept and just timed); `tags`: for finding them otherwise.
     */
    fun make(wav: File, current: SongLyrics?, tags: SongTags, status: (String) -> Unit): SongLyrics? {
        lastMatched = 0.0
        lastListenSeconds = 0.0
        if (!asr.ready) {
            status("第一次使用：下載 ${asr.label} 模型（約 ${asr.sizeMb} MB）")
            asr.download { p -> status("下載 ${asr.label} 模型 ${(p * 100).toInt()}%") }
        }
        var hit: LrcLib.Hit? = null
        var lines: List<String>
        var times: List<Long>?
        if (current != null && current.synced.isNotEmpty()) {
            lines = current.synced.map { it.text }
            times = current.synced.map { it.timeMs }
        } else {
            status("找歌詞（LRCLIB）…")
            hit = runCatching { LrcLib.find(tags) }.getOrNull()
            val parsed = hit?.synced?.let { LrcParser.parse(it) }.orEmpty()
            lines = if (parsed.isNotEmpty()) parsed.map { it.text } else hit?.plain?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            times = if (parsed.isNotEmpty()) parsed.map { it.timeMs } else null
        }
        val label = asr.label
        status("$label 聽寫人聲中…")
        val t0 = android.os.SystemClock.elapsedRealtime()
        // Its percentage while it listens (when the recognizer can tell; not across processes).
        val listening = java.util.concurrent.atomic.AtomicBoolean(true)
        val ticker = Thread({
            var last = -1
            while (listening.get()) {
                val p = asr.progress()
                if (p in 0..100 && p != last) {
                    last = p
                    status("$label 聽寫人聲中 $p%")
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }, "LyricsProgress").apply { isDaemon = true; start() }
        val heard = try {
            listen(wav, lines, times, status)
        } finally {
            listening.set(false)
            ticker.interrupt()
        }
        lastListenSeconds = (android.os.SystemClock.elapsedRealtime() - t0) / 1000.0
        val heardText = heard.joinToString(" ") { it.text }
        // Lyrics whose words were never sung: wrong song. Try heard lines on Genius.
        if (heard.isNotEmpty() && (lines.isEmpty() || LyricsAligner.similarity(lines.joinToString(" "), heardText) < 0.2)) {
            status("用聽到的歌詞反查歌名…")
            reverseLookup(heard, heardText, tags.durationSec)?.let { h ->
                hit = h
                val parsed = h.synced?.let { LrcParser.parse(it) }.orEmpty()
                lines = if (parsed.isNotEmpty()) parsed.map { it.text } else h.plain?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                times = if (parsed.isNotEmpty()) parsed.map { it.timeMs } else null
            }
        }
        val name = hit?.trackName ?: current?.trackName ?: tags.title
        val artist = hit?.artistName ?: current?.artistName ?: tags.artist
        if (lines.isNotEmpty() && heard.isNotEmpty()) {
            val r = LyricsAligner.align(lines, times, heard.flatMap { it.words })
            lastMatched = r.matched
            if (r.matched >= 0.3) return build("手機對齊", name, artist, r.lines)
        }
        if (current != null) return null  // keep what the user has
        hit?.takeIf { it.synced != null }?.let { return it.toLyrics() }
        if (heard.isEmpty()) return null
        return build("手機聽寫", tags.title, tags.artist, LyricsAligner.linesFromWhisper(heard))
    }

    private fun build(source: String, name: String, artist: String, lines: List<AlignedLine>) = SongLyrics(
        source = source, id = 0, trackName = name, artistName = artist, durationSec = 0.0,
        synced = lines.map { LyricLine(it.timeMs, it.text) },
        plain = lines.joinToString("\n") { it.text },
        words = lines.map { it.words },
    )

    private fun reverseLookup(heard: List<HeardSegment>, heardText: String, duration: Double): LrcLib.Hit? {
        val lines = heard.map { it.text }.filter { it.length >= 4 }
        val start = minOf(lines.size / 3, maxOf(0, lines.size - 3))
        val snippets = listOf(lines.drop(start).take(2).joinToString(" "), lines.take(2).joinToString(" ")).filter { it.isNotEmpty() }
        val hits = mutableListOf<LrcLib.Hit>()
        val tried = HashSet<String>()
        for (s in snippets) {
            val songs = runCatching { GeniusLookup.songsWithLine(s.take(60)) }.getOrDefault(emptyList())
            for ((t, a) in songs.take(4)) if (tried.add("$t|$a")) hits += runCatching { LrcLib.search(t, a) }.getOrDefault(emptyList())
        }
        fun text(h: LrcLib.Hit) = h.synced?.let { LrcParser.parse(it).joinToString(" ") { l -> l.text } } ?: h.plain.orEmpty()
        return LrcLib.rank(hits, duration).map { it to LyricsAligner.similarity(heardText, text(it)) }
            .maxByOrNull { it.second }?.takeIf { it.second >= 0.35 }?.first
    }
}
