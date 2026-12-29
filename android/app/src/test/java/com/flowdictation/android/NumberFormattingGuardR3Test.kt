package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3 guard pins for the formatter audit
 * (improvements-r3/mobile/audit-formatter-delivery.md, Q1/Q2).
 *
 * The desktop defects D5 ("four forty five" misread as a decimal or as
 * money) and D6 (currency rewrite eating the space before the amount) were
 * REFUTED on Android: the Android engine already prefers the time reading
 * and never owned the preceding space. These tests pin that current,
 * correct behaviour so neither defect can silently arrive later. Expected
 * values were verified against the current code path (cued-time stage runs
 * before currencies and claims its span; the currency pattern's match
 * starts at the amount phrase, not at the space before it).
 */
class NumberFormattingGuardR3Test {

    private fun formatted(text: String) = NumberFormatter.format(text, emptyList())

    // -- Q1 / D5: a cued spoken time is a time, never a decimal, never money --

    @Test fun d5SpokenTimeAfterCueIsATimeNotADecimalOrMoney() {
        assertEquals("Schedule the call for 4:45",
            formatted("Schedule the call for four forty five"))
        assertEquals("add a reminder for 4:45",
            formatted("add a reminder for four forty five"))
    }

    @Test fun d5SpokenTimeNeverRendersAsDecimalOrCurrency() {
        listOf(
            "Schedule the call for four forty five",
            "schedule the call for four forty five",
            "add a reminder for four forty five",
        ).forEach { spoken ->
            val result = formatted(spoken)
            assertTrue("'$spoken' must format as the time 4:45, was '$result'",
                result.contains("4:45"))
            assertFalse("'$spoken' must never become the decimal 4.45, was '$result'",
                result.contains("4.45"))
            assertFalse("'$spoken' spoke no currency word, so no symbol may appear, was '$result'",
                result.contains("$"))
        }
    }

    @Test fun d5UncuedTimePhraseIsLeftAsWordsNeverADecimal() {
        // Without a cue (at/by/for) there is no time reading either — the
        // phrase stays as words. What it must never become is "4.45".
        assertEquals("four forty five", formatted("four forty five"))
    }

    @Test fun currencySymbolAppearsOnlyWhenACurrencyWordWasSpoken() {
        // No currency word spoken anywhere above; with one spoken, the
        // symbol is exactly the one that word names.
        assertEquals("I paid $20", formatted("I paid twenty dollars"))
        assertFalse(formatted("add a reminder for four forty five").contains("$"))
        assertFalse(formatted("Schedule the call for four forty five").contains("$"))
    }

    // -- Q2 / D6: the currency rewrite keeps the space before the amount -----

    @Test fun d6CurrencyRewriteKeepsTheSpaceBeforeTheAmount() {
        assertEquals("came to $41.97",
            formatted("came to forty one dollars and ninety seven cents"))
        assertEquals("was $41.97",
            formatted("was forty one dollars and ninety seven cents"))
    }
}
