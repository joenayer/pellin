package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4 (Round 15, Stream D): the post-update mic self-check state
 * machine — due exactly once per version change, and probe facts map
 * to the outcome the update notice reports.
 */
class PostUpdateSelfCheckR15Test {

    @Test fun checkIsDueExactlyOncePerVersionChange() {
        val due = PostUpdateSelfCheck.plan(
            previousVersion = "2.3.23", installedVersion = "2.3.24", alreadyCheckedVersion = null,
        )
        assertTrue(due.needed)
        assertEquals(PostUpdateSelfCheck.Step.values().toList(), due.steps)

        // Already checked for this version: never again.
        assertFalse(
            PostUpdateSelfCheck.plan("2.3.23", "2.3.24", alreadyCheckedVersion = "2.3.24").needed,
        )
        // No version change: nothing to cure.
        assertFalse(PostUpdateSelfCheck.plan("2.3.24", "2.3.24", alreadyCheckedVersion = null).needed)
        // Fresh install: no post-update state exists.
        val fresh = PostUpdateSelfCheck.plan(null, "2.3.24", alreadyCheckedVersion = null)
        assertFalse(fresh.needed)
        assertTrue(fresh.steps.isEmpty())
        // A checked OLD version does not cover a newer one.
        assertTrue(PostUpdateSelfCheck.plan("2.3.24", "2.3.25", alreadyCheckedVersion = "2.3.24").needed)
    }

    private fun probe(
        permission: Boolean = true,
        opened: Boolean = true,
        busy: Boolean = false,
        backgroundFailed: Boolean = false,
    ) = PostUpdateSelfCheck.Probe(permission, opened, busy, backgroundFailed)

    @Test fun probeOutcomesCoverTheSilenceDiagnosisShapes() {
        assertEquals(
            PostUpdateSelfCheck.Outcome.PASSED,
            PostUpdateSelfCheck.outcome(probe()),
        )
        // C1 cured: background starts had failed since the update; the
        // foreground warm now opens — the foregrounding was the cure.
        assertEquals(
            PostUpdateSelfCheck.Outcome.CURED_BY_FOREGROUNDING,
            PostUpdateSelfCheck.outcome(probe(backgroundFailed = true)),
        )
        assertEquals(
            PostUpdateSelfCheck.Outcome.FAILED_NEEDS_PERMISSION,
            PostUpdateSelfCheck.outcome(probe(permission = false, opened = false)),
        )
        assertEquals(
            PostUpdateSelfCheck.Outcome.FAILED_MIC_BUSY,
            PostUpdateSelfCheck.outcome(probe(opened = false, busy = true)),
        )
        assertEquals(
            PostUpdateSelfCheck.Outcome.FAILED_TO_OPEN,
            PostUpdateSelfCheck.outcome(probe(opened = false)),
        )
        // Permission outranks busy: restoring it is the owed action.
        assertEquals(
            PostUpdateSelfCheck.Outcome.FAILED_NEEDS_PERMISSION,
            PostUpdateSelfCheck.outcome(probe(permission = false, opened = false, busy = true)),
        )
    }

    @Test fun everyOutcomeHasItsNoticeLineAndOwedAction() {
        // Passing outcomes owe nothing and say the mic was checked.
        for (outcome in listOf(
            PostUpdateSelfCheck.Outcome.PASSED,
            PostUpdateSelfCheck.Outcome.CURED_BY_FOREGROUNDING,
        )) {
            assertTrue(outcome.name, PostUpdateSelfCheck.noticeLine(outcome).contains("checked the microphone"))
            assertNull(outcome.name, PostUpdateSelfCheck.actionOwed(outcome))
        }
        // The cured line names the background failure it fixed — the
        // 2.3.23 deafness, explained in the product at last.
        assertTrue(
            PostUpdateSelfCheck.noticeLine(PostUpdateSelfCheck.Outcome.CURED_BY_FOREGROUNDING)
                .contains("unable to start in the background"),
        )
        // Failing outcomes each owe exactly one plain action.
        assertTrue(
            PostUpdateSelfCheck.actionOwed(PostUpdateSelfCheck.Outcome.FAILED_NEEDS_PERMISSION)
                .orEmpty().contains("microphone permission"),
        )
        assertTrue(
            PostUpdateSelfCheck.actionOwed(PostUpdateSelfCheck.Outcome.FAILED_MIC_BUSY)
                .orEmpty().contains("Close the other app"),
        )
        assertTrue(
            PostUpdateSelfCheck.actionOwed(PostUpdateSelfCheck.Outcome.FAILED_TO_OPEN)
                .orEmpty().contains("Take a dictation"),
        )
        assertEquals("", PostUpdateSelfCheck.noticeLine(PostUpdateSelfCheck.Outcome.NOT_NEEDED))
        assertNull(PostUpdateSelfCheck.actionOwed(PostUpdateSelfCheck.Outcome.NOT_NEEDED))
    }
}
