package com.flowdictation.android

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import kotlin.math.sqrt

/**
 * One capture device for [NoteCaptureSession]: the seam that lets the
 * stop ordering be tested on the JVM with a fake whose read blocks.
 * The production implementation wraps an [AudioRecord].
 */
internal interface NoteCaptureDevice {
    fun startRecording()
    fun read(buffer: ShortArray): Int
    fun stop()
    fun release()
}

private class AudioRecordDevice(private val rec: AudioRecord) : NoteCaptureDevice {
    override fun startRecording() = rec.startRecording()
    override fun read(buffer: ShortArray): Int = rec.read(buffer, 0, buffer.size)
    override fun stop() {
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
        }
    }
    override fun release() {
        runCatching { rec.release() }
    }
}

/**
 * BUG-8: the capture thread and its stop ordering, with no Android types
 * of its own so it is unit-testable.
 *
 * [stop] sets [running] false and stops the device BEFORE joining the
 * thread: a capture thread blocked in `read()` only wakes when the
 * device is stopped, so joining first (the old NoteRecorder code) sat
 * for the full join timeout and then closed the writer under a still
 * live thread. The writer is closed exactly once, and only after the
 * join — i.e. after the capture thread has exited in the normal case.
 */
internal class NoteCaptureSession(
    private val device: NoteCaptureDevice,
    private val writePcm: (ShortArray, Int) -> Unit,
    private val closeWriter: () -> Unit,
    private val onLevel: (Float) -> Unit = {},
    private val onError: (String) -> Unit = {},
) {
    @Volatile var running = false
        private set

    @Volatile var threadExited = false
        private set

    private var thread: Thread? = null
    private val closeLock = Any()
    private var writerClosed = false

    val isThreadAlive: Boolean get() = thread?.isAlive == true

    fun start() {
        if (running) return
        running = true
        thread = Thread({ captureLoop() }, "PellinNoteRecorder").also { it.start() }
    }

    /** Stops capture and closes the writer exactly once. Returns after the join. */
    fun stop() {
        running = false
        // BUG-8: unblock the capture thread's read() first, mirroring
        // AudioCapture.stopPcm — only then does the join below return
        // promptly instead of timing out under a live microphone.
        runCatching { device.stop() }
        try {
            thread?.join(JOIN_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread?.isAlive != true) thread = null
        closeWriterOnce()
    }

    private fun closeWriterOnce() {
        val shouldClose = synchronized(closeLock) {
            if (writerClosed) false else {
                writerClosed = true
                true
            }
        }
        if (shouldClose) runCatching { closeWriter() }
    }

    private fun captureLoop() {
        val buf = ShortArray(512)
        try {
            try {
                device.startRecording()
            } catch (e: Exception) {
                reportError("Could not start the microphone. Try again.")
                running = false
                runCatching { device.release() }
                return
            }
            while (running) {
                val n = try {
                    device.read(buf)
                } catch (e: Exception) {
                    if (running) reportError("Could not read from the microphone. Try again.")
                    break
                }
                if (n < 0) {
                    if (running) reportError("Microphone read failed (AudioRecord error $n).")
                    break
                }
                if (n == 0) continue
                try {
                    writePcm(buf, n)
                } catch (e: Exception) {
                    reportError("Could not write the note audio. Try again.")
                    break
                }
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i] / 32768.0
                    sum += v * v
                }
                runCatching { onLevel(sqrt(sum / n).toFloat().coerceIn(0f, 1f)) }
            }
            runCatching { device.stop() }
            runCatching { device.release() }
            running = false
        } finally {
            threadExited = true
        }
    }

    private fun reportError(message: String) {
        try { onError(message) } catch (_: Exception) {}
    }

    companion object {
        const val JOIN_MS = 3000L
    }
}

/**
 * Long-form note capture: 16 kHz mono PCM16 streamed straight to a WAV file.
 *
 * Unlike [AudioCapture] — which keeps a dictation take in memory under a
 * 5-minute cap — a voice note runs as long as it runs, so samples are
 * written to disk as they arrive ([WavStreamWriter]) and nothing but one
 * read buffer is ever held. The stored audio is the raw microphone signal
 * (no quiet-voice gain): a note is a recording first, and transcription
 * reads the same file the person can play back.
 */
class NoteRecorder(
    private val onLevel: (Float) -> Unit = {},
    private val onError: (String) -> Unit = {},
) {
    // BUG-8: the live AudioRecord is kept (inside the session's device)
    // for the whole take so stop() can stop it before joining, instead
    // of the old code where only the capture thread ever touched it.
    private var session: NoteCaptureSession? = null
    private var writer: WavStreamWriter? = null

    @Volatile var lastError: String? = null
        private set

    val isRunning: Boolean get() = session?.running == true

    /** Samples written so far; the service turns this into the elapsed timer. */
    val recordedSamples: Long get() = writer?.samplesWritten ?: 0

    val recordedDurationMs: Long get() = recordedSamples * 1000 / WavFile.SAMPLE_RATE

    // MissingPermission is intentional: the caller checks RECORD_AUDIO
    // before starting, and a mid-flight revoke surfaces as a clean false.
    @SuppressLint("MissingPermission")
    fun start(file: File): Boolean {
        if (isRunning) return true
        lastError = null
        val minBuf = try {
            AudioRecord.getMinBufferSize(
                WavFile.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return false
        }
        if (minBuf <= 0) {
            lastError = "Microphone does not support 16 kHz mono PCM16."
            return false
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WavFile.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, WavFile.SAMPLE_RATE * 2),
            )
        } catch (e: Exception) {
            lastError = "Could not start the microphone. Try again."
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "Microphone init failed (in use by another app?)."
            rec.release()
            return false
        }
        val out = try {
            file.parentFile?.mkdirs()
            WavStreamWriter(file)
        } catch (e: Exception) {
            lastError = "Could not create the note file. Try again."
            rec.release()
            return false
        }
        writer = out
        val capture = NoteCaptureSession(
            device = AudioRecordDevice(rec),
            writePcm = { samples, count -> out.writePcm(samples, count) },
            closeWriter = { runCatching { out.close() } },
            onLevel = onLevel,
            onError = { message -> reportError(message) },
        )
        session = capture
        capture.start()
        return true
    }

    /** Stops capture, finalizes the WAV header, returns the duration in ms. */
    fun stop(): Long {
        // BUG-8: NoteCaptureSession.stop() stops the AudioRecord before
        // joining the capture thread, then closes the writer once, after
        // the thread exits. This call still blocks until that join is
        // done, so callers on the main thread must not call it there —
        // NoteRecordingService now runs it on its background executor.
        session?.stop()
        session = null
        val duration = recordedDurationMs
        writer = null
        return duration
    }

    private fun reportError(message: String) {
        lastError = message
        try { onError(message) } catch (_: Exception) {}
    }
}
