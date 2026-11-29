package com.example.stemdj

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Where things live on disk:
 *   files/models/<model>.bin          model copied out of the APK once
 *   files/stems/<key>/{drums,bass,other,vocals}.wav   separation cache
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

    fun stemFiles(key: String, engine: Engine): List<File> =
        STEM_NAMES.take(engine.stems).map { File(stemDir(key, engine), "$it.wav") }

    fun isSeparated(key: String, engine: Engine) =
        stemFiles(key, engine).all { it.isFile && it.length() > 44 }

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
        private const val HASH_PREFIX_BYTES = 256L * 1024
    }
}
