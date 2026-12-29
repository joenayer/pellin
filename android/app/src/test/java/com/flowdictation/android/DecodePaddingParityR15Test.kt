package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F9 (Round 15): decode-padding parity between the app and the Day-10
 * bench. The bench ports the phone path in
 * day10-v2v3-bench/bench_chunked.py, whose decode_segment() pads every
 * segment with literal silence built as
 *     head = zeros(SR * 200 // 1000)   (bench_chunked.py:192, SR = 16000)
 *     tail = zeros(SR * 300 // 1000)   (bench_chunked.py:193)
 * i.e. 200 ms head / 300 ms tail, the same values [DecodePadding]
 * documents (which themselves came from the desktop fix recorded in
 * DecodePadding's header). Nothing pinned the two sides together: a
 * silent edit to either would let the bench stop describing the
 * product while every existing test stayed green (the pre-existing
 * DecodePaddingTest checks sample counts at 16 kHz but never names the
 * millisecond constants the bench is built from).
 *
 * This pin names them. If HEAD_MS/TAIL_MS ever change here, this test
 * fails loudly and the bench port must change in the same commit.
 */
class DecodePaddingParityR15Test {

    @Test fun headPadIsTheBenchs200Millis() {
        assertEquals(200, DecodePadding.HEAD_MS)
    }

    @Test fun tailPadIsTheBenchs300Millis() {
        assertEquals(300, DecodePadding.TAIL_MS)
    }

    @Test fun sampleCountsAtTheBenchsSampleRate() {
        // The bench runs at SR = 16000 (bench_chunked.py:52); its padded
        // segment is zeros(3200) + segment + zeros(4800).
        assertEquals(3_200, DecodePadding.headSamples(16_000))
        assertEquals(4_800, DecodePadding.tailSamples(16_000))
        val segment = FloatArray(9_600) { 0.25f }
        assertEquals(3_200 + segment.size + 4_800, DecodePadding.pad(segment, 16_000).size)
    }

    @Test fun constantsAndSampleCountsAgreeAtOtherRates() {
        // headSamples/tailSamples must stay derived from the same two
        // constants at any rate — a hard-coded 16 kHz count would drift.
        assertEquals(1_600, DecodePadding.headSamples(8_000))
        assertEquals(2_400, DecodePadding.tailSamples(8_000))
        assertEquals(9_600, DecodePadding.headSamples(48_000))
        assertEquals(14_400, DecodePadding.tailSamples(48_000))
    }
}
