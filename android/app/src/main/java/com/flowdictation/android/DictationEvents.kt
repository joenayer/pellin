package com.flowdictation.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet

/** Dictation pipeline state. */
enum class DictState {
    IDLE,
    /** Model loading / mic opening: stop/cancel here aborts before capture. */
    PREPARING,
    RECORDING,
    TRANSCRIBING,
    /** Microphone cleanup after Discard; no further recording commands. */
    DISCARDING,
}

/** Callbacks for dictation activity. All are invoked on the main thread. */
interface DictationListener {
    fun onStateChanged(state: DictState) {}
    fun onLevel(level01: Float) {}
    fun onQuiet(quiet: Boolean) {}
    fun onPaused(paused: Boolean) {}
    fun onAudioStatus(status: AudioSignalStatus) {}
    fun onResult(text: String, durationMs: Long) {}
    /**
     * Live preview (Round 4, wC): words decoded mid-take, display only.
     * A separate callback from [onResult]/[onAutoResult] by design — a
     * listener cannot receive a preview through the delivery callbacks,
     * and a preview is never published as a pending result (see
     * [LivePreview]). An empty [LivePreview] clears the surface.
     */
    fun onLivePreview(preview: LivePreview) {}
    fun onError(message: String) {}
    fun onAutoResult(text: String, durationMs: Long, inserted: Boolean) {}
    /**
     * COPY-7 (Round 4): an automatic delivery that was verified as inserted
     * but whose cursor position was not confirmed. Rides its own callback so
     * every existing listener keeps its exact behaviour; only the bubble
     * overrides it (its chip reads "Inserted. Check the cursor." and the
     * delivered check is not drawn for an unconfirmed cursor).
     */
    fun onAutoResultCursorUnconfirmed(text: String, durationMs: Long) {}
    /** C6 (Round 15, Stream C): an automatic delivery that copied instead of inserting. */
    fun onAutoResultCopied(text: String, durationMs: Long, reason: CopiedReason?) {}
    fun onHistorySaved(text: String, entryId: Long) {}
    /** Discard Undo offer changed; [expiresAtUptimeMs] is 0 when no take is offered. */
    fun onDiscardUndoChanged(expiresAtUptimeMs: Long) {}
}

/**
 * Tiny main-thread event bus between [DictationService] and UI (activity, bubble).
 * No external dependencies (deliberately not coroutines/Flow: framework only).
 */
object DictationEvents {
    private val listeners = CopyOnWriteArraySet<DictationListener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTranscript = PendingTranscript()

    // -- Live preview (Round 4, wC) --------------------------------------
    // Display-only and structurally apart from [pendingTranscript]: the
    // preview accumulator below is the only preview state, the emit path
    // never touches pendingTranscript / onResult / onAutoResult, and a
    // take's final text never reads it. Guarded by its own monitor
    // because segments arrive on the service's background executor while
    // resets and flushes arrive on the main thread.
    private val livePreviewLock = Any()
    private var livePreviewAccumulator = LivePreviewAccumulator(enabled = false)
    @Volatile var livePreview: LivePreview = LivePreview("", 0)
        private set
    private val livePreviewFlush = Runnable {
        val flushed = synchronized(livePreviewLock) {
            livePreviewAccumulator.flush(SystemClock.elapsedRealtime())
        }
        if (flushed != null) publishLivePreview(flushed)
    }

    /**
     * Starts the preview for one take, with the toggle as it stands at
     * take start (frozen for the take, like the other per-take
     * settings). With [enabled] false every segment emit is a no-op.
     */
    fun beginLivePreview(enabled: Boolean) {
        mainHandler.removeCallbacks(livePreviewFlush)
        synchronized(livePreviewLock) {
            livePreviewAccumulator = LivePreviewAccumulator(enabled)
        }
        livePreview = LivePreview("", 0)
    }

    /**
     * One phrase decoded mid-take, from the incremental path only (see
     * Transcriber). Emits at segment boundaries, coalesced by the
     * accumulator; a held burst is released by a single delayed flush.
     */
    fun emitLivePreviewSegment(segment: String) {
        val now = SystemClock.elapsedRealtime()
        val emitted = synchronized(livePreviewLock) {
            livePreviewAccumulator.append(segment, now)
        }
        if (emitted != null) {
            mainHandler.removeCallbacks(livePreviewFlush)
            publishLivePreview(emitted)
        } else if (synchronized(livePreviewLock) { livePreviewAccumulator.current.segmentCount } > 0) {
            // Held by the coalescing window (or blank/off, in which case
            // the flush finds nothing held and does nothing).
            mainHandler.removeCallbacks(livePreviewFlush)
            mainHandler.postDelayed(livePreviewFlush, LivePreviewAccumulator.COALESCE_MS)
        }
    }

    private fun publishLivePreview(preview: LivePreview) {
        livePreview = preview
        mainHandler.post { listeners.forEach { it.onLivePreview(preview) } }
    }

    /** Clears the preview on every surface; never a delivery. */
    fun clearLivePreview() {
        mainHandler.removeCallbacks(livePreviewFlush)
        val wasShowing = livePreview.text.isNotEmpty()
        synchronized(livePreviewLock) { livePreviewAccumulator.reset() }
        livePreview = LivePreview("", 0)
        if (wasShowing) {
            mainHandler.post { listeners.forEach { it.onLivePreview(livePreview) } }
        }
    }

    /** Only the latest raw result is retained in memory when history is disabled. */
    @Volatile var originalResult: Pair<String, String>? = null
    @Volatile var paused: Boolean = false
        private set
    @Volatile var quiet: Boolean = false
        private set
    @Volatile var audioStatus = AudioSignalStatus.LISTENING
        private set
    @Volatile var stateStartedAtMs = 0L
        private set
    /** Uptime at which the offered discarded take is deleted; 0 when none is offered. */
    @Volatile var discardUndoExpiresAtMs = 0L
        private set

