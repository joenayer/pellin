package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C3: re-decide on publication drift.
 *
 * Drift between the prepare snapshot and the insert snapshot is
 * classified before it is judged: selection-publication-only drift
 * (the cold field publishing what capture had to guess) earns one
 * re-resolution; content/window/package drift — and any drift from a
 * genuinely published selection — still falls back immediately.
 */
class DriftClassifierTest {

    private fun snapshot(
        pkg: String = "com.example.chat",
        window: Int = 7,
        text: String = "a saved draft",
        selStart: Int,
        selEnd: Int,
        emptyEditable: Boolean = true,
    ) = InputSnapshot(pkg, window, text, selStart, selEnd, emptyEditable)

    @Test fun identicalSnapshotsHaveNoDrift() {
        val snap = snapshot(selStart = 13, selEnd = 13)
        assertEquals(DriftClass.NONE, DriftClassifier.classify(snap, snap))
        assertFalse(DriftClassifier.isReResolvable(snap, snap))
    }

    @Test fun publicationOfARealSelectionOverTheNormalisedGuessIsReResolvable() {
        // Capture recorded end-of-text (13) for a fully unpublished
        // -1/-1 selection on a draft field; by insert time the editor
        // has published its real cursor at 4. Text/window/package are
        // untouched: this is the cold field warming up, not a change.
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(selStart = 4, selEnd = 4)
        assertEquals(DriftClass.SELECTION_PUBLICATION, DriftClassifier.classify(prepared, current))
        assertTrue(DriftClassifier.isReResolvable(prepared, current))
    }

    @Test fun publicationOfASelectionRangeIsReResolvable() {
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(selStart = 2, selEnd = 6)
        assertEquals(DriftClass.SELECTION_PUBLICATION, DriftClassifier.classify(prepared, current))
    }

    @Test fun contentDriftFallsBackImmediately() {
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(text = "a saved draft!", selStart = 13, selEnd = 13)
        assertEquals(DriftClass.CONTENT, DriftClassifier.classify(prepared, current))
        assertFalse(DriftClassifier.isReResolvable(prepared, current))
    }

    @Test fun windowDriftFallsBackImmediately() {
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(window = 8, selStart = 13, selEnd = 13)
        assertEquals(DriftClass.WINDOW, DriftClassifier.classify(prepared, current))
        assertFalse(DriftClassifier.isReResolvable(prepared, current))
    }

    @Test fun packageDriftFallsBackImmediately() {
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(pkg = "com.other.app", selStart = 13, selEnd = 13)
        assertEquals(DriftClass.PACKAGE, DriftClassifier.classify(prepared, current))
        assertFalse(DriftClassifier.isReResolvable(prepared, current))
    }

    @Test fun aMoveFromAGenuinelyPublishedSelectionIsNotPublicationDrift() {
        // The field had already published a real cursor (4) at prepare
        // time; a move to 9 is a real cursor move — content-class, and
        // the take falls back exactly as it did before C3.
        val prepared = snapshot(selStart = 4, selEnd = 4)
        val current = snapshot(selStart = 9, selEnd = 9)
        assertEquals(DriftClass.CONTENT, DriftClassifier.classify(prepared, current))
        assertFalse(DriftClassifier.isReResolvable(prepared, current))
    }

    @Test fun anOutOfBoundsPublishedSelectionIsNotPublicationDrift() {
        // A "publication" that is not a legal position in the unchanged
        // text is not trusted as a mere publication.
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(selStart = 40, selEnd = 40)
        assertEquals(DriftClass.CONTENT, DriftClassifier.classify(prepared, current))
    }

    @Test fun aHalfPublishedSelectionIsNotPublicationDrift() {
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(selStart = -1, selEnd = 5)
        assertEquals(DriftClass.CONTENT, DriftClassifier.classify(prepared, current))
    }

    @Test fun anEditableShapeFlipAlongsideSelectionDriftIsNotPublicationDrift() {
        val prepared = snapshot(selStart = 13, selEnd = 13, emptyEditable = true)
        val current = snapshot(selStart = 4, selEnd = 4, emptyEditable = false)
        assertEquals(DriftClass.CONTENT, DriftClassifier.classify(prepared, current))
    }

    @Test fun publicationDriftStillComputesAReplacementAfterReResolution() {
        // The service's re-resolution: adopt the fresh snapshot as the
        // base and the replacement computes against the published
        // cursor — the words land where the editor says the cursor is.
        val prepared = snapshot(selStart = 13, selEnd = 13)
        val current = snapshot(selStart = 4, selEnd = 4)
        assertTrue(DriftClassifier.isReResolvable(prepared, current))
        val replacement = AutoInputPolicy.replacement(current, current, "new words")
        assertEquals("a sa new words ved draft", replacement?.text)
        assertEquals(15, replacement?.cursor)
    }
}
