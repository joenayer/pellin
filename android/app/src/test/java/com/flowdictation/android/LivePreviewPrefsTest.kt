package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live preview (Round 4, wC): the "Show words as I speak" switch at the
 * Prefs seam. It defaults OFF — mid-take phrases exist only on the
 * Parakeet incremental path (the Whisper and Moonshine models decode
 * the whole take at stop, and a restored discard never streams), so a
 * default-on switch would silently do nothing on those takes. It
 * stores independently and travels in a settings transfer like its
 * neighbouring dictation switches.
 */
class LivePreviewPrefsTest {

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
    fun livePreviewDefaultsOffOnAFreshInstall() {
        val prefs = Prefs(FakeSharedPreferences())
        assertFalse(prefs.livePreviewEnabled)
        assertEquals(false, prefs.snapshot()["live_preview_enabled"])
    }

    @Test
    fun livePreviewStoresIndependentlyOfItsNeighbours() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.livePreviewEnabled = true
        assertTrue(prefs.livePreviewEnabled)
        assertFalse(prefs.holdToTalk)
        assertTrue(prefs.historyEnabled)
        prefs.holdToTalk = true
        assertTrue(prefs.livePreviewEnabled)
        prefs.livePreviewEnabled = false
        assertFalse(prefs.livePreviewEnabled)
        assertTrue(prefs.holdToTalk)
    }

    @Test
    fun livePreviewRoundTripsThroughASettingsTransfer() {
        val source = Prefs(FakeSharedPreferences())
        source.livePreviewEnabled = true

        val target = Prefs(FakeSharedPreferences())
        val applied = target.applySnapshot(
            SettingsTransfer.decode(SettingsTransfer.encode(source.snapshot())).values)
        assertTrue("the preview choice must count as applied", applied >= 1)
        assertTrue(target.livePreviewEnabled)
        assertEquals(true, target.snapshot()["live_preview_enabled"])

        // And the off state travels too: it is a stored choice, not an
        // absence an older file could silently resurrect.
        val offSource = Prefs(FakeSharedPreferences())
        val onTarget = Prefs(FakeSharedPreferences())
        onTarget.livePreviewEnabled = true
        onTarget.applySnapshot(
            SettingsTransfer.decode(SettingsTransfer.encode(offSource.snapshot())).values)
        assertFalse(onTarget.livePreviewEnabled)
    }
}