    fun processingElapsedMs(now: Long = SystemClock.elapsedRealtime()): Long =
        if (state == DictState.PREPARING || state == DictState.TRANSCRIBING)
            (now - stateStartedAtMs).coerceAtLeast(0) else 0

    fun emitAudioStatus(value: AudioSignalStatus) {
        audioStatus = value
        mainHandler.post { listeners.forEach { it.onAudioStatus(value) } }
    }
    @Volatile private var pauseStartedAtMs = 0L
    @Volatile private var pausedTotalMs = 0L

    fun recordingDurationMs(now: Long = SystemClock.elapsedRealtime()): Long {
        if (recordingStartedAtMs == 0L) return 0L
        return ((if (paused) pauseStartedAtMs else now) - recordingStartedAtMs - pausedTotalMs).coerceAtLeast(0)
    }

    fun emitPaused(value: Boolean) {
        if (value == paused) return
        val now = SystemClock.elapsedRealtime()
        if (value) pauseStartedAtMs = now else pausedTotalMs += now - pauseStartedAtMs
        paused = value
        mainHandler.post { listeners.forEach { it.onPaused(value) } }
    }

    fun emitQuiet(value: Boolean) {
        quiet = value
        mainHandler.post { listeners.forEach { it.onQuiet(value) } }
    }

    @Volatile
    var state: DictState = DictState.IDLE
        private set

    /** Monotonic start time shared by UI surfaces across activity recreation. */
    @Volatile
    var recordingStartedAtMs: Long = 0L
        private set

    fun register(listener: DictationListener) {
        listeners.add(listener)
        mainHandler.post {
            listener.onStateChanged(state)
            listener.onPaused(paused)
            listener.onQuiet(quiet)
            listener.onAudioStatus(audioStatus)
            // wC: a surface joining mid-take (bubble shown, activity
            // restarted) gets the words so far, not a blank line.
            if (state == DictState.RECORDING && livePreview.text.isNotEmpty()) {
                listener.onLivePreview(livePreview)
            }
        }
    }

    fun unregister(listener: DictationListener) {
        listeners.remove(listener)
    }

    fun emitState(newState: DictState) {
        if (newState != state) stateStartedAtMs = SystemClock.elapsedRealtime()
        if (newState == DictState.RECORDING && state != DictState.RECORDING) {
            recordingStartedAtMs = SystemClock.elapsedRealtime()
            pausedTotalMs = 0
            paused = false
        } else if (newState == DictState.IDLE) {
            recordingStartedAtMs = 0L
        }
        if (newState != DictState.RECORDING) {
            paused = false
            quiet = false
            audioStatus = AudioSignalStatus.LISTENING
            // wC: the preview belongs to a live take only. Leaving
            // RECORDING (stop, discard, transcribing) clears it before
            // the state itself is published, so no surface can draw
            // preview words over the result or the outcome chip.
            if (livePreview.text.isNotEmpty()) clearLivePreview()
        }
        state = newState
        mainHandler.post {
            listeners.forEach { it.onStateChanged(newState) }
        }
    }

    fun emitLevel(level01: Float) {
        // Round 5 (P0): keep a short trace of the levels actually
        // published, so a diagnostics export can show whether the mic
        // level moved — the first question when a disc looks still.
        LevelTrace.record(level01, SystemClock.elapsedRealtime())
        mainHandler.post {
            listeners.forEach { it.onLevel(level01) }
        }
    }

    fun emitResult(
        text: String,
        durationMs: Long,
        stillValid: () -> Boolean = { true },
    ) {
        val publish = {
            if (stillValid()) {
                pendingTranscript.publish(text, durationMs)
                listeners.forEach { it.onResult(text, durationMs) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) publish() else mainHandler.post { publish() }
    }

    /** History is written after delivery; lets an open editor attach the saved entry without rereading. */
    fun emitHistorySaved(text: String, entryId: Long) {
        listeners.forEach { it.onHistorySaved(text, entryId) }
    }

    /** Auto dictation stays recoverable without opening the manual result panel. */
    fun emitAutoResult(text: String, durationMs: Long, inserted: Boolean) {
        pendingTranscript.publish(text, durationMs)
        listeners.forEach { it.onAutoResult(text, durationMs, inserted) }
    }

    /** COPY-7: the cursor-unconfirmed companion to [emitAutoResult]. */
    fun emitAutoResultCursorUnconfirmed(text: String, durationMs: Long) {
        listeners.forEach { it.onAutoResultCursorUnconfirmed(text, durationMs) }
    }

    /** C6 (Round 15, Stream C): the copied-outcome companion to [emitAutoResult]. */
    fun emitAutoResultCopied(text: String, durationMs: Long, reason: CopiedReason?) {
        listeners.forEach { it.onAutoResultCopied(text, durationMs, reason) }
    }

    /** In-memory recovery when the editor was away while transcription completed. */
    fun peekPendingResult(): PendingTranscript.Result? = pendingTranscript.peek()

    fun acknowledgeResult(result: PendingTranscript.Result) {
        pendingTranscript.acknowledge(result)
    }

    fun emitDiscardUndoChanged(expiresAtUptimeMs: Long) {
        discardUndoExpiresAtMs = expiresAtUptimeMs
        mainHandler.post { listeners.forEach { it.onDiscardUndoChanged(expiresAtUptimeMs) } }
    }

    fun emitError(message: String) {
        mainHandler.post {
            listeners.forEach { it.onError(message) }
        }
    }
}

