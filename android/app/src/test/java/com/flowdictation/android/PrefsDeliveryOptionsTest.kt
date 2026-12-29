package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEED-8 / SEED-9 — the two delivery-option switches at the Prefs seam:
 * both default off (an install that has never stored them behaves
 * exactly as before the options existed), each stores independently of
 * the other, both ride [Prefs.pipelineSettings] to the delivery seam,
 * and both travel in a settings transfer like their neighbouring
 * choices.
 */
class PrefsDeliveryOptionsTest {

    /** Minimal in-memory SharedPreferences for JVM tests (house pattern). */
    private class FakeSharedPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = values
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? Set<String>) ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float =
            values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, value: Set<String>?) =
                apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removals += key }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }

    @Test
    fun bothDeliveryOptionsDefaultOffOnAFreshInstall() {
        val prefs = Prefs(FakeSharedPreferences())
        assertFalse(prefs.reviewBeforeInsert)
        assertFalse(prefs.manualOnlyClipboard)
        assertFalse(prefs.pipelineSettings.reviewBeforeInsert)
        assertFalse(prefs.pipelineSettings.manualOnlyClipboard)
    }

    @Test
    fun eachDeliveryOptionStoresIndependentlyAndReachesThePipelineSettings() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.reviewBeforeInsert = true
        assertTrue(prefs.reviewBeforeInsert)
        assertFalse(prefs.manualOnlyClipboard)
        assertTrue(prefs.pipelineSettings.reviewBeforeInsert)
        assertFalse(prefs.pipelineSettings.manualOnlyClipboard)

        prefs.manualOnlyClipboard = true
        assertTrue(prefs.manualOnlyClipboard)
        assertTrue(prefs.pipelineSettings.manualOnlyClipboard)

        prefs.reviewBeforeInsert = false
        assertFalse(prefs.reviewBeforeInsert)
        assertTrue(prefs.manualOnlyClipboard)
    }

    @Test
    fun bothDeliveryOptionsRoundTripThroughASettingsTransfer() {
        val source = Prefs(FakeSharedPreferences())
        source.reviewBeforeInsert = true
        source.manualOnlyClipboard = true

        val target = Prefs(FakeSharedPreferences())
        val applied = target.applySnapshot(
            SettingsTransfer.decode(SettingsTransfer.encode(source.snapshot())).values)
        assertTrue("both options must count as applied", applied >= 2)
        assertTrue(target.reviewBeforeInsert)
        assertTrue(target.manualOnlyClipboard)
        assertEquals(true, target.snapshot()["review_before_insert"])
        assertEquals(true, target.snapshot()["manual_only_clipboard"])
    }
}
