package com.example.stemdj

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Word-timed lyrics on the phone (whisper.cpp on the CPU), the same steps as the
 * Mac / iPhone apps:
 *   1. LRCLIB lyrics (already found, or by the song's tags)
 *   2. Whisper listens to the separated vocals -> words with times
 *   3. the lyric text is aligned to what was heard -> per-word timing that
 *      fits this recording (live / edited versions too)
 *   4. no lyrics / wrong song: heard lines -> Genius -> LRCLIB
 *   5. still nothing: the recognised text itself
 */
class PhoneLyrics(
    private val context: Context,
    /** Runs Whisper elsewhere (StemDJ: its own process, see WhisperProcess) -> its JSON; null = here. */
    private val remote: ((wav: File, language: String?, model: File) -> String)? = null,
    /** Another recognizer instead of the built-in Whisper (the karaoke app's model choice). */
    private val asr: Asr? = null,
) {
    /** A speech recognizer giving Whisper's JSON (see whisper_jni.cpp). */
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

    private val dir = File(context.filesDir, "whisper").apply { mkdirs() }
    val modelFile = File(dir, MODEL)
    private var ctx = 0L
    private val lock = Any()

    val modelReady get() = modelFile.length() > 100_000_000

    /** ~550 MB on first use. */
    fun downloadModel(onProgress: (Float) -> Unit) {
        if (modelReady) return
        val tmp = File(dir, "$MODEL.part")
        val c = URL(MODEL_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        try {
            if (c.responseCode != 200) throw IOException("下載 Whisper 模型失敗（HTTP ${c.responseCode}）")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var got = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0 && got - last > 4_000_000) { last = got; onProgress(got.toFloat() / total) }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        if (!tmp.renameTo(modelFile)) throw IOException("存不了 Whisper 模型")
    }

    /** Whisper on a WAV (the vocals stem, or the mix). Blocking: background thread. */
    fun transcribe(wav: File, language: String?): List<HeardSegment> = synchronized(lock) {
        val json = asr?.transcribe(wav, language) ?: remote?.invoke(wav, language, modelFile) ?: run {
            if (ctx == 0L) {
                ctx = NativeBridge.whisperInit(modelFile.path)
                if (ctx == 0L) throw IOException("Whisper 模型載入失敗")
            }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            NativeBridge.whisperTranscribeWav(ctx, wav.path, language, threads) ?: throw IOException("Whisper 聽寫失敗")
        }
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

    /** Frees the model (~1 GB). */
    fun release() = synchronized(lock) {
        asr?.release()
        if (ctx != 0L) NativeBridge.whisperFree(ctx)
        ctx = 0L
    }

    /**
     * Lyrics for `wav` with word timing, or null. `current`: lyrics already on the
     * song (kept and just timed); `tags`: for finding them otherwise.
     */
    fun make(wav: File, current: SongLyrics?, tags: SongTags, status: (String) -> Unit): SongLyrics? {
        lastMatched = 0.0
        lastListenSeconds = 0.0
        if (asr != null) {
            if (!asr.ready) {
                status("第一次使用：下載 ${asr.label} 模型（約 ${asr.sizeMb} MB）")
                asr.download { p -> status("下載 ${asr.label} 模型 ${(p * 100).toInt()}%") }
            }
        } else if (!modelReady) {
            status("第一次使用：下載 Whisper 模型（約 550 MB）")
            downloadModel { p -> status("下載 Whisper 模型 ${(p * 100).toInt()}%") }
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
        val label = asr?.label ?: "Whisper"
        status("$label 聽寫人聲中…")
        val t0 = android.os.SystemClock.elapsedRealtime()
        // Its percentage while it listens (Whisper here or the Asr; not across processes).
        val listening = java.util.concurrent.atomic.AtomicBoolean(true)
        val ticker = Thread({
            var last = -1
            while (listening.get()) {
                val p = asr?.progress() ?: if (remote == null) NativeBridge.whisperProgress() else -1
                if (p in 0..100 && p != last) {
                    last = p
                    status("$label 聽寫人聲中 $p%")
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }, "LyricsProgress").apply { isDaemon = true; start() }
        val heard = try {
            transcribe(wav, LyricsAligner.language(lines.joinToString(" ")))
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

    companion object {
        private const val MODEL = "ggml-large-v3-turbo-q5_0.bin"
        private const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$MODEL"
    }
}
