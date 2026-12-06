package com.example.stemdj

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A Mac running StemDJ on the same network (Bonjour `_stemdj._tcp`). */
data class MacService(val name: String, val host: String, val port: Int)

/** A song in the Mac's own library (GET /songs). */
data class MacSong(
    val id: String, val title: String, val status: String, val progress: Float,
    val duration: Double, val bpm: Double?, val lyrics: String, val addedAt: Long, val error: String?,
) {
    val done get() = status == "done"
}

/** Progress of one song sent to the Mac. */
data class MacJob(val key: String, val title: String, val stage: String, val progress: Float, val done: Boolean = false, val error: String? = null)

/**
 * Talks to the Mac app (see ai-stemdj-mac RemoteServer.swift): discovery,
 * pairing, upload -> wait -> download of the six BS-RoFormer SW stems (AAC, or
 * WAV from an older Mac).
 * Blocking network calls: call the suspend functions from Dispatchers.IO.
 */
class MacClient(private val context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _found = MutableStateFlow<List<MacService>>(emptyList())
    val found: StateFlow<List<MacService>> = _found
    private var discovery: NsdManager.DiscoveryListener? = null

    // ------------------------------------------------------------ pairing state

    private val prefs = context.getSharedPreferences("mac", Context.MODE_PRIVATE)
    val pairedName: String? get() = prefs.getString("name", null)
    private val token: String? get() = prefs.getString("token", null)

    fun forget() = prefs.edit().clear().apply()

    /** The paired Mac's current address: from discovery, else the last one that worked. */
    fun pairedAddress(): MacService? {
        val name = pairedName ?: return null
        _found.value.firstOrNull { it.name == name }?.let { return it }
        val host = prefs.getString("host", null) ?: return null
        return MacService(name, host, prefs.getInt("port", 0))
    }

    // ---------------------------------------------------------------- discovery

    fun startDiscovery() {
        if (discovery != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { discovery = null }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                _found.update { list -> list.filterNot { it.name == info.serviceName } }
            }
        }
        discovery = l
        runCatching { nsd.discoverServices("_stemdj._tcp", NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { discovery = null }
    }

    fun stopDiscovery() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
    }

    @Suppress("DEPRECATION")  // resolveService is deprecated on Android 14 but still works everywhere
    private fun resolve(info: NsdServiceInfo) {
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceResolved(si: NsdServiceInfo) {
                val host = si.host?.hostAddress ?: return
                val m = MacService(si.serviceName, if (host.contains(':')) "[$host]" else host, si.port)
                _found.update { list -> list.filterNot { it.name == m.name } + m }
                if (m.name == pairedName) prefs.edit().putString("host", m.host).putInt("port", m.port).apply()
            }
        })
    }

    // ------------------------------------------------------------------ calls

    /** Pairs with the 4-digit code shown on the Mac. Throws with a readable message. */
    fun pair(mac: MacService, code: String) {
        val body = JSONObject().put("code", code.trim()).put("device", "${Build.MANUFACTURER} ${Build.MODEL}").toString()
        val o = JSONObject(request(mac, "POST", "/pair", body.toByteArray(), "application/json", auth = false))
        prefs.edit().putString("name", mac.name).putString("token", o.getString("token"))
            .putString("host", mac.host).putInt("port", mac.port).apply()
    }

    /**
     * Sends [uri] to the Mac, waits for BS-RoFormer SW and downloads the stems
     * (drums bass other vocals guitar piano .wav) into [outDir].
     */
    suspend fun separate(
        uri: Uri, title: String, outDir: File, onJobId: (String) -> Unit = {}, karaoke: Boolean = false,
        onStage: (String, Float) -> Unit,
    ): String {
        val mac = pairedAddress() ?: throw IOException("還沒有配對 Mac（到「Mac」分頁配對）")
        // 1. upload
        onStage("上傳到 ${mac.name}", 0f)
        // The Mac reads Content-Length (no chunked uploads): the size must be known.
        val size = if (uri.scheme == "file") File(uri.path ?: "").length().takeIf { it > 0 } ?: -1L
        else context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L
        // karaoke=1: the Mac's fast mode (less chunk overlap, the two karaoke files made first).
        val c = open(mac, "POST", "/jobs?name=" + URLEncoder.encode(title, "UTF-8") + if (karaoke) "&karaoke=1" else "")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        if (size > 0) c.setFixedLengthStreamingMode(size) else c.setChunkedStreamingMode(64 * 1024)
        context.contentResolver.openInputStream(uri)?.use { input ->
            c.outputStream.use { out ->
                val buf = ByteArray(64 * 1024)
                var sent = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    if (size > 0) onStage("上傳到 ${mac.name}", sent.toFloat() / size)
                }
            }
        } ?: throw IOException("讀不了檔案")
        val id = JSONObject(readResponse(c)).getString("id")
        onJobId(id)

        // 2. wait
        var stems: List<String> = emptyList()
        while (true) {
            val o = JSONObject(request(mac, "GET", "/jobs/$id"))
            when (o.optString("status")) {
                "done" -> {
                    stems = stemNames(o)
                    break
                }
                "failed" -> throw IOException("Mac 分軌失敗：" + o.optString("error"))
                "separating" -> onStage("Mac 分軌中", o.optDouble("progress", 0.0).toFloat())
                else -> onStage("Mac 排隊中", 0f)
            }
            delay(1500)
        }

        // 3. download
        if (!(karaoke && downloadKaraoke(mac, id, outDir, onStage))) downloadStems(mac, id, stems, outDir, onStage)
        return id
    }

    /** The Mac's library: everything dragged into StemDJ for Mac (separated or not). */
    fun listSongs(): List<MacSong> {
        val mac = pairedAddress() ?: throw IOException("還沒有配對 Mac")
        val a = org.json.JSONArray(request(mac, "GET", "/songs"))
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            MacSong(
                id = o.getString("id"), title = o.optString("title"), status = o.optString("status"),
                progress = o.optDouble("progress", 0.0).toFloat(), duration = o.optDouble("duration", 0.0),
                bpm = if (o.has("bpm")) o.optDouble("bpm") else null, lyrics = o.optString("lyrics"),
                addedAt = (o.optDouble("addedAt", 0.0) * 1000).toLong(), error = o.optString("error").ifBlank { null },
            )
        }.sortedByDescending { it.addedAt }
    }

    /** Downloads a song the Mac already separated (no upload). */
    fun download(id: String, outDir: File, karaoke: Boolean = false, onStage: (String, Float) -> Unit) {
        val mac = pairedAddress() ?: throw IOException("還沒有配對 Mac（到「Mac」分頁配對）")
        val o = JSONObject(request(mac, "GET", "/jobs/$id"))
        if (o.optString("status") != "done") throw IOException("Mac 還沒分完這首")
        if (karaoke && downloadKaraoke(mac, id, outDir, onStage)) return
        downloadStems(mac, id, stemNames(o), outDir, onStage)
    }

    /** The stems of a done job, then guitar1 / guitar2 if the Mac split the guitar (newer Macs). */
    private fun stemNames(o: JSONObject): List<String> {
        val a = o.getJSONArray("stems")
        val g = o.optJSONArray("guitars")
        return (0 until a.length()).map { a.getString(it) } + (0 until (g?.length() ?: 0)).map { g!!.getString(it) }
    }

    /**
     * The karaoke app's two files as AAC (instrumental.m4a = every stem but the
     * vocals, vocals.m4a), a fifth of the six WAVs. False if this Mac's StemDJ
     * is too old to make them (then download the stems).
     */
    private fun downloadKaraoke(mac: MacService, id: String, outDir: File, onStage: (String, Float) -> Unit): Boolean {
        outDir.mkdirs()
        for ((i, name) in listOf("instrumental", "vocals").withIndex()) {
            onStage(if (i == 0) "下載伴奏（Mac 轉 AAC）" else "下載人聲", i / 2f)
            val conn = open(mac, "GET", "/jobs/$id/karaoke/$name.m4a")
            conn.readTimeout = 180_000  // the first request makes the file
            val code = conn.responseCode
            if (code == 404 && i == 0) { conn.disconnect(); return false }
            if (code != 200) throw IOException("下載 $name 失敗（HTTP $code）")
            val tmp = File(outDir, "$name.m4a.part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 256 * 1024) } }
            conn.disconnect()
            if (!tmp.renameTo(File(outDir, "$name.m4a"))) throw IOException("存不了 $name")
        }
        File(outDir, "mac_id").writeText(id)
        onStage("完成", 1f)
        return true
    }

    /** Asks the Mac to separate (again) a song in its library. */
    fun requestSeparate(id: String) {
        val mac = pairedAddress() ?: throw IOException("還沒有配對 Mac")
        request(mac, "POST", "/songs/$id/separate", ByteArray(0), "application/json")
    }

    /**
     * The stems as AAC (.m4a 256 kbps, a fifth of the WAVs) when the Mac's StemDJ
     * can make them, else WAV (<name>.wav) from an older one.
     */
    private fun downloadStems(mac: MacService, id: String, stems: List<String>, outDir: File, onStage: (String, Float) -> Unit) {
        outDir.mkdirs()
        var ext = "m4a"
        stems.forEachIndexed { i, name ->
            onStage(if (i == 0) "下載分軌（Mac 轉 AAC）" else "下載分軌", i.toFloat() / stems.size)
            var conn = open(mac, "GET", "/jobs/$id/stems/$name.$ext").apply { readTimeout = 180_000 }
            if (i == 0 && conn.responseCode == 404) {
                conn.disconnect()
                ext = "wav"
                conn = open(mac, "GET", "/jobs/$id/stems/$name")
            }
            if (conn.responseCode != 200) throw IOException("下載 $name 失敗（HTTP ${conn.responseCode}）")
            val tmp = File(outDir, "$name.$ext.part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 256 * 1024) } }
            conn.disconnect()
            for (e in listOf("m4a", "mp3", "wav")) File(outDir, "$name.$e").delete()
            if (!tmp.renameTo(File(outDir, "$name.$ext"))) throw IOException("存不了 $name")
        }
        File(outDir, "mac_id").writeText(id)  // to ask for the lyrics later
        onStage("完成", 1f)
    }

    sealed interface MacLyrics {
        data class Ready(val json: String) : MacLyrics
        data object Pending : MacLyrics   // Whisper still running
        data object None : MacLyrics      // the Mac found nothing
        data object Offline : MacLyrics
    }

    /** Lyrics the Mac made for job [id] (Whisper-aligned), if any yet. */
    /** Takes a job out of the Mac's queue, or stops it if it is separating. */
    fun cancelJob(id: String) {
        val mac = pairedAddress() ?: return
        request(mac, "POST", "/jobs/$id/cancel", ByteArray(0), "application/json")
    }

    fun lyrics(id: String): MacLyrics = runCatching {
        val mac = pairedAddress() ?: return MacLyrics.Offline
        val c = open(mac, "GET", "/jobs/$id/lyrics")
        when (c.responseCode) {
            200 -> MacLyrics.Ready(readResponse(c))
            202 -> MacLyrics.Pending.also { c.disconnect() }
            else -> MacLyrics.None.also { c.disconnect() }
        }
    }.getOrElse { MacLyrics.Offline }

    private fun open(mac: MacService, method: String, path: String, auth: Boolean = true): HttpURLConnection {
        val c = URL("http://${mac.host}:${mac.port}$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5000
        c.readTimeout = 60_000
        if (auth) token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        return c
    }

    private fun request(mac: MacService, method: String, path: String, body: ByteArray? = null,
                        type: String? = null, auth: Boolean = true): String {
        val c = open(mac, method, path, auth)
        if (body != null) {
            c.doOutput = true
            type?.let { c.setRequestProperty("Content-Type", it) }
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        return readResponse(c)
    }

    /** Body of a 2xx response; otherwise throws with the server's error text. */
    private fun readResponse(c: HttpURLConnection): String {
        try {
            val code = c.responseCode
            if (code in 200..299) return c.inputStream.bufferedReader().use { it.readText() }
            val err = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val msg = runCatching { JSONObject(err).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() }
            throw IOException(msg ?: "Mac 回應 HTTP $code")
        } finally {
            c.disconnect()
        }
    }
}
