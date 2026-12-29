package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P0-WHATSAPP-ROUTE (2.3.21): the start gate's pure half. Recording
 * may start over a focused field whose editor has not published its
 * selection metadata yet (-1/-1) — WhatsApp's composer until the
 * first keystroke. These pin the snapshot normalisation the start
 * gate relies on (AutoInputPolicy.effectiveSelection) and the
 * capture probe it feeds (AutoInputPolicy.replacement over the
 * normalised snapshot): with them, the probe that captureTarget runs
 * passes for such a field, so only the gate grade — safeForStart,
 * every hard check strict bar the text-action proof — decides.
 */
class StartGateUnpublishedSelectionTest {

    @Test fun emptyFieldSelectionNormalisesToZero() {
        assertEquals(0 to 0, AutoInputPolicy.effectiveSelection("", -1, -1))
        assertEquals(0 to 0, AutoInputPolicy.effectiveSelection("", 0, 0))
        // A selection reported inside the hint-as-text still has only
        // one legal position on an empty field.
        assertEquals(0 to 0, AutoInputPolicy.effectiveSelection("", 3, 3))
    }

    @Test fun unpublishedSelectionOnContentNormalisesToEndOfText() {
        assertEquals(5 to 5, AutoInputPolicy.effectiveSelection("draft", -1, -1))
    }

    @Test fun publishedSelectionIsKeptRaw() {
        assertEquals(2 to 4, AutoInputPolicy.effectiveSelection("draft", 2, 4))
        assertEquals(0 to 0, AutoInputPolicy.effectiveSelection("draft", 0, 0))
    }

    @Test fun halfPublishedSelectionIsKeptRaw() {
        // Only one bound unpublished: not the metadata-absent shape,
        // and the strict machinery keeps judging it as-is.
        assertEquals(-1 to 2, AutoInputPolicy.effectiveSelection("draft", -1, 2))
        assertEquals(1 to -1, AutoInputPolicy.effectiveSelection("draft", 1, -1))
    }

    @Test fun captureProbePassesWithUnpublishedSelection() {
        // captureTarget's probe: replacement(snapshot, snapshot, "x")
        // must be non-null for a draft-holding field whose editor has
        // published no selection yet, or the start gate refuses a
        // field the eligibility checks all passed.
        val (start, end) = AutoInputPolicy.effectiveSelection("draft", -1, -1)
        val snapshot = InputSnapshot("com.whatsapp", 1, "draft", start, end,
            emptyEditable = true)
        val probe = AutoInputPolicy.replacement(snapshot, snapshot, "x")
        assertNotNull(probe)
        // The probe inserts at the end of the draft, where the
        // normalised selection put the cursor.
        assertEquals("draft x", probe!!.text)
    }

    @Test fun captureProbePassesOnEmptyUnpublishedField() {
        val (start, end) = AutoInputPolicy.effectiveSelection("", -1, -1)
        val snapshot = InputSnapshot("com.whatsapp", 1, "", start, end,
            emptyEditable = true)
        assertNotNull(AutoInputPolicy.replacement(snapshot, snapshot, "x"))
    }

    @Test fun unnormalisedUnpublishedSnapshotStillFailsTheProbe() {
        // Why the normalisation exists: the raw -1/-1 snapshot is
        // rejected by selectionBounds, which is precisely the refusal
        // that kept dictation from starting before 2.3.21.
        val raw = InputSnapshot("com.whatsapp", 1, "draft", -1, -1,
            emptyEditable = true)
        assertNull(AutoInputPolicy.replacement(raw, raw, "x"))
    }
}
