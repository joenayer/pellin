package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the M6 motion constants from logo-mic/m6-motion-system.html (spec v2)
 * and the volume-driven listening rule of m6-motion-v4.html (__drive):
 * real level in, smoothed with a 60 ms attack / 180 ms release, head scale
 * 1 + 0.085 x level, arcs gated off below level 0.07.
 */
class M6MotionPolicyTest {

    private val eps = 0.0001f

    // -- Head scale ------------------------------------------------------------

    @Test
    fun headScaleFollowsTheSpecFormula() {
        assertEquals(1.0f, M6MotionPolicy.headScale(0f), eps)
        assertEquals(1.0425f, M6MotionPolicy.headScale(0.5f), eps)
        assertEquals(1.085f, M6MotionPolicy.headScale(1f), eps)
    }

    @Test
    fun headScaleClampsOutOfRangeLevels() {
        assertEquals(1.0f, M6MotionPolicy.headScale(-0.5f), eps)
        assertEquals(1.085f, M6MotionPolicy.headScale(2f), eps)
    }

    // -- Smoothing: attack vs release -------------------------------------------

    @Test
    fun smoothingUsesAttackWhenRisingAndReleaseWhenFalling() {
        assertEquals(60f, M6MotionPolicy.smoothingTauMs(0.2f, 0.8f), eps)
        assertEquals(180f, M6MotionPolicy.smoothingTauMs(0.8f, 0.2f), eps)
        assertEquals(M6MotionPolicy.ATTACK_MS, 60f, eps)
        assertEquals(M6MotionPolicy.RELEASE_MS, 180f, eps)
    }

    @Test
    fun smoothingStepsExponentiallyTowardTheTarget() {
        // One attack time constant from silence reaches 1 - e^-1 of the way.
        assertEquals(0.6321f, M6MotionPolicy.smooth(0f, 1f, 60f), 0.001f)
        // One release time constant from full falls to e^-1.
        assertEquals(0.3679f, M6MotionPolicy.smooth(1f, 0f, 180f), 0.001f)
        // A zero step changes nothing; more time always gets closer.
        assertEquals(0.4f, M6MotionPolicy.smooth(0.4f, 0.9f, 0f), eps)
        val nearer = M6MotionPolicy.smooth(0.4f, 0.9f, 16f)
        assertTrue(nearer > 0.4f && nearer < 0.9f)
    }

    // -- Arc gate, rate, flight ---------------------------------------------------

    @Test
    fun arcsAreOffBelowTheGateAndOnAtOrAboveIt() {
        assertFalse(M6MotionPolicy.arcsActive(0f))
        assertFalse(M6MotionPolicy.arcsActive(0.069f))
        assertTrue(M6MotionPolicy.arcsActive(0.07f))
        assertTrue(M6MotionPolicy.arcsActive(0.5f))
        assertTrue(M6MotionPolicy.arcsActive(1f))
    }

    @Test
    fun arcGateFadesInAcrossTheSpecSpan() {
        assertEquals(0f, M6MotionPolicy.arcGate(0.07f), eps)
        assertEquals(0.5f, M6MotionPolicy.arcGate(0.18f), eps)
        assertEquals(1f, M6MotionPolicy.arcGate(0.29f), eps)
        assertEquals(1f, M6MotionPolicy.arcGate(1f), eps)
    }

    @Test
    fun arcRateScalesWithLevel() {
        assertEquals(0.45f, M6MotionPolicy.arcRate(0f), eps)
        assertEquals(0.725f, M6MotionPolicy.arcRate(0.5f), eps)
        assertEquals(1.0f, M6MotionPolicy.arcRate(1f), eps)
    }

    // -- Arc phase accumulation (BUG-13) ------------------------------------
    // The phase is the integral of the level-driven rate, accumulated per
    // frame by M6ArcPhaseAccumulator — never total-elapsed x current-rate,
    // which teleported every arc on each level change.

