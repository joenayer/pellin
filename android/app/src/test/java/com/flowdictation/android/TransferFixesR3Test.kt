package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Round 3 transfer/store fixes: R3-06 (the settings import count only
 * credits values applied as written), R3-07 (an unknown settings-file
 * version is refused whole; keys outside the curated table are ignored
 * per key), R3-08 (history entries missing id or date are refused, not
 * manufactured), R3-09 (the vocabulary↔snippet one-namespace check),
 * R3-10/R3-11 (the bulk note export only claims audio it wrote, and
 * never plans a still-recording note's header-only audio), R3-18 (a
 * whitespace-only snippet expansion is refused), R3-19 (the Developer
 * diagnostics switch is neither exported nor imported — it is set only
 * through its consent dialog).
 */
class TransferFixesR3Test {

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

    // ---- R3-19: the diagnostics switch never travels in a file ----

    @Test fun settingsExportNeverContainsTheDiagnosticsSwitch() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.devDiagnosticsEnabled = true
        val text = SettingsTransfer.encode(prefs.snapshot())
        assertFalse(text.contains("dev_diagnostics_enabled"))
        assertFalse(SettingsTransfer.decode(text).values.containsKey("dev_diagnostics_enabled"))
        // And the snapshot itself no longer carries it.
        assertFalse(prefs.snapshot().containsKey("dev_diagnostics_enabled"))
    }

    @Test fun settingsFileWithDiagnosticsSwitchAppliesEverythingExceptThatKey() {
        // Mirrors the consent-key exclusion test: the file's other
        // values apply; the switch stays where this phone had it.
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "dev_diagnostics_enabled": true,
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertEquals(1, decoded.ignored)

        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(1, prefs.applySnapshot(decoded.values))
        assertTrue(prefs.holdToTalk)
        assertFalse(prefs.devDiagnosticsEnabled)

        // Handed the key directly, applySnapshot still refuses it.
        val direct = Prefs(FakeSharedPreferences())
        assertEquals(0, direct.applySnapshot(mapOf("dev_diagnostics_enabled" to true)))
        assertFalse(direct.devDiagnosticsEnabled)
    }

    // ---- R3-07: version gate + per-key ignore ----

    @Test fun unknownFutureVersionIsRefusedWhole() {
        assertThrows(Exception::class.java) {
            SettingsTransfer.decode("""{"format":"pellin-settings","version":2,"values":{"hold_to_talk":true}}""")
        }
        assertThrows(Exception::class.java) {
            SettingsTransfer.decode("""{"format":"pellin-settings","values":{"hold_to_talk":true}}""")
        }
        // The refusal is the unreadable-file refusal: nothing decodes.
        try {
            SettingsTransfer.decode("""{"format":"pellin-settings","version":99,"values":{}}""")
            fail("accepted a future version")
        } catch (e: IllegalArgumentException) {
            assertEquals("Not a Pellin settings file.", e.message)
        }
    }

    @Test fun keysOutsideTheCuratedTableAreIgnoredPerKey() {
        val json = """
            {"format":"pellin-settings","version":1,"values":{
              "last_dictation_timing": "fast",
              "recent_target_packages": ["com.example"],
              "some_future_key": true,
              "hold_to_talk": true
            }}
        """.trimIndent()
        val decoded = SettingsTransfer.decode(json)
        assertEquals(mapOf<String, Any?>("hold_to_talk" to true), decoded.values)
        assertEquals(3, decoded.ignored)
    }

    // ---- R3-06: the count credits only values applied as written ----

    @Test fun setterReplacedValuesAreNotCountedAsApplied() {
        val prefs = Prefs(FakeSharedPreferences())
        // BUG-2: the size is served by BubbleControlsPrefs now, so the
        // count is the two stores' counts summed, as in SettingsActivity.
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        val applied = prefs.applySnapshot(
            mapOf(
                "theme_mode" to "neon",
                "idle_unload_minutes" to 7,
                "history_retention_days" to 45,
                "phrase_splitter_mode" to "bogus",
            ),
        ) + controls.applySnapshot(mapOf("bubble_size_dp" to 999))
        assertEquals(0, applied)
        // The setters' own values stand, exactly as before the fix.
        assertEquals(160, controls.bubbleSizeDp)
        assertEquals(Prefs.THEME_MODE_LIGHT, prefs.themeMode)
        assertEquals(2, prefs.idleUnloadMinutes)
        assertEquals(0, prefs.historyRetentionDays)
        assertEquals(PhraseSplitterMode.ON, prefs.phraseSplitterMode)
    }

    @Test fun valuesAppliedAsWrittenAreCounted() {
        val prefs = Prefs(FakeSharedPreferences())
        // BUG-2: the size counts through its new owner, BubbleControlsPrefs.
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        val applied = prefs.applySnapshot(
            mapOf(
                "theme_mode" to Prefs.THEME_MODE_DARK,
                "idle_unload_minutes" to 5,
                "history_retention_days" to 30,
                "phrase_splitter_mode" to "relaxed",
                "hold_to_talk" to true,
            ),
        ) + controls.applySnapshot(mapOf("bubble_size_dp" to 90))
        assertEquals(6, applied)
        assertEquals(90, controls.bubbleSizeDp)
        assertEquals(Prefs.THEME_MODE_DARK, prefs.themeMode)
        assertEquals(5, prefs.idleUnloadMinutes)
        assertEquals(30, prefs.historyRetentionDays)
        assertEquals(PhraseSplitterMode.RELAXED, prefs.phraseSplitterMode)
        assertTrue(prefs.holdToTalk)
    }

    @Test fun mixedFileCountsOnlyTheAsWrittenValues() {
        val prefs = Prefs(FakeSharedPreferences())
        // BUG-2: the clamped size is served (and not counted) by
        // BubbleControlsPrefs; the theme still counts through Prefs.
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        val applied = prefs.applySnapshot(
            mapOf("theme_mode" to Prefs.THEME_MODE_DARK),
        ) + controls.applySnapshot(mapOf("bubble_size_dp" to 999))
        assertEquals(1, applied)
        assertEquals(160, controls.bubbleSizeDp)
    }

    @Test fun unknownAppStyleIdIsNotCountedAsApplied() {
        val prefs = Prefs(FakeSharedPreferences())
        val applied = prefs.applySnapshot(
            mapOf("app_style_overrides" to mapOf("com.example" to "no-such-style")),
        )
        assertEquals(0, applied)
        // The unknown id still clears the override, as it always did.
        assertEquals(null, prefs.appStyleOverride("com.example"))
    }

    @Test fun bubbleAppearanceFallbackIsNotCountedAsApplied() {
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        assertEquals(0, controls.applySnapshot(mapOf("bubble_appearance" to "GLOWING")))
        assertEquals(BubbleAppearance.SOFT_TINT, controls.appearance)
        assertEquals(1, controls.applySnapshot(mapOf("bubble_appearance" to "CLEAR")))
        assertEquals(BubbleAppearance.CLEAR, controls.appearance)
    }

    // ---- R3-08: no manufactured history entries ----

    @Test fun historyEntryMissingIdOrDateIsRefused() {
        assertThrows(Exception::class.java) {
            HistoryJson.parse("""[{"timestampMs":5000,"text":"spoken words"}]""")
        }
        assertThrows(Exception::class.java) {
            HistoryJson.parse("""[{"id":7,"text":"spoken words"}]""")
        }
        assertThrows(Exception::class.java) {
            HistoryJson.parse("""[{"text":"spoken words"}]""")
        }
        // One bad entry refuses the file; the good entry is not imported.
        assertThrows(Exception::class.java) {
            HistoryJson.parse(
                """[{"id":1,"timestampMs":1000,"text":"good"},{"timestampMs":2000,"text":"bad"}]""",
            )
        }
    }

    @Test fun historyEntryWithIdAndDateStillParsesWithLegacyDefaults() {
        val parsed = HistoryJson.parse("""[{"id":7,"timestampMs":5000,"text":"spoken words"}]""")
        assertEquals(1, parsed.size)
        assertEquals(7L, parsed.single().id)
        assertEquals(5_000L, parsed.single().timestampMs)
        assertEquals("spoken words", parsed.single().text)
    }

    // ---- R3-09: the one-namespace check itself ----

    @Test fun vocabularySnippetClashIsRefusedForTermsAndAliasesInAnyCase() {
        val entries = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        // A trigger matching the term.
        assertThrows(IllegalArgumentException::class.java) {
            VocabularyText.requireNoSnippetClash(entries, listOf("northstar"))
        }
        // A trigger matching an alias.
        assertThrows(IllegalArgumentException::class.java) {
            VocabularyText.requireNoSnippetClash(entries, listOf("North Star"))
        }
        // No clash: passes, and an empty trigger set always passes.
        VocabularyText.requireNoSnippetClash(entries, listOf("my email"))
        VocabularyText.requireNoSnippetClash(entries, emptyList())
    }

    // ---- R3-10 / R3-11: the note export claims only what it wrote ----

    private fun note(id: Long, state: NoteTranscriptionState) = VoiceNote(
        id = id,
        createdMs = 1_700_000_000_000L + id * 60_000,
        durationMs = 60_000,
        title = "Team meeting",
        audioFileName = NoteDocument.audioFileName(id),
        documentFileName = null,
        state = state,
    )

    @Test fun recordingNotePlansNoAudioEvenWhenAFileExists() {
        val plan = NoteBulkExport.plan(listOf(note(1, NoteTranscriptionState.RECORDING))) { true }
        assertTrue(plan.entries.isEmpty())
        assertEquals(0, plan.exportedNotes)
        assertEquals(1, plan.stillTranscribing)
        assertEquals(0, plan.stillTranscribingWithAudio)
        assertEquals(
            "No voice notes were exported. 1 note is still transcribing.",
            NoteBulkExport.completionMessage(plan),
        )
    }

    @Test fun stillTranscribingNoteWithoutAudioOnDiskIsNotClaimedAsIncluded() {
        val plan = NoteBulkExport.plan(
            listOf(note(1, NoteTranscriptionState.PENDING), note(2, NoteTranscriptionState.TRANSCRIBING)),
        ) { note -> note.id == 1L }
        assertEquals(2, plan.stillTranscribing)
        assertEquals(1, plan.stillTranscribingWithAudio)
        assertEquals(
            "Exported 1 note. 2 notes are still transcribing — audio is included for 1 of them.",
            NoteBulkExport.completionMessage(plan),
        )
    }

    @Test fun stillTranscribingNotesWithNoAudioPlannedClaimNoAudio() {
        val plan = NoteBulkExport.plan(
            listOf(note(1, NoteTranscriptionState.PENDING), note(2, NoteTranscriptionState.RECORDING)),
        ) { false }
        assertEquals(2, plan.stillTranscribing)
        assertEquals(0, plan.stillTranscribingWithAudio)
        assertEquals(
            "No voice notes were exported. 2 notes are still transcribing.",
            NoteBulkExport.completionMessage(plan),
        )
    }

    // ---- R3-18: whitespace-only expansions are refused ----

    @Test fun whitespaceOnlySnippetExpansionIsRefused() {
        listOf("   ", "\n\n", " \n ", "\t").forEach { blank ->
            assertThrows(IllegalArgumentException::class.java) {
                SnippetText.normalize(SnippetEntry("trigger", blank))
            }
        }
    }

    @Test fun snippetExpansionLengthIsMeasuredOnTheTrimmedText() {
        // Padding does not eat into the limit; the stored value is verbatim.
        val padded = "  " + "x".repeat(1_000) + "  "
        assertEquals(padded, SnippetText.normalize(SnippetEntry("trigger", padded)).expansion)
        // But 1,001 real characters still refuse.
        assertThrows(IllegalArgumentException::class.java) {
            SnippetText.normalize(SnippetEntry("trigger", "x".repeat(1_001)))
        }
    }
}
