package com.flowdictation.android

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The entry plan for the bulk voice-note export (S-3b): which files go
 * into the ZIP, under which names. Pure — the activity streams the
 * planned files entry by entry, so a library of long recordings is
 * never loaded into memory.
 *
 * A READY note contributes its document (`<date>-<title>.txt`, the
 * [NoteDocument.composeForExport] text) and its audio when the file
 * exists. A note in any other state contributes its audio only —
 * except a note still RECORDING, whose audio file is only a WAV
 * header with no sound in it yet; it contributes nothing (R3-11).
 * [Plan.stillTranscribing] counts the notes whose document is not
 * ready yet because transcription has not finished (a FAILED note is
 * finished — it is not counted). File names that would collide get a
 * " (2)", " (3)", … suffix before the extension, in library order.
 */
object NoteBulkExport {

    enum class Kind { DOCUMENT, AUDIO }

    data class EntryPlan(val noteId: Long, val fileName: String, val kind: Kind)

    data class Plan(
        val entries: List<EntryPlan>,
        val stillTranscribing: Int,
        /** Notes that contribute at least one file. */
        val exportedNotes: Int,
        /** Still-transcribing notes whose audio really is in the file (R3-10). */
        val stillTranscribingWithAudio: Int = 0,
    )

    fun plan(notes: List<VoiceNote>, audioExists: (VoiceNote) -> Boolean): Plan {
        val usedNames = mutableSetOf<String>()
        val entries = mutableListOf<EntryPlan>()
        var exportedNotes = 0
        var stillTranscribingWithAudio = 0
        notes.forEach { note ->
            val base = baseName(note)
            var contributed = false
            if (note.state == NoteTranscriptionState.READY && note.documentFileName != null) {
                entries += EntryPlan(note.id, uniqueName("$base.txt", usedNames), Kind.DOCUMENT)
                contributed = true
            }
            // A still-recording note's file is a header with no sound
            // yet: never planned, whatever is on disk (R3-11).
            if (note.state != NoteTranscriptionState.RECORDING && audioExists(note)) {
                entries += EntryPlan(note.id, uniqueName("$base.wav", usedNames), Kind.AUDIO)
                contributed = true
                if (note.state == NoteTranscriptionState.PENDING ||
                    note.state == NoteTranscriptionState.TRANSCRIBING
                ) {
                    stillTranscribingWithAudio++
                }
            }
            if (contributed) exportedNotes++
        }
        val stillTranscribing = notes.count {
            it.state == NoteTranscriptionState.PENDING ||
                it.state == NoteTranscriptionState.TRANSCRIBING ||
                it.state == NoteTranscriptionState.RECORDING
        }
        return Plan(entries, stillTranscribing, exportedNotes, stillTranscribingWithAudio)
    }

    /** Completion message: what went out, and what is still transcribing. */
    fun completionMessage(plan: Plan): String = buildString {
        append(
            when (plan.exportedNotes) {
                0 -> "No voice notes were exported."
                1 -> "Exported 1 note."
                else -> "Exported ${plan.exportedNotes} notes."
            },
        )
        // R3-10: the audio clause is claimed only for the notes whose
        // audio was actually written — counted at plan time, never
        // assumed from the note's state alone.
        if (plan.stillTranscribing == 1) {
            if (plan.stillTranscribingWithAudio == 1) {
                append(" 1 note is still transcribing — its audio is included.")
            } else {
                append(" 1 note is still transcribing.")
            }
        } else if (plan.stillTranscribing > 1) {
            when {
                plan.stillTranscribingWithAudio == plan.stillTranscribing ->
                    append(" ${plan.stillTranscribing} notes are still transcribing — their audio is included.")
                plan.stillTranscribingWithAudio == 0 ->
                    append(" ${plan.stillTranscribing} notes are still transcribing.")
                plan.stillTranscribingWithAudio == 1 ->
                    append(" ${plan.stillTranscribing} notes are still transcribing — audio is included for 1 of them.")
                else ->
                    append(" ${plan.stillTranscribing} notes are still transcribing — audio is included for ${plan.stillTranscribingWithAudio} of them.")
            }
        }
    }

    private val DATE = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

    private fun baseName(note: VoiceNote): String {
        val date = DATE.format(Date(note.createdMs))
        val title = NoteDocument.displayTitle(note)
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "-")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.')
        return if (title.isBlank()) "$date-voice-note" else "$date-$title"
    }

    private fun uniqueName(candidate: String, used: MutableSet<String>): String {
        if (used.add(candidate.lowercase(Locale.ROOT))) return candidate
        val dot = candidate.lastIndexOf('.')
        val stem = if (dot > 0) candidate.substring(0, dot) else candidate
        val extension = if (dot > 0) candidate.substring(dot) else ""
        var n = 2
        while (true) {
            val next = "$stem ($n)$extension"
            if (used.add(next.lowercase(Locale.ROOT))) return next
            n++
        }
    }
}
