package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C4 (UNCONFIRMED copy tells the truth), C5
 * (UNCONFIRMED clipboard state at the policy seam) and C7 (copied
 * reasons, end to end).
 *
 * C4 pins the full branch copy matrix: every delivery outcome × its
 * user-facing message, its copied flag and its C7 reason. The
 * UNCONFIRMED wording no longer claims "The app accepted typing" —
 * it states only what is known.
 */
class DeliveryCopyMatrixTest {
    private val text = "Synthetic transcript for the copy matrix"

    private fun deliver(
        result: AutoInputResult,
        copySucceeds: Boolean = true,
        manualOnly: Boolean = false,
        prepareFailure: AutoInputResult? = null,
        serviceReason: CopiedReason? = null,
    ): DeliveryResult = AutoInputDeliveryPolicy.deliver(text,
        insert = { result },
        copy = { copySucceeds },
        manualOnlyClipboard = manualOnly,
        prepareFailure = prepareFailure,
        serviceReason = { serviceReason })

    // -- The matrix -------------------------------------------------------------

    @Test fun insertedOutcome() {
        val d = deliver(AutoInputResult.INSERTED)
        assertTrue(d.inserted); assertFalse(d.copied)
        assertEquals("Text inserted.", d.message)
        assertNull(d.reason)
    }

