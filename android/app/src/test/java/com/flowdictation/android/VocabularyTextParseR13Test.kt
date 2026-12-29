package com.flowdictation.android

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R13 regression: [VocabularyText.parse] error messages named the
 * entry's position among non-blank lines, not its line in the file, so
 * a bad line after a blank line was reported one (or more) lines early
 * and the person fixed the wrong line.
 */
class VocabularyTextParseR13Test {
    @Test fun invalidBoostReportsTheFileLineNumberPastBlankLines() {
        val text = "good | | 1.5\n\nbad | | nope\n"
        try {
            VocabularyText.parse(text)
            fail("Expected an invalid-boost error")
        } catch (e: IllegalArgumentException) {
            assertTrue("message was: ${e.message}", e.message!!.contains("Line 3"))
        }
    }

    @Test fun unknownOptionReportsTheFileLineNumberPastBlankLines() {
        val text = "\n\nterm | | 1.5 | bogus:on\n"
        try {
            VocabularyText.parse(text)
            fail("Expected an unknown-option error")
        } catch (e: IllegalArgumentException) {
            assertTrue("message was: ${e.message}", e.message!!.contains("Line 3"))
        }
    }
}
