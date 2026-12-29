package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceTrackerTest {

    @Test fun silenceBeforeTheFirstSpeechNeverFires() {
        // A take that starts and hears nothing must not end itself: the
        // tracker arms only once speech has been heard.
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 0))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 60_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 600_000))
    }

    @Test fun firesAtExactlyTheWindowAfterSpeechEnds() {
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        assertFalse(tracker.onFrame(isSpeech = true, nowMs = 0))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 0))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 14_999))
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 15_000))
    }

    @Test fun speechResetsTheSilenceRun() {
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 10_000))
        // Speech again: the ten quiet seconds are forgotten.
        assertFalse(tracker.onFrame(isSpeech = true, nowMs = 10_032))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 10_032))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 20_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 25_031))
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 25_032))
    }

    @Test fun firesOnceOnlyUntilReset() {
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 15_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 15_032))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 60_000))
        // Not even a fresh speech-then-silence cycle re-fires it.
        assertFalse(tracker.onFrame(isSpeech = true, nowMs = 60_032))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 60_032))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 75_032))
    }

    @Test fun resetRearmsFromScratch() {
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 15_000))
        tracker.reset(nowMs = 100_000)
        // Disarmed again: quiet before any new speech cannot fire.
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 100_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 200_000))
        assertFalse(tracker.onFrame(isSpeech = true, nowMs = 200_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 200_000))
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 215_000))
    }

    @Test fun theWindowIsHonoured() {
        val tracker = SilenceTracker(windowMs = 5_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 4_999))
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 5_000))
    }

    @Test fun restartSilenceRestartsTheRunButKeepsTheArming() {
        // Pausing a take closes the microphone: no frames are fed for the
        // whole pause, so the tracker cannot fire while paused. On resume
        // the service restarts the run, so the pause itself — however
        // long — never counts as quiet time, and the take stays armed.
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 10_000))
        tracker.restartSilence(nowMs = 610_000)
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 610_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 624_999))
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 625_000))
    }

    @Test fun restartSilenceDoesNotUnfire() {
        val tracker = SilenceTracker(windowMs = 15_000)
        tracker.reset(nowMs = 0)
        tracker.onFrame(isSpeech = true, nowMs = 0)
        tracker.onFrame(isSpeech = false, nowMs = 0)
        assertTrue(tracker.onFrame(isSpeech = false, nowMs = 15_000))
        tracker.restartSilence(nowMs = 20_000)
        assertFalse(tracker.onFrame(isSpeech = true, nowMs = 20_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 20_000))
        assertFalse(tracker.onFrame(isSpeech = false, nowMs = 35_000))
    }
}
