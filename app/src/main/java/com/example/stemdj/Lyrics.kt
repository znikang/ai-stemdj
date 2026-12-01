package com.example.stemdj

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One timed line of LRC lyrics. */
data class LyricLine(val timeMs: Long, val text: String)

/** A word (Latin) or character (CJK) as sung, from the Mac's Whisper alignment. */
data class LyricWord(val timeMs: Long, val durMs: Long, val text: String)

/** Lyrics saved for a song (lyrics.json next to its stems). */
data class SongLyrics(
    val source: String,             // "LRCLIB"
    val id: Long,                   // LRCLIB track id
    val trackName: String,
    val artistName: String,
    val durationSec: Double,
    val synced: List<LyricLine>,    // empty = plain text only
    val plain: String,
    val offsetMs: Long = 0,         // user adjustment: + = lyrics later
    // "This line starts now" marks (line index -> track ms). Between marks the
    // timing is stretched linearly, so a live or edited version can be lined up.
    val anchors: List<Pair<Int, Long>> = emptyList(),
    // Per-line word timing (same size as synced) when the Mac aligned the
    // lyrics to the vocals; empty = line timing only.
    val words: List<List<LyricWord>> = emptyList(),
) {
    val hasWords get() = words.isNotEmpty() && words.any { it.isNotEmpty() }

    /** Words of line [index] with times in this recording, after marks and offset. */
    fun wordsOf(index: Int): List<LyricWord> =
        words.getOrNull(index).orEmpty().map { it.copy(timeMs = warp(it.timeMs) + offsetMs) }

    val hasSync get() = synced.isNotEmpty()

    /** When line [index] starts in this recording (track ms), after marks and offset. */
    fun timeOf(index: Int): Long = warp(synced[index].timeMs) + offsetMs

    private fun warp(t: Long): Long {
        if (anchors.isEmpty()) return t
        val pts = anchors.map { synced[it.first].timeMs to it.second }.sortedBy { it.first }
        if (t <= pts.first().first) return t + (pts.first().second - pts.first().first)
        if (t >= pts.last().first) return t + (pts.last().second - pts.last().first)
        val k = pts.indexOfLast { it.first <= t }
        val (o0, n0) = pts[k]
        val (o1, n1) = pts[k + 1]
        if (o1 == o0) return n0
        return n0 + (t - o0) * (n1 - n0) / (o1 - o0)
    }

    /** Index of the line being sung at [positionMs] (track time), or -1 before the first line. */
    fun lineAt(positionMs: Long): Int {
        var lo = 0
        var hi = synced.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (timeOf(mid) <= positionMs) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }

    /**
     * Line [index] split into characters, each with how far it has been sung at
     * [nowMs] (0..1) — a karaoke sweep. Uses the word timing when the line has it;
     * otherwise the line is swept evenly from its start towards the next line.
     */
    fun sungPieces(index: Int, nowMs: Long): List<Pair<String, Float>> {
        if (index !in synced.indices) return emptyList()
        fun chars(s: String) = s.codePoints().toArray().map { String(Character.toChars(it)) }
        fun frac(t0: Long, len: Long) = ((nowMs - t0).toFloat() / len.coerceAtLeast(1)).coerceIn(0f, 1f)
        val out = mutableListOf<Pair<String, Float>>()
        val ws = wordsOf(index)
        if (ws.isNotEmpty()) {
            for ((k, w) in ws.withIndex()) {
                val cs = chars(w.text)
                val step = w.durMs.coerceAtLeast(1) / cs.size.coerceAtLeast(1)
                cs.forEachIndexed { j, c -> out += c to frac(w.timeMs + j * step, step) }
                val latin = (w.text.firstOrNull()?.code ?: 0) < 0x2E80
                if (latin && k < ws.size - 1) out += " " to (out.lastOrNull()?.second ?: 0f)
            }
            return out
        }
        val cs = chars(synced[index].text)
        if (cs.isEmpty()) return out
        val start = timeOf(index)
        val next = if (index + 1 < synced.size) timeOf(index + 1) else start + cs.size * 400L
        // Leave a short gap before the next line; don't crawl through long instrumental gaps.
        val dur = minOf(next - start - 150, cs.size * 450L + 800).coerceAtLeast(300)
        val step = dur / cs.size
        cs.forEachIndexed { j, c -> out += c to frac(start + j * step, step) }
        return out
    }

    /** Marks line [index] as starting at [positionMs]; drops marks that would now be out of order. */
    fun withAnchor(index: Int, positionMs: Long): SongLyrics {
        val at = positionMs - offsetMs
        val kept = anchors.filter { (i, ms) -> i != index && (if (i < index) ms < at else ms > at) }
        return copy(anchors = (kept + (index to at)).sortedBy { it.first })
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("source", source); put("id", id); put("trackName", trackName); put("artistName", artistName)
        put("duration", durationSec); put("plain", plain); put("offsetMs", offsetMs)
        put("synced", JSONArray().apply { synced.forEach { put(JSONArray().put(it.timeMs).put(it.text)) } })
        put("anchors", JSONArray().apply { anchors.forEach { put(JSONArray().put(it.first).put(it.second)) } })
        if (hasWords) put("words", JSONArray().apply {
            words.forEach { line -> put(JSONArray().apply { line.forEach { put(JSONArray().put(it.timeMs).put(it.durMs).put(it.text)) } }) }
        })
    }

    companion object {
        fun fromJson(o: JSONObject) = SongLyrics(
            source = o.optString("source", "LRCLIB"), id = o.optLong("id"),
            trackName = o.optString("trackName"), artistName = o.optString("artistName"),
            durationSec = o.optDouble("duration", 0.0), plain = o.optString("plain"),
            offsetMs = o.optLong("offsetMs"),
            synced = o.optJSONArray("synced")?.let { a ->
                (0 until a.length()).map { i -> a.getJSONArray(i).let { LyricLine(it.getLong(0), it.getString(1)) } }
            }.orEmpty(),
            anchors = o.optJSONArray("anchors")?.let { a ->
                (0 until a.length()).map { i -> a.getJSONArray(i).let { it.getInt(0) to it.getLong(1) } }
            }.orEmpty(),
            words = o.optJSONArray("words")?.let { a ->
                (0 until a.length()).map { i ->
                    val line = a.getJSONArray(i)
                    (0 until line.length()).map { j -> line.getJSONArray(j).let { LyricWord(it.getLong(0), it.getLong(1), it.getString(2)) } }
                }
            }.orEmpty(),
        )

        /**
         * lyrics.json from the Mac: {source: aligned|lrclib|whisper, trackName,
         * artistName, matched, lines: [{t, text, words: [{t, d, w}]}]}.
         */
        fun fromMac(json: String): SongLyrics? = runCatching {
            val o = JSONObject(json)
            val a = o.getJSONArray("lines")
            val lines = (0 until a.length()).map { a.getJSONObject(it) }
            if (lines.isEmpty()) return null
            val src = o.optString("source")
            SongLyrics(
                source = when (src) { "aligned" -> "Mac 對齊"; "whisper" -> "Mac 聽寫"; else -> "LRCLIB（Mac）" },
                id = 0, trackName = o.optString("trackName"), artistName = o.optString("artistName"), durationSec = 0.0,
                synced = lines.map { LyricLine(it.optLong("t"), it.optString("text")) },
                plain = lines.joinToString("\n") { it.optString("text") },
                words = lines.map { l ->
                    val w = l.optJSONArray("words") ?: JSONArray()
                    (0 until w.length()).map { j -> w.getJSONObject(j).let { LyricWord(it.optLong("t"), it.optLong("d"), it.optString("w")) } }
                }.takeIf { ws -> ws.any { it.isNotEmpty() } }.orEmpty(),
            )
        }.getOrNull()

    }
}

