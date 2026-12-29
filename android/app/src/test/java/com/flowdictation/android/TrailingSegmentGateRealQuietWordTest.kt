package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BUG-03 (W-BUG code audit): [TrailingSegmentGate] drops a REAL trailing
 * word spoken softly.
 *
 * The segment facts below describe a genuine dictation: an energetic
 * sentence, a pause, then a sentence-final "okay" spoken at ~14 dB below the
 * sentence level — the normal volume drop at the end of an utterance. Under
 * the gate's original three conditions (last segment, < 0.6 s, RMS < 0.3 x
 * speech level, one closed-set filler word) they were indistinguishable
 * from TrailingSegmentGateTest's phantom fixture: the real word was
 * silently deleted from the delivered text.
 *
 * The fix adds the discriminating signal the original facts did not carry:
 * peak amplitude. A voiced word — even a quiet one — crests far above its
 * RMS (here 0.09 peak against 0.02 RMS); breath/room/tap noise sits close
 * to its RMS. dropIndex now requires the noise shape, so the phantom
 * fixtures in TrailingSegmentGateTest (built without a peak, which reads
 * as flat noise) still drop and this real word is kept. The energetic
 * control passes before and after.
 */
class TrailingSegmentGateRealQuietWordTest {
    private fun seg(samples: Int, rms: Float, text: String, peak: Float = rms) =
        SegmentSignal(samples, rms, text, peak)

    @Test
    fun softlySpokenRealTrailingOkayIsKept() {
        val segments = listOf(
            seg(48_000, 0.10f, "send the file to maria"),
            // A real spoken "okay": quiet in RMS, but voiced — it peaks
            // like speech, not like the noise floor it sits on.
            seg(4_800, 0.02f, "okay", peak = 0.09f),
        )
        assertNull(TrailingSegmentGate.dropIndex(segments))
    }

    @Test
    fun zeroEnergyTrailingFillerStillDrops() {
        // A segment with no energy at all has no crest to judge; it stays
        // phantom-shaped exactly as before the crest signal existed.
        val segments = listOf(
            seg(48_000, 0.10f, "send the file to maria"),
            seg(4_800, 0.0f, "oh"),
        )
        assertEquals(1, TrailingSegmentGate.dropIndex(segments))
    }

    @Test
    fun energeticTrailingOkayIsKeptControl() {
        val segments = listOf(
            seg(48_000, 0.10f, "send the file to maria"),
            seg(4_800, 0.09f, "okay"),
        )
        assertNull(TrailingSegmentGate.dropIndex(segments))
    }
}
