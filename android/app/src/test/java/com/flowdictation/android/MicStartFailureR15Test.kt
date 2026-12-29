package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * D5 (+D8 naming) (Round 15, Stream D): the mic-start failure
 * taxonomy. "Try again" must survive only where it is true advice.
 */
class MicStartFailureR15Test {

    @Test fun permissionGoneIsNamedWhateverStepTripped() {
        for (site in MicStartFailure.Site.values()) {
            val d = MicStartFailure.classify(site, null, permissionGranted = false, startedFromBackground = false)
            assertEquals("$site", MicStartFailure.Cause.PERMISSION_GONE, d.cause)
            assertEquals(MicStartFailure.RecoveryAction.OPEN_APP_SETTINGS, d.recoveryAction)
            assertEquals(MicStartFailure.PERMISSION_MESSAGE, d.message)
        }
        // Even on a background start, a gone permission outranks the
        // background refusal: restoring the permission is the fix.
        val d = MicStartFailure.classify(
            MicStartFailure.Site.SERVICE_TYPE, null,
            permissionGranted = false, startedFromBackground = true,
        )
        assertEquals(MicStartFailure.Cause.PERMISSION_GONE, d.cause)
    }

    @Test fun backgroundServiceTypeRefusalIsNamedWithTheOpenOnceRecovery() {
        // The 2.3.23 shape (silence-dx C1): foreground(mic=true) throws
        // on a background start while the permission is granted.
        val d = MicStartFailure.classify(
            MicStartFailure.Site.SERVICE_TYPE, null,
            permissionGranted = true, startedFromBackground = true,
        )
        assertEquals(MicStartFailure.Cause.BACKGROUND_START_REFUSED, d.cause)
        assertEquals(MicStartFailure.RecoveryAction.OPEN_APP_ONCE, d.recoveryAction)
        assertEquals(MicStartFailure.BACKGROUND_MESSAGE, d.message)
    }

    @Test fun captureBusyTextClassifiesAsMicBusy() {
        val d = MicStartFailure.classify(
            MicStartFailure.Site.CAPTURE,
            "The microphone is busy. Close other apps using it, then try again.",
            permissionGranted = true, startedFromBackground = true,
        )
        assertEquals(MicStartFailure.Cause.MIC_BUSY, d.cause)
        assertEquals(MicStartFailure.RecoveryAction.CLOSE_OTHER_APP, d.recoveryAction)
        assertEquals(MicStartFailure.BUSY_MESSAGE, d.message)
    }

    @Test fun unsupportedFormatKeepsItsOwnMessage() {
        val d = MicStartFailure.classify(
            MicStartFailure.Site.CAPTURE,
            "Microphone does not support 16 kHz mono PCM16.",
            permissionGranted = true, startedFromBackground = false,
        )
        assertEquals(MicStartFailure.Cause.UNSUPPORTED_FORMAT, d.cause)
        assertEquals(MicStartFailure.UNSUPPORTED_MESSAGE, d.message)
    }

    @Test fun unknownFailuresKeepTheLegacyGenericMessage() {
        // Foreground start, permission granted, no readable cause: the
        // taxonomy invents nothing.
        val fg = MicStartFailure.classify(
            MicStartFailure.Site.SERVICE_TYPE, null,
            permissionGranted = true, startedFromBackground = false,
        )
        assertEquals(MicStartFailure.Cause.UNKNOWN, fg.cause)
        assertEquals("Could not start the microphone. Try again.", fg.message)
        assertEquals(MicStartFailure.RecoveryAction.TRY_AGAIN, fg.recoveryAction)
        // A capture failure whose text names no known cause likewise.
        val cap = MicStartFailure.classify(
            MicStartFailure.Site.CAPTURE, MicStartFailure.GENERIC_MESSAGE,
            permissionGranted = true, startedFromBackground = false,
        )
        assertEquals(MicStartFailure.Cause.UNKNOWN, cap.cause)
        // A background CAPTURE failure (service type already set) is
        // not the background-start refusal: that verdict belongs to
        // the service-type step alone.
        val bgCap = MicStartFailure.classify(
            MicStartFailure.Site.CAPTURE, null,
            permissionGranted = true, startedFromBackground = true,
        )
        assertEquals(MicStartFailure.Cause.UNKNOWN, bgCap.cause)
    }

    @Test fun d8RevokedMidSessionIsNamedAsPermission() {
        val d = MicStartFailure.permissionRevokedDiagnosis(
            grantedAtSessionStart = true, grantedNow = false,
        )
        assertEquals(MicStartFailure.Cause.PERMISSION_GONE, d?.cause)
        assertEquals(MicStartFailure.PERMISSION_MESSAGE, d?.message)
        // No change, no diagnosis.
        assertNull(MicStartFailure.permissionRevokedDiagnosis(true, true))
        assertNull(MicStartFailure.permissionRevokedDiagnosis(false, false))
        assertNull(MicStartFailure.permissionRevokedDiagnosis(false, true))
    }
}
