package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingTranscriptTest {

    private fun seg(start: Float, end: Float, speaker: Int) = DiarizedSegment(start, end, speaker)

    @Test fun turnsMergeSameSpeakerAcrossShortGapsOnly() {
        val turns = MeetingTranscript.turns(
            listOf(
                seg(0f, 4f, 0),
                seg(4.8f, 8f, 0), // 0.8 s gap: same turn
                seg(11f, 14f, 0), // 3 s gap: new turn
                seg(14.2f, 18f, 1),
            ),
        )
        assertEquals(
            listOf(
                SpeakerTurn(0, 0f, 8f),
                SpeakerTurn(0, 11f, 14f),
                SpeakerTurn(1, 14.2f, 18f),
            ),
            turns,
        )
    }

    @Test fun turnsSortInputAndDropJitterAndEmptySegments() {
        val turns = MeetingTranscript.turns(
            listOf(
                seg(10f, 12f, 1),
                seg(0f, 5f, 0),
                seg(7f, 7.2f, 1), // isolated 0.2 s blip: below MIN_TURN_SEC, dropped
                seg(20f, 20f, 0), // empty segment, dropped
            ),
        )
        assertEquals(listOf(SpeakerTurn(0, 0f, 5f), SpeakerTurn(1, 10f, 12f)), turns)
        assertEquals(emptyList<SpeakerTurn>(), MeetingTranscript.turns(emptyList()))
    }

    @Test fun adjacentBlipOfTheSameSpeakerMergesIntoTheirTurn() {
        // A 0.2 s fragment of the SAME speaker inside their own pause is
        // part of the turn, not jitter: merging happens before the
        // minimum-length filter, which only removes standalone turns.
        val turns = MeetingTranscript.turns(listOf(seg(0f, 5f, 0), seg(6f, 6.2f, 0)))
        assertEquals(listOf(SpeakerTurn(0, 0f, 6.2f)), turns)
    }

    @Test fun overlappingSameSpeakerSegmentsExtendTheTurn() {
        val turns = MeetingTranscript.turns(listOf(seg(0f, 6f, 0), seg(5f, 9f, 0)))
        assertEquals(listOf(SpeakerTurn(0, 0f, 9f)), turns)
    }

    @Test fun renderLabelsTurnsAndSkipsBlankTranscripts() {
        val turns = listOf(
            SpeakerTurn(0, 0f, 5f),
            SpeakerTurn(1, 5f, 9f),
            SpeakerTurn(0, 9f, 12f),
        )
        val rendered = MeetingTranscript.render(
            turns,
            listOf("Welcome everyone.", "   ", "Let us start."),
            emptyMap(),
        )
        assertEquals("Speaker 1: Welcome everyone.\n\nSpeaker 1: Let us start.", rendered)
    }

    @Test fun keptTurnsDropsBlankTranscriptsAndSpeakersWhoOnlyHaveThem() {
        // B3-04: the summary counts come from the kept turns, so a blank
        // turn — and a speaker whose only turn is blank — must not count.
        val turns = listOf(
            SpeakerTurn(0, 0f, 5f),
            SpeakerTurn(1, 5f, 9f),
            SpeakerTurn(0, 9f, 12f),
        )
        val kept = MeetingTranscript.keptTurns(turns, listOf("Welcome everyone.", "   ", "Let us start."))
        assertEquals(listOf(turns[0], turns[2]), kept.map { it.first })
        assertEquals(1, kept.map { it.first.speaker }.distinct().size)
        assertEquals(2, kept.size)
    }

    @Test fun keptTurnsKeepsEveryTurnWhenNothingIsBlank() {
        val turns = listOf(
            SpeakerTurn(0, 0f, 5f),
            SpeakerTurn(1, 5f, 9f),
            SpeakerTurn(0, 9f, 12f),
        )
        val kept = MeetingTranscript.keptTurns(turns, listOf("One.", "Two.", "Three."))
        assertEquals(turns, kept.map { it.first })
        assertEquals(2, kept.map { it.first.speaker }.distinct().size)
        assertEquals(3, kept.size)
    }

    @Test fun keptTurnsRejectsMismatchedTexts() {
        val failure = runCatching {
            MeetingTranscript.keptTurns(listOf(SpeakerTurn(0, 0f, 1f)), emptyList())
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun renderUsesEnrolledNamesAndOneBasedSpeakerNumbers() {
        val turns = listOf(SpeakerTurn(0, 0f, 5f), SpeakerTurn(2, 5f, 9f))
        val rendered = MeetingTranscript.render(
            turns, listOf("Hi.", "Hello."), mapOf(0 to "Me"),
        )
        assertEquals("Me: Hi.\n\nSpeaker 3: Hello.", rendered)
    }

    @Test fun renderRejectsMismatchedTexts() {
        val failure = runCatching {
            MeetingTranscript.render(listOf(SpeakerTurn(0, 0f, 1f)), emptyList(), emptyMap())
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun namerMatchesOnlySameModelProfilesAboveTheGateFloor() {
        val profile = VoiceProfile(
            embedding = floatArrayOf(1f, 0f, 0f),
            verifierId = MeetingDiarizer.VERIFIER_ID,
            sampleRate = 16000,
            createdAtMs = 0,
        )
        val centroids = mapOf(
            0 to floatArrayOf(0.98f, 0.02f, 0f), // clearly the enrolled voice
            1 to floatArrayOf(0f, 1f, 0f), // clearly someone else
        )
        val names = MeetingSpeakerNamer.nameSpeakers(
            centroids, listOf("Me" to profile), MeetingDiarizer.VERIFIER_ID,
        )
        assertEquals(mapOf(0 to "Me"), names)
    }

    @Test fun namerIgnoresForeignModelProfilesAndDimensionMismatches() {
        val foreign = VoiceProfile(
            embedding = floatArrayOf(1f, 0f), verifierId = "some-other-model",
            sampleRate = 16000, createdAtMs = 0,
        )
        val names = MeetingSpeakerNamer.nameSpeakers(
            mapOf(0 to floatArrayOf(1f, 0f)), listOf("Me" to foreign), MeetingDiarizer.VERIFIER_ID,
        )
        assertEquals(emptyMap<Int, String>(), names)

        val wrongDim = VoiceProfile(
            embedding = floatArrayOf(1f, 0f, 0f, 0f), verifierId = MeetingDiarizer.VERIFIER_ID,
            sampleRate = 16000, createdAtMs = 0,
        )
        val names2 = MeetingSpeakerNamer.nameSpeakers(
            mapOf(0 to floatArrayOf(1f, 0f)), listOf("Me" to wrongDim), MeetingDiarizer.VERIFIER_ID,
        )
        assertEquals(emptyMap<Int, String>(), names2)
    }

    @Test fun namerGivesAProfileToItsStrongestClusterOnly() {
        val profile = VoiceProfile(
            embedding = floatArrayOf(1f, 0f), verifierId = MeetingDiarizer.VERIFIER_ID,
            sampleRate = 16000, createdAtMs = 0,
        )
        val centroids = mapOf(
            0 to floatArrayOf(0.8f, 0.6f), // cosine 0.8
            1 to floatArrayOf(0.95f, 0.312f), // cosine ~0.95: stronger claim
        )
        val names = MeetingSpeakerNamer.nameSpeakers(
            centroids, listOf("Me" to profile), MeetingDiarizer.VERIFIER_ID,
        )
        assertEquals(mapOf(1 to "Me"), names)
    }

    @Test fun diarizerSliceClampsToTheSampleArray() {
        val samples = FloatArray(16000) { it.toFloat() }
        assertEquals(8000, MeetingDiarizer.slice(samples, 0.5f, 1.0f, 16000).size)
        assertEquals(16000, MeetingDiarizer.slice(samples, -1f, 5f, 16000).size)
        assertEquals(0, MeetingDiarizer.slice(samples, 2f, 3f, 16000).size)
        val middle = MeetingDiarizer.slice(samples, 0.25f, 0.5f, 16000)
        assertEquals(4000f, middle.first(), 0f)
    }
}
