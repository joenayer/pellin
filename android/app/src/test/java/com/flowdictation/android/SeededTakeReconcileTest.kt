package com.flowdictation.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-01 (W-BUG code audit): a restored discarded take breaks
 * [IncrementalVadAudioBuffer.reconcile]'s prefix assumption.
 *
 * DictationService.handleRestoreDiscard seeds AudioCapture with the discarded
 * take's PCM (AudioCapture.resetCaptureLocked preloads it into the retained
 * take) and starts a fresh IncrementalVadSession. Only audio spoken AFTER the
 * restore is streamed into the session via onSamples — the seed is never
 * streamed. At stop, Transcriber.finishUtterance receives fullSamples =
 * seed + new speech and calls reconcile(), which used to reconcile by COUNT
 * only: it assumed the streamed samples were a prefix of the full capture and
 * appended fullSamples[sampleCount..]. Here the streamed samples are the
 * SUFFIX, so reconcile fed the middle of the seed plus a second copy of the
 * new speech, and the seed's first window was never fed at all.
 *
 * ADAPTED after the fix (the original asserted reconcile must feed the full
 * capture in order even for the seeded stream — impossible: the suffix window
 * is fed synchronously by append, before reconcile ever runs, and no
 * reconcile implementation can retract it). The fix contract asserted here:
 * reconcile VERIFIES the streamed samples are the capture's prefix by content
 * and REFUSES (returns false) when they are not, so finishUtterance falls
 * back to the batch decode of the full capture — and DictationService no
 * longer starts an incremental session for a seeded take at all. The
 * in-order feeding assertions of the original survive verbatim in the
 * true-prefix case below.
 */
class SeededTakeReconcileTest {

    @Test
    fun restoredSeededTakeRefusesReconcileSoTheBatchPathRuns() {
        val buffer = IncrementalVadAudioBuffer(windowSize = 4)
        val fed = mutableListOf<FloatArray>()

        // The discarded take kept for Undo (the seed), then the speech added
        // after restoring it.
        val seed = floatArrayOf(1f, 1f, 1f, 1f, 2f, 2f, 2f, 2f)
        val newSpeech = floatArrayOf(9f, 9f, 9f, 9f)
        val full = seed + newSpeech

        // Only the post-restore speech is streamed live (AudioCapture's
        // onSamples fires for newly captured chunks only, never for the seed).
        buffer.append(newSpeech) { fed.add(it) }

        // Stop: the final capture (seed + new) is authoritative, but the
        // streamed samples are its suffix, not its prefix — reconcile must
        // refuse rather than append a re-ordered duplicate.
        assertFalse(buffer.reconcile(full) { fed.add(it) })
        assertEquals(newSpeech.size, buffer.sampleCount)
        // Nothing beyond the already-streamed suffix window was fed.
        assertEquals(1, fed.size)
        assertArrayEquals(floatArrayOf(9f, 9f, 9f, 9f), fed[0], 0f)
    }

    @Test
    fun inOrderStreamReconcilesAndFeedsTheFullCaptureInOrder() {
        val buffer = IncrementalVadAudioBuffer(windowSize = 4)
        val fed = mutableListOf<FloatArray>()

        val seed = floatArrayOf(1f, 1f, 1f, 1f, 2f, 2f, 2f, 2f)
        val newSpeech = floatArrayOf(9f, 9f, 9f, 9f)
        val full = seed + newSpeech

        // A take streamed in order from its first sample: reconcile accepts
        // and the VAD has seen the full capture's windows, in order.
        buffer.append(seed) { fed.add(it) }
        buffer.append(newSpeech) { fed.add(it) }
        assertTrue(buffer.reconcile(full) { fed.add(it) })
        assertEquals(full.size, buffer.sampleCount)

        assertEquals(3, fed.size)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f, 1f), fed[0], 0f)
        assertArrayEquals(floatArrayOf(2f, 2f, 2f, 2f), fed[1], 0f)
        assertArrayEquals(floatArrayOf(9f, 9f, 9f, 9f), fed[2], 0f)
    }
}
