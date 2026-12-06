package com.example.stemdj

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Saves separated stems where other apps can see them:
 *   Music/StemDJ/<song>/<song> - 鼓.m4a (or .mp3 / .wav) … (Android 10+: via MediaStore, no permission)
 * On Android 8–9 it falls back to the app's own Music folder
 * (Android/data/com.example.stemdj/files/Music/StemDJ/<song>).
 */
/** 匯出格式. */
enum class ExportFormat(val label: String, val ext: String, val mime: String) {
    AAC("AAC 256k", "m4a", "audio/mp4"),
    MP3("MP3 320k", "mp3", "audio/mpeg"),
    WAV("WAV 無損", "wav", "audio/wav"),
}

object StemExporter {

    private val LABELS = listOf("鼓", "貝斯", "其他", "人聲", "吉他", "鋼琴")
    private const val MP3_KBPS = 320

    /** Saves each chosen stem (indices into drums/bass/other/vocals) as its own file. Returns the folder shown to the user. */
    fun exportStems(context: Context, stems: List<File>, title: String, which: List<Int>, format: ExportFormat,
                    labels: List<String> = LABELS): String {
        val song = safeName(title)
        for (i in which) {
            if (format == ExportFormat.WAV) {
                write(context, song, "$song - ${labels[i]}.wav", "audio/wav") { out ->
                    FileInputStream(stems[i]).use { it.copyTo(out, 1 shl 16) }
                }
            } else {
                encodeMix(context, song, "$song - ${labels[i]}.${format.ext}", listOf(stems[i]), format)
            }
        }
        return folderLabel(context, song)
    }

    /**
     * Mixes the audible stems (the same rule as the player: if any stem is
     * soloed only soloed stems play, otherwise all unmuted ones) into one file.
     * Returns the folder shown to the user, or throws if nothing is audible.
     */
    fun exportMix(context: Context, stems: List<File>, title: String, muted: List<Boolean>, solo: List<Boolean>, format: ExportFormat,
                  labels: List<String> = LABELS): String {
        val anySolo = solo.any { it }
        val audible = stems.indices.filter { if (anySolo) solo[it] else !muted[it] }
        val allButVocals = stems.indices.filter { it != 3 }
        if (audible.isEmpty()) throw IllegalStateException("全部靜音了，沒有東西可以匯出")
        val song = safeName(title)
        val ext = format.ext
        val name = when {
            audible.size == stems.size -> "$song - 混音.$ext"
            audible == allButVocals -> "$song - 伴奏.$ext"
            else -> "$song - " + audible.joinToString("+") { labels[it] } + ".$ext"
        }
        encodeMix(context, song, name, audible.map { stems[it] }, format)
        return folderLabel(context, song)
    }

    /** Sums the given 16-bit stereo WAVs and writes the result as AAC, MP3 or WAV. */
    private fun encodeMix(context: Context, song: String, name: String, files: List<File>, format: ExportFormat) {
        if (format == ExportFormat.AAC) {
            // Android's AAC encoder works from a file: the mix as a WAV in the cache first.
            val tmpWav = File(context.cacheDir, "export-${System.nanoTime()}.wav")
            val tmpAac = File(context.cacheDir, "export-${System.nanoTime()}.m4a")
            try {
                if (files.size == 1) AacFile.encodeWav(files[0], tmpAac)
                else {
                    tmpWav.outputStream().use { mixTo(it, files, mp3 = false) }
                    AacFile.encodeWav(tmpWav, tmpAac)
                }
                write(context, song, name, format.mime) { out -> FileInputStream(tmpAac).use { it.copyTo(out, 1 shl 16) } }
            } finally {
                tmpWav.delete()
                tmpAac.delete()
            }
            return
        }
        write(context, song, name, format.mime) { raw -> mixTo(raw, files, mp3 = format == ExportFormat.MP3) }
    }

