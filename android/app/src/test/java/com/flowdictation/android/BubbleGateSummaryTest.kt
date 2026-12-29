package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Advanced page's plain-language bubble verdict: the headline and
 * the one deciding reason, picked by priority rather than trace order.
 */
class BubbleGateSummaryTest {
    private fun trace(
        pkg: String?,
        eligible: Boolean,
        vararg checks: Pair<String, Boolean>,
    ) = BubbleGateTrace(0L, pkg, checks.toList(), eligible)

    @Test fun eligibleTraceReadsAsShown() {
        val v = BubbleGateSummary.summarize(
            trace("com.whatsapp", true, "focused input found" to true), "WhatsApp")
        assertEquals("Bubble shown in WhatsApp", v.headline)
        assertTrue(v.detail!!.contains("Every check passed"))
    }

    @Test fun numberFieldBeatsThePolicyTail() {
        // The real WhatsApp phone-entry shape: the number-field check is
        // the story even though "bubble shown by policy" also failed.
        val v = BubbleGateSummary.summarize(
            trace("com.whatsapp", false,
                "focused input found" to true,
                "not an app you excluded" to true,
                "not a number field (number fields stay off)" to false,
                "bubble shown by policy" to false), "WhatsApp")
        assertEquals("Bubble hidden in WhatsApp", v.headline)
        assertTrue(v.detail!!.contains("number field"))
        assertTrue(v.detail!!.contains("Categories"))
    }

    @Test fun exclusionBeatsFieldChecks() {
        val v = BubbleGateSummary.summarize(
            trace("com.bank", false,
                "not an app you excluded" to false,
                "focused" to false,
                "bubble shown by policy" to false), null)
        assertEquals("Bubble hidden in com.bank", v.headline)
        assertTrue(v.detail!!.contains("You set this app"))
    }

    @Test fun categoryReasonNamesTheCategory() {
        val v = BubbleGateSummary.summarize(
            trace("com.shop", false,
                "not in a category you turned off (Shopping)" to false), null)
        assertTrue(v.detail!!.contains("(Shopping)"))
    }

    @Test fun noFieldAnywhereIsStructural() {
        val v = BubbleGateSummary.summarize(
            trace("com.whatsapp", false,
                "focused input found" to false,
                "unfocused tree candidate" to false,
                "bubble shown by policy" to false), "WhatsApp")
        assertTrue(v.detail!!.contains("No text field was found"))
    }

    @Test fun unreadyFieldNamesTheTypingReadinessCheck() {
        // The composer-shaped failure: a field exists and is focused,
        // but it is not ready to accept typed text.
        val v = BubbleGateSummary.summarize(
            trace("com.whatsapp", false,
                "focused input found" to true,
                "supports text actions" to false,
                "unfocused tree candidate" to false,
                "bubble shown by policy" to false), "WhatsApp")
        assertTrue(v.detail!!.contains("not ready to accept typed text"))
    }

    @Test fun passwordFieldIsByDesign() {
        val v = BubbleGateSummary.summarize(
            trace("com.bank", false, "not a password field" to false), null)
        assertTrue(v.detail!!.contains("by design"))
    }

    @Test fun featureOffChecksWinFirst() {
        val v = BubbleGateSummary.summarize(
            trace(null, false,
                "automatic typing on" to false,
                "bubble on" to true), null)
        assertEquals("Bubble hidden", v.headline)
        assertTrue(v.detail!!.contains("Automatic typing is off"))
    }

    @Test fun latestPicksTheNewestTrace() {
        val traces = listOf(
            trace("com.a", true, "focused" to true),
            trace("com.b", false, "focused input found" to false,
                "unfocused tree candidate" to false),
        )
        val v = BubbleGateSummary.latest(traces, null)
        assertEquals("Bubble hidden in com.b", v!!.headline)
        assertNull(BubbleGateSummary.latest(emptyList(), null))
    }

    @Test fun unknownFailureNamesTheCheckVerbatim() {
        val v = BubbleGateSummary.summarize(
            trace("com.x", false, "some future check" to false), null)
        assertTrue(v.detail!!.contains("some future check"))
    }
}
