package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-05: "Boost quiet voice" silently flipped (and then persisted)
 * "Sensitive speech detection": sensitiveVad's default WAS boostQuietVoice,
 * so until the key was written its value tracked the other switch, and the
 * Settings boost listener's cross-refresh froze whatever it read into an
 * explicit sensitive_vad value. The two switches are now independent:
 * sensitive_vad has its own fixed default (true — the fresh-install
 * behaviour the coupled default produced).
 */
class PrefsSensitiveVadTest {

    /** Minimal in-memory SharedPreferences for JVM tests. */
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
    fun freshInstallSensitiveVadIsTrueIndependentOfBoost() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        assertTrue(prefs.boostQuietVoice)
        assertTrue(prefs.sensitiveVad)

        // Toggling Boost off (the troubleshooting move for quiet speech)
        // must not also make VAD less sensitive.
        prefs.boostQuietVoice = false
        assertTrue(prefs.sensitiveVad)
    }

    @Test
    fun writingBoostNeverPersistsASensitiveVadValue() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.boostQuietVoice = false
        prefs.boostQuietVoice = true
        assertFalse("sensitive_vad must stay unwritten", fake.contains("sensitive_vad"))
    }

    @Test
    fun explicitSensitiveVadChoiceSurvivesBoostToggles() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.sensitiveVad = false
        prefs.boostQuietVoice = false
        assertFalse(prefs.sensitiveVad)
        prefs.boostQuietVoice = true
        assertFalse(prefs.sensitiveVad)
    }
}
