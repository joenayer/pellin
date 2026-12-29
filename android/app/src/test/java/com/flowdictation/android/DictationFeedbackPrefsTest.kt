package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E5: the three Dictation-feedback Prefs keys — defaults per the round
 * defaults (D-M3: sounds ON, vibration follows ON; E8: play-on-silent
 * OFF), independent storage, and settings-transfer round-trips.
 */
class DictationFeedbackPrefsTest {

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
    fun defaultsFollowTheRoundDefaults() {
        val prefs = Prefs(FakeSharedPreferences())
        // D-M3: dictation sounds default ON, haptics follow the same choice.
        assertTrue(prefs.dictationSoundsEnabled)
        assertTrue(prefs.dictationVibrationEnabled)
        // E8: "Play sounds even on silent" defaults OFF.
        assertFalse(prefs.dictationSoundsOnSilent)
    }

    @Test
    fun eachKeyStoresIndependently() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.dictationSoundsEnabled = false
        assertFalse(prefs.dictationSoundsEnabled)
        assertTrue(prefs.dictationVibrationEnabled)
        assertFalse(prefs.dictationSoundsOnSilent)

        prefs.dictationVibrationEnabled = false
        assertFalse(prefs.dictationVibrationEnabled)
        assertFalse(prefs.dictationSoundsEnabled)

        prefs.dictationSoundsOnSilent = true
        assertTrue(prefs.dictationSoundsOnSilent)
        assertFalse(prefs.dictationSoundsEnabled)
        assertFalse(prefs.dictationVibrationEnabled)
    }

    @Test
    fun keysTravelInASettingsTransfer() {
        val source = Prefs(FakeSharedPreferences())
        source.dictationSoundsEnabled = false
        source.dictationVibrationEnabled = false
        source.dictationSoundsOnSilent = true

        val snapshot = source.snapshot()
        assertEquals(false, snapshot["dictation_sounds_enabled"])
        assertEquals(false, snapshot["dictation_vibration_enabled"])
        assertEquals(true, snapshot["dictation_sounds_on_silent"])

        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(snapshot)
        assertFalse(target.dictationSoundsEnabled)
        assertFalse(target.dictationVibrationEnabled)
        assertTrue(target.dictationSoundsOnSilent)
    }
}
