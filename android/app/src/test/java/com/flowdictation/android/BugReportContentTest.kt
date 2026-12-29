package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BugReportContentTest {
    private val versionLine = "Pellin 2.3.9 (version code 19)"
    private val deviceLine = "Google Pixel 8 · Android 15 (API 35)"

    @Test fun reportsGoToTheDeveloperWithTheFixedSubject() {
        assertEquals("joelnmayer@gmail.com", BugReportContent.RECIPIENT)
        assertEquals("Pellin bug report", BugReportContent.SUBJECT)
    }

    @Test fun bodyLeadsWithThePersonsOwnWords() {
        val body = BugReportContent.body(
            "The bubble never appeared in my bank app.",
            versionLine, deviceLine, BugReportContent.Diagnostics.OFF)
        assertTrue(body.startsWith("The bubble never appeared in my bank app."))
    }

    @Test fun bodyCarriesTheVersionAndDeviceLines() {
        val body = BugReportContent.body(
            "Something broke.", versionLine, deviceLine, BugReportContent.Diagnostics.ATTACHED)
        assertTrue(body.contains(versionLine))
        assertTrue(body.contains(deviceLine))
    }

    @Test fun blankDescriptionGetsAPlaceholderNotAnEmptyBody() {
        val body = BugReportContent.body(
            "   ", versionLine, deviceLine, BugReportContent.Diagnostics.OFF)
        assertTrue(body.startsWith("(No description written.)"))
        assertTrue(body.contains(versionLine))
    }

    @Test fun attachedDiagnosticsAreNamedAndBoundedToBehaviour() {
        val body = BugReportContent.body(
            "Something broke.", versionLine, deviceLine, BugReportContent.Diagnostics.ATTACHED)
        assertTrue(body.contains("pellin-diagnostics.txt"))
        assertTrue(body.contains("never your dictation or audio"))
    }

    @Test fun diagnosticsOffSaysNothingWasRecorded() {
        val body = BugReportContent.body(
            "Something broke.", versionLine, deviceLine, BugReportContent.Diagnostics.OFF)
        assertTrue(body.contains("developer diagnostics are off"))
        assertFalse(body.contains("attached ("))
    }

    @Test fun includedInlineDiagnosticsSayIncludedBelowAndDoNotClaimAnAttachment() {
        val body = BugReportContent.body(
            "Something broke.", versionLine, deviceLine, BugReportContent.Diagnostics.INCLUDED_INLINE)
        assertTrue(body.contains("Diagnostics: included below"))
        assertTrue(body.contains("never your dictation or audio"))
        assertFalse(body.contains("Diagnostics: attached"))
        assertFalse(body.contains("pellin-diagnostics.txt"))
        assertFalse(body.contains("could not be attached"))
    }

    @Test fun unavailableDiagnosticsDoNotClaimAnAttachment() {
        val body = BugReportContent.body(
            "Something broke.", versionLine, deviceLine, BugReportContent.Diagnostics.UNAVAILABLE)
        assertTrue(body.contains("could not be attached"))
        assertFalse(body.contains("Diagnostics: attached"))
    }
}
