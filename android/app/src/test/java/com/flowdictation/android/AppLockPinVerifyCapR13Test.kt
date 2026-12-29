package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 regression (RSI): [AppLockPin.verify] honoured whatever iteration
 * count the stored record carried. A corrupt or tampered record asking
 * for billions of iterations would leave the unlock gate spinning in
 * PBKDF2 effectively forever — a lockout by hang. Records are only ever
 * written at [AppLockPin.ITERATIONS]; verify now refuses counts beyond
 * [AppLockPin.MAX_VERIFY_ITERATIONS] as "no match", immediately.
 */
class AppLockPinVerifyCapR13Test {

    @Test fun absurdIterationCountIsRefusedImmediately() {
        // Salt/hash bodies are well-formed base64; the count alone is absurd.
        val record = "2147483647:c2FsdA==:aGFzaA=="
        val started = System.nanoTime()
        assertFalse(AppLockPin.verify("1234", record))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("verify took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test fun iterationCountJustAboveTheCapIsRefused() {
        val record = "${AppLockPin.MAX_VERIFY_ITERATIONS + 1}:c2FsdA==:aGFzaA=="
        assertFalse(AppLockPin.verify("1234", record))
    }

    @Test fun genuineRecordStillVerifies() {
        val record = AppLockPin.createRecord("4821")
        assertTrue(AppLockPin.verify("4821", record))
        assertFalse(AppLockPin.verify("4822", record))
    }
}