    @Test
    fun arcPhaseAdvanceIsOneFramesSliceOfTheLevelDrivenRate() {
        // One 16 ms frame at full level: 0.016 / 1.15 x rate 1.
        assertEquals(0.013913f, M6MotionPolicy.arcPhaseAdvance(0.016f, 1f), 0.0001f)
        // One full flight-second at rate 1 advances exactly one flight.
        assertEquals(1f, M6MotionPolicy.arcPhaseAdvance(1.15f, 1f), eps)
        // At level 0 the same span only covers rate 0.45 of a flight.
        assertEquals(0.45f, M6MotionPolicy.arcPhaseAdvance(1.15f, 0f), eps)
        // No frame time, no advance — at any level.
        assertEquals(0f, M6MotionPolicy.arcPhaseAdvance(0f, 1f), eps)
        assertEquals(0f, M6MotionPolicy.arcPhaseAdvance(-0.016f, 1f), eps)
    }

    @Test
    fun arcPhasesAreStaggeredByAThirdAtRest() {
        val acc = M6ArcPhaseAccumulator()
        assertEquals(0f, acc.phase(0), eps)
        assertEquals(1f / 3f, acc.phase(1), eps)
        assertEquals(2f / 3f, acc.phase(2), eps)
        // The same offsets come straight off the accumulated-phase seam.
        assertEquals(0.25f, M6MotionPolicy.arcPhaseFromAccumulated(0.25f, 0), eps)
        assertEquals(0.25f + 2f / 3f, M6MotionPolicy.arcPhaseFromAccumulated(0.25f, 2), eps)
        // Past the wrap the pair offset lands back inside 0..1.
        assertEquals(0.5f + 2f / 3f - 1f, M6MotionPolicy.arcPhaseFromAccumulated(0.5f, 2), eps)
    }

    @Test
    fun constantLevelAccumulationReproducesTheShippedFormula() {
        // At a constant level the integral equals the old formula
        // elapsed / ARC_FLIGHT_SECONDS x arcRate(level) + pair / 3, so
        // shipped behaviour at steady speech is unchanged (BUG-13).
        // Level 1 for 575 ms (23 x 25 ms frames): half a flight.
        val full = M6ArcPhaseAccumulator()
        repeat(23) { full.advance(0.025f, 1f) }
        assertEquals(0.5f, full.phase(0), 0.001f)
        // Level 0 for 1.15 s (46 x 25 ms frames): rate 0.45 of a flight.
        val silent = M6ArcPhaseAccumulator()
        repeat(46) { silent.advance(0.025f, 0f) }
        assertEquals(0.45f, silent.phase(0), 0.001f)
        // Level 0.5 for 575 ms (46 x 12.5 ms frames), pair 1 offset added.
        val half = M6ArcPhaseAccumulator()
        repeat(46) { half.advance(0.0125f, 0.5f) }
        assertEquals(0.5f * 0.725f + 1f / 3f, half.phase(1), 0.001f)
    }

    @Test
    fun levelStepMidFlightProducesNoPhaseJumpBeyondOneFrameAtTheNewRate() {
        // Speak at level 0.2 for 30 frames of 16 ms, then step to full.
        val acc = M6ArcPhaseAccumulator()
        repeat(30) { acc.advance(0.016f, 0.2f) }
        val beforeStep = acc.phase(0)
        acc.advance(0.016f, 1f)
        val jump = acc.phase(0) - beforeStep
        // The step may add at most — and exactly — one frame's advance at
        // the NEW rate; the level change itself moves the phase by zero.
        val oneFrameAtNewRate = M6MotionPolicy.arcPhaseAdvance(0.016f, 1f)
        assertTrue("jump $jump exceeds one frame at the new rate", jump <= oneFrameAtNewRate + eps)
        assertEquals(oneFrameAtNewRate, jump, 0.001f)
        // The pre-BUG-13 formula at the same 496 ms elapsed and the new
        // level would have sat at 0.496 / 1.15 = 0.4313 — a ~0.18 teleport
        // from the accumulated phase. Pin that the fix stays far from it.
        assertTrue(kotlin.math.abs(acc.phase(0) - 0.4313f) > 0.1f)
    }

