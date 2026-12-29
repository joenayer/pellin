package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Round 15 Stream B pins: B6 preparing visual, B1 exit curve, B11 pressed
 * state, B2 velocity, B3 projection/spring, B4 rubber-band, B12 constants.
 */
class StreamBRound15Test {

    private val eps = 0.001f

    // -- B6: PREPARING has its own visual --------------------------------

    @Test fun preparingMapsToItsOwnVisualDistinctFromIdleAndThinking() {
        assertEquals(LiveDiscMode.PREPARING,
            M6MotionPolicy.visualFor(DictState.PREPARING, paused = false, verifiedInserted = false))
        assertNotEquals(LiveDiscMode.IDLE,
            M6MotionPolicy.visualFor(DictState.PREPARING, paused = false, verifiedInserted = false))
        assertNotEquals(LiveDiscMode.THINKING,
            M6MotionPolicy.visualFor(DictState.PREPARING, paused = false, verifiedInserted = false))
        // Discarding keeps the idle face; only PREPARING changed.
        assertEquals(LiveDiscMode.IDLE,
            M6MotionPolicy.visualFor(DictState.DISCARDING, paused = false, verifiedInserted = false))
    }

    @Test fun preparingPulseIsRestrainedAndDistinctFromBreatheAndThinking() {
        assertEquals(2400L, M6MotionPolicy.PREPARING_PERIOD_MS)
        // Alpha starts low, peaks mid-period, returns — never reaching the
        // thinking pulse's full opacity and never as faint as its floor.
        assertEquals(0.55f, M6MotionPolicy.preparingAlpha(0L), eps)
        assertEquals(0.90f, M6MotionPolicy.preparingAlpha(1200L), eps)
        assertEquals(0.55f, M6MotionPolicy.preparingAlpha(2400L), eps)
        for (step in 0..24) {
            val a = M6MotionPolicy.preparingAlpha(step * 100L)
            assertTrue("preparing alpha $a out of 0.55..0.90", a in 0.55f..0.90f)
            val s = M6MotionPolicy.preparingScale(step * 100L)
            assertTrue("preparing scale $s out of 0.98..1.0", s in 0.98f..1.0f)
        }
        // Distinct from breathe (scale only grows past 1) at the same instant.
        assertTrue(M6MotionPolicy.preparingScale(1200L) <= 1f)
        assertTrue(M6MotionPolicy.breatheScale(2100L) > 1f)
    }

    @Test fun preparingRingDrawsInPartiallyAndRepeats() {
        assertEquals(0f, M6MotionPolicy.preparingRingSweep(0L), eps)
        assertEquals(0.375f, M6MotionPolicy.preparingRingSweep(1200L), eps)
        assertEquals(0f, M6MotionPolicy.preparingRingSweep(2400L), eps)
        // Never a full circle (that is the first-run draw-in) and never the orbit.
        for (step in 0..24) {
            assertTrue(M6MotionPolicy.preparingRingSweep(step * 100L) <= 0.75f)
        }
        assertEquals(0.75f, M6MotionPolicy.PREPARING_REDUCED_ALPHA, eps)
        assertEquals(0.5f, M6MotionPolicy.PREPARING_REDUCED_SWEEP, eps)
    }

    @Test fun preparingRunsAtTheFastFrameCadence() {
        assertEquals(16L, M6MotionPolicy.frameIntervalMs(LiveDiscMode.PREPARING, drawInActive = false))
    }

    // -- B1: exit curve ----------------------------------------------------

    @Test fun exitMirrorsArrivalAtOneHundredEightyMs() {
        assertEquals(180L, M6MotionPolicy.EXIT_DURATION_MS)
        assertEquals(0.92f, M6MotionPolicy.EXIT_TO_SCALE, eps)
        // From the presentation value (mid-arrival 1.045), not from 1.
        assertEquals(1.045f, M6MotionPolicy.exitScale(0f, fromScale = 1.045f), eps)
        assertEquals(0.92f, M6MotionPolicy.exitScale(1f, fromScale = 1.045f), eps)
        assertEquals(0.9825f, M6MotionPolicy.exitScale(0.5f, fromScale = 1.045f), eps)
        assertEquals(1f, M6MotionPolicy.exitAlpha(0f, fromAlpha = 1f), eps)
        assertEquals(0f, M6MotionPolicy.exitAlpha(1f, fromAlpha = 1f), eps)
        assertEquals(0.4f, M6MotionPolicy.exitAlpha(0.5f, fromAlpha = 0.8f), eps)
        assertEquals(0f, M6MotionPolicy.exitProgress(0L), eps)
        assertEquals(0.5f, M6MotionPolicy.exitProgress(90L), eps)
        assertEquals(1f, M6MotionPolicy.exitProgress(180L), eps)
        assertEquals(1f, M6MotionPolicy.exitProgress(999L), eps)
    }

