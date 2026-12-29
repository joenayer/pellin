package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEED-6: cleanup style presets (Off / Light / Standard, with
 * More paragraphs modelled but inert — see [CleanupStyle]).
 *
 * The load-bearing pins:
 *  - migration: a stored cleanup boolean maps to its preset
 *    (on = Standard, off = Off) with byte-identical pipeline output
 *    on the corpus below, in both pipeline branches;
 *  - Light is Standard stopped early: it removes fillers and nothing
 *    else, so on filler-free input it changes nothing Standard would
 *    have changed, and on filler-only input the two agree;
 *  - More paragraphs runs as Standard today, pinned as such rather
 *    than left as an accident;
 *  - the preset round-trips through settings transfer, and a
 *    boolean-only file from an older build imports as its preset.
 *
 * Corpus inputs are drawn from the behaviours PromptCleanupTest and
 * PromptCleanupV2Test already pin, so every expected string here is
 * an output the shipped stages provably produce.
 */
class CleanupStylePresetsTest {

    private val prose = FieldClassification(FieldKind.PROSE, true)
    private val notes = Destination("com.example.app", prose, WritingStyle.NOTES, "", "")

    private val fillerInput = "Um, I think, uh, we should go."
    private val restartInput = "I I think we we should send it send it tomorrow."
    private val cutoffInput = "I was— I was going to call you."
    private val discourseInput = "So basically, you know, I mean, like, send  this , please."
    private val correctionInput = "the blue box, no, the red box."
    private val codeInput = "val uh = 12\nprintln(uh)"
    private val corpus = listOf(fillerInput, restartInput, discourseInput, correctionInput, codeInput)

    private fun run(raw: String, settings: PipelineSettings): String =
        FormattingPipeline.run(raw, emptyList(), settings, notes).text

    // ---- The enum and the legacy mapping ----

    @Test fun idsRoundTripAndUnknownFallsBackToStandard() {
        CleanupStyle.entries.forEach { assertEquals(it, CleanupStyle.fromId(it.id)) }
        assertEquals(CleanupStyle.STANDARD, CleanupStyle.fromId("bogus"))
        assertEquals(CleanupStyle.STANDARD, CleanupStyle.fromId(null))
    }

    @Test fun legacyMappingIsOnStandardOffOff() {
        assertEquals(CleanupStyle.STANDARD, CleanupStyle.fromLegacy(true))
        assertEquals(CleanupStyle.OFF, CleanupStyle.fromLegacy(false))
        assertTrue(CleanupStyle.STANDARD.cleanupEnabled)
        assertTrue(CleanupStyle.LIGHT.cleanupEnabled)
        assertFalse(CleanupStyle.OFF.cleanupEnabled)
    }

    @Test fun unsetCallersDeriveThePresetFromTheBoolean() {
        assertEquals(CleanupStyle.OFF, PipelineSettings().effectiveCleanupStyle)
        assertEquals(CleanupStyle.STANDARD, PipelineSettings(cleanup = true).effectiveCleanupStyle)
        // A copy that flips only the boolean still turns cleanup on, as
        // it did before presets existed.
        assertEquals(
            CleanupStyle.STANDARD,
            PipelineSettings().copy(cleanup = true).effectiveCleanupStyle,
        )
        assertEquals(
            CleanupStyle.LIGHT,
            PipelineSettings(cleanup = true, cleanupStyle = CleanupStyle.LIGHT).effectiveCleanupStyle,
        )
    }

    // ---- PromptCleanup stage selection ----

    @Test fun lightRemovesFillersAndNothingElse() {
        assertEquals("I think we should go.", PromptCleanup.clean(fillerInput, style = CleanupStyle.LIGHT))
        // No fillers in these inputs, so Light is the identity — while
        // Standard (pinned in PromptCleanupTest / V2) changes all three.
        assertEquals(restartInput, PromptCleanup.clean(restartInput, style = CleanupStyle.LIGHT))
        assertEquals(correctionInput, PromptCleanup.clean(correctionInput, style = CleanupStyle.LIGHT))
        // (Since the fidelity fix, Standard leaves restartInput
        // unchanged too: repeated words survive every preset.)
        // The spacing tidy is a Standard stage: Light leaves the double
        // space and the space before the comma exactly as spoken.
        assertEquals("send  this , please.", PromptCleanup.clean(discourseInput, style = CleanupStyle.LIGHT))
    }

    @Test fun lightAgreesWithStandardWhereOnlyFillersAreAtStake() {
        assertEquals(
            PromptCleanup.clean(fillerInput, style = CleanupStyle.STANDARD),
            PromptCleanup.clean(fillerInput, style = CleanupStyle.LIGHT),
        )
        assertEquals("the red box.", PromptCleanup.clean(correctionInput, style = CleanupStyle.STANDARD))
        assertEquals("send this, please.", PromptCleanup.clean(discourseInput, style = CleanupStyle.STANDARD))
    }

