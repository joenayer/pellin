package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P0-B FIX 2a: the diagnostics export names process exit reasons instead
 * of printing raw ints. The ints below are the platform
 * android.app.ApplicationExitInfo REASON_* constants (stable public API
 * values, verified against the android-36 platform jar); the expected
 * strings are the constant names without the REASON_ prefix.
 */
class ProcessExitReasonNamesP0BTest {

    @Test fun everyPlatformReasonMapsToItsConstantName() {
        val expected = mapOf(
            0 to "UNKNOWN",
            1 to "EXIT_SELF",
            2 to "SIGNALED",
            3 to "LOW_MEMORY",
            4 to "CRASH",
            5 to "CRASH_NATIVE",
            6 to "ANR",
            7 to "INITIALIZATION_FAILURE",
            8 to "PERMISSION_CHANGE",
            9 to "EXCESSIVE_RESOURCE_USAGE",
            10 to "USER_REQUESTED",
            11 to "USER_STOPPED",
            12 to "DEPENDENCY_DIED",
            13 to "OTHER",
            14 to "FREEZER",
            15 to "PACKAGE_STATE_CHANGE",
            16 to "PACKAGE_UPDATED",
        )
        expected.forEach { (reason, name) ->
            assertEquals("reason $reason", name, ProcessExitReasonNames.nameFor(reason))
        }
    }

    @Test fun anUnrecognisedReasonIsNamedUnknownWithItsInt() {
        assertEquals("UNKNOWN (999)", ProcessExitReasonNames.nameFor(999))
        assertEquals("UNKNOWN (-1)", ProcessExitReasonNames.nameFor(-1))
    }
}