    @Test fun exitIsMonotonicAndReducedMotionIsCrossfadeOnly() {
        var lastScale = Float.MAX_VALUE
        var lastAlpha = Float.MAX_VALUE
        for (step in 0..18) {
            val p = step / 18f
            val s = M6MotionPolicy.exitScale(p, fromScale = 1f)
            val a = M6MotionPolicy.exitAlpha(p, fromAlpha = 1f)
            assertTrue(s <= lastScale + eps); assertTrue(a <= lastAlpha + eps)
            lastScale = s; lastAlpha = a
        }
        assertEquals(120L, M6MotionPolicy.REDUCED_EXIT_DURATION_MS)
        assertEquals(1.03f, M6MotionPolicy.exitScaleReduced(fromScale = 1.03f), eps)
    }

    // -- B11: pressed state -------------------------------------------------

    @Test fun pressedStateLandsOnTouchDownAtPointNineSevenInOneHundredMs() {
        assertEquals(0.97f, M6MotionPolicy.PRESSED_SCALE, eps)
        assertEquals(100L, M6MotionPolicy.PRESSED_IN_MS)
        assertEquals(1f, M6MotionPolicy.pressedScale(0L), eps)
        assertEquals(0.97f, M6MotionPolicy.pressedScale(100L), eps)
        assertEquals(0.97f, M6MotionPolicy.pressedScale(500L), eps)
        // Ease-out: most of the travel happens early.
        assertTrue(M6MotionPolicy.pressedScale(50L) < 0.98f)
        var last = Float.MAX_VALUE
        for (step in 0..10) {
            val s = M6MotionPolicy.pressedScale(step * 10L)
            assertTrue(s <= last + eps); last = s
        }
        assertEquals(1f, M6MotionPolicy.pressedScaleReduced(), eps)
        assertTrue(BubbleGesturePolicy.pressedAppliesOnTouchDown(resizeMode = false))
        assertFalse(BubbleGesturePolicy.pressedAppliesOnTouchDown(resizeMode = true))
    }

    // -- B2: velocity --------------------------------------------------------

    @Test fun velocityUsesTheLastMovesWindow() {
        val tracker = BubbleVelocityTracker()
        assertEquals(0f, tracker.velocity(0L).xPxPerSec, eps)
        tracker.add(0L, 0f, 0f)
        tracker.add(50L, 50f, 0f)
        tracker.add(100L, 100f, 20f)
        val v = tracker.velocity(100L)
        assertEquals(1000f, v.xPxPerSec, 1f)
        assertEquals(200f, v.yPxPerSec, 1f)
        // A sample older than the 100 ms window no longer counts.
        val t2 = BubbleVelocityTracker()
        t2.add(0L, 0f, 0f)
        t2.add(500L, 10f, 0f)
        t2.add(550L, 60f, 0f)
        assertEquals(1000f, t2.velocity(550L).xPxPerSec, 1f)
        t2.clear()
        assertEquals(0f, t2.velocity(550L).xPxPerSec, eps)
    }

    // -- B3: projection + spring ----------------------------------------------

    @Test fun projectionUsesTheAppleDecayForm() {
        assertEquals(0.998, BubbleGesturePolicy.PROJECTION_DECAY_PER_MS, 0.0)
        assertEquals(0f, BubbleGesturePolicy.projectionOffsetPx(0f), eps)
        // 1000 px/s = 1 px/ms; 1 * 0.998/0.002 = 499 px of travel.
        assertEquals(499f, BubbleGesturePolicy.projectionOffsetPx(1000f), 0.5f)
        assertEquals(-499f, BubbleGesturePolicy.projectionOffsetPx(-1000f), 0.5f)
        assertEquals(599f, BubbleGesturePolicy.projectedPosition(100f, 1000f), 0.5f)
    }

    @Test fun nearestEdgeComesFromTheProjectionNotTheReleasePoint() {
        // Released left of centre but flung right: the projection picks RIGHT.
        val projected = BubbleGesturePolicy.projectedPosition(200f, 2000f)
        assertEquals(BubbleGesturePolicy.Edge.RIGHT,
            BubbleGesturePolicy.nearestEdge(projected, screenWidthPx = 1000))
        assertEquals(BubbleGesturePolicy.Edge.LEFT,
            BubbleGesturePolicy.nearestEdge(200f, screenWidthPx = 1000))
        assertEquals(28f + 28f, BubbleGesturePolicy.edgeAnchorCenterX(
            BubbleGesturePolicy.Edge.LEFT, screenWidthPx = 1000, discWidthPx = 56f, edgeInsetPx = 28f), eps)
        assertEquals(1000f - 56f, BubbleGesturePolicy.edgeAnchorCenterX(
            BubbleGesturePolicy.Edge.RIGHT, screenWidthPx = 1000, discWidthPx = 56f, edgeInsetPx = 28f), eps)
    }

