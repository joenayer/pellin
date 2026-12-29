package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H7) — the one export convention: container names per
 * surface, empty copy, and every failure line in the one shape
 * ("Could not <verb> the <thing>. Try again."). Share text is the
 * surface's own composed export text (NoteDocument.composeForExport),
 * pinned by NoteDocumentTest — here the canonical action names it
 * travels under are pinned against ReviewLabels (H6).
 */
class ExportConventionR15Test {

    @Test fun containerNamesPerSurface() {
        assertEquals(
            "Pellin-history.txt",
            ExportConvention.containerFileName("Pellin", ExportConvention.Surface.HISTORY_TEXT),
        )
        assertEquals(
            "Pellin-voice-notes.zip",
            ExportConvention.containerFileName("Pellin", ExportConvention.Surface.VOICE_NOTES_ZIP),
        )
        // The pattern is brand-driven, not a hardcoded brand string.
        assertEquals(
            "Acme-voice-notes.zip",
            ExportConvention.containerFileName("Acme", ExportConvention.Surface.VOICE_NOTES_ZIP),
        )
    }

    @Test fun emptyCopyPerSurface() {
        assertEquals(
            "There is no history to export yet.",
            ExportConvention.emptyMessage(ExportConvention.Surface.HISTORY_TEXT),
        )
        assertEquals(
            "There are no voice notes to export yet.",
            ExportConvention.emptyMessage(ExportConvention.Surface.VOICE_NOTES_ZIP),
        )
    }

    @Test fun everyFailureLineEndsWithTryAgain() {
        val failures = listOf(
            ExportConvention.exportFailureMessage(ExportConvention.Surface.HISTORY_TEXT),
            ExportConvention.exportFailureMessage(ExportConvention.Surface.VOICE_NOTES_ZIP),
            ExportConvention.SHARE_DOCUMENT_FAILURE,
            ExportConvention.SHARE_AUDIO_FAILURE,
            ExportConvention.SHARE_TEXT_FAILURE,
        )
        for (line in failures) {
            assertTrue("$line must end with Try again.", line.endsWith("Try again."))
            assertTrue("$line must name the failure", line.startsWith("Could not "))
        }
        assertEquals("Could not save the file. Try again.", failures[0])
        assertEquals("Could not export the voice notes. Try again.", failures[1])
        assertEquals("Could not share the document. Try again.", failures[2])
        assertEquals("Could not share the audio. Try again.", failures[3])
        assertEquals("Could not share the text. Try again.", failures[4])
    }

    @Test fun shareActionsUseTheCanonicalNames() {
        // The note share actions travel under ReviewLabels' names (H6) —
        // the same words on the detail buttons and the library menu.
        assertEquals("Share document", ReviewLabels.SHARE_DOCUMENT)
        assertEquals("Share audio", ReviewLabels.SHARE_AUDIO)
        assertTrue(ReviewLabels.SHARE_TEXT in ReviewLabels.CANONICAL_ACTIONS)
    }
}
