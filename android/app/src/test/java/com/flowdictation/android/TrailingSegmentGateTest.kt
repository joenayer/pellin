package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrailingSegmentGateTest {
    private fun seg(samples: Int, rms: Float, text: String) = SegmentSignal(samples, rms, text)

    // A normal speech segment: 3 s at the take's typical level.
    private fun speech(text: String = "the meeting moved to three") = seg(48_000, 0.10f, text)

    // The phantom's shape: 0.3 s, ~14 dB under speech, one filler word.
    private fun phantom(text: String = "oh") = seg(4_800, 0.02f, text)

    @Test fun phantomTrailingFillerIsDropped() {
        assertEquals(1, TrailingSegmentGate.dropIndex(listOf(speech(), phantom())))
    }

    @Test fun punctuationAndCaseDoNotShieldThePhantom() {
        assertEquals(1, TrailingSegmentGate.dropIndex(listOf(speech(), phantom("Okay."))))
        assertEquals(1, TrailingSegmentGate.dropIndex(listOf(speech(), phantom("OH!"))))
    }

    @Test fun energeticTrailingWordSurvives() {
        // A real trailing "okay" spoken at near-speech level must survive.
        assertNull(TrailingSegmentGate.dropIndex(listOf(speech(), seg(4_800, 0.09f, "okay"))))
    }

    @Test fun longTrailingSegmentSurvives() {
        // Quiet but a full second: too long to be a tail blip.
        assertNull(TrailingSegmentGate.dropIndex(listOf(speech(), seg(16_000, 0.02f, "okay"))))
    }

    @Test fun nonFillerTrailingWordSurvives() {
        assertNull(TrailingSegmentGate.dropIndex(listOf(speech(), phantom("today"))))
    }

    @Test fun twoWordTrailingDecodeSurvives() {
        assertNull(TrailingSegmentGate.dropIndex(listOf(speech(), phantom("thank you"))))
        assertNull(TrailingSegmentGate.dropIndex(listOf(speech(), phantom("okay then"))))
    }

    @Test fun singleSegmentTakeIsKeptWhole() {
        assertNull(TrailingSegmentGate.dropIndex(listOf(phantom())))
        assertNull(TrailingSegmentGate.dropIndex(emptyList()))
    }

    @Test fun blankDecodedSpeechStillSetsTheLevel() {
        // A real segment that decoded to nothing still proves the take's
        // speech level, so the quiet filler after it drops (leaving an
        // honest empty transcript rather than a lone phantom word).
        val blankSpeech = seg(48_000, 0.10f, "")
        assertEquals(1, TrailingSegmentGate.dropIndex(listOf(blankSpeech, phantom())))
    }

    @Test fun candidateAsTheTakesFirstSegmentIsKept() {
        // No segment before the candidate means no speech level to judge
        // it against, even if a blank segment follows it.
        val blankTail = seg(48_000, 0.10f, "")
        assertNull(TrailingSegmentGate.dropIndex(listOf(phantom(), blankTail)))
    }

    @Test fun midTakeFillerIsKept() {
        val segments = listOf(speech(), phantom(), speech("and then we left"))
        assertNull(TrailingSegmentGate.dropIndex(segments))
    }

    @Test fun blankSegmentAfterThePhantomDoesNotShieldIt() {
        val blankTail = seg(3_000, 0.01f, "")
        assertEquals(1, TrailingSegmentGate.dropIndex(listOf(speech(), phantom(), blankTail)))
    }

    @Test fun uniformlyQuietTakeIsKept() {
        // No segment stands out as speech, so there is no level to judge
        // the tail against — the relative gate must not fire.
        val quietSpeech = seg(48_000, 0.010f, "a quiet aside")
        val quietTail = seg(4_800, 0.009f, "oh")
        assertNull(TrailingSegmentGate.dropIndex(listOf(quietSpeech, quietTail)))
    }

    @Test fun everyFillerInTheClosedSetDrops() {
        for (word in listOf("oh", "okay", "ok", "uh", "um", "hmm", "ah", "eh")) {
            assertEquals(word, 1, TrailingSegmentGate.dropIndex(listOf(speech(), phantom(word))))
        }
    }

    @Test fun singleWordNormalization() {
        assertEquals("oh", TrailingSegmentGate.singleWord("Oh!"))
        assertEquals("okay", TrailingSegmentGate.singleWord("  okay, "))
        assertNull(TrailingSegmentGate.singleWord("thank you"))
        assertNull(TrailingSegmentGate.singleWord(""))
        assertNull(TrailingSegmentGate.singleWord("   "))
    }
}
