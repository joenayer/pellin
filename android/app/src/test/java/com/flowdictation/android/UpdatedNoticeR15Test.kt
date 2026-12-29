package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D9 (Round 15, Stream D): the update notice names the user's part —
 * what changed, what the app self-checked, and any action still owed,
 * or explicitly "Nothing needed from you."
 */
class UpdatedNoticeR15Test {

    @Test fun cleanUpdateSaysNothingIsNeededExplicitly() {
        val content = UpdatedNoticePolicy.noticeContent(
            topChange = "Faster first load",
            selfCheckOutcome = PostUpdateSelfCheck.Outcome.PASSED,
        )
        assertEquals("Faster first load", content.changedLine)
        assertTrue(content.selfCheckLine.orEmpty().contains("checked the microphone"))
        assertEquals("Nothing needed from you.", content.actionLine)
        assertEquals(
            "Pellin 2.3.25 is installed.\n" +
                "Faster first load\n" +
                "Pellin checked the microphone after the update: it is working.\n" +
                "Nothing needed from you.",
            UpdatedNoticePolicy.messageBody("2.3.25", content),
        )
    }

    @Test fun curedUpdateExplainsItselfAndStillOwesNothing() {
        val content = UpdatedNoticePolicy.noticeContent(
            topChange = null,
            selfCheckOutcome = PostUpdateSelfCheck.Outcome.CURED_BY_FOREGROUNDING,
        )
        assertNull(content.changedLine)
        assertTrue(content.selfCheckLine.orEmpty().contains("Opening Pellin fixed it"))
        assertEquals(UpdatedNoticePolicy.NOTHING_NEEDED, content.actionLine)
        val body = UpdatedNoticePolicy.messageBody("2.3.24", content)
        assertFalse(body.contains("\n\n"))
        assertTrue(body.endsWith("Nothing needed from you."))
    }

    @Test fun failedCheckNamesTheActionOwedInsteadOfTheAllClear() {
        val content = UpdatedNoticePolicy.noticeContent(
            topChange = "Bug fixes",
            selfCheckOutcome = PostUpdateSelfCheck.Outcome.FAILED_NEEDS_PERMISSION,
        )
        assertEquals(
            "Turn on microphone permission for Pellin in Android settings.",
            content.actionLine,
        )
        val body = UpdatedNoticePolicy.messageBody("2.3.25", content)
        assertTrue(body.contains("microphone permission is off"))
        assertFalse(body.contains("Nothing needed from you."))
    }

    @Test fun noCheckAndNoNotesStillProducesTheExplicitAllClear() {
        // Play-flavour shape: no self-check ran, no notes were fetched.
        // The notice must still answer the user's-part question.
        val content = UpdatedNoticePolicy.noticeContent(
            topChange = "  ",
            selfCheckOutcome = PostUpdateSelfCheck.Outcome.NOT_NEEDED,
        )
        assertNull(content.changedLine)
        assertNull(content.selfCheckLine)
        assertEquals(
            "Pellin 2.3.25 is installed.\nNothing needed from you.",
            UpdatedNoticePolicy.messageBody("2.3.25", content),
        )
    }

    @Test fun noticeCopyStaysPlainAndInventsNoNumbers() {
        // Copy pass pin: every D9 line is sentence-case plain verbs and
        // carries no digit the app did not measure (no "%", no counts).
        val lines = mutableListOf<String>()
        for (outcome in PostUpdateSelfCheck.Outcome.values()) {
            lines += PostUpdateSelfCheck.noticeLine(outcome)
            PostUpdateSelfCheck.actionOwed(outcome)?.let { lines += it }
        }
        lines += UpdatedNoticePolicy.NOTHING_NEEDED
        for (line in lines) {
            assertFalse("digits invented in: $line", line.any { it.isDigit() })
            assertFalse("shouting in: $line", line.contains("!"))
        }
    }
}
