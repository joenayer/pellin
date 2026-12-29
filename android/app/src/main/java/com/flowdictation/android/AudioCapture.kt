package com.flowdictation.android

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File

/**
 * 16 kHz mono PCM16 microphone capture via [AudioRecord].
 *
 * Runs a dedicated capture thread; [onLevel] receives a 0..1 loudness estimate.
 * [stop] returns the full utterance as normalized float samples for sherpa-onnx.
 * [onCapReached] fires once on the capture thread when the 5-minute cap ends
 * capture; the owner should stop-and-transcribe (state must not stick).
 *
 * Voice-gate note ("Only my voice", see VoiceVerifier): the retained take and
 * the [onSamples] chunks are gain-adjusted — [QuietVoiceGain] rewrites the
 * read buffer before it is copied. The gate in DictationService therefore
 * judges gain-adjusted audio today. That is acceptable for the placeholder
 * verifier, but a real speaker-embedding verifier should be evaluated on
 * original microphone audio (docs/voice-filtering.md): if it proves to
 * matter, the raw chunk must be tapped here, before `gain.process`, not
 * reconstructed downstream.
 */
class AudioCapture(
    private val sampleRate: Int = 16000,
    private val onLevel: (Float) -> Unit = {},
    private val onCapReached: () -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val boostQuietVoice: Boolean = true,
    private val onQuiet: (Boolean) -> Unit = {},
    private val onAudioStatus: (AudioSignalStatus) -> Unit = {},
    /**
     * Per accepted live frame: true when the frame is speech, false when
     * it is quiet by [AudioSignalMonitor]'s floor. Never called for warm
     * (pre-roll) or paused frames — those are not take audio yet, or any
     * more. Only DictationService passes this (the silence auto-stop);
     * voice notes use NoteRecorder, a separate class, and never see it.
     */
    private val onSpeechFrame: ((Boolean) -> Unit)? = null,
    /** Accepted, gain-adjusted PCM. Immutable and identical to the retained take. Never block here. */
    private val onSamples: ((ShortArray) -> Unit)? = null,
    /**
     * Debug-only test seam: when non-null and the file exists, capture reads that
     * PCM16 mono WAV in real time instead of the microphone (see [start]). The
     * caller passes a file only for debug builds; with the file absent the
     * microphone path below is completely unchanged.
     */
    private val debugAudioFile: File? = null,
    /** Already gain-adjusted PCM from a discarded take, restored ahead of new audio. */
    private val seedPcm: ShortArray? = null,
    /** Start paused (used when a discarded take is restored, never live). */
    private val startPaused: Boolean = false,
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null
    // Recorder lifecycle changes are serialized with pause boundaries by [lock].
    private var recorder: AudioRecord? = null
    private var recorderEpoch = 0L
    /** WAV samples for the debug seam; null on the normal microphone path. */
    @Volatile private var debugSamples: ShortArray? = null
    private val lock = Any()

    // Guarded by [lock].
    private val captured = ArrayList<ShortArray>()
    private var capturedCount = 0
    private val gain = QuietVoiceGain(sampleRate)
    private val signal = AudioSignalMonitor(sampleRate)

    // Mic pre-warm (Batch D, I-084). While [warmMode] holds, the capture
    // thread runs and processed chunks roll into [preRoll] only: nothing
    // is retained as a take, streamed to a recognizer, or metered.
    // [beginTake] drains the ring into the take exactly once, ahead of
    // every live chunk. A seeded (restored) capture never warms — the
    // Batch A seed contract owns its first samples.
    private val preRoll = PreRollBuffer(sampleRate)
    @Volatile private var warmMode = false

    /** Samples the last begun take was prepended with (0 = no pre-roll). */
    @Volatile var preRollSamples: Int = 0
        private set

    /** True while this capture is warming and no take has begun. */
    val isWarming: Boolean get() = warmMode && running

    /** Pre-roll this capture currently offers a take, in milliseconds. */
    val preRollDurationMs: Long
        get() = (if (isWarming) synchronized(lock) { preRoll.size } else preRollSamples) *
            1000L / sampleRate
    @Volatile private var paused = false
    @Volatile private var pauseEpoch = 0L
    @Volatile private var durationSamples = 0L

    val isPaused: Boolean get() = paused
    val capturedDurationMs: Long get() = durationSamples * 1000 / sampleRate

    /**
     * Pausing closes the microphone: the capture thread stops and releases
     * AudioRecord, keeping this take's samples. Resuming opens it again and
     * appends to the same take. While paused there is no recording client.
     */
    fun setPaused(value: Boolean) {
        synchronized(lock) {
            if (paused != value) {
                paused = value
                pauseEpoch++
                gain.reset()
                signal.reset()
                // Stop before a Resume can enter this lock. The capture thread
                // must retire this recorder even if it never observes paused.
                if (value) recorder?.let(::stopRecorderLocked)
            }
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (lock as Object).notifyAll()
        }
        if (value) {
            runCatching { onLevel(0f) }
            runCatching { onQuiet(false) }
            runCatching { onAudioStatus(AudioSignalStatus.LISTENING) }
        }
    }

    val isRunning: Boolean
        get() = running

    /**
     * Starts capture. Returns false (with [lastError] set) if the microphone
     * cannot be opened.
     */
    @Volatile
    var lastError: String? = null
        private set

    // MissingPermission is intentional: DictationService checks RECORD_AUDIO
    // before starting, and a mid-flight revoke throws SecurityException,
    // which the try/catch below turns into a clean false.
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) {
            // Starting a warmed capture begins its take (see [beginTake]).
            if (warmMode) beginTake()
            return true
        }
        lastError = null
        // Debug seam (see debugAudioFile): a staged WAV replaces the microphone
        // so the real pipeline can be timed end to end on an emulator. Debug
        // builds only; the file can only be placed with adb run-as.
        debugAudioFile?.takeIf { it.isFile }?.let { return startDebug(it) }
        if (startPaused) {
            // A restored take must not open the microphone until Resume.
            synchronized(lock) { resetCaptureLocked() }
            recorder = null
            running = true
            try {
                thread = Thread(::captureLoop, "FlowAudioCapture").also { it.start() }
            } catch (e: Exception) {
                running = false
                lastError = "Could not start the microphone. Try again."
                return false
            }
            return true
        }
        val minBuf = try {
            AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return false
        }
        if (minBuf <= 0) {
            lastError = "Microphone does not support 16 kHz mono PCM16."
            return false
        }
        val bufferSize = maxOf(minBuf * 2, sampleRate * 2)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "The microphone is busy. Close other apps using it, then try again."
            rec.release()
            return false
        }
        synchronized(lock) {
            resetCaptureLocked()
            recorder = rec
            recorderEpoch = pauseEpoch
        }
        running = true
        try {
            thread = Thread(::captureLoop, "FlowAudioCapture").also { it.start() }
        } catch (e: Exception) {
            running = false
            recorder = null
            rec.release()
            lastError = "Could not start the microphone. Try again."
            return false
        }
        return true
    }

    /**
     * Warms the audio path ahead of a take (Batch D, I-084): opens the
     * microphone and rolls processed audio into the pre-roll ring so
     * [beginTake] can prepend the last ~1 s. The mic is held only from
     * this call until [beginTake] or [stop]/[stopPcm] — DictationService
     * warms only inside an armed take (its PREPARING state, after the
     * user's explicit start), never on field focus or bubble display, so
     * the system mic indicator never lights for a take the user did not
     * ask for. A seeded (restored) or start-paused capture refuses: its
     * first samples belong to the seed, byte-identical to Batch A.
     */
    fun warmUp(): Boolean {
        if (running) return isWarming
        if (seedPcm != null || startPaused) return false
        lastError = null
        debugAudioFile?.takeIf { it.isFile }?.let { return startDebug(it, warm = true) }
        val rec = openRecorder() ?: return false
        synchronized(lock) {
            resetCaptureLocked()
            recorder = rec
            recorderEpoch = pauseEpoch
            warmMode = true
        }
        running = true
        try {
            thread = Thread(::captureLoop, "FlowAudioCapture").also { it.start() }
        } catch (e: Exception) {
            running = false
            synchronized(lock) { warmMode = false; recorder = null }
            rec.release()
            lastError = "Could not start the microphone. Try again."
            return false
        }
        return true
    }

    /**
     * Begins the take on a warmed capture: the pre-roll ring drains into
     * the retained take exactly once, in order, ahead of every live chunk,
     * and reaches [onSamples] as the take's first chunk so the streamed
     * and retained audio agree. A no-op on a capture that is not warming.
     */
    fun beginTake() {
        var drained: ShortArray? = null
        synchronized(lock) {
            if (!warmMode) return
            warmMode = false
            val pre = preRoll.drain()
            preRollSamples = pre.size
            if (pre.isNotEmpty()) {
                captured.add(pre)
                capturedCount += pre.size
                durationSamples += pre.size.toLong()
                drained = pre
            }
        }
        drained?.let { samples -> runCatching { onSamples?.invoke(samples) } }
    }

    /** Debug seam start: load the WAV, then run the normal capture loop from it. */
    private fun startDebug(file: File, warm: Boolean = false): Boolean {
        val samples = try {
            parseDebugWav(file.readBytes(), sampleRate)
        } catch (e: Exception) {
            lastError = "Could not read the debug audio file. Try again."
            return false
        }
        if (samples == null) {
            lastError = "Debug audio file must be PCM16 mono WAV at $sampleRate Hz."
            return false
        }
        synchronized(lock) {
            resetCaptureLocked()
            warmMode = warm
        }
        recorder = null
        debugSamples = samples
        running = true
        try {
            thread = Thread(::captureLoop, "FlowAudioCapture").also { it.start() }
        } catch (e: Exception) {
            running = false
            debugSamples = null
            lastError = "Could not start the microphone. Try again."
            return false
        }
        return true
    }

    /** Stop accepting audio immediately, without joining a thread or calling AudioRecord on main. */
    fun requestStop() {
        synchronized(lock) {
            running = false
            pauseEpoch++
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (lock as Object).notifyAll()
        }
    }

    /** Opens (but does not start) a recorder; sets [lastError] and returns null on failure. */
    @SuppressLint("MissingPermission")
    private fun openRecorder(): AudioRecord? {
        val minBuf = try {
            AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return null
        }
        if (minBuf <= 0) {
            lastError = "Microphone does not support 16 kHz mono PCM16."
            return null
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, sampleRate * 2),
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "The microphone is busy. Close other apps using it, then try again."
            rec.release()
            return null
        }
        return rec
    }

    /** Clears capture state, preloads any restored PCM and applies the start pause. */
    private fun resetCaptureLocked() {
        captured.clear()
        capturedCount = 0
        durationSamples = 0
        val seed = seedPcm
        if (seed != null && seed.isNotEmpty()) {
            val count = minOf(seed.size, sampleRate * 300)
            captured.add(seed.copyOf(count))
            capturedCount = count
            durationSamples = count.toLong()
        }
        paused = startPaused
        pauseEpoch++
        gain.reset()
        signal.reset()
        preRoll.clear()
        preRollSamples = 0
    }

    /**
     * Stops capture and returns normalized float samples in [-1, 1].
     * Safe to call when not recording (returns empty array).
     */
    fun stop(): FloatArray {
        val pcm = stopPcm()
        return FloatArray(pcm.size) { pcm[it] / 32768.0f }
    }

    /** Stops capture and returns the retained PCM16 audio (used to keep a discarded take). */
    fun stopPcm(): ShortArray {
        requestStop()
        synchronized(lock) {
            recorder?.let(::stopRecorderLocked)
        }
        try {
            thread?.join(3000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        thread = null
        debugSamples = null
        synchronized(lock) {
            recorder?.let(::closeRecorderLocked)
            val out = ShortArray(capturedCount)
            var target = 0
            for (chunk in captured) {
                chunk.copyInto(out, target)
                target += chunk.size
            }
            captured.clear()
            capturedCount = 0
            // A warm that never began a take leaves nothing behind.
            preRoll.clear()
            warmMode = false
            return out
        }
    }

    /** Unblocks a pending read. Only the capture thread starts a recorder. */
    private fun stopRecorderLocked(rec: AudioRecord) {
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
        }
    }

    /** Retires each recorder once, including Stop racing a pause or read. */
    private fun closeRecorderLocked(rec: AudioRecord) {
        if (recorder !== rec) return
        stopRecorderLocked(rec)
        runCatching { rec.release() }
        recorder = null
    }

    private fun captureLoop() {
        var rec: AudioRecord?
        var recEpoch: Long
        synchronized(lock) {
            rec = recorder
            recEpoch = recorderEpoch
        }
        val debug = debugSamples
        // 32 ms per read: RMS updates keep pace with the 30 fps bubble without polling.
        val buf = ShortArray(512)
        var lastQuiet = false
        var lastStatus = AudioSignalStatus.LISTENING
        var recStarted = false
        // Debug seam pacing: one chunk per buffer duration, like a live mic;
        // after the file ends, silence is delivered until stopped. Everything
        // below this read (accept, gain, callbacks, cap) is shared unchanged.
        val chunkNs = buf.size * 1_000_000_000L / sampleRate
        var debugPos = 0
        var nextChunkAtNs = System.nanoTime()
        while (running) {
            var startError: String? = null
            val readEpoch = synchronized(lock) {
                // Every pause boundary invalidates the recorder permanently.
                // A quick Resume cannot make an already stopped recorder live.
                if (rec != null && recEpoch != pauseEpoch) {
                    closeRecorderLocked(rec!!)
                    rec = null
                    recStarted = false
                }
                if (!running) return@synchronized null
                if (paused) {
                    if (running) {
                        try {
                            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                            (lock as Object).wait(250)
                        } catch (_: InterruptedException) {
                        }
                    }
                    nextChunkAtNs = System.nanoTime()
                    return@synchronized null
                }
                if (debug == null && !recStarted) {
                    if (rec == null) {
                        rec = openRecorder()
                        if (rec == null) {
                            startError = lastError ?: "Could not start the microphone. Try again."
                            running = false
                            return@synchronized null
                        }
                        recorder = rec
                        recorderEpoch = pauseEpoch
                        recEpoch = recorderEpoch
                    }
                    try {
                        // Pausing cannot slip between start and publication of
                        // this generation, then leave a microphone running.
                        rec!!.startRecording()
                        recStarted = true
                    } catch (e: Exception) {
                        startError = "Could not start the microphone. Try again."
                        running = false
                        return@synchronized null
                    }
                }
                // Use the generation that was checked with recorder startup,
                // never a newer epoch sampled after this recorder was stopped.
                pauseEpoch
            }
            if (startError != null) {
                reportError(startError!!)
                break
            }
            if (readEpoch == null) continue
            val n: Int
            if (debug != null) {
                nextChunkAtNs += chunkNs
                val sleepNs = nextChunkAtNs - System.nanoTime()
                if (sleepNs > 0) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepNs < -4 * chunkNs) {
                    nextChunkAtNs = System.nanoTime()
                }
                if (!running) break
                val take = minOf(buf.size, (debug.size - debugPos).coerceAtLeast(0))
                if (take > 0) {
                    debug.copyInto(buf, 0, debugPos, debugPos + take)
                    debugPos += take
                }
                if (take < buf.size) buf.fill(0, take, buf.size)
                n = buf.size
            } else {
                n = try {
                    rec!!.read(buf, 0, buf.size)
                } catch (e: Exception) {
                    // A pause stops the recorder under a blocked read; that is
                    // the close-the-mic path, not a capture failure.
                    if (paused || !running || readEpoch != pauseEpoch) continue
                    reportError("Could not read from the microphone. Try again.")
                    break
                }
                if (n < 0) {
                    if (paused || !running || readEpoch != pauseEpoch) continue
                    reportError("Could not read from the microphone. Try again.")
                    break
                }
                if (n == 0) {
                    Thread.yield()
                    continue
                }
            }
            // Hard cap: 5 minutes per utterance to bound memory.
            var level = 0f
            var quiet = false
            var speechFrame = false
            var audioStatus = AudioSignalStatus.LISTENING
            var acceptedSamples: ShortArray? = null
            val accepted = synchronized(lock) {
                // A frame crossing either pause boundary is discarded too.
                if (!running || paused || readEpoch != pauseEpoch) return@synchronized 0
                if (warmMode) {
                    // Warm (I-084): the processed chunk rolls into the
                    // pre-roll ring only — not retained, not streamed,
                    // not metered, and the take cap does not apply.
                    signal.process(buf, n)
                    gain.process(buf, n, boostQuietVoice)
                    preRoll.offer(buf, n)
                    return@synchronized 0
                }
                val count = minOf(n, sampleRate * 300 - capturedCount)
                if (count > 0) {
                    signal.process(buf, count)
                    gain.process(buf, count, boostQuietVoice)
                    level = signal.level
                    speechFrame = !signal.frameQuiet
                    audioStatus = signal.status
                    quiet = audioStatus == AudioSignalStatus.TOO_QUIET
                    val chunk = buf.copyOf(count)
                    captured.add(chunk)
                    acceptedSamples = chunk
                }
                capturedCount += count
                durationSamples += count
                count
            }
            if (accepted == 0) continue
            acceptedSamples?.let { samples -> runCatching { onSamples?.invoke(samples) } }
            try { onLevel(level) } catch (_: Exception) {}
            onSpeechFrame?.let { callback ->
                try { callback(speechFrame) } catch (_: Exception) {}
            }
            if (audioStatus != lastStatus) {
                lastStatus = audioStatus
                runCatching { onAudioStatus(audioStatus) }
            }
            if (quiet != lastQuiet) {
                lastQuiet = quiet
                try { onQuiet(quiet) } catch (_: Exception) {}
            }
            val overCap = synchronized(lock) { capturedCount >= sampleRate * 300 }
            if (overCap) {
                running = false
                try {
                    onCapReached()
                } catch (_: Exception) {
                }
                break
            }
        }
        // Close as soon as capture ends, even while recognition is still busy.
        synchronized(lock) {
            rec?.let(::closeRecorderLocked)
            running = false
        }
    }

    private fun reportError(message: String) {
        lastError = message
        try { onError(message) } catch (_: Exception) {}
    }

    companion object {
        /**
         * Minimal RIFF parser for the debug seam: PCM16 mono WAV at
         * [expectedRate] only; returns null for anything else so a bad file
         * fails loudly instead of silently feeding the pipeline garbage.
         */
        internal fun parseDebugWav(bytes: ByteArray, expectedRate: Int = 16000): ShortArray? {
            fun tag(offset: Int): String? =
                if (offset + 4 <= bytes.size) String(bytes, offset, 4, Charsets.US_ASCII) else null
            fun u32(offset: Int): Long? = if (offset + 4 <= bytes.size) {
                (bytes[offset].toLong() and 0xFF) or
                    ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                    ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                    ((bytes[offset + 3].toLong() and 0xFF) shl 24)
            } else null
            fun u16(offset: Int): Int? = if (offset + 2 <= bytes.size) {
                (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            } else null

            if (tag(0) != "RIFF" || tag(8) != "WAVE") return null
            var fmtOk = false
            var offset = 12
            while (offset + 8 <= bytes.size) {
                val id = tag(offset) ?: return null
                val size = u32(offset + 4) ?: return null
                val body = offset + 8
                if (body + size > bytes.size) return null
                when (id) {
                    "fmt " -> {
                        if (size < 16) return null
                        val format = u16(body) ?: return null
                        val channels = u16(body + 2) ?: return null
                        val rate = u32(body + 4) ?: return null
                        val bits = u16(body + 14) ?: return null
                        if (format != 1 || channels != 1 || rate != expectedRate.toLong() || bits != 16) {
                            return null
                        }
                        fmtOk = true
                    }
                    "data" -> {
                        if (!fmtOk) return null
                        val count = (size / 2).toInt()
                        return ShortArray(count) { i ->
                            val lo = bytes[body + i * 2].toInt() and 0xFF
                            val hi = bytes[body + i * 2 + 1].toInt()
                            ((hi shl 8) or lo).toShort()
                        }
                    }
                }
                // Chunks are padded to an even size.
                offset = body + size.toInt() + (size.toInt() % 2)
            }
            return null
        }
    }
}

