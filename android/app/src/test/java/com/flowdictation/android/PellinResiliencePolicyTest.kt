package com.flowdictation.android

import android.provider.Settings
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
    fun fullMatrixRespectsOptOutMissingOverlayLockedAndAlreadyRunning() {
        val allTriggers = PellinLifecycleTrigger.values().toList()

        // Opted out: every trigger is strictly NO_OP.
        val optedOut = PellinTriggerContext(
            bubbleEnabled = false,
            overlayGranted = true,
            userUnlocked = true,
            foregroundServiceRunning = false,
        )
        for (trigger in allTriggers) {
            assertEquals("optedOut $trigger", PellinLifecycleAction.NO_OP, PellinResiliencePolicy.evaluateTrigger(trigger, optedOut))
        }

        // Missing overlay permission: every trigger is strictly NO_OP.
        val noOverlay = optedOut.copy(bubbleEnabled = true, overlayGranted = false)
        for (trigger in allTriggers) {
            assertEquals("noOverlay $trigger", PellinLifecycleAction.NO_OP, PellinResiliencePolicy.evaluateTrigger(trigger, noOverlay))
        }

        // Locked user: only LOCKED_BOOT_COMPLETED waits for unlock; all others NO_OP.
        val locked = optedOut.copy(bubbleEnabled = true, userUnlocked = false)
        for (trigger in allTriggers) {
            val expected = if (trigger == PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED) {
                PellinLifecycleAction.WAIT_FOR_USER_UNLOCK
            } else {
                PellinLifecycleAction.NO_OP
            }
            assertEquals("locked $trigger", expected, PellinResiliencePolicy.evaluateTrigger(trigger, locked))
        }

        // Service already running: every trigger (including TASK_REMOVED & PACKAGE_REPLACED) is NO_OP
        // so Recents swipes never burn WorkManager quota while START_STICKY is active.
        val alreadyRunning = optedOut.copy(bubbleEnabled = true, foregroundServiceRunning = true)
        for (trigger in allTriggers) {
            assertEquals(
                "alreadyRunning $trigger",
                PellinLifecycleAction.NO_OP,
                PellinResiliencePolicy.evaluateTrigger(trigger, alreadyRunning),
            )
        }
    }

    @Test
    fun revivalWorkerRetryCapPreventsUnboundedLoop() {
        assertTrue(PellinResiliencePolicy.shouldRetryRevival(0))
        assertTrue(PellinResiliencePolicy.shouldRetryRevival(1))
        assertTrue(PellinResiliencePolicy.shouldRetryRevival(2))
        assertFalse(PellinResiliencePolicy.shouldRetryRevival(3))
        assertFalse(PellinResiliencePolicy.shouldRetryRevival(10))
        assertFalse(PellinResiliencePolicy.shouldRetryRevival(-1))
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

        assertEquals(
            listOf(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            PellinBatteryHealth.fallbackActionOrder(allowDirectRequestPermission = true),
        )
        assertEquals(
            listOf(
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            PellinBatteryHealth.fallbackActionOrder(allowDirectRequestPermission = false),
        )
    }

    @Test
    fun bootReceiverOnlyAcceptsPostUnlockBootAndPackageReplaced() {
        assertEquals(
            PellinLifecycleTrigger.BOOT_COMPLETED,
            PellinBootReceiver.mapActionToTrigger(android.content.Intent.ACTION_BOOT_COMPLETED),
        )
        assertEquals(
            PellinLifecycleTrigger.PACKAGE_REPLACED,
            PellinBootReceiver.mapActionToTrigger(android.content.Intent.ACTION_MY_PACKAGE_REPLACED),
        )
        assertEquals(null, PellinBootReceiver.mapActionToTrigger(android.content.Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(null, PellinBootReceiver.mapActionToTrigger(null))
        assertEquals(null, PellinBootReceiver.mapActionToTrigger("com.example.SPOOFED"))
    }

    @Test
    fun prefsAndServiceActionsMatchRealHostContracts() {
        assertEquals("flow_dictation", Prefs.PREFS_NAME_PUBLIC)
        assertEquals("bubble_enabled", Prefs.KEY_BUBBLE_PUBLIC)
        assertEquals(
            "com.flowdictation.android.AUTO_START_IDLE",
            DictationService.ACTION_AUTO_START_IDLE,
        )
        assertEquals("flow_dictation", DictationService.CHANNEL_ID)
    }
}
