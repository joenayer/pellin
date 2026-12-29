package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEED-8 (review-before-insert) and SEED-9 (manual-only clipboard
 * fallback), pinned at the delivery seams the items name:
 * [ReviewBeforeInsertPolicy] over a real [FormattingPipeline] take, and
 * [AutoInputDeliveryPolicy] with the manual-only flag.
 *
 * SEED-8: with the option on, a clean take for a clean multi-line field —
 * the take that inserts today — comes out REVIEW_ONLY with its text
 * untouched; with it off, the pipeline result is returned exactly as it
 * was (same object), so behaviour is byte-identical to before the option
 * existed. Safety dispositions are never rewritten by the option.
 *
 * SEED-9: with manual-only on, a failed insert never consults the copy
 * seam — no clipboard write — and the words wait in Pellin (the result's
 * own message, which says the text is available in Pellin). A copy the
 * person taps for is not this seam's act: the review card's Copy button
 * calls TextOutput.copy directly, with the sensitive marking and the
 * 60-second clear, and nothing here changes that path. With the option
 * off, the I-082 automatic fallback runs exactly as today, on both the
 * direct and the paste delivery paths.
 */
class DeliveryOptionsSeedTest {
    private val text = "Synthetic transcript for delivery option tests"

    private val prose = FieldClassification(FieldKind.PROSE, true)

    private fun cleanDestination() = Destination(
        "com.example.app", prose, WritingStyle.NOTES, textBefore = "", textAfter = "",
    )

    // -- SEED-8: review-before-insert --------------------------------------

    @Test fun reviewBeforeInsertTurnsACleanTakeReviewOnly() {
        val settings = PipelineSettings(formatting = true, commands = true, cleanup = false,
            reviewBeforeInsert = true)
        // A clean multi-line field: this take inserts when the option is off.
        val result = FormattingPipeline.run("Hello there. See you soon.", emptyList(), settings, cleanDestination())
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertFalse(result.insert)
        assertEquals("Hello there. See you soon.", result.text)
        assertEquals(ReviewBeforeInsertPolicy.REVIEW_MESSAGE, result.message)
    }

    @Test fun reviewBeforeInsertOffKeepsTodaysDisposition() {
        val settings = PipelineSettings(formatting = true, commands = true, cleanup = false,
            reviewBeforeInsert = false)
        val result = FormattingPipeline.run("Hello there. See you soon.", emptyList(), settings, cleanDestination())
        assertEquals(FormattingEngine.Disposition.INSERT, result.disposition)
        assertTrue(result.insert)
    }

    @Test fun reviewBeforeInsertPolicyLeavesSafetyDispositionsUntouched() {
        val blocked = FormattingPipeline.run("secret words", emptyList(),
            PipelineSettings(formatting = true, commands = true, cleanup = false, reviewBeforeInsert = true),
            Destination("com.example.app", FieldClassification(FieldKind.PASSWORD, false),
                WritingStyle.NOTES, textBefore = "", textAfter = ""))
        assertEquals(FormattingEngine.Disposition.BLOCKED, blocked.disposition)
        // The policy itself is a no-op on anything that is not an INSERT,
        // and on every take when the option is off — same object back.
        val reviewOnly = FormattedTranscript(text, FormattingEngine.Disposition.REVIEW_ONLY, "earlier message")
        assertSame(reviewOnly, ReviewBeforeInsertPolicy.apply(reviewOnly, reviewBeforeInsert = true))
        val insert = FormattedTranscript(text, FormattingEngine.Disposition.INSERT, "")
        assertSame(insert, ReviewBeforeInsertPolicy.apply(insert, reviewBeforeInsert = false))
    }

    @Test fun reviewBeforeInsertDoesNotTouchTheAppsOwnEditor() {
        // A null destination is the app's own editor, not automatic
        // typing: the pipeline must not hold its takes back even when
        // the option is on (delivery applies the policy separately for
        // automatic takes whose destination could not be resolved).
        val settings = PipelineSettings(formatting = true, commands = true, cleanup = false,
            reviewBeforeInsert = true)
        val result = FormattingPipeline.run("Hello there. See you soon.", emptyList(), settings, null)
        assertEquals(FormattingEngine.Disposition.INSERT, result.disposition)
    }

    @Test fun deliveryOptionsDefaultOffInPipelineSettingsAndMigration() {
        assertFalse(PipelineSettings().reviewBeforeInsert)
        assertFalse(PipelineSettings().manualOnlyClipboard)
        val migrated = FormattingMigration.settings(
            storedFormatting = null, storedCommands = null, storedCleanup = null)
        assertFalse(migrated.reviewBeforeInsert)
        assertFalse(migrated.manualOnlyClipboard)
        val chosen = FormattingMigration.settings(
            storedFormatting = null, storedCommands = null, storedCleanup = null,
            reviewBeforeInsert = true, manualOnlyClipboard = true)
        assertTrue(chosen.reviewBeforeInsert)
        assertTrue(chosen.manualOnlyClipboard)
    }

    // -- SEED-9: manual-only clipboard fallback ----------------------------

    @Test fun manualOnlyFailedInsertNeverWritesTheClipboard() {
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.UNSUPPORTED },
            copy = { copyCalls++; true },
            manualOnlyClipboard = true)
        assertFalse(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals("the copy seam must not even be consulted", 0, copyCalls)
        // The words wait in Pellin: the result's own message says so.
        assertEquals(AutoInputResult.UNSUPPORTED.message, delivery.message)
        assertTrue(delivery.message.contains("available in ${Brand.NAME}"))
    }

    @Test fun manualOnlyFailedPasteNeverWritesTheClipboardAndArmsNoRestore() {
        var copyCalls = 0
        var restoreArmed = 0
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.TARGET_CHANGED },
            copy = { copyCalls++; true },
            scheduleRestore = { restoreArmed++ },
            manualOnlyClipboard = true)
        assertFalse(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(0, copyCalls)
        assertEquals(0, restoreArmed)
        assertEquals(AutoInputResult.TARGET_CHANGED.message, delivery.message)
    }

    @Test fun manualOnlyOnStillDeliversACleanInsertWithoutTouchingTheClipboard() {
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.INSERTED },
            copy = { copyCalls++; true },
            manualOnlyClipboard = true)
        assertTrue(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(0, copyCalls)
    }

    @Test fun manualOnlyOffKeepsTheAutomaticFallbackExactlyAsToday() {
        var copiedText: String? = null
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.UNSUPPORTED },
            copy = { value -> copiedText = value; true },
            manualOnlyClipboard = false)
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals(text, copiedText)
        assertEquals(AutoInputDeliveryPolicy.COPIED_MESSAGE, delivery.message)

        val pasted = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.TARGET_CHANGED },
            copy = { value -> copiedText = value; true },
            scheduleRestore = { },
            manualOnlyClipboard = false)
        assertFalse(pasted.inserted)
        assertTrue(pasted.copied)
        assertEquals(AutoInputDeliveryPolicy.COPIED_MESSAGE, pasted.message)
    }
}