    @Test
    fun phaseAdvancesOnlyFromTheLevelDrivenRate() {
        // Zero-length frames never move the phase, however often they
        // arrive and whatever the level: no hidden clock, no canned loop.
        val still = M6ArcPhaseAccumulator()
        repeat(100) { still.advance(0f, 1f) }
        assertEquals(0f, still.phase(0), eps)
        assertEquals(1f / 3f, still.phase(1), eps)
        // The same frames at a higher level advance strictly further, by
        // exactly the arcRate ratio's worth of flights.
        val low = M6ArcPhaseAccumulator()
        val high = M6ArcPhaseAccumulator()
        repeat(10) {
            low.advance(0.016f, 0f)
            high.advance(0.016f, 1f)
        }
        assertEquals(10f * 0.016f / 1.15f * 0.45f, low.phase(0), 0.001f)
        assertEquals(10f * 0.016f / 1.15f * 1.0f, high.phase(0), 0.001f)
        assertTrue(high.phase(0) > low.phase(0))
        // Identical (dt, level) sequences give identical phases: the
        // accumulator's input is its whole story.
        val twin = M6ArcPhaseAccumulator()
        repeat(10) { twin.advance(0.016f, 1f) }
        assertEquals(high.phase(0), twin.phase(0), eps)
        assertEquals(high.phase(2), twin.phase(2), eps)
    }

    @Test
    fun accumulatorResetReturnsPairsToTheirRestOffsets() {
        // The drawable resets on (re)entering the listening state, the
        // same moment its other per-state clocks restart (BUG-13).
        val acc = M6ArcPhaseAccumulator()
        repeat(40) { acc.advance(0.016f, 0.8f) }
        acc.reset()
        assertEquals(0f, acc.phase(0), eps)
        assertEquals(1f / 3f, acc.phase(1), eps)
        assertEquals(2f / 3f, acc.phase(2), eps)
    }

    @Test
    fun accumulatedPhaseWrapsAndKeepsTheThirdStagger() {
        val acc = M6ArcPhaseAccumulator()
        acc.advance(M6MotionPolicy.ARC_FLIGHT_SECONDS, 1f)
        assertEquals(0f, acc.phase(0), eps)
        assertEquals(1f / 3f, acc.phase(1), eps)
        assertEquals(2f / 3f, acc.phase(2), eps)
    }

    @Test
    fun arcOpacityIsGateTimesFlightFadeTimesLevel() {
        // Silence: the gate is shut, so opacity is 0 at any phase.
        assertEquals(0f, M6MotionPolicy.arcOpacity(0f, 0f), eps)
        assertEquals(0f, M6MotionPolicy.arcOpacity(0.05f, 0.5f), eps)
        // Full level, flight start: gate 1 x fade 1 x (0.3 + 0.7) = 1.
        assertEquals(1f, M6MotionPolicy.arcOpacity(1f, 0f), eps)
        // Flight end: the (1 - p)^1.4 fade reaches 0.
        assertEquals(0f, M6MotionPolicy.arcOpacity(1f, 1f), eps)
        // Half level, half flight: gate (0.43/0.22 -> 1) x 0.5^1.4 x 0.65.
        assertEquals(0.2463f, M6MotionPolicy.arcOpacity(0.5f, 0.5f), 0.001f)
    }

    @Test
    fun arcTravelAndScaleFollowTheFlight() {
        assertEquals(3f, M6MotionPolicy.arcTravel(0f, 1f), eps)
        assertEquals(12f, M6MotionPolicy.arcTravel(1f, 1f), eps)
        assertEquals(0f, M6MotionPolicy.arcTravel(1f, 0f), eps)
        assertEquals(0.88f, M6MotionPolicy.arcScale(0f), eps)
        assertEquals(1.06f, M6MotionPolicy.arcScale(1f), eps)
    }

    // -- Idle breathe ---------------------------------------------------------------