    @Test fun lightHonoursTheCallersCapitalizationContract() {
        val raw = "um, send it. then wait."
        assertEquals(
            "Send it. Then wait.",
            PromptCleanup.clean(raw, capitalizeSentences = true, style = CleanupStyle.LIGHT),
        )
        assertEquals(
            PromptCleanup.clean(raw, capitalizeSentences = true, style = CleanupStyle.STANDARD),
            PromptCleanup.clean(raw, capitalizeSentences = true, style = CleanupStyle.LIGHT),
        )
    }

    @Test fun standardIsTheDefaultAndMoreParagraphsRunsAsStandard() {
        corpus.forEach { raw ->
            assertEquals(PromptCleanup.clean(raw, style = CleanupStyle.STANDARD), PromptCleanup.clean(raw))
            assertEquals(
                PromptCleanup.clean(raw, style = CleanupStyle.STANDARD),
                PromptCleanup.clean(raw, style = CleanupStyle.MORE_PARAGRAPHS),
            )
        }
    }

    // ---- Pipeline behaviour per preset ----

    @Test fun settingsExamplesAreTruePipelineOutputs() {
        // The before/after pairs printed in the Settings explanation
        // (strings.xml cleanup_explanation), run through the real
        // pipeline in both branches so the copy cannot drift from the
        // stages it describes.
        for (formatting in listOf(true, false)) {
            val light = PipelineSettings(formatting = formatting, commands = true, cleanup = true, cleanupStyle = CleanupStyle.LIGHT)
            val standard = PipelineSettings(formatting = formatting, commands = true, cleanup = true, cleanupStyle = CleanupStyle.STANDARD)
            assertEquals("I think we should go.", run(fillerInput, light))
            assertEquals("I was going to call you.", run(cutoffInput, standard))
            assertEquals(cutoffInput, run(cutoffInput, light))
            // Fidelity fix: the old Standard example was the repeated-
            // words sentence; repeats now survive every preset, so it
            // is pinned here as a survival case instead.
            assertEquals(restartInput, run(restartInput, standard))
            assertEquals(restartInput, run(restartInput, light))
        }
    }

    @Test fun moreParagraphsMatchesStandardThroughThePipeline() {
        corpus.forEach { raw ->
            for (formatting in listOf(true, false)) {
                val standard = PipelineSettings(formatting = formatting, commands = true, cleanup = true, cleanupStyle = CleanupStyle.STANDARD)
                val more = PipelineSettings(formatting = formatting, commands = true, cleanup = true, cleanupStyle = CleanupStyle.MORE_PARAGRAPHS)
                assertEquals(run(raw, standard), run(raw, more))
            }
        }
    }

    @Test fun presetStillWithheldForANonEnglishTake() {
        val raw = "Wir treffen uns um drei Uhr"
        val german = PipelineSettings(
            formatting = false, commands = true, cleanup = true,
            language = "de", cleanupStyle = CleanupStyle.STANDARD,
        )
        assertEquals(raw, FormattingPipeline.run(raw, emptyList(), german, null).text)
    }

    // ---- Migration: byte-identical output for existing installs ----

    @Test fun migrationMapsStoredBooleansToTheirPresets() {
        assertEquals(
            PipelineSettings(true, true, false),
            FormattingMigration.settings(null, null, null),
        )
        assertEquals(
            CleanupStyle.STANDARD,
            FormattingMigration.settings(null, null, true).effectiveCleanupStyle,
        )
        assertEquals(
            CleanupStyle.OFF,
            FormattingMigration.settings(null, null, false).effectiveCleanupStyle,
        )
        // Once a preset is stored it governs, whatever the boolean says.
        val light = FormattingMigration.settings(null, null, true, storedCleanupStyle = CleanupStyle.LIGHT)
        assertEquals(CleanupStyle.LIGHT, light.effectiveCleanupStyle)
        assertTrue(light.cleanup)
        val off = FormattingMigration.settings(null, null, true, storedCleanupStyle = CleanupStyle.OFF)
        assertEquals(CleanupStyle.OFF, off.effectiveCleanupStyle)
        assertFalse(off.cleanup)
    }

    @Test fun migratedSettingsAreByteIdenticalToTheBooleanOnesOnTheCorpus() {
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        val inputs = corpus + "um, north star. new line three kids"
        for (formatting in listOf(true, false)) {
            for (on in listOf(true, false)) {
                val booleanSettings = PipelineSettings(formatting = formatting, commands = true, cleanup = on)
                val migrated = FormattingMigration.settings(formatting, true, on)
                assertEquals(booleanSettings, migrated)
                inputs.forEach { raw ->
                    val expected = FormattingPipeline.run(raw, vocabulary, booleanSettings, notes)
                    val actual = FormattingPipeline.run(raw, vocabulary, migrated, notes)
                    assertEquals(expected.text, actual.text)
                    assertEquals(expected.disposition, actual.disposition)
                }
            }
        }
    }

