package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPinTest {
    @Test fun createAndVerifyRoundTrip() {
        val record = AppLockPin.createRecord("1234")
        assertTrue(AppLockPin.verify("1234", record))
        assertTrue(AppLockPin.verify("87654321", AppLockPin.createRecord("87654321")))
    }

    @Test fun wrongPinFails() {
        val record = AppLockPin.createRecord("1234")
        assertFalse(AppLockPin.verify("1235", record))
        assertFalse(AppLockPin.verify("12340", record))
        assertFalse(AppLockPin.verify("", record))
    }

    @Test fun malformedRecordsFailClosed() {
        assertFalse(AppLockPin.verify("1234", ""))
        assertFalse(AppLockPin.verify("1234", "not-a-record"))
        assertFalse(AppLockPin.verify("1234", "100000:only-two"))
        assertFalse(AppLockPin.verify("1234", "abc:AAAA:AAAA"))
        assertFalse(AppLockPin.verify("1234", "0:AAAA:AAAA"))
        assertFalse(AppLockPin.verify("1234", "100000:!!!:AAAA"))
        assertFalse(AppLockPin.verify("1234", "100000::"))
    }

    @Test fun samePinMakesDifferentRecords() {
        // Random salt: two records for one PIN differ, and both verify.
        val first = AppLockPin.createRecord("4321")
        val second = AppLockPin.createRecord("4321")
        assertNotEquals(first, second)
        assertTrue(AppLockPin.verify("4321", first))
        assertTrue(AppLockPin.verify("4321", second))
    }

    @Test fun recordShapeIsIterationsSaltHash() {
        val parts = AppLockPin.createRecord("1234").split(":")
        assertEquals(3, parts.size)
        assertEquals(AppLockPin.ITERATIONS.toString(), parts[0])
    }

    @Test fun pinRulesAreFourToEightDigits() {
        assertFalse(AppLockPin.isValidPin("123"))
        assertTrue(AppLockPin.isValidPin("1234"))
        assertTrue(AppLockPin.isValidPin("12345678"))
        assertFalse(AppLockPin.isValidPin("123456789"))
        assertFalse(AppLockPin.isValidPin("12a4"))
        assertFalse(AppLockPin.isValidPin(""))
    }
}
