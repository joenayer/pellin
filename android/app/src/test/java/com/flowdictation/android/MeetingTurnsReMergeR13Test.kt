package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 (wave 2): dropping a sub-[MeetingTranscript.MIN_TURN_SEC] jitter
 * turn could leave the same speaker in two adjacent turns, so the
 * rendered document printed that speaker's label twice back to back
 * for one stretch of speech. Neighbours separated only by a dropped
 * turn are re-merged under the same gap rule.
 */
class MeetingTurnsReMergeR13Test {

    @Test fun droppedJitterTurnDoesNotSplitOneSpeaker() {
        val turns = MeetingTranscript.turns(
            listOf(
                DiarizedSegment(0f, 2f, 0),
                DiarizedSegment(2f, 2.2f, 1),
                DiarizedSegment(2.2f, 4f, 0),
            ),
        )
        assertEquals(listOf(SpeakerTurn(0, 0f, 4f)), turns)
    }

    @Test fun genuinelySeparateSameSpeakerTurnsStaySeparate() {
        // A real pause (well past MAX_GAP_SEC) still splits the turns.
        val turns = MeetingTranscript.turns(
            listOf(
                DiarizedSegment(0f, 2f, 0),
                DiarizedSegment(2f, 2.2f, 1),
                DiarizedSegment(9f, 11f, 0),
            ),
        )
        assertEquals(2, turns.count { it.speaker == 0 })
        assertTrue(turns.zipWithNext().none { (a, b) -> a.speaker == b.speaker && b.startSec - a.endSec <= MeetingTranscript.MAX_GAP_SEC })
    }

    @Test fun shortTurnsStillDropped() {
        val turns = MeetingTranscript.turns(listOf(DiarizedSegment(0f, 0.2f, 1)))
        assertTrue(turns.isEmpty())
    }
}
