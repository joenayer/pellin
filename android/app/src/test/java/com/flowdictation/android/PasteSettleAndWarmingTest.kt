package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C1 (patient paste verification) and C2 (warm the
 * field before the paste route), at the pure seams.
 *
 * C1: the paste read-back is a bounded settle-and-recheck on
 * [SettleRecheckPolicy]'s staged delays. Async-editor fakes land the
 * paste at +150/+300/+600 ms and must verify; UNCONFIRMED outcomes are
 * only reachable after the full patience window, and they split into
 * ABSENT_PROVEN vs UNKNOWN because C5 hangs the clipboard state on it.
 *
 * C2: a cold fake editor refuses paste pre-warm and accepts it
 * post-warm; where warming publishes the strict proof, the re-decision
 * opens STRICT.
 */
class PasteSettleAndWarmingTest {

    // -- C1: the settle schedule itself ---------------------------------------

    @Test fun settleScheduleReusesSettleRecheckStages() {
        assertEquals(0L, PasteSettlePolicy.delayBeforeAttempt(0))
        assertEquals(SettleRecheckPolicy.FIRST_DELAY_MS, PasteSettlePolicy.delayBeforeAttempt(1))
        assertEquals(SettleRecheckPolicy.SECOND_DELAY_MS, PasteSettlePolicy.delayBeforeAttempt(2))
        assertEquals(SettleRecheckPolicy.MAX_STAGE + 1, PasteSettlePolicy.MAX_ATTEMPTS)
    }

    // -- C1: async-editor fakes ------------------------------------------------

    /** An editor that applies an accepted paste at [landsAtMs] of virtual time. */
    private class AsyncEditor(
        private val before: String,
        private val inserted: String,
        private val landsAtMs: Long?,
        private val cursor: Int,
        private val rewrite: Boolean = false,
    ) {
        var nowMs = 0L
        var reads = 0
        fun read(): String {
            reads++
            if (landsAtMs == null || nowMs < landsAtMs) return before
            val landed = before.substring(0, cursor) + inserted + before.substring(cursor)
            // A rewriting editor trims the pasted text as it accepts it:
            // growth, but never the exact growth verification demands.
            return if (rewrite) landed.replace(inserted, inserted.trim()) else landed
        }
        fun advance(ms: Long) { nowMs += ms }
    }

    private fun verify(editor: AsyncEditor, selStart: Int, selEnd: Int): PasteSettlePolicy.Result =
        PasteSettlePolicy.verify(
            before = "hello ", inserted = "world",
            selectionStart = selStart, selectionEnd = selEnd,
            readBack = editor::read, wait = editor::advance,
        )

