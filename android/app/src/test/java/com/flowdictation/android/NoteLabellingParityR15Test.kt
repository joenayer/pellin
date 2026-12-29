package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H6) — labelling parity: ReviewLabels carries the one
 * canonical action set, the speakers-toggle pair, and no second name
 * for the same action.
 */
class NoteLabellingParityR15Test {

    @Test fun canonicalActionSetIsComplete() {
        assertEquals(
            listOf("Copy text", "Share text", "Save", "Export", "Show original"),
            ReviewLabels.CANONICAL_ACTIONS,
        )
        assertEquals("Copy text", ReviewLabels.COPY_TEXT)
        assertEquals("Share text", ReviewLabels.SHARE_TEXT)
        assertEquals("Save", ReviewLabels.SAVE)
        assertEquals("Export", ReviewLabels.EXPORT)
        assertEquals("Show original", ReviewLabels.SHOW_ORIGINAL)
    }

    @Test fun noSecondNameForTheSameAction() {
        // Every canonical label is distinct, and none is a bare
        // abbreviation or variant of another.
        assertEquals(
            ReviewLabels.CANONICAL_ACTIONS.size,
            ReviewLabels.CANONICAL_ACTIONS.distinct().size,
        )
        assertTrue(ReviewLabels.CANONICAL_ACTIONS.none { it == "Copy" || it == "Share" || it == "Original" })
    }

    @Test fun speakersTogglePairNamesItsTarget() {
        // Showing speakers -> the action views the plain document, and
        // vice versa; no speakers document -> null (the button is the
        // run-the-job action, labelled by its string resource).
        assertEquals(
            ReviewLabels.VIEW_PLAIN_DOCUMENT,
            ReviewLabels.speakersToggleLabel(showingSpeakers = true, hasSpeakers = true),
        )
        assertEquals(
            ReviewLabels.VIEW_SPEAKER_TRANSCRIPT,
            ReviewLabels.speakersToggleLabel(showingSpeakers = false, hasSpeakers = true),
        )
        assertNull(ReviewLabels.speakersToggleLabel(showingSpeakers = false, hasSpeakers = false))
        assertEquals("View plain document", ReviewLabels.VIEW_PLAIN_DOCUMENT)
        assertEquals("View speaker transcript", ReviewLabels.VIEW_SPEAKER_TRANSCRIPT)
    }

    @Test fun toggleStateIsVisibleAtAGlance() {
        assertEquals("Speaker transcript", ReviewLabels.documentKindLabel(showingSpeakers = true))
        assertEquals("Document", ReviewLabels.documentKindLabel(showingSpeakers = false))
    }

    @Test fun noteShareActionsMatchTheDetailButtons() {
        // The library long-press menu and the detail page's buttons
        // (via @string/share_document / @string/share_audio) use the
        // same words, from this one inventory.
        assertEquals("Share document", ReviewLabels.SHARE_DOCUMENT)
        assertEquals("Share audio", ReviewLabels.SHARE_AUDIO)
    }
}
