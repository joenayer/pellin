package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D6 (Round 15, Stream D): dead-service truth at the bubble, reusing
 * AutomaticTypingPresentation's verdict — the bubble and the settings
 * page must never disagree about the service state.
 */
class BubbleFailurePresentationR15Test {

    private fun typing(
        pref: Boolean = true,
        service: Boolean = true,
        overlay: Boolean = true,
        bubble: Boolean = true,
        connected: Boolean = true,
    ) = AutomaticTypingPresentation.present(
        AutomaticTypingPresentation.Input(pref, service, overlay, bubble, connected),
    )

    @Test fun deadServiceSurfacesTheTruthAndTheReenableAction() {
        // The F-04 shape: preference on, service gone (force-stop).
        val p = BubbleFailurePresentation.forCaptureFailure(
            typing(service = false), captureStarted = false,
        )
        assertTrue(p.showChip)
        assertEquals(BubbleFailurePresentation.SERVICE_GONE_MESSAGE, p.message)
        assertEquals("Turn it back on", p.actionLabel)
        // The message must not claim the user turned anything off:
        // the stored preference is still on and the surface says so.
        assertTrue(p.message.orEmpty().contains("still set to use it"))
    }

    @Test fun overlayGoneAndConnectingGetTheirOwnSurfaces() {
        val overlay = BubbleFailurePresentation.forCaptureFailure(
            typing(overlay = false), captureStarted = false,
        )
        assertTrue(overlay.showChip)
        assertEquals(BubbleFailurePresentation.OVERLAY_GONE_MESSAGE, overlay.message)
        assertEquals("Allow display", overlay.actionLabel)

        val connecting = BubbleFailurePresentation.forCaptureFailure(
            typing(connected = false), captureStarted = false,
        )
        assertTrue(connecting.showChip)
        assertEquals(BubbleFailurePresentation.CONNECTING_MESSAGE, connecting.message)
        assertNull(connecting.actionLabel)
    }

    @Test fun chosenStatesAndHealthyStatesStaySilent() {
        // User turned automatic typing off, or paused the bubble: no nag.
        assertFalse(
            BubbleFailurePresentation.forCaptureFailure(
                typing(pref = false), captureStarted = false,
            ).showChip,
        )
        assertFalse(
            BubbleFailurePresentation.forCaptureFailure(
                typing(bubble = false), captureStarted = false,
            ).showChip,
        )
        // Service side healthy: a capture failure here is not this
        // surface's story (D5's taxonomy owns it).
        assertFalse(
            BubbleFailurePresentation.forCaptureFailure(
                typing(), captureStarted = false,
            ).showChip,
        )
        // A start that succeeded has nothing to surface, whatever the state.
        assertFalse(
            BubbleFailurePresentation.forCaptureFailure(
                typing(service = false), captureStarted = true,
            ).showChip,
        )
    }

    @Test fun bubbleVerdictAlwaysMatchesTheSettingsPageVerdict() {
        // One presentation object, two surfaces: for every input
        // combination, the bubble chips exactly when the shared
        // presentation reports a service-side gap (SERVICE_NEEDED /
        // OVERLAY_NEEDED / CONNECTING).
        for (pref in listOf(false, true)) for (service in listOf(false, true))
        for (overlay in listOf(false, true)) for (bubble in listOf(false, true))
        for (connected in listOf(false, true)) {
            val shared = typing(pref, service, overlay, bubble, connected)
            val surface = BubbleFailurePresentation.forCaptureFailure(shared, captureStarted = false)
            val gap = shared.status in listOf(
                AutomaticTypingPresentation.Status.SERVICE_NEEDED,
                AutomaticTypingPresentation.Status.OVERLAY_NEEDED,
                AutomaticTypingPresentation.Status.CONNECTING,
            )
            assertEquals(
                "pref=$pref service=$service overlay=$overlay bubble=$bubble connected=$connected",
                gap, surface.showChip,
            )
        }
    }
}
