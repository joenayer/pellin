package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 (wave 2): AppLockPin.isValidPin used Char.isDigit(), which also
 * accepts other scripts' digits (Arabic-Indic, Devanagari, fullwidth).
 * The PIN pad types only 0-9, so a PIN accepted with those digits
 * could be set but never entered at the unlock gate.
 */
class AppLockPinDigitsR13Test {

    @Test fun asciiDigitPinsStayValid() {
        assertTrue(AppLockPin.isValidPin("1234"))
        assertTrue(AppLockPin.isValidPin("00000000"))
    }

    @Test fun nonAsciiDigitsAreNotValidPins() {
        assertFalse(AppLockPin.isValidPin("٤٥٦٧")) // Arabic-Indic digits
        assertFalse(AppLockPin.isValidPin("１２３４")) // fullwidth digits
        assertFalse(AppLockPin.isValidPin("१२३४")) // Devanagari digits
        assertFalse(AppLockPin.isValidPin("12३४")) // mixed scripts
    }

    @Test fun lengthAndContentRulesUnchanged() {
        assertFalse(AppLockPin.isValidPin("123"))
        assertFalse(AppLockPin.isValidPin("123456789"))
        assertFalse(AppLockPin.isValidPin("12a4"))
        assertFalse(AppLockPin.isValidPin(""))
    }

    @Test fun existingRecordsStillVerify() {
        // verify() is untouched: a record made before the tightening
        // still opens with its PIN.
        val record = AppLockPin.createRecord("1234")
        assertTrue(AppLockPin.verify("1234", record))
        assertFalse(AppLockPin.verify("4321", record))
    }
}