    @Test fun springIsCriticallyDampedWithAZeroPointThreeFiveSecondResponse() {
        assertEquals(1.0, BubbleGesturePolicy.SPRING_DAMPING_RATIO, 0.0)
        assertEquals(0.35, BubbleGesturePolicy.SPRING_RESPONSE_S, 0.0)
        val k = BubbleGesturePolicy.springStiffness()
        assertEquals((2 * Math.PI / 0.35) * (2 * Math.PI / 0.35), k, 0.01)
        assertEquals(2.0 * Math.sqrt(k), BubbleGesturePolicy.springDampingCoeff(), 0.01)
        // Simulated settle: converges without meaningful overshoot.
        var state = BubbleGesturePolicy.SpringState(x = 0f, v = 0f)
        var maxX = Float.MIN_VALUE
        repeat(120) {
            state = BubbleGesturePolicy.springStep(state, target = 500f, dtSec = 1f / 60f)
            if (state.x > maxX) maxX = state.x
        }
        assertTrue("spring should settle near target, x=${state.x}", abs(state.x - 500f) < 2f)
        assertTrue("critically damped: overshoot < 2% (max $maxX)", maxX < 510f)
        assertTrue(BubbleGesturePolicy.springSettled(state, target = 500f))
        assertFalse(BubbleGesturePolicy.springSettled(
            BubbleGesturePolicy.SpringState(0f, 0f), target = 500f))
    }

    // -- B4: rubber-band --------------------------------------------------------

    @Test fun rubberBandResistsProgressivelyPastTheBounds() {
        // Inside the bounds: untouched (the old coerceIn region, unclamped value kept).
        assertEquals(50f, BubbleGesturePolicy.rubberBanded(50f, minPx = 0f, maxPx = 100f, dimensionPx = 400f), eps)
        assertEquals(0f, BubbleGesturePolicy.rubberBanded(0f, minPx = 0f, maxPx = 100f, dimensionPx = 400f), eps)
        // Past the bound: moves, but less than the finger.
        val small = BubbleGesturePolicy.rubberBanded(110f, minPx = 0f, maxPx = 100f, dimensionPx = 400f)
        assertTrue(small > 100f && small < 110f)
        val big = BubbleGesturePolicy.rubberBanded(300f, minPx = 0f, maxPx = 100f, dimensionPx = 400f)
        assertTrue(big > small && big < 300f)
        // Resistance grows: each further 10 px past the bound adds less.
        val firstGain = small - 100f
        val next = BubbleGesturePolicy.rubberBanded(120f, 0f, 100f, 400f)
        val secondGain = next - small
        assertTrue("secondGain $secondGain must be < firstGain $firstGain", secondGain < firstGain)
        val bigGain = BubbleGesturePolicy.rubberBanded(300f, 0f, 100f, 400f) -
            BubbleGesturePolicy.rubberBanded(290f, 0f, 100f, 400f)
        assertTrue("deep-drag gain $bigGain must be smaller still", bigGain < secondGain)
        // Never further than one dimension past the bound, however far the drag.
        assertTrue(BubbleGesturePolicy.rubberBanded(100_000f, 0f, 100f, 400f) < 500f)
        // Symmetric at the low bound.
        val low = BubbleGesturePolicy.rubberBanded(-10f, minPx = 0f, maxPx = 100f, dimensionPx = 400f)
        assertTrue(low < 0f && low > -10f)
        assertEquals(0f, BubbleGesturePolicy.rubberBandOffset(0f, dimensionPx = 400f), eps)
    }

    // -- B12: one constants table ------------------------------------------------

    @Test fun gestureConstantsTableCarriesTheShippedValues() {
        assertEquals(400L, BubbleGesturePolicy.HOLD_MS)
        assertEquals(300L, BubbleGesturePolicy.HOLD_DECIDE_MS)
        assertEquals(120L, BubbleGesturePolicy.LIVE_REVEAL_MS)
        assertEquals(400L, BubbleGesturePolicy.LIVE_HOLD_PAUSE_MS)
        assertEquals(500L, BubbleGesturePolicy.ACTIVE_TAP_SUPPRESSION_MS)
        assertEquals(8f, BubbleGesturePolicy.TOUCH_SLOP_DP, eps)
        assertEquals(100L, BubbleGesturePolicy.VELOCITY_WINDOW_MS)
    }
}
