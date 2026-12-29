package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * R13 (wave 2): the settings-file version check used a bare toInt(),
 * so a fractional version (1.5, 1.9) truncated to 1 and the file was
 * applied as a version-1 file — the exact future-file shape the check
 * exists to refuse whole (R3-07). The version must be integral and
 * equal, the same rule decode already applies to INT values.
 */
class SettingsTransferVersionR13Test {

    private fun file(version: String) =
        """{"format":"pellin-settings","version":$version,"values":{"bubble_enabled":true}}"""

    @Test fun fractionalVersionsAreRefused() {
        listOf("1.5", "1.9", "0.9").forEach { version ->
            try {
                SettingsTransfer.decode(file(version))
                fail("version $version must be refused, not truncated to an integer")
            } catch (expected: IllegalArgumentException) {
                assertEquals("Not a Pellin settings file.", expected.message)
            }
        }
    }

    @Test fun exactVersionStillDecodes() {
        val decoded = SettingsTransfer.decode(file("1"))
        assertEquals(true, decoded.values["bubble_enabled"])
        // An integral JSON double (1.0) is the same version, not a fraction.
        assertEquals(true, SettingsTransfer.decode(file("1.0")).values["bubble_enabled"])
    }

    @Test fun otherVersionsStillRefused() {
        listOf("2", "0", "\"1\"").forEach { version ->
            try {
                SettingsTransfer.decode(file(version))
                fail("version $version must be refused")
            } catch (expected: IllegalArgumentException) {
                // refused whole, as before
            }
        }
    }
}
