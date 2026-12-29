package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Batch D — I-082 (delivery-failure clipboard fallback) and I-083
 * (clipboard preservation after a verified paste), at the seams the plan
 * names: [AutoInputDeliveryPolicy] for outcomes, [ClipboardRestorePolicy]
 * for the restore decision, [HistoryJson] for the not-inserted flag.
 */
class DeliveryFallbackBatchDTest {
    private val text = "Synthetic transcript for Batch D delivery tests"

    // -- I-082: every unverifiable outcome copies, flags, and says so --------

    @Test fun fieldChangedDeliveryCopiesTranscriptAndSaysCouldntInsert() {
        var copiedText: String? = null
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.TARGET_CHANGED },
            copy = { value -> copiedText = value; true })
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals(text, copiedText)
        assertEquals("Could not insert. Your words are copied. Paste within a minute. The copy then clears.", delivery.message)
    }

    @Test fun unsupportedDeliveryCopiesTranscript() {
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.UNSUPPORTED },
            copy = { true })
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals("Could not insert. Your words are copied. Paste within a minute. The copy then clears.", delivery.message)
    }

    @Test fun notConnectedDeliveryCopiesTranscript() {
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.NOT_CONNECTED },
            copy = { true })
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals("Could not insert. Your words are copied. Paste within a minute. The copy then clears.", delivery.message)
    }

    @Test fun insertionExceptionCopiesTranscript() {
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { throw IllegalStateException("synthetic bridge failure") },
            copy = { true })
        assertEquals(AutoInputResult.UNSUPPORTED, delivery.result)
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals("Could not insert. Your words are copied. Paste within a minute. The copy then clears.", delivery.message)
    }

    @Test fun unconfirmedInsertionKeepsTodaysBehaviourAndNeverCopies() {
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.INSERTION_UNCONFIRMED },
            copy = { copyCalls++; true })
        assertFalse(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(0, copyCalls)
        assertTrue(delivery.message.contains("Check the field"))
    }

    @Test fun failedCopyKeepsTheReviewMessageInsteadOfClaimingACopy() {
        listOf<(String) -> Boolean>(
            { false },
            { throw IllegalStateException("synthetic clipboard failure") },
        ).forEach { copy ->
            val delivery = AutoInputDeliveryPolicy.deliver(text,
                insert = { AutoInputResult.TARGET_CHANGED }, copy = copy)
            assertFalse(delivery.inserted)
            assertFalse(delivery.copied)
            assertTrue(delivery.message.contains("available in ${Brand.NAME}"))
            assertFalse(delivery.message.contains("copied"))
        }
    }

    @Test fun emptyTranscriptIsNeverCopiedOnTheFailurePath() {
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver("",
            insert = { AutoInputResult.TARGET_CHANGED },
            copy = { copyCalls++; true })
        assertFalse(delivery.copied)
        assertEquals(0, copyCalls)
        // Even with text in hand, an EMPTY_TRANSCRIPT verdict copies nothing:
        // the recognizer reported no speech, so there is nothing to rescue.
        val empty = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.EMPTY_TRANSCRIPT },
            copy = { copyCalls++; true })
        assertFalse(empty.copied)
        assertEquals(0, copyCalls)
    }

    // -- I-082: the not-inserted history flag ---------------------------------

    @Test fun notInsertedFlagRoundTripsThroughHistoryJson() {
        val flagged = HistoryEntry(7L, 1000L, "kept words", 500L, "model", notInserted = true)
        val plain = HistoryEntry(8L, 1001L, "inserted words", 500L, "model")
        val parsed = HistoryJson.parse(HistoryJson.format(listOf(flagged, plain)))
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].notInserted)
        assertFalse(parsed[1].notInserted)
        assertEquals("kept words", parsed[0].text)
    }

    @Test fun historyEntriesWrittenBeforeTheFlagStillParseAsInserted() {
        val legacy = """[{"id":3,"timestampMs":9,"text":"old words","durationMs":1,"modelId":"m","originalText":"old words"}]"""
        val parsed = HistoryJson.parse(legacy)
        assertEquals(1, parsed.size)
        assertFalse(parsed.single().notInserted)
    }

    @Test fun historyStoreAddCarriesTheNotInsertedFlag() {
        val file = File.createTempFile("history-batchd", ".json")
        try {
            val io = object : HistoryFileIo {
                override fun readTextOrNull(): String? =
                    if (file.exists() && file.length() > 0) file.readText() else null
                override fun writeText(text: String) { file.writeText(text) }
                override fun delete() { file.delete() }
            }
            val store = HistoryStore(io)
            val kept = store.add("not inserted words", 10L, "model", notInserted = true)
            val landed = store.add("inserted words", 10L, "model")
            assertTrue(kept.notInserted)
            assertFalse(landed.notInserted)
            val reloaded = store.load()
            assertTrue(reloaded.first { it.id == kept.id }.notInserted)
            assertFalse(reloaded.first { it.id == landed.id }.notInserted)
        } finally {
            file.delete()
        }
    }

    // -- I-083: verified paste arms exactly one restore -----------------------

    @Test fun verifiedPasteArmsRestoreAndKeepsTheInsertedResult() {
        var restoreArmed = 0
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.INSERTED },
            scheduleRestore = { restoreArmed++ })
        assertTrue(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(AutoInputResult.INSERTED.message, delivery.message)
        assertEquals(1, restoreArmed)
    }

    @Test fun cursorUnconfirmedPasteStillCountsAsDeliveredAndArmsRestore() {
        var restoreArmed = 0
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.INSERTED_CURSOR_UNCONFIRMED },
            scheduleRestore = { restoreArmed++ })
        assertTrue(delivery.inserted)
        assertEquals(1, restoreArmed)
    }

    @Test fun unverifiedPasteNeverArmsRestoreAndFallsBackToTheFailureCopy() {
        var restoreArmed = 0
        var copiedText: String? = null
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.INSERTION_UNCONFIRMED },
            copy = { value -> copiedText = value; true },
            scheduleRestore = { restoreArmed++ })
        assertEquals(0, restoreArmed)
        assertFalse(delivery.inserted)
        // INSERTION_UNCONFIRMED keeps today's hands-off behaviour (I-082
        // carve-out): no copy either — the field may hold the words.
        assertFalse(delivery.copied)
        assertNull(copiedText)
    }

    @Test fun failedPasteFallsBackToCopiedTranscriptWithoutRestore() {
        var restoreArmed = 0
        var copiedText: String? = null
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.TARGET_CHANGED },
            copy = { value -> copiedText = value; true },
            scheduleRestore = { restoreArmed++ })
        assertEquals(0, restoreArmed)
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals(text, copiedText)
        assertEquals("Could not insert. Your words are copied. Paste within a minute. The copy then clears.", delivery.message)
    }

    // -- Combined I-082 + I-083 (the plan's combined test) ---------------------

    @Test fun combinedFailedDeliveryLeavesTranscriptOnClipboardAndVerifiedPasteRestoresPrior() {
        // One fake clipboard standing in for the user's: it starts with the
        // user's own text, a paste delivery overwrites it, a failed delivery
        // overwrites it with the transcript.
        var clip = "the user's own copied text"
        var restoreCalls = 0

        val failed = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.UNSUPPORTED },
            copy = { value -> clip = value; true },
            scheduleRestore = { restoreCalls++ })
        assertTrue(failed.copied)
        assertEquals("failed delivery leaves the transcript on the clipboard", text, clip)
        assertEquals("no restore may fire for a failed delivery", 0, restoreCalls)

        clip = "the user's own copied text"
        val pasted = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { clip = text; AutoInputResult.INSERTED },
            copy = { value -> clip = value; true },
            scheduleRestore = { restoreCalls++ })
        assertTrue(pasted.inserted)
        assertEquals(text, clip)
        assertEquals("verified paste arms the restore of the prior clip", 1, restoreCalls)
    }

    // -- I-083: the restore decision itself ------------------------------------

    @Test fun restoreFiresOnlyWhileTheClipboardStillHoldsOurDeliveryClip() {
        assertTrue(ClipboardRestorePolicy.shouldRestore("delivery-id", "delivery-id"))
        assertFalse("a newer user copy must survive",
            ClipboardRestorePolicy.shouldRestore("newer-user-copy-id", "delivery-id"))
        assertFalse("another app's clip must survive",
            ClipboardRestorePolicy.shouldRestore("other-id", "delivery-id"))
        assertFalse("unreadable clipboard metadata never restores on a guess",
            ClipboardRestorePolicy.shouldRestore(null, "delivery-id"))
    }

    @Test fun restoreDelayIsThePlannedHalfSecond() {
        assertEquals(500L, ClipboardRestorePolicy.RESTORE_DELAY_MS)
    }
}
