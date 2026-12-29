package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 pins for the hands-free auto-stop keys in settings export / import.
 * `auto_stop_silence_enabled` (BOOLEAN) and `auto_stop_silence_seconds`
 * (INT) are curated transfer keys: they round-trip through the codec and
 * land through [Prefs]' validating setters. `auto_stop_notice_shown` is
 * the opposite kind of key: a one-time, per-install flag in
 * [SettingsTransfer.EXCLUDED_KEYS], so it is never written on export and
 * is ignored (and counted) when a file carries it. Wrong-typed values
 * for the transfer keys are ignored per key, never fatal — the same
 * `as?`-cast discipline the neighbouring transfer suites pin.
 */
class SettingsTransferAutoStopP0Test {

    /** Minimal in-memory SharedPreferences for JVM tests. */
    private class FakeSharedPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        override fun getAll(): Map<String, *> = values
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? Set<String>) ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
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
            override fun putStringSet(key: String, value: Set<String>?) = apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removals += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }

    // ---- The curated table carries both keys, with their kinds ----

    @Test fun autoStopKeysAreInTheCuratedTableWithTheirKinds() {
        val specs = SettingsTransfer.KEYS.associateBy { it.key }
        assertEquals(SettingsTransfer.Kind.BOOLEAN, specs["auto_stop_silence_enabled"]?.kind)
        assertEquals(SettingsTransfer.Kind.INT, specs["auto_stop_silence_seconds"]?.kind)
    }

    // ---- auto_stop_silence_enabled round-trips ----

    @Test fun autoStopEnabledFalseDecodesAsFalse() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_silence_enabled": false
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(0, decoded.ignored)
        assertEquals(mapOf<String, Any?>("auto_stop_silence_enabled" to false), decoded.values)
        assertEquals(false, decoded.values["auto_stop_silence_enabled"])
    }

    @Test fun autoStopEnabledTrueDecodesAsTrue() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_silence_enabled": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(0, decoded.ignored)
        assertEquals(mapOf<String, Any?>("auto_stop_silence_enabled" to true), decoded.values)
        assertEquals(true, decoded.values["auto_stop_silence_enabled"])
    }

    @Test fun autoStopEnabledRoundTripsThroughEncode() {
        // False is the telling direction: the key defaults to on, so a
        // codec that dropped or flipped it would be visible at once.
        val off = SettingsTransfer.decode(
            SettingsTransfer.encode(mapOf("auto_stop_silence_enabled" to false)),
        )
        assertEquals(0, off.ignored)
        assertEquals(false, off.values["auto_stop_silence_enabled"])

        val on = SettingsTransfer.decode(
            SettingsTransfer.encode(mapOf("auto_stop_silence_enabled" to true)),
        )
        assertEquals(0, on.ignored)
        assertEquals(true, on.values["auto_stop_silence_enabled"])
    }

    @Test fun autoStopEnabledLandsThroughPrefsApply() {
        val source = Prefs(FakeSharedPreferences())
        source.autoStopSilenceEnabled = false
        val text = SettingsTransfer.encode(source.snapshot())
        assertTrue(text.contains("auto_stop_silence_enabled"))

        // The target starts from the default (on): only a landed false
        // explains it reading off afterwards.
        val target = Prefs(FakeSharedPreferences())
        assertTrue(target.autoStopSilenceEnabled)
        target.applySnapshot(SettingsTransfer.decode(text).values)
        assertFalse(target.autoStopSilenceEnabled)
        assertEquals(false, target.snapshot()["auto_stop_silence_enabled"])

        // And back on again: a target switched off takes the true.
        val offTarget = Prefs(FakeSharedPreferences())
        offTarget.autoStopSilenceEnabled = false
        val onSource = Prefs(FakeSharedPreferences())
        onSource.autoStopSilenceEnabled = true
        offTarget.applySnapshot(
            SettingsTransfer.decode(SettingsTransfer.encode(onSource.snapshot())).values,
        )
        assertTrue(offTarget.autoStopSilenceEnabled)
        assertEquals(true, offTarget.snapshot()["auto_stop_silence_enabled"])
    }

    // ---- auto_stop_silence_seconds round-trips ----

    @Test fun autoStopSecondsTwentyDecodesAsTwenty() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_silence_seconds": 20
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(0, decoded.ignored)
        assertEquals(mapOf<String, Any?>("auto_stop_silence_seconds" to 20), decoded.values)
        assertEquals(20, decoded.values["auto_stop_silence_seconds"])
    }

    @Test fun autoStopSecondsRoundTripsThroughExportImport() {
        val source = Prefs(FakeSharedPreferences())
        source.autoStopSilenceSeconds = 20
        val text = SettingsTransfer.encode(source.snapshot())
        assertTrue(text.contains("auto_stop_silence_seconds"))

        val decoded = SettingsTransfer.decode(text)
        assertEquals(20, decoded.values["auto_stop_silence_seconds"])

        // 20 is one of the offered pauses, so the setter applies it as
        // written and the honest count credits it.
        val target = Prefs(FakeSharedPreferences())
        assertEquals(1, target.applySnapshot(mapOf("auto_stop_silence_seconds" to 20)))
        target.applySnapshot(decoded.values)
        assertEquals(20, target.autoStopSilenceSeconds)
        assertEquals(20, target.snapshot()["auto_stop_silence_seconds"])
    }

    // ---- auto_stop_notice_shown does NOT transfer ----

    @Test fun autoStopNoticeShownIsExcludedByDesign() {
        assertTrue("auto_stop_notice_shown" in SettingsTransfer.EXCLUDED_KEYS)
        assertFalse(SettingsTransfer.KEYS.any { it.key == "auto_stop_notice_shown" })

        // Export never writes it, even when this install has shown it.
        val source = Prefs(FakeSharedPreferences())
        source.autoStopNoticeShown = true
        assertFalse(source.snapshot().containsKey("auto_stop_notice_shown"))
        val text = SettingsTransfer.encode(source.snapshot())
        assertFalse(text.contains("auto_stop_notice_shown"))
        assertFalse(
            SettingsTransfer.encode(mapOf("auto_stop_notice_shown" to true))
                .contains("auto_stop_notice_shown"),
        )
    }

    @Test fun autoStopNoticeShownInAFileIsIgnoredAndCounted() {
        // Mirrors the diagnostics-consent exclusion: the file's other
        // values decode; the notice flag is counted as ignored and
        // never appears in the decoded values.
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_notice_shown": true,
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertFalse(decoded.values.containsKey("auto_stop_notice_shown"))
        assertEquals(1, decoded.ignored)

        // It cannot set the flag on a fresh install...
        val fresh = Prefs(FakeSharedPreferences())
        fresh.applySnapshot(decoded.values)
        assertFalse(fresh.autoStopNoticeShown)

        // ...cannot clear it where it was already shown...
        val shown = Prefs(FakeSharedPreferences())
        shown.autoStopNoticeShown = true
        shown.applySnapshot(decoded.values)
        assertTrue(shown.autoStopNoticeShown)

        // ...and is refused even handed to applySnapshot directly.
        assertEquals(0, shown.applySnapshot(mapOf("auto_stop_notice_shown" to false)))
        assertTrue(shown.autoStopNoticeShown)
        assertEquals(0, fresh.applySnapshot(mapOf("auto_stop_notice_shown" to true)))
        assertFalse(fresh.autoStopNoticeShown)
    }

    // ---- Wrong-typed values are ignored per key, never fatal ----

    @Test fun wrongTypedAutoStopSecondsIsIgnoredNotFatal() {
        // The neighbouring suites pin the same for other keys (a string
        // for a boolean, a number for a string): the bad value is
        // counted and dropped, the rest of the file still decodes.
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_silence_seconds": "20",
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertFalse(decoded.values.containsKey("auto_stop_silence_seconds"))
        assertEquals(1, decoded.ignored)
    }

    @Test fun wrongTypedAutoStopEnabledIsIgnoredNotFatal() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_silence_enabled": "yes",
              "auto_stop_silence_seconds": 20
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("auto_stop_silence_seconds" to 20), decoded.values)
        assertFalse(decoded.values.containsKey("auto_stop_silence_enabled"))
        assertEquals(1, decoded.ignored)
    }
}
