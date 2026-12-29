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
    fun samsungGithubWithoutExemptionFlagsAttentionChecklistAndDirectAction() {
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
        assertEquals("Pellin", ui.appName)
        assertTrue(ui.needsAttention)
        assertTrue(ui.showSamsungChecklist)
        assertEquals(PellinReliabilityUiState.Headline.BATTERY_OPTIMIZATION_WARNING, ui.headline)
        assertEquals(PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_ACTIVE, ui.detail)
        assertEquals(PellinReliabilityUiState.Action.ALLOW_UNRESTRICTED, ui.action)
    }

    @Test
    fun nonSamsungGithubWithoutExemptionRequestsDirectExemptionWithoutSamsungChecklist() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = false,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = true,
            ),
        )
        assertTrue(ui.needsAttention)
        assertFalse(ui.showSamsungChecklist)
        assertEquals(PellinReliabilityUiState.Headline.BATTERY_OPTIMIZATION_WARNING, ui.headline)
        assertEquals(PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_ACTIVE, ui.detail)
        assertEquals(PellinReliabilityUiState.Action.ALLOW_UNRESTRICTED, ui.action)
    }

    @Test
    fun playFlavorNonSamsungUsesSettingsActionWithoutDirectRequestClaim() {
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
        assertEquals(PellinReliabilityUiState.Action.OPEN_SETTINGS, ui.action)
    }

    @Test
    fun playFlavorSamsungKeepsChecklistAndUsesSettingsAction() {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = true,
                overlayGranted = true,
                bubbleEnabled = true,
                allowDirectBatteryRequest = false,
            ),
        )
        assertTrue(ui.needsAttention)
        assertTrue(ui.showSamsungChecklist)
        assertEquals(PellinReliabilityUiState.Action.OPEN_SETTINGS, ui.action)
    }

    @Test
    fun exemptedActiveFloatingMicReportsHealthyReadyAutoStart() {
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
        assertEquals(PellinReliabilityUiState.Headline.UNRESTRICTED_ACTIVE, ui.headline)
        assertEquals(PellinReliabilityUiState.Detail.READY_AUTO_START, ui.detail)
        assertEquals(PellinReliabilityUiState.Action.BATTERY_SETTINGS, ui.action)
    }

    @Test
    fun exemptedSamsungDeviceKeepsNeverSleepingChecklistWithoutWarning() {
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
        assertEquals(PellinReliabilityUiState.Headline.UNRESTRICTED_ACTIVE, ui.headline)
        assertEquals(PellinReliabilityUiState.Detail.READY_AUTO_START, ui.detail)
        assertEquals(PellinReliabilityUiState.Action.BATTERY_SETTINGS, ui.action)
    }

    @Test
    fun inactiveBubbleOrRevokedOverlayQualifiesAutoStartDetail() {
        val bubbleOffExempt = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = true,
                samsungOneUi = false,
                overlayGranted = true,
                bubbleEnabled = false,
                allowDirectBatteryRequest = true,
            ),
        )
        assertEquals(PellinReliabilityUiState.Detail.READY_WHEN_FLOATING_MIC_ON, bubbleOffExempt.detail)

        val overlayMissingExempt = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = true,
                samsungOneUi = true,
                overlayGranted = false,
                bubbleEnabled = true,
                allowDirectBatteryRequest = false,
            ),
        )
        assertEquals(PellinReliabilityUiState.Detail.READY_WHEN_FLOATING_MIC_ON, overlayMissingExempt.detail)
        assertTrue(overlayMissingExempt.showSamsungChecklist)

        val bubbleOffNotExempt = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = false,
                overlayGranted = true,
                bubbleEnabled = false,
                allowDirectBatteryRequest = true,
            ),
        )
        assertEquals(PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_INACTIVE, bubbleOffNotExempt.detail)

        val overlayMissingNotExempt = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = "Pellin",
                batteryExempt = false,
                samsungOneUi = false,
                overlayGranted = false,
                bubbleEnabled = true,
                allowDirectBatteryRequest = true,
            ),
        )
        assertEquals(PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_INACTIVE, overlayMissingNotExempt.detail)
    }

    @Test
    fun blankOrWhitespaceAppNameFallsBackToBrandName() {
        for (blank in listOf("", "   ")) {
            val ui = PellinReliabilityPresentation.describe(
                PellinReliabilitySnapshot(
                    appName = blank,
                    batteryExempt = true,
                    samsungOneUi = false,
                    overlayGranted = true,
                    bubbleEnabled = true,
                    allowDirectBatteryRequest = true,
                ),
            )
            assertEquals(Brand.NAME, ui.appName)
        }
    }

    @Test
    fun settingsIndexSurfacesBatteryAndRebootQueriesToTypingPage() {
        for (query in listOf("battery", "reboot", "background", "sleeping apps", "Keep running in background")) {
            val pages = SettingsIndex.search(query).map { it.page }
            assertTrue("Expected '$query' to reach SettingsTypingActivity, got $pages", SettingsTypingActivity::class.java in pages)
        }
    }
}
