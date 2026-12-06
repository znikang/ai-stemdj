package com.example.stemdj

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/**
 * Where things live on disk (compressed only):
 *   files/models/<model>.bin                       model copied out of the APK once
 *   files/stems/<key>/source.<ext>                 the picked file, as it was (plays before the stems exist)
 *   files/stems/<key>/<engine>/<stem>.m4a          stems (AAC 256 kbps): as the Mac sends them, or encoded here
 * WAVs exist only for a moment: decoded into cache/wav to be read ([asWavs],
 * [originalWav]), or a separation's output until [compress]. Older versions'
 * WAV stems and mix.wav are still read, and compressed at start.
 *
 * <key> is a hash of the file's first 256 KB + its size, so the same song
 * picked again (even from another folder) is not separated twice.
 */
/** A song in the library: every folder under stems/ with at least one finished separation. */
data class LibrarySong(val key: String, val name: String, val uri: Uri?, val engines: List<Engine>, val added: Long)

class StemRepository(private val context: Context) {

    private val stemsRoot = File(context.filesDir, "stems")

    /** meta.json: display name and source uri, written at import (first import date kept). */
    fun saveMeta(key: String, name: String, uri: Uri?) {
        val dir = File(stemsRoot, key).apply { mkdirs() }
        val f = File(dir, "meta.json")
        val added = runCatching { JSONObject(f.readText()).optLong("added") }.getOrNull()?.takeIf { it > 0 }
            ?: System.currentTimeMillis()
        f.writeText(JSONObject().put("name", name).put("uri", uri?.toString() ?: "").put("added", added).toString())
    }

    fun listSongs(): List<LibrarySong> =
        (stemsRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()).mapNotNull { dir ->
            val key = dir.name
            val engines = Engine.entries.filter { isSeparated(key, it) }
            if (engines.isEmpty()) return@mapNotNull null
            val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrNull()
            val tagsTitle = runCatching { JSONObject(File(dir, "tags.json").readText()).optString("title") }.getOrNull()
            LibrarySong(
                key = key,
                name = meta?.optString("name")?.takeIf { it.isNotBlank() } ?: tagsTitle?.takeIf { it.isNotBlank() } ?: key.take(8),
                uri = meta?.optString("uri")?.takeIf { it.isNotBlank() }?.let(Uri::parse),
                engines = engines,
                added = meta?.optLong("added") ?: dir.lastModified(),
            )
        }.sortedByDescending { it.added }

    fun deleteSong(key: String) { File(stemsRoot, key).deleteRecursively() }

    /** Folder of a song (stems are in engine subfolders; mix.wav = decoded original). */
    fun songDir(key: String) = File(stemsRoot, key).apply { mkdirs() }

    /** Mac job ids of the songs on this phone that came from the Mac. */
    fun macIds(): Set<String> =
        (stemsRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()).mapNotNull { dir ->
            runCatching { File(File(dir, Engine.MAC.dirName), "mac_id").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }.toSet()

    fun keyFor(uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-1")
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (total < HASH_PREFIX_BYTES) md.update(buf, 0, minOf(n.toLong(), HASH_PREFIX_BYTES - total).toInt())
                total += n
                if (total >= HASH_PREFIX_BYTES) break
            }
        } ?: throw FileNotFoundException(uri.toString())
        md.update((sizeOf(uri) ?: total).toString().toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?: uri.lastPathSegment ?: "track"

    private fun sizeOf(uri: Uri): Long? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }

    /** Stems are cached per engine so both can be compared on the same song. */
    fun stemDir(key: String, engine: Engine) = File(File(stemsRoot, key), engine.dirName)

    /** The stems of a separation: AAC (.m4a), or MP3 / WAV (older builds, or not compressed yet). */
    fun stemFiles(key: String, engine: Engine): List<File> =
        STEM_NAMES.take(engine.stems).map { name ->
            STEM_EXTENSIONS.map { File(stemDir(key, engine), "$name.$it") }.firstOrNull { it.isFile }
                ?: File(stemDir(key, engine), "$name.m4a")
        }

    /** The Mac's guitar split by panning (guitar1/2), if it came with the stems. */
    fun guitarFiles(key: String, engine: Engine): List<File>? {
        if (engine.stems < 6) return null
        return GUITAR_NAMES.map { name ->
            STEM_EXTENSIONS.map { File(stemDir(key, engine), "$name.$it") }.firstOrNull { it.isFile && it.length() > 44 }
                ?: return null
        }
    }

