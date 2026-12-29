package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4 wave 2b (W10): SEED-10 (clear the recent-apps list) and the
 * Prefs half of SEED-11 (the original-text retention switch).
 *
 * SEED-10: [Prefs.recentTargetPackages] had a reader and a recorder
 * but no clear. [Prefs.clearRecentTargets] empties the list only —
 * per-app style overrides live under a separate key and must survive.
 *
 * SEED-11: [Prefs.historyKeepOriginalText] defaults to on (today's
 * behaviour) so an install that never sees the switch is unchanged.
 */
class PrefsW10Test {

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

    // SEED-10 ------------------------------------------------------------

    @Test
    fun recordThenClearLeavesRecentTargetsEmpty() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.noteTargetPackage("com.example.one")
        prefs.noteTargetPackage("com.example.two")
        assertEquals(listOf("com.example.two", "com.example.one"), prefs.recentTargetPackages)

        prefs.clearRecentTargets()

        assertTrue(Prefs(fake).recentTargetPackages.isEmpty())
    }

    @Test
    fun clearKeepsPerAppStyleOverrides() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.setAppStyleOverride("com.example.one", WritingStyle.EMAIL)
        prefs.noteTargetPackage("com.example.one")
        prefs.noteTargetPackage("com.example.two")

        prefs.clearRecentTargets()

        val after = Prefs(fake)
        assertTrue(after.recentTargetPackages.isEmpty())
        assertEquals(WritingStyle.EMAIL, after.appStyleOverride("com.example.one"))
        assertEquals(
            mapOf("com.example.one" to WritingStyle.EMAIL),
            after.appStyleOverrides(),
        )
    }

    @Test
    fun clearOnEmptyListIsHarmlessAndRecordingStillWorks() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.clearRecentTargets()
        assertTrue(prefs.recentTargetPackages.isEmpty())

        prefs.noteTargetPackage("com.example.three")
        assertEquals(listOf("com.example.three"), Prefs(fake).recentTargetPackages)
    }

    // SEED-11 (Prefs half) ----------------------------------------------

    @Test
    fun keepOriginalTextDefaultsOn() {
        assertTrue(Prefs(FakeSharedPreferences()).historyKeepOriginalText)
    }

    @Test
    fun keepOriginalTextRoundTrips() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.historyKeepOriginalText = false
        assertFalse(Prefs(fake).historyKeepOriginalText)
        prefs.historyKeepOriginalText = true
        assertTrue(Prefs(fake).historyKeepOriginalText)
    }
}