    /** The sum of 16-bit stereo WAVs into [raw], as a WAV or (mp3) MP3 320k. */
    private fun mixTo(raw: OutputStream, files: List<File>, mp3: Boolean) {
        val inputs = files.map { openWav(it) }
        var enc = 0L
        try {
            val first = inputs[0]
            if (inputs.any { it.sampleRate != first.sampleRate || it.channels != 2 })
                throw IOException("分軌格式不一致")
            val frames = inputs.minOf { it.dataBytes } / 4
            if (mp3) {
                enc = NativeBridge.mp3Open(first.sampleRate, MP3_KBPS)
                if (enc == 0L) throw IOException("MP3 編碼器無法啟動")
            }
            run {
                val out = BufferedOutputStream(raw, 1 shl 16)
                if (!mp3) out.write(wavHeader(first.sampleRate, frames))
                val chunk = 8192 // frames
                val inBuf = ByteArray(chunk * 4)
                val acc = IntArray(chunk * 2)
                val pcm = ShortArray(chunk * 2)
                val outBuf = ByteBuffer.allocate(chunk * 4).order(ByteOrder.LITTLE_ENDIAN)
                var left = frames
                while (left > 0) {
                    val n = minOf(chunk.toLong(), left).toInt()
                    acc.fill(0, 0, n * 2)
                    for (w in inputs) {
                        w.stream.readFully(inBuf, 0, n * 4)
                        val bb = ByteBuffer.wrap(inBuf, 0, n * 4).order(ByteOrder.LITTLE_ENDIAN)
                        for (k in 0 until n * 2) acc[k] += bb.short.toInt()
                    }
                    for (k in 0 until n * 2) pcm[k] = acc[k].coerceIn(-32768, 32767).toShort()
                    if (mp3) {
                        out.write(NativeBridge.mp3Encode(enc, pcm, n) ?: throw IOException("MP3 編碼失敗"))
                    } else {
                        outBuf.clear()
                        for (k in 0 until n * 2) outBuf.putShort(pcm[k])
                        out.write(outBuf.array(), 0, n * 4)
                    }
                    left -= n
                }
                if (mp3) out.write(NativeBridge.mp3Finish(enc))
                out.flush()
            }
        } finally {
            if (enc != 0L) NativeBridge.mp3Close(enc)
            inputs.forEach { it.stream.close() }
        }
    }

    // ------------------------------------------------------------------ helpers

    private class WavIn(val stream: DataInputStream, val sampleRate: Int, val channels: Int, val dataBytes: Long)

    /** Opens a 16-bit PCM WAV and positions the stream at the start of its data. */
    private fun openWav(f: File): WavIn {
        val s = DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 16))
        try {
            val hdr = ByteArray(12)
            s.readFully(hdr)
            if (String(hdr, 0, 4, Charsets.US_ASCII) != "RIFF" || String(hdr, 8, 4, Charsets.US_ASCII) != "WAVE")
                throw IOException("${f.name} 不是 WAV")
            var rate = 0
            var ch = 0
            var bits = 0
            val id = ByteArray(4)
            while (true) {
                s.readFully(id)
                val size = Integer.reverseBytes(s.readInt()).toLong() and 0xffffffffL
                when (String(id, Charsets.US_ASCII)) {
                    "fmt " -> {
                        val fmt = ByteArray(size.toInt())
                        s.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        bb.short // format tag
                        ch = bb.short.toInt()
                        rate = bb.int
                        bb.int; bb.short
                        bits = bb.short.toInt()
                        if (size % 2 == 1L) s.skipBytes(1)
                    }
                    "data" -> {
                        if (bits != 16) throw IOException("${f.name} 不是 16-bit")
                        return WavIn(s, rate, ch, minOf(size, f.length()))
                    }
                    else -> s.skipBytes((size + (size and 1)).toInt())
                }
            }
        } catch (e: Exception) {
            s.close()
            throw e
        }
    }

    private fun wavHeader(rate: Int, frames: Long): ByteArray {
        val data = frames * 4
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(2)
            putInt(rate); putInt(rate * 4); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(data.toInt())
        }.array()
    }

    private fun safeName(title: String): String =
        title.substringBeforeLast('.').ifBlank { "track" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(80)

    private fun folderLabel(context: Context, song: String): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "音樂/StemDJ/$song"
        else File(legacyDir(context), song).path

    private fun legacyDir(context: Context) =
        File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "StemDJ")

    private fun write(context: Context, song: String, fileName: String, mime: String, body: (OutputStream) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val relPath = "${Environment.DIRECTORY_MUSIC}/StemDJ/$song/"
            // Exporting twice replaces the earlier file instead of piling up "(1)" copies.
            resolver.query(
                collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(relPath, fileName), null,
            )?.use { c ->
                while (c.moveToNext()) {
                    resolver.delete(android.content.ContentUris.withAppendedId(collection, c.getLong(0)), null, null)
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: throw IOException("無法建立 $fileName")
            try {
                resolver.openOutputStream(uri)?.use(body) ?: throw IOException("無法寫入 $fileName")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            val dir = File(legacyDir(context), song).apply { mkdirs() }
            File(dir, fileName).outputStream().use(body)
        }
    }
}
