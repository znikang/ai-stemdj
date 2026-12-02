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

    // whisper.cpp: word-timed lyrics on the phone (whisper_jni.cpp)
    external fun whisperInit(modelPath: String): Long
    external fun whisperFree(ctx: Long)
    /** JSON [{"text", "words": [{"w", "s", "e"}]}] or null. Slow: background thread. */
    /** Stops a whisperTranscribeWav running on another thread, or the next one (it returns null), until reset. */
    external fun whisperCancel()
    /** Lets transcriptions run again after whisperCancel(). */
    external fun whisperResetCancel()
    /** How far the running transcription is, 0..100. */
    external fun whisperProgress(): Int
    external fun whisperTranscribeWav(ctx: Long, wavPath: String, language: String?, threads: Int): String?
}