    /** What a deck plays: the stems, with the guitar as 吉他1 / 吉他2 when it was split. */
    fun trackFiles(key: String, engine: Engine): List<File> {
        val stems = stemFiles(key, engine)
        val g = guitarFiles(key, engine) ?: return stems
        return stems.take(GUITAR) + g + stems.drop(GUITAR + 1)
    }

    fun isSeparated(key: String, engine: Engine) =
        stemFiles(key, engine).all { it.isFile && it.length() > 44 }

    // ------------------------------------------------------------ compressed storage

    /** A file to read as a WAV now; [done] deletes it if it was decoded just for this. */
    class Wav(val file: File, private val temp: Boolean) {
        fun done() { if (temp) file.delete() }
    }

    private fun tempWav(tag: String) =
        File(File(context.cacheDir, "wav").apply { mkdirs() }, "$tag-${System.nanoTime()}.wav")

    private fun decode(uri: Uri, tag: String, onProgress: (Float) -> Unit = {}): Wav {
        val out = tempWav(tag)
        try {
            AudioDecoder.decodeToWav(context, uri, out, onProgress = onProgress)
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        return Wav(out, temp = true)
    }

    /** [files] as WAVs: WAVs as they are, the others decoded into the cache, all at once. Blocking. */
    suspend fun asWavs(files: List<File>): List<Wav> = coroutineScope {
        val jobs = files.mapIndexed { i, f ->
            async(Dispatchers.Default) {
                runCatching { if (f.name.endsWith(".wav")) Wav(f, false) else decode(Uri.fromFile(f), "stem$i") }
            }
        }
        val results = jobs.awaitAll()
        results.firstOrNull { it.isFailure }?.let { failed ->
            results.forEach { r -> r.getOrNull()?.done() }
            throw failed.exceptionOrNull()!!
        }
        results.map { it.getOrThrow() }
    }

    /** [files] decoded into memory (no WAVs), all at once. Close them when done. Blocking. */
    suspend fun asPcms(files: List<File>): List<Pcm> = coroutineScope {
        val jobs = files.map { f -> async(Dispatchers.Default) { runCatching { AudioDecoder.decodeToPcm(context, f) } } }
        val results = jobs.awaitAll()
        results.firstOrNull { it.isFailure }?.let { failed ->
            results.forEach { r -> r.getOrNull()?.close() }
            throw failed.exceptionOrNull()!!
        }
        results.map { it.getOrThrow() }
    }

    /**
     * The original decoded into memory, straight from the picked file (no copy is kept):
     * an older version's mix.wav or source.<ext> if the song has one. Blocking.
     */
    fun originalPcm(key: String, uri: Uri?, onProgress: (Float) -> Unit = {}): Pcm? {
        val from = File(songDir(key), "mix.wav").takeIf { it.length() > 1024 }?.let(Uri::fromFile)
            ?: sourceFile(key)?.let(Uri::fromFile) ?: uri ?: return null
        return AudioDecoder.decodeToPcm(context, from, onProgress = onProgress)
    }

    /** A small 16 kHz mono WAV of [pcm] in the cache, for the lyrics recognizer. */
    fun lyricsWav(pcm: Pcm): Wav {
        val out = tempWav("lyrics")
        NativeBridge.pcmWriteWav16kMono(pcm.handle, out.path)?.let { out.delete(); error(it) }
        return Wav(out, temp = true)
    }

    /** The picked file kept with the song by older versions (source.<ext>), if any. */
    fun sourceFile(key: String): File? =
        songDir(key).listFiles { f -> f.isFile && f.name.startsWith("source.") && !f.name.endsWith(".part") }?.firstOrNull()

    /** Keeps a copy of the picked file (once): it plays before the stems exist. Blocking. */
    fun keepSource(uri: Uri, key: String, name: String) {
        if (sourceFile(key) != null) return
        val ext = name.substringAfterLast('.', "").lowercase().takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "mp3"
        val part = File(songDir(key), "source.$ext.part")
        (context.contentResolver.openInputStream(uri) ?: return).use { input -> part.outputStream().use { input.copyTo(it, 256 * 1024) } }
        if (!part.renameTo(File(songDir(key), "source.$ext"))) part.delete()
    }

    /** The original as a WAV: an older mix.wav, else the kept source (or [uri]) decoded. Blocking. */
    fun originalWav(key: String, uri: Uri?, onProgress: (Float) -> Unit = {}): Wav? {
        File(songDir(key), "mix.wav").takeIf { it.length() > 1024 }?.let { return Wav(it, false) }
        val from = sourceFile(key)?.let(Uri::fromFile) ?: uri ?: return null
        return decode(from, "mix", onProgress)
    }

    /**
     * Every WAV of a song encoded to AAC (.m4a) and deleted: the stems of each engine,
     * and an older mix.wav (dropped when the song has its source or stems, else kept as
     * source.m4a). Blocking, seconds per file.
     */
    fun compress(key: String) {
        for (engine in Engine.entries) {
            for (name in STEM_NAMES) {
                val wav = File(stemDir(key, engine), "$name.wav")
                if (wav.length() <= 44) continue
                val m4a = File(stemDir(key, engine), "$name.m4a")
                if (!m4a.isFile && !File(stemDir(key, engine), "$name.mp3").isFile) AacFile.encodeWav(wav, m4a, BITRATE)
                wav.delete()
            }
        }
        val mix = File(songDir(key), "mix.wav")
        if (mix.exists()) {
            if (sourceFile(key) != null || Engine.entries.any { isSeparated(key, it) }) mix.delete()
            else {
                AacFile.encodeWav(mix, File(songDir(key), "source.m4a"), BITRATE)
                mix.delete()
            }
        }
    }

    /** Songs that still have WAVs (older versions, or an interrupted compression). */
    fun keysWithWavs(): List<String> =
        (stemsRoot.listFiles()?.filter { it.isDirectory } ?: emptyList())
            .filter { d -> d.walkTopDown().maxDepth(2).any { it.isFile && it.name.endsWith(".wav") } }
            .map { it.name }

    /** WAVs decoded for reading and left behind (a crash): gone after an hour. */
    fun cleanCache() {
        val old = System.currentTimeMillis() - 3_600_000
        File(context.cacheDir, "wav").listFiles()?.forEach { if (it.lastModified() < old) it.delete() }
    }

    /**
     * Copies the engine's model out of assets on first use. Blocking.
     * A ".txt" model is a split-model manifest: its "part" files are copied too.
     */
    fun ensureModel(engine: Engine): File {
        val main = ensureManifest(engine.modelAsset, engine.label)
        if (main.name.endsWith(".txt")) File(main.parentFile, "htdemucs.onnx").delete()  // unsplit model from older builds
        return main
    }

    /** Copies a model (a ".txt" manifest also copies its "part" files). Blocking. */
    fun ensureManifest(asset: String, label: String = asset): File {
        val main = ensureAsset(asset, label)
        if (main.name.endsWith(".txt")) {
            main.readLines().filter { it.startsWith("part ") }
                .forEach { ensureAsset(it.removePrefix("part ").trim(), label) }
        }
        return main
    }

    fun hasAsset(asset: String): Boolean =
        runCatching { context.assets.openFd(asset).use { true } }.getOrDefault(false)

    /** Copies an asset to files/models on first use (or when its size changed). Blocking. */
    fun ensureAsset(asset: String, label: String = asset): File {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, asset)
        val expected = try {
            context.assets.openFd(asset).use { it.length }
        } catch (e: FileNotFoundException) {
            throw IllegalStateException("找不到 $label 的模型檔 $asset")
        }
        if (target.isFile && target.length() == expected) return target
        val tmp = File(dir, "$asset.tmp")
        context.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
        if (!tmp.renameTo(target)) throw IllegalStateException("無法寫入模型檔")
        return target
    }

    companion object {
        fun statusKey(key: String, engine: Engine) = "$key/${engine.dirName}"

        val STEM_NAMES = listOf("drums", "bass", "other", "vocals", "guitar", "piano")
        /** The guitar stem split in two by the Mac (by panning); in place of "guitar". */
        val GUITAR_NAMES = listOf("guitar1", "guitar2")
        const val GUITAR = 4
        /** How stems are kept: AAC (.m4a) at this bit rate, as the Mac sends them too. Older builds: MP3 / WAV. */
        const val BITRATE = 256_000
        val STEM_EXTENSIONS = listOf("m4a", "mp3", "wav")
        private const val HASH_PREFIX_BYTES = 256L * 1024
    }
}
