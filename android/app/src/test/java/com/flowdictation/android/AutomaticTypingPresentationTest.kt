package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticTypingPresentationTest {

    private fun present(
        pref: Boolean,
        service: Boolean,
        overlay: Boolean = true,
        bubble: Boolean = true,
        connected: Boolean = true,
    ) = AutomaticTypingPresentation.present(
        AutomaticTypingPresentation.Input(pref, service, overlay, bubble, connected)
    )

    @Test fun forceStopStateSwitchShowsTheLiveTruthAndBannerAppears() {
        // F-04: preference on, service removed from Android's enabled
        // list by a force-stop. The switch must not read ON, and the
        // page must proactively explain + offer the re-enable path.
        val p = present(pref = true, service = false)
        assertFalse("switch must not claim on beside a dead service", p.switchChecked)
        assertEquals(AutomaticTypingPresentation.Status.SERVICE_NEEDED, p.status)
        assertTrue(p.showReenableBanner)
        assertTrue(p.showRestrictedHelp)
    }

    @Test fun healthyStateSwitchOnNoBanner() {
        val p = present(pref = true, service = true)
        assertTrue(p.switchChecked)
        assertEquals(AutomaticTypingPresentation.Status.READY, p.status)
        assertFalse(p.showReenableBanner)
        assertFalse(p.showRestrictedHelp)
    }

    @Test fun preferenceOffStaysOffWhateverTheServiceDoes() {
        for (service in listOf(false, true)) {
            val p = present(pref = false, service = service)
            assertFalse(p.switchChecked)
            assertEquals(AutomaticTypingPresentation.Status.OFF, p.status)
            assertFalse("no banner when the person never turned it on", p.showReenableBanner)
            assertFalse(p.showRestrictedHelp)
        }
    }

    @Test fun overlayMissingOutranksServiceStateForStatusButNotTheSwitch() {
        // Matches the page's long-standing status order: overlay is
        // asked for before the service state is reported.
        val p = present(pref = true, service = false, overlay = false)
        assertEquals(AutomaticTypingPresentation.Status.OVERLAY_NEEDED, p.status)
        assertTrue("the dead service is still banner-worthy", p.showReenableBanner)
        assertFalse(p.switchChecked)
        val q = present(pref = true, service = true, overlay = false)
        assertEquals(AutomaticTypingPresentation.Status.OVERLAY_NEEDED, q.status)
        assertTrue("service enabled in Android: the switch tells that truth", q.switchChecked)
        assertFalse(q.showReenableBanner)
    }

    @Test fun pausedAndConnectingKeepTheirStatuses() {
        val paused = present(pref = true, service = true, bubble = false)
        assertEquals(AutomaticTypingPresentation.Status.PAUSED, paused.status)
        assertTrue(paused.switchChecked)
        val connecting = present(pref = true, service = true, connected = false)
        assertEquals(AutomaticTypingPresentation.Status.CONNECTING, connecting.status)
        assertTrue(connecting.switchChecked)
    }
}
