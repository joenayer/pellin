package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * The voice-notes library: every long recording with its state in plain
 * words. Opening the library recovers notes whose recording or process was
 * interrupted, so an interrupted note is transcribed, not stranded.
 */
class VoiceNotesActivity : FlowActivity() {
    private lateinit var store: VoiceNoteStore
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val adapter = Notes()
    private var notes: List<VoiceNote> = emptyList()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_voice_notes)
        applyInsets()
        store = VoiceNoteStore(this)
        list = findViewById(R.id.list_notes)
        empty = findViewById(R.id.empty_notes)
        list.adapter = adapter
        list.emptyView = empty
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<Button>(R.id.record_note).setOnClickListener {
            startActivity(Intent(this, NoteRecorderActivity::class.java))
        }
        // SEED-5: "Transcribe a file" — pick an audio file and it becomes
        // a voice note through the same store and transcription machinery
        // as a finished recording (see importPickedFile).
        findViewById<Button>(R.id.transcribe_file).setOnClickListener {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"),
                    IMPORT_FILE,
                )
            } catch (_: Exception) { message("No file picker is available.") }
        }
        // S-3b: the whole library as one ZIP — a document per finished
        // note, plus the audio — instead of sharing every note by hand.
        findViewById<Button>(R.id.export_all_notes).setOnClickListener {
            if (notes.isEmpty()) {
                message(ExportConvention.emptyMessage(ExportConvention.Surface.VOICE_NOTES_ZIP))
                return@setOnClickListener
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                    .putExtra(
                        Intent.EXTRA_TITLE,
                        ExportConvention.containerFileName(Brand.NAME, ExportConvention.Surface.VOICE_NOTES_ZIP),
                    ), EXPORT_ALL)
            } catch (_: Exception) { message("No file picker is available.") }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            startActivity(
                Intent(this, VoiceNoteDetailActivity::class.java)
                    .putExtra(VoiceNoteDetailActivity.EXTRA_NOTE_ID, adapter.items[position].id),
            )
        }
        // M2-15: long-press offers the detail page's actions in place, so
        // sharing or deleting one note costs no page round-trip. A
        // RECORDING row is owned by the recorder and gets no dialog.
        list.setOnItemLongClickListener { _, _, position, _ ->
            val note = adapter.items[position]
            if (note.state != NoteTranscriptionState.RECORDING) {
                showNoteActions(note)
            } else {
                // E13: the gesture used to be a silent no-op on the one
                // row a user is most likely to prod. Say why, and what
                // a tap does instead.
                message("This note is still recording. Tap it to open the recorder.")
            }
            true
        }
    }

    /** The detail page's three actions, with its guards and wording. */
    private fun showNoteActions(note: VoiceNote) {
        val actions = arrayOf(ReviewLabels.SHARE_DOCUMENT, ReviewLabels.SHARE_AUDIO, "Delete")
        MaterialAlertDialogBuilder(this).setTitle(NoteDocument.displayTitle(note))
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> shareNoteDocument(note)
                    1 -> shareNoteAudio(note)
                    2 -> confirmDeleteNote(note)
                }
            }.show()
    }

    private fun shareNoteDocument(note: VoiceNote) {
        val doc = store.documentFile(note)
        if (note.state != NoteTranscriptionState.READY || doc == null || !doc.isFile) {
            message("There is no document yet. Transcription must finish first.")
            return
        }
        val text = NoteDocument.composeForExport(note, doc.readText(Charsets.UTF_8))
        if (!TextOutput.share(this, text)) message(ExportConvention.SHARE_DOCUMENT_FAILURE)
    }

    private fun shareNoteAudio(note: VoiceNote) {
        val audio = store.audioFile(note)
        if (!audio.isFile) {
            message("The audio file is missing.")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", audio)
            val intent = Intent(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, null))
        } catch (_: Exception) {
            message(ExportConvention.SHARE_AUDIO_FAILURE)
        }
    }

    private fun confirmDeleteNote(note: VoiceNote) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete this voice note?")
            .setMessage("The recording and its document will be deleted from this phone. Share or export them first to keep a copy.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ ->
                NoteTranscription.cancel(this, note.id)
                runCatching { store.delete(note.id) }
                    .onSuccess { reload() }
                    .onFailure { message("Could not delete this note. Try again.") }
            }
            .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
    }

    override fun onResume() {
        super.onResume()
        recoverInterrupted()
        reload()
        showRecoveredNoteNoticeIfOwed()
    }

    /**
     * H2: if a sweep recovered interrupted notes and the one-time
     * notice is still owed, claim it — claiming clears the ledger in
     * the same commit, before the dialog opens — and show it once,
     * with a path back to the first recovered note.
     */
    private fun showRecoveredNoteNoticeIfOwed() {
        if (isFinishing || isDestroyed) return
        val notice = NoteInterruptionNoticePolicy.claimNotice(RecoveredNoteLedgerStore(this))
            ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(notice.title)
            .setMessage(notice.message)
            .setNegativeButton(notice.dismissActionLabel, null)
            .setPositiveButton(notice.openActionLabel) { _, _ ->
                startActivity(
                    Intent(this, VoiceNoteDetailActivity::class.java)
                        .putExtra(VoiceNoteDetailActivity.EXTRA_NOTE_ID, notice.openNoteId),
                )
            }
            .show()
    }

    /**
     * A note left in RECORDING by a killed service/process has its audio on
     * disk but no duration and no transcription queued. Recover it to
     * PENDING and queue the job; an empty husk is failed with the reason,
     * mirroring the recording service's own stop path.
     */
    private fun recoverInterrupted() {
        if (NoteRecordingSession.isRecording) return
        // An unreadable index refuses to load (VoiceNoteStore): there is
        // nothing safe to recover from, and reload() below shows the
        // error state — recovery must not turn it into a crash.
        val stored = runCatching { store.load() }.getOrNull() ?: return
        val interrupted = stored.filter { it.state == NoteTranscriptionState.RECORDING }
        // H2: capture the recovered ids into the notice ledger BEFORE
        // the sweep below transitions them out of RECORDING — that
        // transition consumes the only interruption evidence, and the
        // user is owed exactly one notice that it happened.
        NoteInterruptionNoticePolicy.captureRecovered(
            RecoveredNoteLedgerStore(this), interrupted.map { it.id },
        )
        interrupted.forEach { note ->
            val audio = store.audioFile(note)
            // BUG-1: fix the header on disk, not just in the reader — a
            // killed recording's header still claims 0 data bytes, which
            // the transcription reader now tolerates but MediaPlayer
            // playback on the detail screen does not. One small in-place
            // patch, run once here at recovery (this sweep already does
            // store I/O on this thread; the patch is 8 bytes).
            if (audio.isFile) WavFile.repairHeader(audio)
            val dataBytes = if (audio.isFile) audio.length() - WavFile.HEADER_BYTES else 0L
            val durationMs = WavFile.durationMsForDataBytes(dataBytes)
            store.update(note.id) { it.copy(durationMs = durationMs) }
            store.transition(note.id, NoteTranscriptionMachine.Event.Recover)
            if (durationMs > 0) {
                NoteTranscription.enqueue(this, note.id)
            } else {
                store.transition(note.id, NoteTranscriptionMachine.Event.Start)
                store.transition(
                    note.id, NoteTranscriptionMachine.Event.Fail,
                    "The recording was interrupted before any audio was saved.",
                )
            }
        }
    }

    private fun reload() {
        // The four states of this list: content, empty, and — when the
        // index cannot be read — an error that stays on screen with its
        // recovery, in the empty view's place. (Loading is not a state
        // here: the load is a small local file read on resume.) Before
        // this, an unreadable index threw out of onResume and the
        // library could not be opened at all.
        val loaded = runCatching { store.load() }
        notes = loaded.getOrDefault(emptyList())
        adapter.items = notes
        adapter.notifyDataSetChanged()
        empty.text = if (loaded.isFailure) LOAD_ERROR_TEXT else EMPTY_TEXT
        // Like History's Export: no library, no export (S-3b).
        findViewById<Button>(R.id.export_all_notes).isEnabled = notes.isNotEmpty()
    }

    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMPORT_FILE) {
            if (resultCode != Activity.RESULT_OK) return
            val picked = data?.data ?: return
            importPickedFile(picked)
            return
        }
        if (requestCode != EXPORT_ALL || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val snapshot = notes
        Thread {
            val outcome = runCatching {
                val plan = NoteBulkExport.plan(snapshot) { note -> store.audioFile(note).isFile }
                val byId = snapshot.associateBy { it.id }
                contentResolver.openOutputStream(uri, "wt")?.use { raw ->
                    java.util.zip.ZipOutputStream(raw.buffered()).use { zip ->
                        val buffer = ByteArray(64 * 1024)
                        plan.entries.forEach { entry ->
                            val note = byId.getValue(entry.noteId)
                            zip.putNextEntry(java.util.zip.ZipEntry(entry.fileName))
                            when (entry.kind) {
                                NoteBulkExport.Kind.DOCUMENT -> {
                                    val body = store.documentFile(note)?.let { file ->
                                        runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                                    } ?: ""
                                    zip.write(NoteDocument.composeForExport(note, body).toByteArray(Charsets.UTF_8))
                                }
                                NoteBulkExport.Kind.AUDIO -> {
                                    // Streamed in chunks: a long recording
                                    // is never loaded into memory.
                                    store.audioFile(note).inputStream().use { input ->
                                        while (true) {
                                            val count = input.read(buffer)
                                            if (count < 0) break
                                            zip.write(buffer, 0, count)
                                        }
                                    }
                                }
                            }
                            zip.closeEntry()
                        }
                    }
                } ?: error("Cannot open file")
                plan
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess { plan -> message(NoteBulkExport.completionMessage(plan)) }
                    .onFailure {
                        message(ExportConvention.exportFailureMessage(ExportConvention.Surface.VOICE_NOTES_ZIP))
                    }
            }
        }.start()
    }

    /** How a picked-file import ended (SEED-5). */
    private enum class ImportOutcome { ACCEPTED, REFUSED, COPY_FAILED }

    /**
     * SEED-5: a picked audio file becomes a voice note. The bytes are read
     * and copied off the main thread (the export above follows the same
     * Thread pattern): the file is streamed into a staging file inside the
     * notes directory — never loaded into memory — [NoteFileImport]
     * decides from its header, its true length and its display name, and
     * only an accepted file creates a note, through
     * [VoiceNoteStore.createImported], the same store a finished recording
     * lands in. The staging file then becomes the note's audio file and
     * the same background transcription is queued. A refused file leaves
     * the library unchanged: the staging file is deleted and no note was
     * ever created.
     */
    private fun importPickedFile(uri: Uri) {
        Thread {
            val outcome = runCatching { copyPickedFile(uri) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess { result ->
                    when (result) {
                        ImportOutcome.ACCEPTED -> reload()
                        ImportOutcome.REFUSED -> message(NoteFileImport.REFUSAL_MESSAGE)
                        ImportOutcome.COPY_FAILED -> message("Could not copy that file into Pellin. Try again.")
                    }
                }.onFailure { message(NoteFileImport.REFUSAL_MESSAGE) }
            }
        }.start()
    }

    /** Runs on the import thread: copy, decide, create, queue. */
    private fun copyPickedFile(uri: Uri): ImportOutcome {
        val displayName = pickedDisplayName(uri)
        store.directory().mkdirs()
        val staging = File.createTempFile("import-", ".tmp", store.directory())
        var moved = false
        try {
            // The first bytes are kept while streaming: they carry the
            // header NoteFileImport decides from (8192 matches the head
            // read WavPcmReader itself makes).
            var header = ByteArray(0)
            val input = contentResolver.openInputStream(uri) ?: return ImportOutcome.REFUSED
            input.use { stream ->
                staging.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (header.size < HEADER_PROBE_BYTES) {
                            val take = minOf(count, HEADER_PROBE_BYTES - header.size)
                            header += buffer.copyOf(take)
                        }
                        out.write(buffer, 0, count)
                    }
                }
            }
            val decision = NoteFileImport.decide(header, staging.length(), displayName)
            if (decision !is NoteFileImport.Decision.Accept) return ImportOutcome.REFUSED
            val note = store.createImported(decision.durationMs, decision.title)
            val target = store.audioFile(note)
            if (!staging.renameTo(target)) {
                // Same directory, so a rename is expected; fall back to a
                // copy rather than failing an accepted file.
                val copied = runCatching {
                    staging.copyTo(target, overwrite = true)
                    staging.delete()
                }.isSuccess
                if (!copied) {
                    runCatching { store.delete(note.id) }
                    return ImportOutcome.COPY_FAILED
                }
            }
            moved = true
            NoteTranscription.enqueue(this, note.id)
            return ImportOutcome.ACCEPTED
        } finally {
            if (!moved) runCatching { staging.delete() }
        }
    }

    /** The picked file's display name for the note's title, when reported. */
    private fun pickedDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) cursor.getString(index) else null
        }
    }.getOrNull()

    companion object {
        private const val EXPORT_ALL = 95
        private const val IMPORT_FILE = 96
        private const val HEADER_PROBE_BYTES = 8192
        // The layout's empty text, restated so reload() can restore it
        // after showing the error text in the same view.
        private const val EMPTY_TEXT =
            "No voice notes yet. Record one and its words are written up in the background."
        private const val LOAD_ERROR_TEXT =
            "Your voice notes could not be read. They have not been deleted. Restart Pellin and try again."
    }

    private fun stateLabel(note: VoiceNote): String = when (note.state) {
        NoteTranscriptionState.RECORDING -> "Recording…"
        NoteTranscriptionState.PENDING -> "Waiting to transcribe"
        NoteTranscriptionState.TRANSCRIBING -> "Transcribing in the background…"
        NoteTranscriptionState.READY -> "Document ready"
        // The generic failure error is already the full sentence
        // ("Transcription did not finish. The audio is kept."); prefixing
        // it with "Transcription failed ·" would say the same thing
        // twice — the detail page applies the same dedup rule.
        NoteTranscriptionState.FAILED ->
            if (note.error == NoteFailureText.TRANSCRIPTION_FAILED) {
                NoteFailureText.TRANSCRIPTION_FAILED
            } else {
                "Transcription failed" + (note.error?.let { " · $it" } ?: "")
            }
    }

    private inner class Notes : BaseAdapter() {
        var items: List<VoiceNote> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun getView(position: Int, reused: View?, parent: ViewGroup): View {
            val view = reused ?: layoutInflater.inflate(R.layout.item_voice_note, parent, false)
            val note = items[position]
            view.findViewById<TextView>(R.id.row_title).text = NoteDocument.displayTitle(note)
            view.findViewById<TextView>(R.id.row_meta).text =
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(note.createdMs)) +
                    if (note.durationMs > 0) " · " + NoteDocument.durationLabel(note.durationMs) else ""
            view.findViewById<TextView>(R.id.row_state).text = stateLabel(note)
            // RSI (R13 wave 2): the Insights week rows carry their whole
            // row as one screen-reader stop (D9); these rows — the same
            // three-line shape — were left as three separate stops.
            view.contentDescription =
                "${NoteDocument.displayTitle(note)}, " +
                    "${view.findViewById<TextView>(R.id.row_meta).text}, ${stateLabel(note)}"
            return view
        }
    }
}