    @Test
    fun breatheRunsFourPointTwoSecondsBetweenOneAndOnePointZeroTwo() {
        assertEquals(1f, M6MotionPolicy.breatheScale(0L), eps)
        assertEquals(1.01f, M6MotionPolicy.breatheScale(1050L), eps)
        assertEquals(1.02f, M6MotionPolicy.breatheScale(2100L), eps)
        assertEquals(1f, M6MotionPolicy.breatheScale(4200L), eps)
        assertEquals(4200L, M6MotionPolicy.BREATHE_PERIOD_MS)
    }

    // -- Thinking -----------------------------------------------------------------------

    @Test
    fun thinkingOrbitTurnsOncePerOnePointEightSecondsLinearly() {
        assertEquals(0f, M6MotionPolicy.orbitDegrees(0L), eps)
        assertEquals(90f, M6MotionPolicy.orbitDegrees(450L), eps)
        assertEquals(180f, M6MotionPolicy.orbitDegrees(900L), eps)
        assertEquals(0f, M6MotionPolicy.orbitDegrees(1800L), eps)
    }

    @Test
    fun thinkingAlphaPulsesBetweenPointFourFiveAndOne() {
        assertEquals(0.45f, M6MotionPolicy.thinkingAlpha(0L), eps)
        assertEquals(1f, M6MotionPolicy.thinkingAlpha(900L), eps)
        assertEquals(0.45f, M6MotionPolicy.thinkingAlpha(1800L), eps)
    }

    // -- Delivered -------------------------------------------------------------------------

    @Test
    fun deliveredCheckDrawsInSixHundredMsHoldsThenFadesInTwoHundred() {
        assertEquals(0f, M6MotionPolicy.checkDrawProgress(0L), eps)
        assertEquals(0.5f, M6MotionPolicy.checkDrawProgress(300L), eps)
        assertEquals(1f, M6MotionPolicy.checkDrawProgress(600L), eps)
        assertEquals(1f, M6MotionPolicy.checkAlpha(600L), eps)
        assertEquals(1f, M6MotionPolicy.checkAlpha(1200L), eps)
        assertEquals(0.5f, M6MotionPolicy.checkAlpha(1300L), eps)
        assertEquals(0f, M6MotionPolicy.checkAlpha(1400L), eps)
        assertFalse(M6MotionPolicy.deliveredFinished(1399L))
        assertTrue(M6MotionPolicy.deliveredFinished(1400L))
    }

    @Test
    fun deliveredHeadFadesToPointOneEightWhileTheCheckIsUp() {
        assertEquals(1f, M6MotionPolicy.deliveredHeadAlpha(0L), eps)
        assertEquals(0.18f, M6MotionPolicy.deliveredHeadAlpha(600L), eps)
        assertEquals(0.18f, M6MotionPolicy.deliveredHeadAlpha(1200L), eps)
        assertEquals(0.59f, M6MotionPolicy.deliveredHeadAlpha(1300L), eps)
        assertEquals(1f, M6MotionPolicy.deliveredHeadAlpha(1400L), eps)
    }

    // -- Arrival ------------------------------------------------------------------------------

    @Test
    fun arrivalSpringsFromPointNineWithOneSoftOvershoot() {
        assertEquals(0.9f, M6MotionPolicy.arrivalScale(0f), eps)
        assertEquals(1.045f, M6MotionPolicy.arrivalScale(0.44f), eps)
        assertEquals(0.985f, M6MotionPolicy.arrivalScale(0.72f), eps)
        assertEquals(1f, M6MotionPolicy.arrivalScale(1f), eps)
        assertEquals(450L, M6MotionPolicy.ARRIVAL_DURATION_MS)
        // Never from nothing, never past the overshoot.
        for (step in 0..100) {
            val scale = M6MotionPolicy.arrivalScale(step / 100f)
            assertTrue(scale >= 0.9f && scale <= 1.045f)
        }
    }

    // -- First-run draw-in ------------------------------------------------------------------------

