package com.example.stemdj

/** Called from native code during separation, on the separating thread. */
fun interface ProgressListener {
    fun onProgress(progress: Float)
}

/** Thin JNI layer over the C++ engine. See app/src/main/cpp/jni_bridge.cpp. */
object NativeBridge {
    init {
        System.loadLibrary("stemdj")
    }

    external fun create(): Long
    external fun destroy(handle: Long)

    /** Opens the Oboe output stream. */
    external fun start(handle: Long): Boolean
    external fun stop(handle: Long)

    // --- separation (blocking calls: use a background thread) ---
    /** Loads the model for [engine] (an [Engine.id]). @return null on success, else an error. */
    external fun loadModel(handle: Long, engine: Int, modelPath: String, npuConfig: String): String?
    /** NPU probe; call only in the :npuprobe process. First line "RESULT ...". */
    external fun probeNpu(handle: Long, modelPath: String, config: String): String
    /** Tiny-model NPU reachability check; call only in the :npuprobe process. */
    external fun probeTiny(handle: Long, modelPath: String): String
    /** @return null on success, otherwise an error message ("cancelled" if cancelled). */
    external fun separate(handle: Long, engine: Int, inWav: String, outDir: String, listener: ProgressListener?): String?
    external fun cancelSeparation(handle: Long)
    /** Cache dir for compiled NPU graphs + native lib dir (QNN skel libs for the DSP). */
    external fun setPaths(handle: Long, cacheDir: String, nativeLibDir: String)
    /** Report of the last ONNX model load: first line "NPU 啟用" or "CPU", then details. */
    external fun engineInfo(handle: Long): String

    // --- decks ---
    /** Blocking file read. @return null on success, otherwise an error message. */
    external fun loadStems(handle: Long, deck: Int, paths: Array<String>): String?
    /** Frees tracks the audio thread has released. Call periodically. */
    external fun collectGarbage(handle: Long)

    external fun setPlaying(handle: Long, deck: Int, playing: Boolean)
    external fun seek(handle: Long, deck: Int, seconds: Double)
    external fun setRate(handle: Long, deck: Int, rate: Float)
    /** Keylock: tempo changes keep the pitch (time-stretch). */
    external fun setKeylock(handle: Long, deck: Int, on: Boolean)
    /** Jog wheel: while scratching the deck follows [setScratchVelocity] (track s per s, negative = backwards). */
    external fun setScratch(handle: Long, deck: Int, on: Boolean)
    external fun setScratchVelocity(handle: Long, deck: Int, velocity: Float)
    /** Temporary tempo multiplier (jog edge nudge), 1 = none. */
    external fun setBend(handle: Long, deck: Int, bend: Float)
    external fun setDeckGain(handle: Long, deck: Int, gain: Float)
    external fun setStemGain(handle: Long, deck: Int, stem: Int, gain: Float)
    external fun setStemMute(handle: Long, deck: Int, stem: Int, muted: Boolean)
    external fun setStemSolo(handle: Long, deck: Int, stem: Int, solo: Boolean)
    external fun setCrossfader(handle: Long, x: Float)
    external fun setMasterGain(handle: Long, gain: Float)

    /** out = [positionSec, durationSec, playing, peak, loaded, bpmNow, syncFactor, loopStart, loopEnd] (loop -1 = none) */
    external fun getDeckState(handle: Long, deck: Int, out: FloatArray)

    /** Beats of a drums stem WAV: [downbeat, bpm, beat seconds…], or null. Slow (~1 s): background thread. */
    external fun analyzeBeats(path: String): DoubleArray?
    external fun setBeatGrid(handle: Long, deck: Int, beats: DoubleArray, downbeat: Int)
    /** SYNC: this deck follows the other deck's tempo and beat. */
    external fun setSync(handle: Long, deck: Int, on: Boolean)
    /** Loops [beats] beats from the beat nearest the playhead (resizes a loop that plays). false without beats. */
    external fun loopBeats(handle: Long, deck: Int, beats: Double): Boolean
    external fun setLoop(handle: Long, deck: Int, startSec: Double, endSec: Double)
    external fun clearLoop(handle: Long, deck: Int)

    // MP3 export (LAME): open, feed interleaved stereo 16-bit chunks, finish, close.
    external fun mp3Open(sampleRate: Int, kbps: Int): Long
    external fun mp3Encode(enc: Long, pcm: ShortArray, frames: Int): ByteArray?
    external fun mp3Finish(enc: Long): ByteArray
    external fun mp3Close(enc: Long)

    // SenseVoice-Small: word-timed lyrics on the phone (sensevoice_jni.cpp)
    external fun senseVoiceInit(modelPath: String, tokensPath: String, threads: Int): Long
    external fun senseVoiceFree(handle: Long)
    external fun senseVoiceCancel()
    /** How far the running transcription is, 0..100. */
    external fun senseVoiceProgress(): Int
    /** UTF-8 JSON [{"text", "words": [{"w", "s", "e"}]}], null on failure. Background thread. */
    external fun senseVoiceTranscribeWav(handle: Long, wavPath: String, language: String?): ByteArray?

    // --- decoded audio in native memory (pcm_jni.cpp): no temp WAVs ---
    external fun pcmNew(): Long
    external fun pcmFree(pcm: Long)
    external fun pcmReserve(pcm: Long, frames: Long)
    /** Decoder output ([bytes] at [offset] of a direct buffer) appended. False: out of memory. */
    external fun pcmAppend(pcm: Long, buf: java.nio.ByteBuffer, offset: Int, bytes: Int, rate: Int, channels: Int, isFloat: Boolean): Boolean
    external fun pcmFrames(pcm: Long): Long
    external fun pcmRate(pcm: Long): Int
    /** Frames [from, from + count) as 16-bit stereo into a direct buffer. @return frames copied. */
    external fun pcmRead(pcm: Long, from: Long, count: Int, dst: java.nio.ByteBuffer): Int
    /** A small 16 kHz mono WAV for the lyrics recognizer. Null or an error. */
    external fun pcmWriteWav16kMono(pcm: Long, path: String): String?
    /** A deck from memory: one Pcm per stem (copied). Null or an error. */
    external fun loadStemsPcm(handle: Long, deck: Int, pcms: LongArray): String?
    /** The song in memory -> its stems as new Pcms (the caller's). Null: see lastError. */
    external fun separatePcm(handle: Long, engine: Int, pcm: Long, listener: ProgressListener?): LongArray?
    external fun lastError(handle: Long): String?
    /** Beats of audio in memory: [downbeat, bpm, beats...] or null. */
    external fun analyzeBeatsPcm(pcm: Long): DoubleArray?
}
