package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D7 (Round 6): the gate trace note. Checks alone cannot say WHICH
 * node was judged or what the tree walk did — "focused input found:
 * FAIL" in WhatsApp and in a field-less settings screen look the
 * same. The note carries the candidate's identity (view id + class)
 * and the walk summary ("walked 812 nodes", "walk skipped
 * (content-changed refresh)", "walk budget exhausted") so a phone
 * diagnostics export can name the failing surface without a
 * development machine attached.
 */
class BubbleDiagnosticsNoteTest {

    @Test fun formatRendersTheNoteAsItsOwnLine() {
        val text = BubbleDiagnostics.format(listOf(
            BubbleGateTrace(
                0L, "com.whatsapp",
                listOf("focused input found" to false),
                eligible = false,
                note = "no candidate · entry/composer not in tree · walked 214 nodes",
            ),
        ))
        assertTrue(text.contains("note · no candidate · entry/composer not in tree · walked 214 nodes"))
    }

    @Test fun formatOmitsTheNoteLineWhenThereIsNoNote() {
        val text = BubbleDiagnostics.format(listOf(
            BubbleGateTrace(
                0L, "com.example",
                listOf("focused input found" to true),
                eligible = true,
            ),
        ))
        assertFalse(text.contains("note ·"))
    }

    @Test fun exportTextCarriesTheNote() {
        val text = BubbleDiagnostics.exportText(listOf(
            BubbleGateTrace(
                0L, "com.whatsapp",
                listOf("focused input found" to true, "unfocused tree candidate" to true),
                eligible = true,
                note = "candidate com.whatsapp:id/entry (EditText) · shown by policy",
            ),
        ))
        assertTrue(text.contains("note · candidate com.whatsapp:id/entry (EditText) · shown by policy"))
    }

    @Test fun noteDefaultsToNullSoExistingTracesAreUnchanged() {
        val trace = BubbleGateTrace(0L, "com.example", emptyList(), false)
        assertEquals(null, trace.note)
    }

    @Test fun tracesDifferingOnlyInNoteStillCollapse() {
        // The collapse rule is deliberately unchanged (package, checks,
        // verdict): event spam can repeat the same evaluation many
        // times a second, and the first sighting's note is the one a
        // diagnosis needs.
        BubbleDiagnostics.clear()
        BubbleDiagnostics.record(BubbleGateTrace(
            0L, "com.whatsapp", listOf("focused input found" to false), false,
            note = "walked 100 nodes",
        ))
        BubbleDiagnostics.record(BubbleGateTrace(
            1_000L, "com.whatsapp", listOf("focused input found" to false), false,
            note = "walked 120 nodes",
        ))
        val snapshot = BubbleDiagnostics.snapshot()
        assertEquals(1, snapshot.size)
        assertEquals("walked 100 nodes", snapshot.single().note)
        BubbleDiagnostics.clear()
    }
}
