package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Day-5 #3 (dark theme follows the system): an install that has never made
 * an appearance choice defaults to System, so the generated dark tokens
 * actually take effect when the phone is in night mode. An explicitly
 * stored choice always wins; an unrecognised stored value reads as System.
 * The setter keeps its historical sanitisation (an invalid write lands as
 * Light), which the settings-transfer suites pin — import garbage must not
 * change the appearance contract.
 */
class PrefsThemeModeTest {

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
    fun freshInstallDefaultsToSystem() {
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(Prefs.THEME_MODE_SYSTEM, prefs.themeMode)
    }

    @Test
    fun explicitChoicesRoundTrip() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        for (mode in listOf(Prefs.THEME_MODE_LIGHT, Prefs.THEME_MODE_DARK, Prefs.THEME_MODE_SYSTEM)) {
            prefs.themeMode = mode
            assertEquals(mode, Prefs(fake).themeMode)
        }
    }

    @Test
    fun unrecognisedStoredValueReadsAsSystem() {
        val fake = FakeSharedPreferences()
        fake.values["theme_mode"] = "neon"
        assertEquals(Prefs.THEME_MODE_SYSTEM, Prefs(fake).themeMode)
    }

    @Test
    fun invalidWriteStillSanitisesToLight() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.themeMode = "neon"
        assertEquals(Prefs.THEME_MODE_LIGHT, Prefs(fake).themeMode)
    }

    @Test
    fun snapshotCarriesTheEffectiveMode() {
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(Prefs.THEME_MODE_SYSTEM, prefs.snapshot()["theme_mode"])
    }
}
