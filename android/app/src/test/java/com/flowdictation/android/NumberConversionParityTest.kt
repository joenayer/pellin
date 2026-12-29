package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Formatter parity for the fidelity fix (2026-11): the Android
 * formatting stack performed the same context-blind number
 * conversions the desktop formatter was convicted of in the
 * 2026-11-03 diagnosis, plus the same silent duplicate-phrase
 * deletion (in [PromptCleanup]). These pins mirror the desktop
 * fix's verbatim cases and its three-way setting — full /
 * restricted / off, default restricted at the app layer — and pin
 * repeats surviving cleanup.
 */
class NumberConversionParityTest {

    private val prose = FieldClassification(FieldKind.PROSE, true)
    private val notes = Destination("com.example.app", prose, WritingStyle.NOTES, "", "")

    private fun formatted(raw: String, mode: NumberConversion): String =
        NumberFormatter.format(raw, emptyList(), mode)

    private fun engine(raw: String, settings: FormattingEngine.Settings): String =
        FormattingEngine.format(
            FormattingEngine.Request(raw, "notes", FormattingEngine.Field(safeMultiline = true), settings),
        ).text

    // ---- The desktop formatter's verbatim convictions ----

    @Test fun restrictedKeepsTheConvictedSentencesVerbatim() {
        // Desktop deliveries, diagnosis 2026-11-03: "not one long one"
        // -> "not 1 long 1"; "T three" -> "T 3"; "five by seven" ->
        // "five by 7" (half-converted). Restricted keeps the words —
        // and converts the dimension span whole, or not at all.
        assertEquals("not one long one", formatted("not one long one", NumberConversion.RESTRICTED))
        assertEquals("T three", formatted("T three", NumberConversion.RESTRICTED))
        assertEquals("5 by 7", formatted("five by seven", NumberConversion.RESTRICTED))
        assertEquals(
            "shift from one agent to the next",
            formatted("shift from one agent to the next", NumberConversion.RESTRICTED),
        )
        assertEquals("one at a time", formatted("one at a time", NumberConversion.RESTRICTED))
        assertEquals(
            "we counted three damaged cases",
            formatted("we counted three damaged cases", NumberConversion.RESTRICTED),
        )
        assertEquals(
            "answer the same question three times",
            formatted("answer the same question three times", NumberConversion.RESTRICTED),
        )
        assertEquals("the first layer", formatted("the first layer", NumberConversion.RESTRICTED))
        assertEquals("one by one", formatted("one by one", NumberConversion.RESTRICTED))
    }

    @Test fun restrictedStillConvertsAnchoredSpans() {
        assertEquals("24", formatted("twenty four", NumberConversion.RESTRICTED))
        assertEquals(
            "105 people came",
            formatted("one hundred and five people came", NumberConversion.RESTRICTED),
        )
        assertEquals(
            "the truck arrived 2 hours late",
            formatted("the truck arrived two hours late", NumberConversion.RESTRICTED),
        )
        assertEquals(
            "30 minutes before sunset",
            formatted("thirty minutes before sunset", NumberConversion.RESTRICTED),
        )
        assertEquals("it costs $5", formatted("it costs five dollars", NumberConversion.RESTRICTED))
        assertEquals("grew by 2%", formatted("grew by two percent", NumberConversion.RESTRICTED))
        assertEquals("version 2.3", formatted("version two point three", NumberConversion.RESTRICTED))
        assertEquals("5 by 7 inches", formatted("five by seven inches", NumberConversion.RESTRICTED))
        assertEquals(
            "Twenty One Pilots announced a tour",
            formatted("Twenty One Pilots announced a tour", NumberConversion.RESTRICTED),
        )
    }

    @Test fun fullKeepsThePreFixBehaviour() {
        assertEquals("not 1 long 1", formatted("not one long one", NumberConversion.FULL))
        assertEquals("T 3", formatted("T three", NumberConversion.FULL))
        assertEquals(
            "we counted 3 damaged cases",
            formatted("we counted three damaged cases", NumberConversion.FULL),
        )
        assertEquals("the 1st layer", formatted("the first layer", NumberConversion.FULL))
        assertEquals("5 by 7", formatted("five by seven", NumberConversion.FULL))
    }

    @Test fun offNeverRewritesNumberWords() {
        assertEquals(
            "twenty four dollars and five percent",
            formatted("twenty four dollars and five percent", NumberConversion.OFF),
        )
        assertEquals("five by seven", formatted("five by seven", NumberConversion.OFF))
        assertEquals("meet at five pm", formatted("meet at five pm", NumberConversion.OFF))
    }

