package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S-3b: the bulk voice-note export plan. READY notes give a document
 * plus their audio; every other state gives audio only; a READY note
 * whose audio file is gone gives the document only; name collisions
 * get a " (2)" suffix.
 */
class NoteBulkExportR2Test {

    private fun note(
        id: Long,
        state: NoteTranscriptionState,
        title: String = "Team meeting",
        withDocument: Boolean = state == NoteTranscriptionState.READY,
    ) = VoiceNote(
        id = id,
        createdMs = 1_700_000_000_000L + id * 60_000,
        durationMs = 60_000,
        title = title,
        audioFileName = NoteDocument.audioFileName(id),
        documentFileName = if (withDocument) NoteDocument.documentFileName(id) else null,
        state = state,
    )

    @Test fun readyNotePlansDocumentAndAudio() {
        val plan = NoteBulkExport.plan(listOf(note(1, NoteTranscriptionState.READY))) { true }
        assertEquals(
            listOf(NoteBulkExport.Kind.DOCUMENT, NoteBulkExport.Kind.AUDIO),
            plan.entries.map { it.kind },
        )
        assertTrue(plan.entries[0].fileName.endsWith("-Team meeting.txt"))
        assertTrue(plan.entries[1].fileName.endsWith("-Team meeting.wav"))
        assertEquals(1, plan.exportedNotes)
        assertEquals(0, plan.stillTranscribing)
    }

    @Test fun unfinishedAndFailedNotesPlanAudioOnly() {
        val notes = listOf(
            note(1, NoteTranscriptionState.PENDING, withDocument = false),
            note(2, NoteTranscriptionState.TRANSCRIBING, withDocument = false),
            note(3, NoteTranscriptionState.FAILED, withDocument = false),
        )
        val plan = NoteBulkExport.plan(notes) { true }
        assertEquals(3, plan.entries.size)
        assertTrue(plan.entries.all { it.kind == NoteBulkExport.Kind.AUDIO })
        // FAILED is finished, not still transcribing.
        assertEquals(2, plan.stillTranscribing)
        assertEquals(
            "Exported 3 notes. 2 notes are still transcribing — their audio is included.",
            NoteBulkExport.completionMessage(plan),
        )
    }

    @Test fun readyNoteWithMissingAudioPlansDocumentOnly() {
        val plan = NoteBulkExport.plan(listOf(note(1, NoteTranscriptionState.READY))) { false }
        assertEquals(listOf(NoteBulkExport.Kind.DOCUMENT), plan.entries.map { it.kind })
        assertEquals(1, plan.exportedNotes)
    }

    @Test fun noteWithNoFilesContributesNothing() {
        val plan = NoteBulkExport.plan(listOf(note(1, NoteTranscriptionState.PENDING, withDocument = false))) { false }
        assertTrue(plan.entries.isEmpty())
        assertEquals(0, plan.exportedNotes)
        assertEquals(1, plan.stillTranscribing)
    }

    @Test fun sameTitleNotesGetNumberedSuffixes() {
        val notes = listOf(
            note(1, NoteTranscriptionState.READY),
            note(1, NoteTranscriptionState.READY),
            note(1, NoteTranscriptionState.READY),
        )
        // Same id and createdMs on purpose: identical derived names.
        val plan = NoteBulkExport.plan(notes) { true }
        val names = plan.entries.map { it.fileName }
        assertEquals(6, names.size)
        assertEquals(names.size, names.distinct().size)
        assertTrue(names.any { it.contains(" (2).txt") })
        assertTrue(names.any { it.contains(" (3).wav") })
    }

    @Test fun emptyLibraryPlansNothing() {
        val plan = NoteBulkExport.plan(emptyList()) { true }
        assertTrue(plan.entries.isEmpty())
        assertEquals(0, plan.exportedNotes)
        assertEquals("No voice notes were exported.", NoteBulkExport.completionMessage(plan))
    }

    @Test fun fileNamesCarryNoPathOrWindowsHostileCharacters() {
        val plan = NoteBulkExport.plan(
            listOf(note(1, NoteTranscriptionState.READY, title = "Plan: Q3/Q4 *draft*")),
        ) { true }
        plan.entries.forEach { entry ->
            assertTrue(entry.fileName.none { it in "\\/:*?\"<>|" })
        }
    }
}
