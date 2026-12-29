package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R2-BUG-05 (= M2-04): five of the eleven advertised spoken commands did
 * nothing in the legacy pipeline (Formatting off). They must behave like
 * the engine pipeline's commands, with the same boundary and
 * ordinary-use guards.
 */
class SpokenCommandsParityR2Test {

    @Test fun fullStopFiresAtEndOfSentence() {
        assertEquals(
            "end of sentence.",
            TranscriptProcessing.process("end of sentence full stop", emptyList(), commands = true, cleanup = false),
        )
    }

    @Test fun exclamationMarkFiresAtEndOfSentence() {
        assertEquals("watch out!", SpokenCommands.apply("watch out exclamation mark"))
    }

    @Test fun semicolonReplacesPauseComma() {
        assertEquals("first part; second part", SpokenCommands.apply("first part, semicolon second part"))
    }

    @Test fun colonReplacesPauseComma() {
        assertEquals("bring these: apples and pears", SpokenCommands.apply("bring these, colon apples and pears"))
    }

    @Test fun ellipsisReplacesPauseComma() {
        assertEquals("well... I am not sure", SpokenCommands.apply("well, ellipsis I am not sure"))
    }

    @Test fun bothPipelinesExposeTheSameCommandSet() {
        assertEquals(FormattingEngine.commandNameSet, SpokenCommands.commandNames)
    }

    @Test fun ordinaryUseOfNewCommandsStaysLiteral() {
        assertEquals("The ellipsis is broken.", SpokenCommands.apply("The ellipsis is broken."))
        assertEquals("A full stop is a punctuation mark.", SpokenCommands.apply("A full stop is a punctuation mark."))
        assertEquals("The colon is part of the sentence.", SpokenCommands.apply("The colon is part of the sentence."))
    }
}