    @Test
    fun drawInRingProgressAndRestAlpha() {
        assertEquals(0f, M6MotionPolicy.drawInRingProgress(0L), eps)
        assertEquals(0.5f, M6MotionPolicy.drawInRingProgress(700L), eps)
        assertEquals(1f, M6MotionPolicy.drawInRingProgress(1400L), eps)
        assertEquals(0f, M6MotionPolicy.drawInRestAlpha(0L), eps)
        assertEquals(1f, M6MotionPolicy.drawInRestAlpha(1400L), eps)
        assertEquals(98f, M6MotionPolicy.DRAW_IN_RING_UNITS, eps)
    }

    // -- State -> visual ---------------------------------------------------------------------------

    @Test
    fun stateToVisualMapping() {
        assertEquals(LiveDiscMode.LIVE,
            M6MotionPolicy.visualFor(DictState.RECORDING, paused = false, verifiedInserted = false))
        assertEquals(LiveDiscMode.PAUSED,
            M6MotionPolicy.visualFor(DictState.RECORDING, paused = true, verifiedInserted = false))
        assertEquals(LiveDiscMode.THINKING,
            M6MotionPolicy.visualFor(DictState.TRANSCRIBING, paused = false, verifiedInserted = false))
        // B6 (Round 15): PREPARING has its own visual now — it was IDLE
        // here before, which made a cold-model tap look like nothing happened.
        assertEquals(LiveDiscMode.PREPARING,
            M6MotionPolicy.visualFor(DictState.PREPARING, paused = false, verifiedInserted = false))
        assertEquals(LiveDiscMode.IDLE,
            M6MotionPolicy.visualFor(DictState.DISCARDING, paused = false, verifiedInserted = false))
        assertEquals(LiveDiscMode.IDLE,
            M6MotionPolicy.visualFor(DictState.IDLE, paused = false, verifiedInserted = false))
    }

    // -- Frame interval (P0-A: the idle loop must not run at 60 fps) -------------

    @Test
    fun frameIntervalIdleUsesTheSlowCadence() {
        // The breathe is a 4.2 s cosine sampled from elapsed time, so a
        // 150 ms sampling is visually identical to 16 ms — but the disc
        // must never again wake the main thread ~60x/s while idle.
        assertEquals(150L, M6MotionPolicy.IDLE_FRAME_MS)
        val idle = M6MotionPolicy.frameIntervalMs(LiveDiscMode.IDLE, drawInActive = false)
        assertEquals(M6MotionPolicy.IDLE_FRAME_MS, idle)
        assertTrue("idle interval must be >= 100 ms, was $idle", idle >= 100L)
    }

    @Test
    fun frameIntervalLiveModesStayAtSixteenMs() {
        assertEquals(16L, M6MotionPolicy.FRAME_MS)
        for (mode in listOf(
            LiveDiscMode.LIVE, LiveDiscMode.CANCEL_ARMED,
            LiveDiscMode.THINKING, LiveDiscMode.DELIVERED,
        )) {
            assertEquals(
                "mode $mode must keep the 16 ms cadence",
                16L, M6MotionPolicy.frameIntervalMs(mode, drawInActive = false),
            )
        }
    }

    @Test
    fun frameIntervalDrawInForcesSixteenMsRegardlessOfMode() {
        for (mode in LiveDiscMode.values()) {
            assertEquals(
                "draw-in must run at 16 ms in mode $mode",
                16L, M6MotionPolicy.frameIntervalMs(mode, drawInActive = true),
            )
        }
    }

    @Test
    fun deliveredIsReachableOnlyForAVerifiedInsertion() {
        assertEquals(LiveDiscMode.DELIVERED,
            M6MotionPolicy.visualFor(DictState.IDLE, paused = false, verifiedInserted = true))
        // The same flag in any other state can never produce the check.
        assertEquals(LiveDiscMode.LIVE,
            M6MotionPolicy.visualFor(DictState.RECORDING, paused = false, verifiedInserted = true))
        assertEquals(LiveDiscMode.THINKING,
            M6MotionPolicy.visualFor(DictState.TRANSCRIBING, paused = false, verifiedInserted = true))
    }
}
