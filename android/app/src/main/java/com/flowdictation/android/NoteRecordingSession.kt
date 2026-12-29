package com.flowdictation.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Process-owned view of the note recording owned by [NoteRecordingService],
 * so the recorder screen can observe and control it across recreation
 * (same pattern as [ModelImportJob]). The service is the only writer.
 */
object NoteRecordingSession {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    @Volatile var isRecording = false
        internal set
    @Volatile var noteId: Long = 0L
        internal set
    @Volatile var level: Float = 0f
        internal set
    @Volatile var lastError: String? = null
        internal set
    @Volatile private var startedAtElapsedMs: Long = 0L

    val elapsedMs: Long
        get() = if (isRecording) SystemClock.elapsedRealtime() - startedAtElapsedMs else 0L

    fun register(listener: () -> Unit) {
        listeners.add(listener)
        listener()
    }

    fun unregister(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun began(id: Long) {
        noteId = id
        lastError = null
        level = 0f
        startedAtElapsedMs = SystemClock.elapsedRealtime()
        isRecording = true
        notifyChanged()
    }

    internal fun heard(levelNow: Float) {
        level = levelNow
        notifyChanged()
    }

    internal fun ended(error: String? = null) {
        isRecording = false
        level = 0f
        if (error != null) lastError = error
        notifyChanged()
    }

    private fun notifyChanged() {
        val snapshot = listeners.toList()
        if (Looper.myLooper() == Looper.getMainLooper()) snapshot.forEach { it() }
        else main.post { snapshot.forEach { it() } }
    }
}
