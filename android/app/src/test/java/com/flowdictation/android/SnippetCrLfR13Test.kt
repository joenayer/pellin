package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * R13 (wave 2): a snippet expansion pasted from a Windows-style source
 * carries CRLF line endings; the expansion validator refused it whole
 * because '\r' is an ISO control character, even though '\n' — the
 * other half of the same line ending — is explicitly allowed.
 */
class SnippetCrLfR13Test {

    @Test fun crlfExpansionIsAcceptedVerbatim() {
        val value = "line one\r\nline two"
        assertEquals(value, SnippetText.expansion(value))
    }

    @Test fun lfOnlyExpansionStillAccepted() {
        val value = "line one\nline two"
        assertEquals(value, SnippetText.expansion(value))
    }

    @Test fun otherControlCharactersStillRefused() {
        try {
            SnippetText.expansion("has a bell\u0007in it")
            fail("a control character other than CR/LF must stay refused")
        } catch (expected: IllegalArgumentException) {
            // refused, as before
        }
    }

    @Test fun normalizeKeepsCrLfExpansion() {
        val entry = SnippetText.normalize(SnippetEntry("my address", "1 Main St\r\nBrooklyn"))
        assertEquals("1 Main St\r\nBrooklyn", entry.expansion)
    }
}
