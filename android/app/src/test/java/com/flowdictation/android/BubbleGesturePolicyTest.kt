package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleGesturePolicyTest {
    @Test
    fun idleTapStartsAtOnceWithNoMultiTapWait() {
        val taps = BubbleTapSequence()
        assertEquals(BubbleGesturePolicy.Decision.START, taps.onTap(0, DictState.IDLE))
        assertFalse("An idle start does not suppress the next tap", taps.isSuppressed(1))
    }

    @Test
    fun listeningStopIsImmediateAndTheRestOfThatBurstIsSuppressed() {
        val taps = BubbleTapSequence()
        assertEquals(BubbleGesturePolicy.Decision.STOP, taps.onTap(100, DictState.RECORDING))
        assertEquals(BubbleGesturePolicy.Decision.NONE, taps.onTap(200, DictState.IDLE))
        assertEquals(BubbleGesturePolicy.Decision.NONE, taps.onTap(599, DictState.IDLE))
        assertTrue(taps.isSuppressed(599))
        assertEquals(BubbleGesturePolicy.Decision.START, taps.onTap(601, DictState.IDLE))
    }

    @Test
    fun preparationTapCancelsImmediatelyAndSuppressesTheBurst() {
        val taps = BubbleTapSequence()
        assertEquals(BubbleGesturePolicy.Decision.CANCEL, taps.onTap(100, DictState.PREPARING))
        assertEquals(BubbleGesturePolicy.Decision.NONE, taps.onTap(200, DictState.IDLE))
    }

    @Test
    fun processingTapDoesNothing() {
        val taps = BubbleTapSequence()
        assertEquals(BubbleGesturePolicy.Decision.NONE, taps.onTap(100, DictState.TRANSCRIBING))
        assertEquals(BubbleGesturePolicy.Decision.NONE, taps.onTap(150, DictState.DISCARDING))
        assertEquals(BubbleGesturePolicy.Decision.START, taps.onTap(200, DictState.IDLE))
    }

    @Test
    fun holdToTalkOpensTheMicOnTouchDownOnlyWhenIdleAndAllowed() {
        assertTrue(BubbleGesturePolicy.opensMicOnTouchDown(DictState.IDLE, BubbleGestureAction.HOLD_TO_TALK,
            resizeMode = false, suppressed = false, canStart = true))
        assertFalse("Already listening: a touch is a tap or a pause, never a second start",
            BubbleGesturePolicy.opensMicOnTouchDown(DictState.RECORDING, BubbleGestureAction.HOLD_TO_TALK,
                resizeMode = false, suppressed = false, canStart = true))
        assertFalse("Another hold action keeps the classic tap",
            BubbleGesturePolicy.opensMicOnTouchDown(DictState.IDLE, BubbleGestureAction.RESIZE,
                resizeMode = false, suppressed = false, canStart = true))
        assertFalse(BubbleGesturePolicy.opensMicOnTouchDown(DictState.IDLE, BubbleGestureAction.HOLD_TO_TALK,
            resizeMode = true, suppressed = false, canStart = true))
        assertFalse("The tail of a stop burst cannot reopen the mic",
            BubbleGesturePolicy.opensMicOnTouchDown(DictState.IDLE, BubbleGestureAction.HOLD_TO_TALK,
                resizeMode = false, suppressed = true, canStart = true))
        assertFalse("No permission or no text field: a drag stays silent",
            BubbleGesturePolicy.opensMicOnTouchDown(DictState.IDLE, BubbleGestureAction.HOLD_TO_TALK,
                resizeMode = false, suppressed = false, canStart = false))
    }

    @Test
    fun anEarlyOpenedMicIsDecidedAtRelease() {
        assertEquals("Released within 300 ms: a tap, keep listening", BubbleGesturePolicy.Decision.KEEP_LISTENING,
            BubbleGesturePolicy.onEarlyRelease(heldMs = 120, dragged = false))
        assertEquals(BubbleGesturePolicy.Decision.KEEP_LISTENING,
            BubbleGesturePolicy.onEarlyRelease(heldMs = BubbleGesturePolicy.HOLD_DECIDE_MS - 1, dragged = false))
        assertEquals("Still pressed at 300 ms: push-to-talk, release finishes", BubbleGesturePolicy.Decision.STOP,
            BubbleGesturePolicy.onEarlyRelease(heldMs = BubbleGesturePolicy.HOLD_DECIDE_MS, dragged = false))
        assertEquals("Moved first: a drag discards the audio", BubbleGesturePolicy.Decision.CANCEL,
            BubbleGesturePolicy.onEarlyRelease(heldMs = 80, dragged = true))
        assertEquals("Held to the decision point: push-to-talk owns its stop even with thumb drift",
            BubbleGesturePolicy.Decision.STOP,
            BubbleGesturePolicy.onEarlyRelease(heldMs = BubbleGesturePolicy.HOLD_DECIDE_MS, dragged = true))
    }

    @Test
    fun theLiveColourWaitsLongerThanAQuickDragNeedsAndLessThanTheHoldDecision() {
        assertEquals(300L, BubbleGesturePolicy.HOLD_DECIDE_MS)
        assertEquals(120L, BubbleGesturePolicy.LIVE_REVEAL_MS)
        assertTrue(BubbleGesturePolicy.LIVE_REVEAL_MS < BubbleGesturePolicy.HOLD_DECIDE_MS)
    }

    @Test
    fun liveHoldPauseIsPersistentAndReleaseOrCancelNeverResumes() {
        assertEquals(BubbleGesturePolicy.Decision.PAUSE,
            BubbleGesturePolicy.onHold(recordingAtDown = true, idleAtDown = false, dragged = false))
        assertEquals("Letting go after a hold pause stays paused until an explicit Resume",
            BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onHoldRelease(pauseFired = true, holdFired = false, dragged = true))
        assertEquals("A system cancel after a hold pause also stays paused",
            BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onCancel(holdFired = false, pauseFired = true))
        assertEquals(BubbleGesturePolicy.Decision.CANCEL,
            BubbleGesturePolicy.onCancel(holdFired = true))
    }

    @Test
    fun onlyAHandsFreePressCanPauseOnLiveHold() {
        assertEquals(400L, BubbleGesturePolicy.LIVE_HOLD_PAUSE_MS)
        assertTrue(BubbleGesturePolicy.shouldPauseOnLiveHold(
            BubbleGestureAction.HOLD_TO_TALK, DictState.RECORDING,
            pausedAtDown = false, earlyStartPress = false, dragged = false))
        assertTrue(BubbleGesturePolicy.shouldPauseOnLiveHold(
            BubbleGestureAction.PAUSE_RESUME, DictState.RECORDING,
            pausedAtDown = false, earlyStartPress = false, dragged = false))
        assertFalse("A push-to-talk press that opened the mic is never reinterpreted as pause",
            BubbleGesturePolicy.shouldPauseOnLiveHold(
                BubbleGestureAction.HOLD_TO_TALK, DictState.RECORDING,
                pausedAtDown = false, earlyStartPress = true, dragged = false))
        assertFalse("An idle press cannot pause",
            BubbleGesturePolicy.shouldPauseOnLiveHold(
                BubbleGestureAction.HOLD_TO_TALK, DictState.IDLE,
                pausedAtDown = false, earlyStartPress = false, dragged = false))
        assertFalse("A press on the paused disc resumes or moves, never pauses again",
            BubbleGesturePolicy.shouldPauseOnLiveHold(
                BubbleGestureAction.HOLD_TO_TALK, DictState.RECORDING,
                pausedAtDown = true, earlyStartPress = false, dragged = false))
        assertFalse("A drag moves the row instead of pausing",
            BubbleGesturePolicy.shouldPauseOnLiveHold(
                BubbleGestureAction.HOLD_TO_TALK, DictState.RECORDING,
                pausedAtDown = false, earlyStartPress = false, dragged = true))
        assertFalse("Another configured hold action keeps its own meaning while listening",
            BubbleGesturePolicy.shouldPauseOnLiveHold(
                BubbleGestureAction.DISCARD, DictState.RECORDING,
                pausedAtDown = false, earlyStartPress = false, dragged = false))
    }

    @Test
    fun liveDiscReleaseFinishesResumesOrKeepsTheTake() {
        assertEquals("A short tap on the live disc finishes, like Done",
            BubbleGesturePolicy.Decision.STOP,
            BubbleGesturePolicy.onLiveDiscRelease(pauseFired = false, dragged = false, pausedAtDown = false))
        assertEquals("A tap on the paused disc resumes",
            BubbleGesturePolicy.Decision.RESUME,
            BubbleGesturePolicy.onLiveDiscRelease(pauseFired = false, dragged = false, pausedAtDown = true))
        assertEquals("Release after a hold pause does nothing more",
            BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onLiveDiscRelease(pauseFired = true, dragged = false, pausedAtDown = false))
        assertEquals("A drag only moved the row; the take keeps going",
            BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onLiveDiscRelease(pauseFired = false, dragged = true, pausedAtDown = false))
        assertEquals("A drag on the paused disc stays paused",
            BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onLiveDiscRelease(pauseFired = false, dragged = true, pausedAtDown = true))
    }

    @Test
    fun pausedTapResumesWithoutSuppressingAndDoneOrDiscardSuppressesRestart() {
        val taps = BubbleTapSequence()
        assertEquals(BubbleGesturePolicy.Decision.RESUME, taps.onTap(100, DictState.RECORDING, paused = true))
        assertFalse("Resuming does not suppress the finishing tap", taps.isSuppressed(101))
        assertEquals(BubbleGesturePolicy.Decision.STOP, taps.onTap(150, DictState.RECORDING, paused = false))

        val fromDone = BubbleTapSequence()
        fromDone.noteFinishOrDiscard(100)
        assertEquals(BubbleGesturePolicy.Decision.NONE, fromDone.onTap(300, DictState.IDLE))
        assertEquals(BubbleGesturePolicy.Decision.START, fromDone.onTap(601, DictState.IDLE))
    }

    @Test
    fun configuredPauseResumeLongHoldTogglesAndReleaseOrCancelDoesNotUndoIt() {
        assertEquals(BubbleGesturePolicy.Decision.PAUSE,
            BubbleGesturePolicy.onPauseResumeToggle(currentlyPaused = false))
        assertEquals(BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onHoldRelease(pauseFired = false, holdFired = false, dragged = false))
        assertEquals(BubbleGesturePolicy.Decision.NONE,
            BubbleGesturePolicy.onCancel(holdFired = false, pauseFired = false))
        assertEquals(BubbleGesturePolicy.Decision.RESUME,
            BubbleGesturePolicy.onPauseResumeToggle(currentlyPaused = true))
    }

    @Test
    fun onlyResizeModeOwnsTwoFingerPinches() {
        assertEquals(false, BubbleGesturePolicy.ownsPinch(resizeMode = false, pointerCount = 2))
        assertEquals(false, BubbleGesturePolicy.ownsPinch(resizeMode = true, pointerCount = 1))
        assertEquals(true, BubbleGesturePolicy.ownsPinch(resizeMode = true, pointerCount = 2))
    }

    @Test
    fun aPlainTapExitsResizeModeWithoutRecording() {
        assertEquals(true,
            BubbleGesturePolicy.exitsResizeModeOnRelease(true, dragged = false, pinched = false, longPressed = false))
        assertEquals(false,
            BubbleGesturePolicy.exitsResizeModeOnRelease(true, dragged = false, pinched = true, longPressed = false))
        assertEquals(false,
            BubbleGesturePolicy.exitsResizeModeOnRelease(true, dragged = false, pinched = false, longPressed = true))
        assertEquals(false,
            BubbleGesturePolicy.exitsResizeModeOnRelease(false, dragged = false, pinched = false, longPressed = false))
    }
}
