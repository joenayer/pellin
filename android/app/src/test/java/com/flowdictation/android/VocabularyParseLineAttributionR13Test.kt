package com.flowdictation.android

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R13 regression: [VocabularyText.parse] attributed its syntax errors
 * (invalid boost, unknown option) to the file line, but phrase-shape and
 * boost-range errors only surface inside normalize — which validate()
 * runs over the whole list after parsing — so they reached the user
 * with no line number at all. Every per-line failure must name its line.
 */
class VocabularyParseLineAttributionR13Test {

    private fun parseError(text: String): String {
        try {
            VocabularyText.parse(text)
            fail("parse accepted: $text")
        } catch (e: IllegalArgumentException) {
            return e.message ?: ""
        }
        error("unreachable")
    }

    @Test fun emptyAliasFromTrailingCommaNamesItsLine() {
        val message = parseError("good term\nother term | alias,\n")
        assertTrue("message was: $message", message.contains("Line 2"))
    }

    @Test fun outOfRangeBoostNamesItsLine() {
        val message = parseError("\nfine | | 9.0\n")
        assertTrue("message was: $message", message.contains("Line 2"))
        assertTrue("message was: $message", message.contains("Boost"))
    }

    @Test fun blankTermNamesItsLine() {
        val message = parseError("fine\n | alias\n")
        assertTrue("message was: $message", message.contains("Line 2"))
    }

    @Test fun validFileStillParsesUnchanged() {
        val entries = VocabularyText.parse("Acme | akmee | 2.0\nBeta\n")
        assertTrue(entries.size == 2)
        assertTrue(entries[0].term == "Acme" && entries[0].boost == 2.0)
    }
}
