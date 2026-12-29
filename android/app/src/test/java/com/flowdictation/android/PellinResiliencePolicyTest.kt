package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TDD unit tests for Pellin's Android 14-16 & Samsung One UI always-alive resilience layer
 * (ADR-005, Phase 2 Slice 5).
 */
class PellinResiliencePolicyTest {

    @Test
    fun bootAndUpdateTriggersStartSpecialUseFgsWhenReady() {
        val ready = PellinTriggerContext(
            bubbleEnabled = true,
            overlayGranted = true,
            userUnlocked = true,
            foregroundServiceRunning = false,
        )

        assertEquals(
            PellinLifecycleAction.START_SPECIAL_USE_FGS,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.BOOT_COMPLETED, ready),
        )
        assertEquals(
            PellinLifecycleAction.START_SPECIAL_USE_FGS,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.PACKAGE_REPLACED, ready),
        )
        assertEquals(
            PellinLifecycleAction.START_SPECIAL_USE_FGS,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.ACCESSIBILITY_CONNECTED, ready),
        )
        assertEquals(
            PellinLifecycleAction.SCHEDULE_WORK_MANAGER_REVIVAL,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.TASK_REMOVED, ready),
        )
        // Once user is already unlocked, BOOT_COMPLETED is canonical; LOCKED_BOOT_COMPLETED is NO_OP.
        assertEquals(
            PellinLifecycleAction.NO_OP,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED, ready),
        )
    }

    @Test
    fun lockedOrOptedOutOrMissingOverlayNeverStartsFgs() {
        val locked = PellinTriggerContext(
            bubbleEnabled = true,
            overlayGranted = true,
            userUnlocked = false,
            foregroundServiceRunning = false,
        )
        assertEquals(
            PellinLifecycleAction.WAIT_FOR_USER_UNLOCK,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED, locked),
        )
        assertEquals(
            PellinLifecycleAction.NO_OP,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.BOOT_COMPLETED, locked),
        )

        val optedOut = locked.copy(userUnlocked = true, bubbleEnabled = false)
        assertEquals(
            PellinLifecycleAction.NO_OP,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.BOOT_COMPLETED, optedOut),
        )

        val noOverlay = locked.copy(userUnlocked = true, overlayGranted = false)
        assertEquals(
            PellinLifecycleAction.NO_OP,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.PACKAGE_REPLACED, noOverlay),
        )

        val alreadyRunning = locked.copy(userUnlocked = true, foregroundServiceRunning = true)
        assertEquals(
            PellinLifecycleAction.NO_OP,
            PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.ACCESSIBILITY_CONNECTED, alreadyRunning),
        )
    }

    @Test
    fun userUnlockedHelperFailsClosedWhenUserManagerIsNull() {
        assertFalse(PellinResiliencePolicy.resolveUserUnlocked(userManagerPresent = false, isUserUnlocked = true))
        assertFalse(PellinResiliencePolicy.resolveUserUnlocked(userManagerPresent = true, isUserUnlocked = false))
        assertTrue(PellinResiliencePolicy.resolveUserUnlocked(userManagerPresent = true, isUserUnlocked = true))
    }

    @Test
    fun samsungOneUiDetectionAndFlavorPermissionGatingMatchPolicy() {
        assertTrue(PellinBatteryHealth.isSamsungOneUiManufacturer("samsung"))
        assertTrue(PellinBatteryHealth.isSamsungOneUiManufacturer("  SAMSUNG  "))
        assertFalse(PellinBatteryHealth.isSamsungOneUiManufacturer("Google"))

        assertTrue(PellinBatteryHealth.allowsDirectBatteryRequest("github"))
        assertFalse(PellinBatteryHealth.allowsDirectBatteryRequest("play"))
        assertFalse(PellinBatteryHealth.allowsDirectBatteryRequest(""))
    }

    @Test
    fun prefsAndServiceActionsMatchRealHostContracts() {
        assertEquals("flow_dictation", Prefs.PREFS_NAME_PUBLIC)
        assertEquals("bubble_enabled", Prefs.KEY_BUBBLE_PUBLIC)
        assertEquals(
            "com.flowdictation.android.AUTO_START_IDLE",
            DictationService.ACTION_AUTO_START_IDLE,
        )
    }
}
