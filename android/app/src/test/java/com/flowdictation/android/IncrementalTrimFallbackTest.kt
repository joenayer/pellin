package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-04: the live (incremental) path never applied [EndSilenceTrim], so a
 * below-floor tail that was streamed and decoded live survived as a phantom
 * fragment that the batch path would have trimmed. finishUtterance now
 * falls back to the batch decode when the trim boundary falls inside the
 * already-streamed prefix; this pins the pure decision it consults.
 */
class IncrementalTrimFallbackTest {
    private val win = OpenPhraseSplitter.WINDOW_SAMPLES // 512

    /** A take whose windows have the given constant amplitudes (RMS = |amp|). */
    private fun take(vararg amps: Float): FloatArray {
        val samples = FloatArray(amps.size * win)
        amps.forEachIndexed { window, amp ->
            for (i in 0 until win) samples[window * win + i] = amp
        }
        return samples
    }

    @Test
    fun tailAlreadyStreamedForcesTheBatchPath() {
        // Loud body, long silence tail — all of it streamed live before Stop.
        val samples = take(
            0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        )
        val trimmedEnd = EndSilenceTrim.trimmedEnd(samples)
        assertTrue(
            "trimmedEnd $trimmedEnd inside the streamed ${samples.size} must force batch",
            incrementalTrimForcesBatch(trimmedEnd, streamedSamples = samples.size),
        )
    }

    @Test
    fun noBelowFloorTailKeepsTheIncrementalResult() {
        val samples = take(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)
        val trimmedEnd = EndSilenceTrim.trimmedEnd(samples)
        assertFalse(incrementalTrimForcesBatch(trimmedEnd, streamedSamples = samples.size))
    }

    @Test
    fun trimOfOnlyTheUnstreamedSuffixKeepsTheIncrementalResult() {
        // Body + silence tail, but the tail was never streamed (the stop
        // raced the last chunks): the trim boundary is past the streamed
        // prefix, so nothing already decoded needs the batch path.
        val samples = take(
            0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        )
        val trimmedEnd = EndSilenceTrim.trimmedEnd(samples)
        assertFalse(incrementalTrimForcesBatch(trimmedEnd, streamedSamples = 8 * win))
    }
}
