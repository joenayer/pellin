package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * F8 (Round 15) audit pin: [TrailingSegmentGate] against
 * production-shaped segments.
 *
 * The audit question: the gate never fired in the Day-10 bench (32
 * android-path runs — results/android-v2.json + android-v3.json,
 * gate_dropped null in every clip). Dead weight, or correctly rare?
 *
 * Answer from the bench's own segment records: every clip's final
 * segment is real closing speech — 0.92 s to 4.89 s long at speech-like
 * RMS — so each run fails the gate's duration condition alone (the cap
 * is 0.6 s) before any other condition is consulted. A file-fed bench
 * clip cannot produce the gate's trigger shape: a sub-0.6 s fragment
 * force-flushed at Stop (the still-open VAD fragment holding breath,
 * room sound, or the stop tap) decoded as one quiet filler word after
 * real speech. That shape only exists on the live capture path.
 *
 * These tests pin both sides with production numbers: the live-shaped
 * tail fires, and bench-shaped endings never do.
 */
class TrailingSegmentGateProductionShapeR15Test {

    private fun seg(samples: Int, rms: Float, text: String, peak: Float = rms) =
        SegmentSignal(samples, rms, text, peak)

    @Test fun productionStopTailFragmentDrops() {
        // A ~24 s take cut by the splitter into two full phrases, then
        // the user stops: the VAD's still-open fragment (0.28 s of
        // breath/tap, ~16 dB under speech, noise-shaped crest ~1.9)
        // decodes as a lone "oh". This is the Oct 21 phantom's shape.
        val segments = listOf(
            seg(128_000, 0.10f, "the quarterly numbers are ready for review", peak = 0.46f),
            seg(121_600, 0.09f, "and the board packet goes out on friday", peak = 0.41f),
            seg(4_480, 0.015f, "oh", peak = 0.028f),
        )
        assertEquals(2, TrailingSegmentGate.dropIndex(segments))
    }

    @Test fun benchShapedEndingsNeverDrop() {
        // The bench's actual final-segment shapes (durations/RMS read
        // from results/android-v2.json): closing speech, seconds long.
        // Duration alone acquits each of them.
        val breneEnding = listOf(
            seg(118_400, 0.09f, "so the whole system has to change", peak = 0.40f),
            seg(14_720, 0.024f, "thank you", peak = 0.11f), // 0.92 s final segment
        )
        assertNull(TrailingSegmentGate.dropIndex(breneEnding))
        val lexEnding = listOf(
            seg(96_000, 0.11f, "the incentives are completely misaligned", peak = 0.5f),
            seg(78_240, 0.1248f, "and that is the whole problem", peak = 0.55f), // 4.89 s
        )
        assertNull(TrailingSegmentGate.dropIndex(lexEnding))
        // Even a one-word bench ending survives: at 0.92 s it is over
        // the 0.6 s cap, and spoken it crests like voice.
        val oneWordEnding = listOf(
            seg(96_000, 0.11f, "that is the whole problem", peak = 0.5f),
            seg(14_720, 0.024f, "okay", peak = 0.11f),
        )
        assertNull(TrailingSegmentGate.dropIndex(oneWordEnding))
    }

    @Test fun voicedSoftFinalWordInALongTakeIsKept() {
        // Same long take, but the final fragment is a real word spoken
        // softly at the end of the sentence: quiet RMS, voiced crest.
        val segments = listOf(
            seg(128_000, 0.10f, "send the signed copy to maria today", peak = 0.46f),
            seg(4_800, 0.02f, "okay", peak = 0.09f),
        )
        assertNull(TrailingSegmentGate.dropIndex(segments))
    }

    @Test fun gateConstantsMatchTheBenchPort() {
        // bench_chunked.py's _gate_drop() port hard-codes the same
        // numbers (9600 samples, 0.3 ratio, 2.5 crest, the same filler
        // set). Pinning them here keeps the port honest: a change to
        // any of them must update the bench in the same commit.
        assertEquals(9_600, TrailingSegmentGate.MAX_TRAILING_SAMPLES)
        assertEquals(0.3f, TrailingSegmentGate.MAX_TRAILING_RMS_RATIO)
        assertEquals(2.5f, TrailingSegmentGate.MAX_NOISE_CREST)
        assertEquals(
            setOf("oh", "okay", "ok", "uh", "um", "hmm", "ah", "eh"),
            TrailingSegmentGate.FILLER_WORDS,
        )
    }
}
