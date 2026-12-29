package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S-3c + M2-17: settings export / import. The codec is pure over a
 * map; Prefs applies a decoded snapshot only through its validating
 * setters. Consent flags, anti-nag state and measurements are excluded
 * by design and ignored on import even when a file carries them.
 */
class SettingsTransferR2Test {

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

    @Test fun codecRoundTripPreservesEveryKind() {
        val values = linkedMapOf<String, Any?>(
            "model_id" to "whisper-base",
            "bubble_enabled" to true,
            "bubble_size_dp" to 96,
            "bubble_excluded_packages" to setOf("com.bank", "com.trading"),
            "app_style_overrides" to mapOf("com.whatsapp" to "chat"),
            "bubble_appearance" to "SOLID",
        )
        val decoded = SettingsTransfer.decode(SettingsTransfer.encode(values))
        assertEquals(0, decoded.ignored)
        assertEquals(values, decoded.values)
    }

    @Test fun encodeNeverWritesExcludedOrUnknownKeys() {
        val text = SettingsTransfer.encode(
            mapOf(
                "accessibility_disclosure_accepted" to true,
                "last_model_load_ms" to 42,
                "some_future_key" to "x",
                "hold_to_talk" to true,
            ),
        )
        assertFalse(text.contains("accessibility_disclosure_accepted"))
        assertFalse(text.contains("last_model_load_ms"))
        assertFalse(text.contains("some_future_key"))
        assertTrue(text.contains("hold_to_talk"))
    }

    @Test fun prefsSnapshotRoundTripsThroughApply() {
        val source = Prefs(FakeSharedPreferences())
        source.themeMode = Prefs.THEME_MODE_DARK
        source.bubbleEnabled = true
        source.holdToTalk = true
        source.historyRetentionDays = 30
        source.autoStopSilenceEnabled = false
        source.autoStopSilenceSeconds = 30
        source.idleUnloadMinutes = 5
        source.cleanupPrompt = true
        source.phraseSplitterMode = PhraseSplitterMode.RELAXED
        source.setBubbleExcluded("com.bank", true)
        source.setAppStyleOverride("com.whatsapp", WritingStyle.EMAIL)
        val snapshot = source.snapshot()
        // BUG-2: the bubble size is not a Prefs key any more —
        // BubbleControlsPrefs owns it (see the controls tests below).
        assertFalse(snapshot.containsKey("bubble_size_dp"))

        val target = Prefs(FakeSharedPreferences())
        val applied = target.applySnapshot(SettingsTransfer.decode(SettingsTransfer.encode(snapshot)).values)
        assertEquals(snapshot.size, applied)
        assertEquals(snapshot, target.snapshot())
    }

    @Test fun excludedKeysInAFileAreIgnoredAndCounted() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "accessibility_disclosure_accepted": true,
              "dev_diagnostics_consent": true,
              "history_notice_shown": true,
              "auto_stop_notice_shown": true,
              "dictionary_prompt_offered": ["word"],
              "last_model_load_ms": 123,
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertEquals(6, decoded.ignored)