    // ---- Engine and pipeline threading ----

    @Test fun engineAppliesTheThreadedStrength() {
        val restricted = FormattingEngine.Settings(numberConversion = NumberConversion.RESTRICTED)
        assertEquals(
            "I have three kids and $20.",
            engine("I have three kids and twenty dollars.", restricted),
        )
        assertEquals("The rug is 5 by 7.", engine("The rug is five by seven.", restricted))
        assertEquals("Use the T three.", engine("Use the T three.", restricted))
        // The engine's own default stays FULL: the golden and parity
        // corpora pin that layer byte-for-byte, exactly as the
        // cleanup preset's engine default stayed STANDARD.
        assertEquals(
            "I have 3 kids and $20.",
            engine("I have three kids and twenty dollars.", FormattingEngine.Settings()),
        )
        val off = FormattingEngine.Settings(numberConversion = NumberConversion.OFF)
        assertEquals(
            "I have three kids and twenty dollars.",
            engine("I have three kids and twenty dollars.", off),
        )
    }

    @Test fun pipelineDefaultsToRestrictedAndHonoursTheChoice() {
        val raw = "I have three kids. It costs twenty dollars."
        assertEquals(
            "I have three kids. It costs $20.",
            FormattingPipeline.run(raw, emptyList(), PipelineSettings(), notes).text,
        )
        assertEquals(
            "I have 3 kids. It costs $20.",
            FormattingPipeline.run(
                raw, emptyList(),
                PipelineSettings(numberConversion = NumberConversion.FULL), notes,
            ).text,
        )
        assertEquals(
            raw,
            FormattingPipeline.run(
                raw, emptyList(),
                PipelineSettings(numberConversion = NumberConversion.OFF), notes,
            ).text,
        )
        assertEquals(NumberConversion.RESTRICTED, PipelineSettings().numberConversion)
        assertEquals(
            NumberConversion.RESTRICTED,
            FormattingMigration.settings(null, null, null).numberConversion,
        )
    }

    // ---- Repeats are the speaker's words ----

    @Test fun repeatsSurviveTheCleanupStageAndTheLegacyPipeline() {
        // Desktop convictions, same shapes: "that was that was"
        // deleted to "that was"; "and and" deleted to "and".
        assertEquals(
            "the response that was that was captured",
            PromptCleanup.clean("the response that was that was captured", style = CleanupStyle.STANDARD),
        )
        assertEquals(
            "we need and and tell me",
            PromptCleanup.clean("we need and and tell me", style = CleanupStyle.STANDARD),
        )
        // The legacy caller capitalises sentences explicitly; the
        // repeats themselves survive untouched.
        assertEquals(
            "The response that was that was captured",
            TranscriptProcessing.process(
                "the response that was that was captured", emptyList(),
                commands = false, style = CleanupStyle.STANDARD,
            ),
        )
    }

    // ---- The setting itself ----

    @Test fun idsRoundTripAndUnknownFallsBackToRestricted() {
        NumberConversion.entries.forEach { assertEquals(it, NumberConversion.fromId(it.id)) }
        assertEquals(NumberConversion.RESTRICTED, NumberConversion.fromId("bogus"))
        assertEquals(NumberConversion.RESTRICTED, NumberConversion.fromId(null))
    }

    @Test fun prefsDefaultToRestrictedAndStoreTheChoice() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        assertEquals(NumberConversion.RESTRICTED, prefs.numberConversion)
        assertEquals(NumberConversion.RESTRICTED, prefs.pipelineSettings.numberConversion)
        prefs.numberConversion = NumberConversion.FULL
        assertEquals("full", fake.values["number_conversion"])
        assertEquals(NumberConversion.FULL, prefs.pipelineSettings.numberConversion)
        prefs.numberConversion = NumberConversion.OFF
        assertEquals(NumberConversion.OFF, Prefs(fake).numberConversion)
    }

    @Test fun numberConversionRoundTripsThroughSettingsTransfer() {
        val specs = SettingsTransfer.KEYS.associateBy { it.key }
        assertEquals(SettingsTransfer.Kind.STRING, specs["number_conversion"]?.kind)

        val source = Prefs(FakeSharedPreferences())
        source.numberConversion = NumberConversion.FULL
        val text = SettingsTransfer.encode(source.snapshot())
        assertTrue(text.contains("number_conversion"))

        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(SettingsTransfer.decode(text).values)
        assertEquals(NumberConversion.FULL, target.numberConversion)
        assertEquals("full", target.snapshot()["number_conversion"])
    }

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
}