    // ---- Prefs: derivation, storage, pipeline wiring ----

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

    @Test fun prefsDeriveThePresetFromTheStoredBooleanUntilTheKeyExists() {
        val fresh = Prefs(FakeSharedPreferences())
        assertEquals(CleanupStyle.OFF, fresh.cleanupStyle)
        assertEquals(CleanupStyle.OFF, fresh.pipelineSettings.effectiveCleanupStyle)

        val onFake = FakeSharedPreferences()
        onFake.values["cleanup_prompt"] = true
        val on = Prefs(onFake)
        assertEquals(CleanupStyle.STANDARD, on.cleanupStyle)
        assertEquals(CleanupStyle.STANDARD, on.pipelineSettings.effectiveCleanupStyle)

        val offFake = FakeSharedPreferences()
        offFake.values["cleanup_prompt"] = false
        assertEquals(CleanupStyle.OFF, Prefs(offFake).cleanupStyle)
    }

    @Test fun writingAPresetStoresItsIdAndKeepsTheBooleanInStep() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        prefs.cleanupStyle = CleanupStyle.LIGHT
        assertEquals("light", fake.values["cleanup_style"])
        assertEquals(true, fake.values["cleanup_prompt"])
        assertTrue(prefs.cleanupPrompt)
        assertEquals(CleanupStyle.LIGHT, prefs.pipelineSettings.effectiveCleanupStyle)

        prefs.cleanupStyle = CleanupStyle.OFF
        assertEquals("off", fake.values["cleanup_style"])
        assertEquals(false, fake.values["cleanup_prompt"])
        assertFalse(prefs.cleanupPrompt)
    }

    // ---- Settings transfer ----

    @Test fun cleanupStyleIsACuratedStringKeyAndRoundTripsThroughTheCodec() {
        val specs = SettingsTransfer.KEYS.associateBy { it.key }
        assertEquals(SettingsTransfer.Kind.STRING, specs["cleanup_style"]?.kind)
        assertEquals(SettingsTransfer.Kind.BOOLEAN, specs["cleanup_prompt"]?.kind)

        CleanupStyle.entries.forEach { style ->
            val decoded = SettingsTransfer.decode(
                SettingsTransfer.encode(mapOf("cleanup_style" to style.id)),
            )
            assertEquals(0, decoded.ignored)
            assertEquals(style.id, decoded.values["cleanup_style"])
        }
        // A wrong-typed preset is ignored per key, never fatal.
        val bad = SettingsTransfer.decode(
            """{"format":"pellin-settings","version":1,"values":{"cleanup_style":3}}""",
        )
        assertEquals(1, bad.ignored)
        assertFalse(bad.values.containsKey("cleanup_style"))
    }

    @Test fun presetRoundTripsThroughExportImport() {
        val source = Prefs(FakeSharedPreferences())
        source.cleanupStyle = CleanupStyle.LIGHT
        val text = SettingsTransfer.encode(source.snapshot())
        assertTrue(text.contains("cleanup_style"))

        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(SettingsTransfer.decode(text).values)
        assertEquals(CleanupStyle.LIGHT, target.cleanupStyle)
        assertTrue(target.cleanupPrompt)
        assertEquals("light", target.snapshot()["cleanup_style"])
        assertEquals(CleanupStyle.LIGHT, target.pipelineSettings.effectiveCleanupStyle)
    }

    @Test fun booleanOnlyFileFromAnOlderBuildImportsAsItsPreset() {
        val json = """{"format":"pellin-settings","version":1,"values":{"cleanup_prompt":true}}"""
        val target = Prefs(FakeSharedPreferences())
        assertEquals(1, target.applySnapshot(SettingsTransfer.decode(json).values))
        assertEquals(CleanupStyle.STANDARD, target.cleanupStyle)
        assertEquals("standard", target.snapshot()["cleanup_style"])
    }

    @Test fun presetGovernsWhenAFileCarriesBothKeys() {
        val target = Prefs(FakeSharedPreferences())
        val applied = target.applySnapshot(
            mapOf<String, Any?>("cleanup_prompt" to false, "cleanup_style" to "light"),
        )
        assertEquals(CleanupStyle.LIGHT, target.cleanupStyle)
        // The boolean disagreed with the preset, so only the preset
        // counts as applied — the honest count (R3-06 discipline).
        assertEquals(1, applied)
        assertTrue(target.cleanupPrompt)
    }

    @Test fun singlePresetKeyAppliesAndCounts() {
        val target = Prefs(FakeSharedPreferences())
        assertEquals(1, target.applySnapshot(mapOf("cleanup_style" to "standard")))
        assertEquals(CleanupStyle.STANDARD, target.cleanupStyle)
    }
}