        val prefs = Prefs(FakeSharedPreferences())
        prefs.applySnapshot(decoded.values)
        assertTrue(prefs.holdToTalk)
        // The consent flags were not applied and were never written.
        assertFalse(prefs.accessibilityDisclosureAccepted)
        assertFalse(prefs.devDiagnosticsConsent)
        assertFalse(prefs.historyNoticeShown)
        assertFalse(prefs.autoStopNoticeShown)
    }

    @Test fun autoStopSettingsRoundTripThroughExportImport() {
        val source = Prefs(FakeSharedPreferences())
        source.autoStopSilenceEnabled = false
        source.autoStopSilenceSeconds = 20
        val text = SettingsTransfer.encode(source.snapshot())
        assertTrue(text.contains("auto_stop_silence_enabled"))
        assertTrue(text.contains("auto_stop_silence_seconds"))

        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(SettingsTransfer.decode(text).values)
        assertFalse(target.autoStopSilenceEnabled)
        assertEquals(20, target.autoStopSilenceSeconds)
        assertEquals(false, target.snapshot()["auto_stop_silence_enabled"])
        assertEquals(20, target.snapshot()["auto_stop_silence_seconds"])
    }

    @Test fun autoStopSecondsImportRespectsTheWhitelist() {
        // The import goes through the property setter, so a value
        // outside the offered set lands on the default and, per the
        // honest-count rule, is not counted as applied as written.
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(0, prefs.applySnapshot(mapOf("auto_stop_silence_seconds" to 7)))
        assertEquals(SilenceTracker.DEFAULT_SECONDS, prefs.autoStopSilenceSeconds)
        assertEquals(1, prefs.applySnapshot(mapOf("auto_stop_silence_seconds" to 10)))
        assertEquals(10, prefs.autoStopSilenceSeconds)
    }

    @Test fun autoStopNoticeFlagDoesNotTransfer() {
        assertTrue("auto_stop_notice_shown" in SettingsTransfer.EXCLUDED_KEYS)

        // Export never writes it, even when this install has shown it.
        val source = Prefs(FakeSharedPreferences())
        source.autoStopNoticeShown = true
        val text = SettingsTransfer.encode(source.snapshot())
        assertFalse(text.contains("auto_stop_notice_shown"))

        // A file carrying it cannot set it on a fresh install...
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "auto_stop_notice_shown": true,
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertEquals(1, decoded.ignored)
        val fresh = Prefs(FakeSharedPreferences())
        fresh.applySnapshot(decoded.values)
        assertFalse(fresh.autoStopNoticeShown)

        // ...and cannot clear it where it was already shown, even
        // when the key is handed to applySnapshot directly.
        val shown = Prefs(FakeSharedPreferences())
        shown.autoStopNoticeShown = true
        assertEquals(0, shown.applySnapshot(mapOf("auto_stop_notice_shown" to false)))
        assertTrue(shown.autoStopNoticeShown)
    }

    @Test fun applySnapshotRefusesExcludedKeysEvenWhenHandedDirectly() {
        val prefs = Prefs(FakeSharedPreferences())
        val applied = prefs.applySnapshot(
            mapOf(
                "accessibility_disclosure_accepted" to true,
                "dictionary_prompt_offered" to setOf("word"),
                "last_dictation_timing" to "fast",
            ),
        )
        assertEquals(0, applied)
        assertFalse(prefs.accessibilityDisclosureAccepted)
        assertTrue(prefs.dictionaryPromptOffered.isEmpty())
    }

    @Test fun wrongTypedValuesAreIgnoredPerKey() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "bubble_enabled": "yes",
              "bubble_size_dp": 90,
              "theme_mode": 7,
              "bubble_excluded_packages": ["com.bank", 3],
              "unknown_future_key": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("bubble_size_dp" to 90), decoded.values)
        assertEquals(4, decoded.ignored)
    }

    @Test fun aFileThatIsNotASettingsFileRefusesWhole() {
        assertThrows(Exception::class.java) { SettingsTransfer.decode("not json") }
        assertThrows(Exception::class.java) {
            SettingsTransfer.decode("""{"format":"something-else","version":1,"values":{}}""")
        }
        assertThrows(Exception::class.java) {
            SettingsTransfer.decode("""{"format":"pellin-settings","version":1}""")
        }
    }

    @Test fun appliedValuesInheritTheSetterClamps() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.applySnapshot(
            mapOf(
                "theme_mode" to "neon",
                "idle_unload_minutes" to 7,
                "history_retention_days" to 45,
            ),
        )
        assertEquals(Prefs.THEME_MODE_LIGHT, prefs.themeMode)
        assertEquals(2, prefs.idleUnloadMinutes)
        assertEquals(0, prefs.historyRetentionDays)

        // BUG-2: the size clamp is the controls owner's, through
        // BubbleSizePolicy (32..160) — the same 999 lands on 160 there.
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        controls.applySnapshot(mapOf("bubble_size_dp" to 999))
        assertEquals(160, controls.bubbleSizeDp)
    }

    @Test fun bubbleControlsKeysRoundTripThroughTheirSetters() {
        val fake = FakeSharedPreferences()
        val controls = BubbleControlsPrefs(fake)
        // BUG-2: the bubble size is one of this class's keys now.
        controls.bubbleSizeDp = 96
        controls.appearance = BubbleAppearance.CLEAR
        controls.longPressAction = BubbleGestureAction.DISCARD
        val snapshot = controls.snapshot()

        val target = BubbleControlsPrefs(FakeSharedPreferences())
        // wD: the snapshot gained the customization page's two keys
        // (bubble_disc_color, bubble_disc_alpha_percent) — five then;
        // Round 15 (D-M1) added bubble_quiet_when_idle — six now.
        assertEquals(6, target.applySnapshot(snapshot))
        assertEquals(snapshot, target.snapshot())
        assertEquals(96, target.bubbleSizeDp)

        // An unknown gesture name is ignored, not fatal.
        assertEquals(0, target.applySnapshot(mapOf("bubble_long_press_action" to "EXPLODE")))
        assertEquals(BubbleGestureAction.DISCARD, target.longPressAction)
    }

    // ---- BUG-2: the bubble size has one owner in transfer ----

    @Test fun bubbleSizeRoundTripsThroughTheFullTransferAt40() {
        // The full transfer, merged exactly as SettingsActivity merges
        // it (Prefs snapshot + BubbleControlsPrefs snapshot), applied
        // exactly as it applies it (both stores, counts summed). Both
        // classes share one store per side, as they share the
        // "flow_dictation" file on a phone. 40 dp is the telling value:
        // the old Prefs owner clamped it up to 56 on export.
        val sourceStore = FakeSharedPreferences()
        val sourceControls = BubbleControlsPrefs(sourceStore)
        sourceControls.bubbleSizeDp = 40
        val text = SettingsTransfer.encode(
            Prefs(sourceStore).snapshot() + sourceControls.snapshot(),
        )
        val decoded = SettingsTransfer.decode(text)
        assertEquals(40, decoded.values["bubble_size_dp"])

        val targetStore = FakeSharedPreferences()
        val targetControls = BubbleControlsPrefs(targetStore)
        Prefs(targetStore).applySnapshot(decoded.values)
        targetControls.applySnapshot(decoded.values)
        assertEquals(40, targetControls.bubbleSizeDp)
        assertEquals(40, targetControls.snapshot()["bubble_size_dp"])
    }

    @Test fun bubbleSizeNeverSetRoundTripsAsTheControlsDefault56() {
        // Nothing was ever set on the source: the live bubble is the
        // controls default, 56. Before BUG-2 the export carried the
        // Prefs default, 64, for a bubble that was actually 56.
        val sourceStore = FakeSharedPreferences()
        val text = SettingsTransfer.encode(
            Prefs(sourceStore).snapshot() + BubbleControlsPrefs(sourceStore).snapshot(),
        )
        val decoded = SettingsTransfer.decode(text)
        assertEquals(BubbleSizePolicy.DEFAULT_DP, decoded.values["bubble_size_dp"])
        assertEquals(56, decoded.values["bubble_size_dp"])

        val targetStore = FakeSharedPreferences()
        val targetControls = BubbleControlsPrefs(targetStore)
        Prefs(targetStore).applySnapshot(decoded.values)
        targetControls.applySnapshot(decoded.values)
        assertEquals(56, targetControls.bubbleSizeDp)
    }

    @Test fun bubbleSizeImportClampsToTheControlsRange() {
        // An imported value outside BubbleSizePolicy's range lands
        // inside 32..160 (BUG-2). Before the fix the Prefs clamp's
        // floor was 56, so 10 would have landed on 56, not 32.
        val high = BubbleControlsPrefs(FakeSharedPreferences())
        high.applySnapshot(mapOf("bubble_size_dp" to 999))
        assertEquals(BubbleSizePolicy.MAX_DP, high.bubbleSizeDp)
        assertEquals(160, high.bubbleSizeDp)

        val low = BubbleControlsPrefs(FakeSharedPreferences())
        low.applySnapshot(mapOf("bubble_size_dp" to 10))
        assertEquals(BubbleSizePolicy.MIN_DP, low.bubbleSizeDp)
        assertEquals(32, low.bubbleSizeDp)

        // Handed to the old owner directly, the size is not applied
        // at all: Prefs no longer serves the key (BUG-2).
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(0, prefs.applySnapshot(mapOf("bubble_size_dp" to 90)))
        assertFalse(prefs.snapshot().containsKey("bubble_size_dp"))
    }
}
