package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteDocumentTest {

    @Test fun fileNamesAreStablePerNote() {
        assertEquals("note-123.wav", NoteDocument.audioFileName(123))
        assertEquals("note-123.txt", NoteDocument.documentFileName(123))
    }

    @Test fun deriveTitleTakesTheFirstWordsOfTheFirstLine() {
        assertEquals(
            "The orchard needs pruning before the frost",
            NoteDocument.deriveTitle("The orchard needs pruning before the frost comes and more words follow here.\nSecond line."),
        )
    }

    @Test fun deriveTitleSkipsBlankAndBulletOnlyLinesAndMarkers() {
        assertEquals("Buy oats and barley for winter", NoteDocument.deriveTitle("\n\n• Buy oats and barley for winter\n• Next"))
        assertEquals("", NoteDocument.deriveTitle("   \n \n"))
        assertEquals("", NoteDocument.deriveTitle(""))
    }

    @Test fun deriveTitleTrimsTrailingPunctuationAndCapsLength() {
        assertEquals("Remember this", NoteDocument.deriveTitle("Remember this."))
        val long = NoteDocument.deriveTitle("wonderful beautiful spectacular marvelous incredible fantastic astonishing amazing")
        assertTrue(long.length <= 49)
        assertTrue(long.endsWith("…"))
    }

    @Test fun displayTitleFallsBackToTheRecordingDate() {
        val note = VoiceNote(id = 1, createdMs = 0, durationMs = 0, audioFileName = "note-1.wav")
        assertTrue(NoteDocument.displayTitle(note).startsWith("Voice note · "))
        assertEquals("My title", NoteDocument.displayTitle(note.copy(title = "My title")))
    }

    @Test fun durationLabels() {
        assertEquals("0:00", NoteDocument.durationLabel(0))
        assertEquals("0:07", NoteDocument.durationLabel(7_000))
        assertEquals("5:00", NoteDocument.durationLabel(300_000))
        assertEquals("12:34", NoteDocument.durationLabel(754_000))
        assertEquals("1:02:03", NoteDocument.durationLabel(3_723_000))
    }

    @Test fun exportComposesHeaderOverBody() {
        val note = VoiceNote(
            id = 9, createdMs = 0, durationMs = 65_000, title = "Trip ideas",
            audioFileName = "note-9.wav", state = NoteTranscriptionState.READY,
        )
        val export = NoteDocument.composeForExport(note, "  First thought.\n\nSecond thought.  ")
        val lines = export.lines()
        assertEquals("Trip ideas", lines[0])
        assertTrue(lines[1].endsWith(" · 1:05"))
        assertEquals("", lines[2])
        assertEquals("First thought.", lines[3])
        assertEquals("", lines[4])
        assertEquals("Second thought.", lines[5])
        // A body-less export is just the header, with no dangling blank tail.
        assertEquals(2, NoteDocument.composeForExport(note, "  ").lines().size)
    }
}
