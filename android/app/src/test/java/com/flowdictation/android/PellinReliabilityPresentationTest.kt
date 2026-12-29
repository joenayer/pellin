package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TDD unit tests for Phase 2 Slice 6: Always-Alive Reliability & Samsung One UI
 * Battery Health UX (`PellinReliabilityPresentation` + `SettingsIndex` discoverability).
 */
class PellinReliabilityPresentationTest {

    @Test
    fun samsungPhoneWithoutExemptionFlagsAttentionAndChecklist() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = true,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = true,
            ),
        )
        assertTrue(ui.needsAttention)
        assertTrue(ui.showSamsungChecklist)
        assertTrue(ui.statusHeadline.contains("Battery", ignoreCase = true))
        assertTrue(ui.statusDetail.contains("Never auto sleeping apps", ignoreCase = true))
        assertEquals("Allow unrestricted battery", ui.actionLabel)
    }

    @Test
    fun playFlavorUsesSettingsActionCopyWithoutDirectRequestClaim() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = false,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = false,
            ),
        )
        assertTrue(ui.needsAttention)
        assertFalse(ui.showSamsungChecklist)
        assertEquals("Open battery settings", ui.actionLabel)
    }

    @Test
    fun exemptedNonSamsungDeviceReportsHealthyReadyState() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = true,
                samsungOneUi = false,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = true,
            ),
        )
        assertFalse(ui.needsAttention)
        assertFalse(ui.showSamsungChecklist)
        assertTrue(ui.statusHeadline.contains("Unrestricted", ignoreCase = true))
        assertTrue(ui.statusDetail.contains("reboot", ignoreCase = true))
        assertEquals("Battery settings", ui.actionLabel)
    }

    @Test
    fun exemptedSamsungDeviceKeepsNeverSleepingReminderWithoutWarning() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = true,
                samsungOneUi = true,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = true,
            ),
        )
        assertFalse(ui.needsAttention)
        assertTrue(ui.showSamsungChecklist)
        assertTrue(ui.statusDetail.contains("Never auto sleeping apps", ignoreCase = true))
    }

    @Test
    fun settingsIndexSurfacesBatteryAndRebootQueriesToTypingPage() {
        for (query in listOf("battery", "reboot", "background", "sleeping apps", "Keep running in background")) {
            val pages = SettingsIndex.search(query).map { it.page }
            assertTrue("Expected '$query' to reach SettingsTypingActivity, got $pages", SettingsTypingActivity::class.java in pages)
        }
    }
}
