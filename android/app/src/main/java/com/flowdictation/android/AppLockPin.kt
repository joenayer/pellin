package com.flowdictation.android

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The optional app PIN, stored as a salted PBKDF2 record — never the PIN
 * itself. The record is "iterations:base64(salt):base64(hash)". Nothing
 * here leaves the phone; the PIN exists so a phone without a usable
 * system unlock can still be gated, and so it can be an alternative
 * when the system prompt is inconvenient.
 */
object AppLockPin {
    const val ITERATIONS = 100_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    /**
     * PINs are 4–8 digits: long enough to matter, short enough to type at a gate.
     * R13 (wave 2): the digits are '0'..'9' specifically — Char.isDigit()
     * also accepts other scripts' digits (Arabic-Indic, Devanagari, …),
     * which the PIN pad cannot type, so a PIN "set" with them could
     * never be entered at the unlock gate.
     */
    fun isValidPin(pin: String): Boolean = pin.length in 4..8 && pin.all { it in '0'..'9' }

    fun createRecord(pin: String): String {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val hash = derive(pin, salt, ITERATIONS)
        val encoder = Base64.getEncoder()
        return "$ITERATIONS:${encoder.encodeToString(salt)}:${encoder.encodeToString(hash)}"
    }

    /**
     * The most iterations a record may ask [verify] to run. Records are
     * only ever written at [ITERATIONS]; a stored record whose count is
     * wildly larger is corrupt or tampered, and honouring it would make
     * the unlock gate burn minutes-to-hours in PBKDF2 — a lockout by
     * hang. Ten times headroom leaves room for a future raise.
     */
    const val MAX_VERIFY_ITERATIONS = 1_000_000

    /** A malformed record is simply "no match" — it must never throw at the gate. */
    fun verify(pin: String, record: String): Boolean {
        return try {
            val parts = record.split(":")
            if (parts.size != 3) return false
            val iterations = parts[0].toInt()
            if (iterations <= 0 || iterations > MAX_VERIFY_ITERATIONS) return false
            val decoder = Base64.getDecoder()
            val salt = decoder.decode(parts[1])
            val expected = decoder.decode(parts[2])
            if (salt.isEmpty() || expected.isEmpty()) return false
            MessageDigest.isEqual(expected, derive(pin, salt, iterations))
        } catch (_: Exception) {
            false
        }
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}
