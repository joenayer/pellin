package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevDiagnosticsConsentPolicyTest {
    @Test fun turningOnWithoutConsentNeedsThePrompt() {
        assertTrue(DevDiagnosticsConsentPolicy.needsPrompt(turningOn = true, consentGiven = false))
    }

    @Test fun turningOnWithConsentAlreadyGivenDoesNotPromptAgain() {
        assertFalse(DevDiagnosticsConsentPolicy.needsPrompt(turningOn = true, consentGiven = true))
    }

    @Test fun turningOffNeverPrompts() {
        assertFalse(DevDiagnosticsConsentPolicy.needsPrompt(turningOn = false, consentGiven = false))
        assertFalse(DevDiagnosticsConsentPolicy.needsPrompt(turningOn = false, consentGiven = true))
    }
}
