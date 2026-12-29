package com.flowdictation.android

import android.content.Context
import android.util.AtomicFile
import java.io.File

/**
 * Storage seam for the voice-note index file: production reads/writes
 * through [AtomicFile] exactly as before; JVM tests substitute a plain
 * file. Mirrors [HistoryFileIo].
 */
internal interface VoiceNoteFileIo {
    /** File contents, or null when no index file (or backup) exists yet. */
    fun readTextOrNull(): String?
    fun writeText(text: String)
}

private class AtomicVoiceNoteFileIo(private val file: File) : VoiceNoteFileIo {
    override fun readTextOrNull(): String? {
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        return AtomicFile(file).openRead().bufferedReader().use { it.readText() }
    }

    override fun writeText(text: String) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }
}

/**
 * File/JSON store for long voice notes (mirrors [HistoryStore]).
 *
 * Layout under filesDir:
 *   voice-notes/index.json     — metadata for every note ([VoiceNoteIndex])
 *   voice-notes/note-<id>.wav  — the recording (16 kHz mono PCM16)
 *   voice-notes/note-<id>.txt  — the formatted document, once transcribed
 *
 * State changes go through [NoteTranscriptionMachine] so the index can
 * never hold an impossible lifecycle state. Newest first, like history.
 *
 * A missing index reads as an empty library. An index that exists but
 * cannot be parsed fails visibly — [load] throws, and because every
 * mutation derives its new contents from [loadLocked], they refuse to
 * save over an unreadable index instead of silently wiping it (the rule
 * [HistoryStore] and [VocabularyStore] already follow).
 */
class VoiceNoteStore internal constructor(
    private val dir: File,
    private val io: VoiceNoteFileIo,
) {
    constructor(context: Context) : this(
        File(context.filesDir, DIRECTORY),
        AtomicVoiceNoteFileIo(File(File(context.filesDir, DIRECTORY), INDEX_NAME)),
    )

    fun directory(): File = dir

    fun audioFile(note: VoiceNote): File = File(dir, note.audioFileName)

    fun documentFile(note: VoiceNote): File? =
        note.documentFileName?.let { File(dir, it) }

    fun speakersDocumentFile(note: VoiceNote): File? =
        note.speakersDocumentFileName?.let { File(dir, it) }

    fun load(): List<VoiceNote> = synchronized(STORE_LOCK) { loadLocked() }

    fun get(id: Long): VoiceNote? = load().firstOrNull { it.id == id }

    /**
     * Registers a note whose recording is starting. Ids are monotonic
     * millisecond values, as in HistoryStore, so files never collide.
     */
    fun createRecording(nowMs: Long = System.currentTimeMillis()): VoiceNote =
        synchronized(STORE_LOCK) { createLocked(nowMs, durationMs = 0, title = "", NoteTranscriptionState.RECORDING) }

    /**
     * Registers a note imported from a file the person picked (SEED-5).
     * The audio already exists in full, so the note starts PENDING —
     * the same state a finished recording reaches — with its duration
     * and title already known; the caller moves the copied file to
     * [audioFile] for the returned note and queues transcription.
     * This is the creation seam [createRecording] could not offer the
     * import path: it hard-codes the RECORDING state and no duration.
     */
    fun createImported(
        durationMs: Long,
        title: String,
        nowMs: Long = System.currentTimeMillis(),
    ): VoiceNote =
        synchronized(STORE_LOCK) { createLocked(nowMs, durationMs, title, NoteTranscriptionState.PENDING) }

    private fun createLocked(
        nowMs: Long,
        durationMs: Long,
        title: String,
        state: NoteTranscriptionState,
    ): VoiceNote {
        dir.mkdirs()
        val notes = loadLocked().toMutableList()
        val id = maxOf(nowMs, (notes.maxOfOrNull { it.id } ?: 0) + 1)
        val note = VoiceNote(
            id = id,
            createdMs = nowMs,
            durationMs = durationMs,
            title = title,
            audioFileName = NoteDocument.audioFileName(id),
            state = state,
        )
        notes.add(0, note)
        saveLocked(notes)
        return note
    }

    /** Applies a lifecycle event; returns the updated note, or null if refused. */
    fun transition(id: Long, event: NoteTranscriptionMachine.Event, error: String? = null): VoiceNote? =
        synchronized(STORE_LOCK) {
            val notes = loadLocked()
            val current = notes.firstOrNull { it.id == id } ?: return@synchronized null
            val updated = NoteTranscriptionMachine.apply(current, event, error) ?: return@synchronized null
            saveLocked(notes.map { if (it.id == id) updated else it })
            updated
        }

    /** Free-form metadata update (duration at stop, title/document at success). */
    fun update(id: Long, transform: (VoiceNote) -> VoiceNote): VoiceNote? = synchronized(STORE_LOCK) {
        val notes = loadLocked()
        val current = notes.firstOrNull { it.id == id } ?: return@synchronized null
        val updated = transform(current)
        saveLocked(notes.map { if (it.id == id) updated else it })
        updated
    }

    /**
     * Removes the note and its files. Returns false when absent.
     *
     * BUG-11: the index is saved FIRST and the files are deleted only once
     * the deletion is durable. If [saveLocked] throws, the exception
     * propagates (the contract the other stores follow) and every file is
     * still on disk, so the delete fails cleanly instead of leaving an
     * index entry that names files which no longer exist. A crash after
     * the save leaves only orphan files, which are invisible and can be
     * reclaimed later.
     */
    fun delete(id: Long): Boolean = synchronized(STORE_LOCK) {
        val notes = loadLocked()
        val note = notes.firstOrNull { it.id == id } ?: return@synchronized false
        saveLocked(notes.filterNot { it.id == id })
        runCatching { audioFile(note).delete() }
        documentFile(note)?.let { runCatching { it.delete() } }
        speakersDocumentFile(note)?.let { runCatching { it.delete() } }
        true
    }

    private fun loadLocked(): List<VoiceNote> {
        val text = io.readTextOrNull() ?: return emptyList()
        return try {
            VoiceNoteIndex.decode(text)
        } catch (e: Exception) {
            throw IllegalStateException(
                "Voice note index is unreadable; refusing to use or overwrite it.",
                e,
            )
        }
    }

    private fun saveLocked(notes: List<VoiceNote>) {
        dir.mkdirs()
        io.writeText(VoiceNoteIndex.encode(notes))
    }

    companion object {
        private val STORE_LOCK = Any()
        private const val DIRECTORY = "voice-notes"
        private const val INDEX_NAME = "index.json"
    }
}