    @Test fun pasteLandingAt150msVerifies() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = 150, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(6, result.insertionPoint)
        assertEquals(2, result.attemptsUsed)
    }

    @Test fun pasteLandingAt300msVerifies() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = 300, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(2, result.attemptsUsed)
    }

    @Test fun pasteLandingAt600msVerifies() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = 600, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(2, result.attemptsUsed)
    }

    @Test fun pasteLandingInTheSecondStageVerifiesOnTheLastRead() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = 1_200, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(PasteSettlePolicy.MAX_ATTEMPTS, result.attemptsUsed)
    }

    @Test fun immediateLandingVerifiesOnTheFirstRead() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = 0, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(1, result.attemptsUsed)
    }

    @Test fun unconfirmedIsOnlyDeclaredAfterTheFullPatienceWindow() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = null, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.MAX_ATTEMPTS, result.attemptsUsed)
        assertEquals(PasteSettlePolicy.MAX_ATTEMPTS, editor.reads)
        // Virtual time consumed equals the full staged window.
        assertEquals(
            SettleRecheckPolicy.FIRST_DELAY_MS + SettleRecheckPolicy.SECOND_DELAY_MS,
            editor.nowMs,
        )
    }

    @Test fun neverLandingPasteWithCollapsedSelectionProvesAbsence() {
        val editor = AsyncEditor("hello ", "world", landsAtMs = null, cursor = 6)
        val result = verify(editor, 6, 6)
        assertEquals(PasteSettlePolicy.Outcome.ABSENT_PROVEN, result.outcome)
        assertNull(result.insertionPoint)
        assertEquals("hello ", result.finalText)
    }

    @Test fun neverLandingPasteOverASelectionStaysUnknown() {
        // The selection's text could have been replaced by identical
        // words — unchanged text over a live selection proves nothing.
        val editor = AsyncEditor("hello ", "world", landsAtMs = null, cursor = 6)
        val result = verify(editor, 0, 5)
        assertEquals(PasteSettlePolicy.Outcome.UNKNOWN, result.outcome)
    }

    @Test fun rewritingEditorStaysUnknownNeverVerified() {
        // Growth that is not EXACT growth is not proof (the contract's
        // bar does not move): a trimming editor ends UNKNOWN.
        val editor = AsyncEditor("hello ", " world ", landsAtMs = 150, cursor = 6, rewrite = true)
        val result = PasteSettlePolicy.verify(
            before = "hello ", inserted = " world ",
            selectionStart = 6, selectionEnd = 6,
            readBack = editor::read, wait = editor::advance,
        )
        assertEquals(PasteSettlePolicy.Outcome.UNKNOWN, result.outcome)
        assertEquals(PasteSettlePolicy.MAX_ATTEMPTS, result.attemptsUsed)
    }

    @Test fun failedReadsAreInconclusiveNotAbsence() {
        var calls = 0
        val result = PasteSettlePolicy.verify(
            before = "hello ", inserted = "world",
            selectionStart = 6, selectionEnd = 6,
            readBack = { calls++; null }, wait = {},
        )
        assertEquals(PasteSettlePolicy.Outcome.UNKNOWN, result.outcome)
        assertNull(result.finalText)
        assertEquals(PasteSettlePolicy.MAX_ATTEMPTS, calls)
    }

    @Test fun aFailedReadThenALandingStillVerifies() {
        var calls = 0
        val result = PasteSettlePolicy.verify(
            before = "hello ", inserted = "world",
            selectionStart = 6, selectionEnd = 6,
            readBack = { calls++; if (calls == 1) null else "hello world" }, wait = {},
        )
        assertEquals(PasteSettlePolicy.Outcome.VERIFIED, result.outcome)
        assertEquals(2, result.attemptsUsed)
    }

    // -- C5: what each settle outcome does to result + clipboard ---------------

    @Test fun provenAbsenceRestoresThePriorClipAndKeepsThePlainUnconfirmedResult() {
        assertTrue(PasteSettlePolicy.shouldRestorePriorClip(PasteSettlePolicy.Outcome.ABSENT_PROVEN))
        assertEquals(AutoInputResult.INSERTION_UNCONFIRMED,
            PasteSettlePolicy.unconfirmedResult(PasteSettlePolicy.Outcome.ABSENT_PROVEN))
    }

    @Test fun unknownPresenceRestoresNothingAndNamesTheClipboard() {
        assertFalse(PasteSettlePolicy.shouldRestorePriorClip(PasteSettlePolicy.Outcome.UNKNOWN))
        assertEquals(AutoInputResult.PASTE_UNCONFIRMED,
            PasteSettlePolicy.unconfirmedResult(PasteSettlePolicy.Outcome.UNKNOWN))
    }

    @Test fun verifiedRestoresAndHasNoUnconfirmedResult() {
        assertTrue(PasteSettlePolicy.shouldRestorePriorClip(PasteSettlePolicy.Outcome.VERIFIED))
        assertNull(PasteSettlePolicy.unconfirmedResult(PasteSettlePolicy.Outcome.VERIFIED))
    }

    // -- C2: warm the field ------------------------------------------------------

    /**
     * A cold editor: it withholds its actions until warmed. The paste
     * action is refused while cold; warming publishes paste — and, for
     * [strictOpensOnWarm], the strict SET_TEXT proof as well.
     */
    private class FakeColdEditor(private val strictOpensOnWarm: Boolean) {
        var warmed = false
            private set
        fun warm() { warmed = true }
        fun facts() = DeliveryRoutePolicy.Input(
            focusedTargetPresent = true,
            strictProofPassed = warmed && strictOpensOnWarm,
            focusedEligibilityPassed = true,
        )
        fun pasteAccepted(): Boolean = warmed
    }

    @Test fun warmingIsOwedOnlyOnThePasteRoute() {
        assertTrue(FieldWarmingPolicy.shouldWarm(DeliveryRoutePolicy.Route.PASTE_AT_CURSOR))
        assertFalse(FieldWarmingPolicy.shouldWarm(DeliveryRoutePolicy.Route.STRICT))
        assertFalse(FieldWarmingPolicy.shouldWarm(DeliveryRoutePolicy.Route.NONE))
        assertFalse(FieldWarmingPolicy.shouldWarm(DeliveryRoutePolicy.Route.FOCUS_FIRST))
        assertEquals(SettleRecheckPolicy.FIRST_DELAY_MS, FieldWarmingPolicy.SETTLE_MS)
    }

    @Test fun coldEditorRefusesPastePreWarmAndAcceptsItPostWarm() {
        val editor = FakeColdEditor(strictOpensOnWarm = false)
        val coldRoute = DeliveryRoutePolicy.decide(editor.facts())
        assertEquals(DeliveryRoutePolicy.Route.PASTE_AT_CURSOR, coldRoute)
        assertTrue(FieldWarmingPolicy.shouldWarm(coldRoute))
        assertFalse("a cold editor refuses the paste action", editor.pasteAccepted())

        editor.warm()
        val warmedRoute = DeliveryRoutePolicy.decide(editor.facts())
        assertEquals("strict never opens on this fake; paste remains the route",
            DeliveryRoutePolicy.Route.PASTE_AT_CURSOR, warmedRoute)
        assertTrue("the warmed editor accepts the paste", editor.pasteAccepted())
    }

    @Test fun warmingOpensStrictWhenTheEditorPublishesItsProof() {
        val editor = FakeColdEditor(strictOpensOnWarm = true)
        assertEquals(
            DeliveryRoutePolicy.Route.PASTE_AT_CURSOR,
            DeliveryRoutePolicy.decide(editor.facts()),
        )
        editor.warm()
        assertEquals(
            DeliveryRoutePolicy.Route.STRICT,
            DeliveryRoutePolicy.decide(editor.facts()),
        )
    }
}