/** What we know about the song, for the lyrics search. */
data class SongTags(val title: String, val artist: String, val album: String, val durationSec: Double)

object LrcParser {
    private val tag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val offsetTag = Regex("""\[offset:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)

    /** Parses LRC text; a line may carry several time tags. Sorted by time. */
    fun parse(lrc: String): List<LyricLine> {
        val offset = offsetTag.find(lrc)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val out = mutableListOf<LyricLine>()
        for (raw in lrc.lineSequence()) {
            val times = tag.findAll(raw).toList()
            if (times.isEmpty()) continue
            val text = raw.substring(times.last().range.last + 1).trim()
            for (m in times) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val fracStr = m.groupValues[3]
                val frac = when (fracStr.length) {
                    0 -> 0L
                    1 -> fracStr.toLong() * 100
                    2 -> fracStr.toLong() * 10
                    else -> fracStr.take(3).toLong()
                }
                // LRC [offset:+ms] means lyrics should appear earlier.
                out += LyricLine(maxOf(0L, min * 60_000 + sec * 1000 + frac - offset), text)
            }
        }
        return out.sortedBy { it.timeMs }
    }
}

/**
 * LRCLIB (https://lrclib.net): free, open lyrics database with time-synced
 * LRC lyrics; no API key. Blocking calls: use from Dispatchers.IO.
 */
/**
 * "Which song has this line?": LRCLIB only searches titles, so a line someone
 * heard goes to Genius' lyric search (the one genius.com uses, no key). Only
 * title and artist are taken from it; the lyrics still come from LRCLIB.
 */
object GeniusLookup {
    fun songsWithLine(line: String): List<Pair<String, String>> {
        val c = URL("https://genius.com/api/search/lyric?q=" + URLEncoder.encode(line.trim(), "UTF-8"))
            .openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "StemDJ (https://github.com/znikang/ai-stemdj)")
        try {
            if (c.responseCode != 200) throw java.io.IOException("Genius HTTP ${c.responseCode}")
            val resp = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONObject("response") ?: return emptyList()
            val hits = mutableListOf<JSONObject>()
            resp.optJSONArray("hits")?.let { a -> for (i in 0 until a.length()) hits += a.getJSONObject(i) }
            resp.optJSONArray("sections")?.let { s ->
                for (i in 0 until s.length()) s.getJSONObject(i).optJSONArray("hits")?.let { a -> for (j in 0 until a.length()) hits += a.getJSONObject(j) }
            }
            return hits.mapNotNull { h ->
                val r = h.optJSONObject("result") ?: return@mapNotNull null
                val title = r.optString("title").ifBlank { return@mapNotNull null }
                title to (r.optJSONObject("primary_artist")?.optString("name").orEmpty())
            }.distinct()
        } finally {
            c.disconnect()
        }
    }
}

object LrcLib {
    private const val BASE = "https://lrclib.net/api"
    private const val UA = "StemDJ (https://github.com/znikang/ai-stemdj)"

    data class Hit(
        val id: Long, val trackName: String, val artistName: String, val albumName: String,
        val durationSec: Double, val synced: String?, val plain: String?, val instrumental: Boolean,
        /** Where it came from: "LRCLIB" or "酷狗" (Kugou, see [Kugou]). */
        val source: String = "LRCLIB",
    ) {
        fun toLyrics() = SongLyrics(
            source, id, trackName, artistName, durationSec,
            synced?.let { LrcParser.parse(it) }.orEmpty(), plain.orEmpty(),
        )
    }

    /** Exact match by tags (fast, cached on their side). null = not found. */
    fun get(t: SongTags): Hit? {
        if (t.title.isBlank() || t.artist.isBlank()) return null
        val q = buildString {
            append("track_name=").append(enc(t.title)).append("&artist_name=").append(enc(t.artist))
            if (t.album.isNotBlank()) append("&album_name=").append(enc(t.album))
            if (t.durationSec > 0) append("&duration=").append(t.durationSec.toInt())
        }
        val body = http("$BASE/get?$q") ?: return null
        return hit(JSONObject(body))
    }

    /** Free-text search (title and/or artist). */
    fun search(title: String, artist: String = ""): List<Hit> {
        val q = if (artist.isBlank()) "q=${enc(title)}" else "track_name=${enc(title)}&artist_name=${enc(artist)}"
        val body = http("$BASE/search?$q") ?: return emptyList()
        val a = JSONArray(body)
        return (0 until a.length()).map { hit(a.getJSONObject(it)) }
    }

    /** Best automatic pick: tags first, then a search ranked by synced lyrics and length match. */
    fun find(t: SongTags): Hit? {
        get(t)?.let { if (!it.synced.isNullOrBlank() || !it.plain.isNullOrBlank()) return it }
        val hits = if (t.artist.isNotBlank()) search(t.title, t.artist).ifEmpty { search("${t.artist} ${t.title}") }
                   else search(t.title)
        return rank(hits, t.durationSec).firstOrNull()
    }

    fun rank(hits: List<Hit>, durationSec: Double): List<Hit> =
        hits.filter { !it.instrumental && (!it.synced.isNullOrBlank() || !it.plain.isNullOrBlank()) }
            .sortedWith(compareBy<Hit>(
                { if (durationSec > 0 && kotlin.math.abs(it.durationSec - durationSec) > 4) 1 else 0 },
                { if (it.synced.isNullOrBlank()) 1 else 0 },
                { if (durationSec > 0) kotlin.math.abs(it.durationSec - durationSec) else 0.0 },
            ))

    private fun hit(o: JSONObject) = Hit(
        id = o.optLong("id"), trackName = o.optString("trackName"), artistName = o.optString("artistName"),
        albumName = o.optString("albumName"), durationSec = o.optDouble("duration", 0.0),
        synced = o.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" },
        plain = o.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" },
        instrumental = o.optBoolean("instrumental"),
    )

    private fun enc(s: String) = URLEncoder.encode(s.trim(), "UTF-8")

    /** GET; null on 404. Throws on network errors. */
    private fun http(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "application/json")
        try {
            return when (c.responseCode) {
                200 -> c.inputStream.bufferedReader().use { it.readText() }
                404 -> null
                else -> throw java.io.IOException("LRCLIB HTTP ${c.responseCode}")
            }
        } finally {
            c.disconnect()
        }
    }
}

/** Reads tags from the file; falls back to "Artist - Title" in the file name. */
fun readSongTags(context: Context, uri: Uri, fileName: String): SongTags {
    var title = ""
    var artist = ""
    var album = ""
    var dur = 0.0
    val r = MediaMetadataRetriever()  // not AutoCloseable before Android 10
    try {
        r.setDataSource(context, uri)
        title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty().trim()
        artist = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)).orEmpty().trim()
        album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty().trim()
        dur = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull() ?: 0.0) / 1000
    } catch (e: Exception) {
        // no tags: fall back to the file name below
    } finally {
        runCatching { r.release() }
    }
    if (title.isBlank()) {
        val base = fileName.substringBeforeLast('.')
            .replace(Regex("""^\d{1,3}[\s._-]+"""), "")            // "01 - " track numbers
            .replace(Regex("""\s*[(\[【].*?(official|mv|lyric|audio|video|官方|歌詞).*?[)\]】]""", RegexOption.IGNORE_CASE), "")
            .trim()
        val parts = base.split(Regex("""\s+[-–—]\s+"""), limit = 2)
        if (parts.size == 2) {
            if (artist.isBlank()) artist = parts[0].trim()
            title = parts[1].trim()
        } else {
            title = base
        }
    }
    return SongTags(title, artist, album, dur)
}

/** lyrics.json / tags.json in the song's folder (shared by all engines). */
class LyricsStore(context: Context) {
    private val root = File(context.filesDir, "stems")
    private fun dir(key: String) = File(root, key).apply { mkdirs() }

    fun load(key: String): SongLyrics? = runCatching {
        SongLyrics.fromJson(JSONObject(File(dir(key), "lyrics.json").readText()))
    }.getOrNull()

    fun save(key: String, l: SongLyrics) = File(dir(key), "lyrics.json").writeText(l.toJson().toString())

    fun clear(key: String) { File(dir(key), "lyrics.json").delete() }

    fun loadTags(key: String): SongTags? = runCatching {
        val o = JSONObject(File(dir(key), "tags.json").readText())
        SongTags(o.optString("title"), o.optString("artist"), o.optString("album"), o.optDouble("duration", 0.0))
    }.getOrNull()

    fun saveTags(key: String, t: SongTags) = File(dir(key), "tags.json").writeText(
        JSONObject().put("title", t.title).put("artist", t.artist).put("album", t.album).put("duration", t.durationSec).toString()
    )
}

/**
 * Kugou's lyrics service (lyrics.kugou.com, the one desktop players use; no
 * key, works outside China, strong on Chinese and Japanese songs): the second
 * source when LRCLIB has nothing. Unofficial: any failure just means no hit.
 * Blocking calls: use from Dispatchers.IO.
 */
object Kugou {
    private const val BASE = "https://lyrics.kugou.com"

    /** Synced lyrics for "artist title" (or the title), closest length first; at most [max] downloads. */
    fun search(keyword: String, durationSec: Double, max: Int = 3): List<LrcLib.Hit> {
        if (keyword.isBlank()) return emptyList()
        val q = "ver=1&man=yes&client=pc&keyword=" + URLEncoder.encode(keyword.trim(), "UTF-8") +
            "&duration=" + (if (durationSec > 0) (durationSec * 1000).toLong().toString() else "") + "&hash="
        val body = http("$BASE/search?$q") ?: return emptyList()
        val cands = JSONObject(body).optJSONArray("candidates") ?: return emptyList()
        val list = (0 until cands.length()).map { cands.getJSONObject(it) }
            .filter { it.optString("id").isNotBlank() && it.optString("accesskey").isNotBlank() }
            .sortedWith(compareBy<JSONObject>(
                { if (durationSec > 0 && kotlin.math.abs(it.optLong("duration") / 1000.0 - durationSec) > 4) 1 else 0 },
                { -it.optInt("score") },
            ))
        return list.take(max).mapNotNull { c -> runCatching { download(c) }.getOrNull() }
    }

    /** Best automatic pick for [t]: "artist title", then the title alone. */
    fun find(t: SongTags): LrcLib.Hit? {
        val keys = listOf(listOf(t.artist, t.title).filter { it.isNotBlank() }.joinToString(" "), t.title).distinct()
        for (k in keys) runCatching { search(k, t.durationSec, 1) }.getOrNull()?.firstOrNull()?.let { return it }
        return null
    }

    private fun download(c: JSONObject): LrcLib.Hit? {
        val url = "$BASE/download?ver=1&client=pc&fmt=lrc&charset=utf8&id=" + URLEncoder.encode(c.optString("id"), "UTF-8") +
            "&accesskey=" + URLEncoder.encode(c.optString("accesskey"), "UTF-8")
        val body = http(url) ?: return null
        val content = JSONObject(body).optString("content").ifBlank { return null }
        val lrc = String(android.util.Base64.decode(content, android.util.Base64.DEFAULT), Charsets.UTF_8).removePrefix("\uFEFF")
        if (LrcParser.parse(lrc).none { it.text.isNotBlank() }) return null
        return LrcLib.Hit(
            id = c.optString("id").toLongOrNull() ?: c.optString("id").hashCode().toLong(),
            trackName = c.optString("song"), artistName = c.optString("singer"), albumName = "",
            durationSec = c.optLong("duration") / 1000.0, synced = lrc, plain = null, instrumental = false,
            source = "酷狗",
        )
    }

    /** GET; null on 404 / not OK. Throws on network errors. */
    private fun http(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        try {
            return when (c.responseCode) {
                200 -> c.inputStream.bufferedReader().use { it.readText() }
                404 -> null
                else -> throw java.io.IOException("Kugou HTTP ${c.responseCode}")
            }
        } finally {
            c.disconnect()
        }
    }
}

/** Automatic lyrics: LRCLIB first, then Kugou. */
object LyricsFinder {
    fun find(t: SongTags): LrcLib.Hit? =
        runCatching { LrcLib.find(t) }.getOrNull() ?: runCatching { Kugou.find(t) }.getOrNull()
}
