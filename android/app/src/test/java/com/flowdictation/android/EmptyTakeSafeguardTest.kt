package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C11: the empty-take safeguard. A fake
 * transcriber pins every case: speech-levels-but-empty re-decodes
 * ONCE; empty-then-empty stays empty; a silent take never retries.
 */
class EmptyTakeSafeguardTest {

    /** A fake transcriber: each decode consumes the next scripted result. */
    private class FakeTranscriber(vararg results: String) {
        private val queue = ArrayDeque(results.asList())
        var decodeCalls = 0
            private set
        fun decode(): String {
            decodeCalls++
            return if (queue.isEmpty()) "" else queue.removeFirst()
        }
    }

    @Test fun emptyThenTextRecoversTheTake() {
        val fake = FakeTranscriber("", "the recovered words")
        var fired = 0
        val text = EmptyTakeSafeguardPolicy.transcribe(
            audioHadSpeechLevels = true,
            decode = fake::decode,
            onSafeguardFired = { fired++ },
        )
        assertEquals("the recovered words", text)
        assertEquals(2, fake.decodeCalls)
        assertEquals("the safeguard firing is logged exactly once", 1, fired)
    }

    @Test fun emptyThenEmptyStaysEmptyWithOneRetryMax() {
        // A third scripted result exists to prove it is never reached.
        val fake = FakeTranscriber("", "", "must never be decoded")
        var fired = 0
        val text = EmptyTakeSafeguardPolicy.transcribe(
            audioHadSpeechLevels = true,
            decode = fake::decode,
            onSafeguardFired = { fired++ },
        )
        assertEquals("", text)
        assertEquals(1 + EmptyTakeSafeguardPolicy.MAX_RETRIES, fake.decodeCalls)
        assertEquals(1, fired)
    }

    @Test fun silentAudioNeverRetries() {
        // No speech levels: the first empty decode is the verdict —
        // the safeguard must not spend work (or risk a hallucinated
        // retry) on a genuinely silent take.
        val fake = FakeTranscriber("", "must never be decoded")
        var fired = 0
        val text = EmptyTakeSafeguardPolicy.transcribe(
            audioHadSpeechLevels = false,
            decode = fake::decode,
            onSafeguardFired = { fired++ },
        )
        assertEquals("", text)
        assertEquals(1, fake.decodeCalls)
        assertEquals(0, fired)
    }

    @Test fun aSuccessfulFirstDecodeNeverRetries() {
        val fake = FakeTranscriber("first pass words", "must never be decoded")
        var fired = 0
        val text = EmptyTakeSafeguardPolicy.transcribe(
            audioHadSpeechLevels = true,
            decode = fake::decode,
            onSafeguardFired = { fired++ },
        )
        assertEquals("first pass words", text)
        assertEquals(1, fake.decodeCalls)
        assertEquals(0, fired)
    }

    @Test fun whitespaceOnlyOutputCountsAsEmpty() {
        val fake = FakeTranscriber("   ", "real words")
        val text = EmptyTakeSafeguardPolicy.transcribe(
            audioHadSpeechLevels = true, decode = fake::decode,
        )
        assertEquals("real words", text)
        assertEquals(2, fake.decodeCalls)
    }

    @Test fun theRetryDecisionMatrix() {
        assertTrue(EmptyTakeSafeguardPolicy.shouldRetry(true, "", 0))
        assertTrue(EmptyTakeSafeguardPolicy.shouldRetry(true, "  ", 0))
        assertFalse(EmptyTakeSafeguardPolicy.shouldRetry(true, "", 1))
        assertFalse(EmptyTakeSafeguardPolicy.shouldRetry(false, "", 0))
        assertFalse(EmptyTakeSafeguardPolicy.shouldRetry(true, "words", 0))
        assertEquals(1, EmptyTakeSafeguardPolicy.MAX_RETRIES)
    }
}