    @Test fun cursorUnconfirmedOutcome() {
        val d = deliver(AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
        assertTrue(d.inserted); assertFalse(d.copied)
        assertEquals(AutoInputResult.INSERTED_CURSOR_UNCONFIRMED.message, d.message)
        assertNull(d.reason)
    }

    @Test fun unconfirmedOutcomeTellsTheTruth() {
        val d = deliver(AutoInputResult.INSERTION_UNCONFIRMED)
        assertFalse(d.inserted); assertFalse(d.copied)
        // C4: only what is known — no acceptance claim, no "typing".
        assertEquals(
            "Insertion could not be confirmed. Check the field; your transcript is available in ${Brand.NAME}.",
            d.message,
        )
        assertFalse(d.message.contains("accepted"))
        assertFalse(d.message.contains("typing"))
        assertEquals(CopiedReason.UNCONFIRMED, d.reason)
    }

    @Test fun pasteUnconfirmedOutcomeSaysWhereTheWordsAre() {
        // C5's unknown branch: no copy is made (the paste clip already
        // holds the words) and the message says they are on the clipboard.
        val d = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.PASTE_UNCONFIRMED },
            copy = { true },
            scheduleRestore = { error("no restore may arm") })
        assertFalse(d.inserted); assertFalse(d.copied)
        assertEquals(
            "The paste could not be confirmed. Check the field; if the words are not there, they are on your clipboard.",
            d.message,
        )
        assertFalse(d.message.contains("accepted"))
        assertEquals(CopiedReason.UNCONFIRMED, d.reason)
    }

    @Test fun copiedOutcomesShareTheCopiedMessageAndCarryTheirReasons() {
        val cases = listOf(
            AutoInputResult.TARGET_CHANGED to CopiedReason.TARGET_CHANGED,
            AutoInputResult.NO_TARGET to CopiedReason.NO_TARGET,
            AutoInputResult.NOT_CONNECTED to CopiedReason.NOT_CONNECTED,
            AutoInputResult.UNSUPPORTED to CopiedReason.UNSUPPORTED,
        )
        for ((result, reason) in cases) {
            val d = deliver(result)
            assertFalse("$result", d.inserted)
            assertTrue("$result", d.copied)
            assertEquals("$result", AutoInputDeliveryPolicy.COPIED_MESSAGE, d.message)
            assertEquals("$result", reason, d.reason)
        }
    }

    @Test fun prepareFailureUnsupportedReadsAsPrepareFailure() {
        val d = deliver(
            AutoInputResult.UNSUPPORTED,
            prepareFailure = AutoInputResult.UNSUPPORTED,
        )
        assertTrue(d.copied)
        assertEquals(CopiedReason.PREPARE_FAILURE, d.reason)
    }

    @Test fun serviceReasonWinsWhereTheResultEnumCannotTell() {
        // UNSUPPORTED from the insert seam is route NONE, a refused
        // paste, or a refused SET_TEXT — the service's diagnostics
        // know which, and that reason is the one carried (C7).
        assertEquals(CopiedReason.PASTE_REFUSED,
            deliver(AutoInputResult.UNSUPPORTED, serviceReason = CopiedReason.PASTE_REFUSED).reason)
        assertEquals(CopiedReason.ROUTE_NONE,
            deliver(AutoInputResult.UNSUPPORTED, serviceReason = CopiedReason.ROUTE_NONE).reason)
    }

    @Test fun failedCopyFallsBackToTheResultsOwnWording() {
        val d = deliver(AutoInputResult.TARGET_CHANGED, copySucceeds = false)
        assertFalse(d.copied)
        assertEquals(AutoInputResult.TARGET_CHANGED.message, d.message)
        assertEquals(CopiedReason.TARGET_CHANGED, d.reason)
    }

    @Test fun manualOnlyNeverCopiesAndKeepsTheReason() {
        val d = deliver(AutoInputResult.NO_TARGET, manualOnly = true)
        assertFalse(d.copied)
        assertEquals(AutoInputResult.NO_TARGET.message, d.message)
        assertEquals(CopiedReason.NO_TARGET, d.reason)
    }

    @Test fun emptyTranscriptOutcome() {
        val d = deliver(AutoInputResult.EMPTY_TRANSCRIPT)
        assertFalse(d.inserted); assertFalse(d.copied)
        assertEquals(AutoInputResult.EMPTY_TRANSCRIPT.message, d.message)
        assertNull(d.reason)
    }

    // -- C7: the plain words, and History saying the same thing -----------------

    @Test fun reasonWordsAreExact() {
        assertEquals("the field refused paste", CopiedReasonWords.text(CopiedReason.PASTE_REFUSED))
        assertEquals("the field changed", CopiedReasonWords.text(CopiedReason.TARGET_CHANGED))
        assertEquals("no field was focused", CopiedReasonWords.text(CopiedReason.NO_TARGET))
        assertEquals("the field was not ready", CopiedReasonWords.text(CopiedReason.PREPARE_FAILURE))
        assertEquals("the field would not take the words", CopiedReasonWords.text(CopiedReason.ROUTE_NONE))
        assertEquals("the field would not take the words", CopiedReasonWords.text(CopiedReason.UNSUPPORTED))
        assertEquals("automatic typing is unavailable", CopiedReasonWords.text(CopiedReason.NOT_CONNECTED))
        assertEquals("landing could not be confirmed", CopiedReasonWords.text(CopiedReason.UNCONFIRMED))
    }

    @Test fun historyRowCarriesTheReasonInPlainWords() {
        val entry = HistoryEntry(1L, 1000L, "kept words", 500L, "model",
            notInserted = true, notInsertedReason = "the field refused paste")
        assertEquals("Today · Not inserted — the field refused paste",
            HistoryText.rowMeta("Today", entry))
        // The UNCONFIRMED branch gets its own wording — it no longer
        // borrows the copied branch's story (C4).
        val unconfirmed = entry.copy(notInsertedReason = "landing could not be confirmed")
        assertEquals("Today · Not inserted — landing could not be confirmed",
            HistoryText.rowMeta("Today", unconfirmed))
        // Entries saved before C7 keep the bare flag.
        val legacy = entry.copy(notInsertedReason = null)
        assertEquals("Today · Not inserted", HistoryText.rowMeta("Today", legacy))
        // An inserted entry never grows the flag.
        val inserted = entry.copy(notInserted = false)
        assertEquals("Today", HistoryText.rowMeta("Today", inserted))
    }

    @Test fun notInsertedReasonRoundTripsThroughHistoryJson() {
        val flagged = HistoryEntry(7L, 1000L, "kept words", 500L, "model",
            notInserted = true, notInsertedReason = "the field changed")
        val plain = HistoryEntry(8L, 1001L, "inserted words", 500L, "model")
        val parsed = HistoryJson.parse(HistoryJson.format(listOf(flagged, plain)))
        assertEquals("the field changed", parsed[0].notInsertedReason)
        assertNull(parsed[1].notInsertedReason)
        // Files written before Round 15 have no key: they read as null.
        val legacy = """[{"id":3,"timestampMs":9,"text":"old words","durationMs":1,"modelId":"m","originalText":"old words","notInserted":true}]"""
        assertNull(HistoryJson.parse(legacy).single().notInsertedReason)
    }
}
