package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-M1: pins the idle-collapse (quiet dock) policy — Joel's 20 s default. */
class IdleCollapsePolicyTest {

    private val eps = 0.0001f

    @Test fun joelsDefaultIsOnAtTwentySeconds() {
        assertTrue(IdleCollapsePolicy.DEFAULT_ENABLED)
        assertEquals(20_000L, IdleCollapsePolicy.COLLAPSE_AFTER_MS)
        assertEquals("bubble_quiet_when_idle", IdleCollapsePolicy.PREF_KEY)
    }

    @Test fun collapsesOnlyAfterTwentyContinuousRestSeconds() {
        assertFalse(IdleCollapsePolicy.shouldCollapse(
            enabled = true, offeredRest = true, continuousRestMs = 19_999L, alreadyCollapsed = false))
        assertTrue(IdleCollapsePolicy.shouldCollapse(
            enabled = true, offeredRest = true, continuousRestMs = 20_000L, alreadyCollapsed = false))
        assertTrue(IdleCollapsePolicy.shouldCollapse(
            enabled = true, offeredRest = true, continuousRestMs = 60_000L, alreadyCollapsed = false))
    }

    @Test fun neverCollapsesWhenOffNotAtRestOrAlreadyCollapsed() {
        assertFalse(IdleCollapsePolicy.shouldCollapse(
            enabled = false, offeredRest = true, continuousRestMs = 60_000L, alreadyCollapsed = false))
        assertFalse(IdleCollapsePolicy.shouldCollapse(
            enabled = true, offeredRest = false, continuousRestMs = 60_000L, alreadyCollapsed = false))
        assertFalse(IdleCollapsePolicy.shouldCollapse(
            enabled = true, offeredRest = true, continuousRestMs = 60_000L, alreadyCollapsed = true))
    }

    @Test fun quietDockIsSixtyPercentScaleAndFiftyFiveOpacity() {
        assertEquals(0.60f, IdleCollapsePolicy.QUIET_SCALE, eps)
        assertEquals(0.55f, IdleCollapsePolicy.QUIET_ALPHA, eps)
        assertEquals(1f, IdleCollapsePolicy.scaleAt(0f), eps)
        assertEquals(0.60f, IdleCollapsePolicy.scaleAt(1f), eps)
        assertEquals(0.80f, IdleCollapsePolicy.scaleAt(0.5f), eps)
        assertEquals(1f, IdleCollapsePolicy.alphaAt(0f), eps)
        assertEquals(0.55f, IdleCollapsePolicy.alphaAt(1f), eps)
        // Only scale/opacity move, and only downward to the dock values.
        for (step in 0..20) {
            val p = step / 20f
            assertTrue(IdleCollapsePolicy.scaleAt(p) in 0.60f..1f)
            assertTrue(IdleCollapsePolicy.alphaAt(p) in 0.55f..1f)
        }
    }

    @Test fun restoreReturnsExactlyToFullPresence() {
        assertEquals(0.60f, IdleCollapsePolicy.restoreScaleAt(0f), eps)
        assertEquals(1f, IdleCollapsePolicy.restoreScaleAt(1f), eps)
        assertEquals(0.55f, IdleCollapsePolicy.restoreAlphaAt(0f), eps)
        assertEquals(1f, IdleCollapsePolicy.restoreAlphaAt(1f), eps)
        for (trigger in IdleCollapsePolicy.RestoreTrigger.values()) {
            assertTrue(IdleCollapsePolicy.shouldRestore(trigger, collapsed = true))
            assertFalse(IdleCollapsePolicy.shouldRestore(trigger, collapsed = false))
        }
    }

    @Test fun breatheIsOffInTheQuietDock() {
        assertTrue(IdleCollapsePolicy.breatheActive(collapsed = false))
        assertFalse(IdleCollapsePolicy.breatheActive(collapsed = true))
    }

    @Test fun reducedMotionJumpsStraightToTheDock() {
        assertEquals(0f, IdleCollapsePolicy.progressWithReducedMotion(0f, reducedMotion = true), eps)
        assertEquals(1f, IdleCollapsePolicy.progressWithReducedMotion(0.01f, reducedMotion = true), eps)
        assertEquals(0.5f, IdleCollapsePolicy.progressWithReducedMotion(0.5f, reducedMotion = false), eps)
        assertEquals(1f, IdleCollapsePolicy.collapseProgress(IdleCollapsePolicy.COLLAPSE_DURATION_MS), eps)
        assertEquals(1f, IdleCollapsePolicy.restoreProgress(IdleCollapsePolicy.RESTORE_DURATION_MS), eps)
    }
}
