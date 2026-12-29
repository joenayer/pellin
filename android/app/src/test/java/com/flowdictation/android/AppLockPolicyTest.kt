package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPolicyTest {
    @Test fun disabledNeverLocks() {
        assertFalse(AppLockPolicy.shouldLock(false, false, 0, 1_000_000, 60))
        assertFalse(AppLockPolicy.shouldLock(false, true, 1, 1_000_000, 0))
    }

    @Test fun coldStartLocksUntilUnlocked() {
        assertTrue(AppLockPolicy.shouldLock(true, false, 0, 0, 60))
        assertTrue(AppLockPolicy.shouldLock(true, false, 500, 400, 60))
        assertFalse(AppLockPolicy.shouldLock(true, true, 0, 0, 60))
    }

    @Test fun backgroundTimeoutEdges() {
        val backgroundedAt = 100_000L
        // One millisecond short of a 60-second timeout: still open.
        assertFalse(AppLockPolicy.shouldLock(true, true, backgroundedAt, backgroundedAt + 59_999, 60))
        // Exactly at the boundary: locked.
        assertTrue(AppLockPolicy.shouldLock(true, true, backgroundedAt, backgroundedAt + 60_000, 60))
        assertTrue(AppLockPolicy.shouldLock(true, true, backgroundedAt, backgroundedAt + 60_001, 60))
        // Every offered timeout honours its own boundary.
        AppLockPolicy.TIMEOUT_OPTIONS_SECONDS.forEach { seconds ->
            assertFalse(AppLockPolicy.shouldLock(true, true, backgroundedAt, backgroundedAt + seconds * 1000L - 1, seconds))
            assertTrue(AppLockPolicy.shouldLock(true, true, backgroundedAt, backgroundedAt + seconds * 1000L, seconds))
        }
    }

    @Test fun timeoutZeroLocksAsSoonAsBackgrounded() {
        assertTrue(AppLockPolicy.shouldLock(true, true, 100_000, 100_000, 0))
        // But never backgrounded at all (stamp 0) is not backgrounding.
        assertFalse(AppLockPolicy.shouldLock(true, true, 0, 100_000, 0))
    }

    @Test fun clampKeepsOnlyOfferedTimeouts() {
        AppLockPolicy.TIMEOUT_OPTIONS_SECONDS.forEach {
            assertEquals(it, AppLockPolicy.clampTimeout(it))
        }
        assertEquals(AppLockPolicy.DEFAULT_TIMEOUT_SECONDS, AppLockPolicy.clampTimeout(61))
        assertEquals(AppLockPolicy.DEFAULT_TIMEOUT_SECONDS, AppLockPolicy.clampTimeout(-5))
        assertEquals(AppLockPolicy.DEFAULT_TIMEOUT_SECONDS, AppLockPolicy.clampTimeout(9999))
        assertEquals(60, AppLockPolicy.DEFAULT_TIMEOUT_SECONDS)
    }

    @Test fun canEnableNeedsSomethingThatCanUnlock() {
        assertTrue(AppLockPolicy.canEnable(systemUnlockAvailable = true, pinSet = false))
        assertTrue(AppLockPolicy.canEnable(systemUnlockAvailable = false, pinSet = true))
        assertTrue(AppLockPolicy.canEnable(systemUnlockAvailable = true, pinSet = true))
        assertFalse(AppLockPolicy.canEnable(systemUnlockAvailable = false, pinSet = false))
    }
}
