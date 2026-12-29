package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I-086 (C18): language picker labels are display names, and "Auto" is an
 * opt-in option offered only when the active model can actually detect a
 * language. Most models in the catalog are English-only, so Auto is never
 * offered for them, a stored "Auto" falls back to the model's single
 * language (never an error, never a fake detection request), and the
 * default path resolves to exactly the language the transcriber has
 * always received ("en"). Whisper Base (multilingual) is the exception
 * that resolves for real; it is pinned at the end of this class.
 */
class LanguagePolicyBatchETest {

    private fun spec(kind: ModelKind, languages: List<String>) = ModelSpec(
        id = "test-spec", displayName = "Test", kind = kind,
        downloadUrl = "", approxSizeMb = 1, blurb = "", license = "MIT",
        languages = languages,
    )

    private val englishWhisper = spec(ModelKind.WHISPER, listOf("en"))
    private val multiWhisper = spec(ModelKind.WHISPER, listOf("en", "es", "de"))

    @Test
    fun pickerLabelsAreDisplayNamesNotCodes() {
        assertEquals("English", LanguagePolicy.displayName("en"))
        assertEquals("Spanish", LanguagePolicy.displayName("es"))
        assertEquals("German", LanguagePolicy.displayName("de"))
        assertEquals("Auto", LanguagePolicy.displayName(LanguagePolicy.AUTO))
    }

    @Test
    fun autoIsOfferedOnlyForMultilingualModels() {
        assertEquals(
            listOf(LanguagePolicy.AUTO, "en", "es", "de"),
            LanguagePolicy.optionsFor(multiWhisper),
        )
        // Every English-only shipped catalog model: no Auto anywhere.
        // Multilingual specs offer Auto first, then their languages.
        ModelCatalog.models.forEach { shipped ->
            if (shipped.languages.size == 1) {
                assertFalse(LanguagePolicy.optionsFor(shipped).contains(LanguagePolicy.AUTO))
                assertEquals(listOf("en"), LanguagePolicy.optionsFor(shipped))
            } else {
                assertEquals(
                    listOf(LanguagePolicy.AUTO) + shipped.languages,
                    LanguagePolicy.optionsFor(shipped),
                )
            }
        }
    }

    @Test
    fun autoOffPathIsIdenticalToToday() {
        // Default stored value is the fixed language the app has always used;
        // it resolves to "en" for every shipped spec, multilingual included
        // (English is in every shipped language list).
        ModelCatalog.models.forEach { shipped ->
            assertEquals("en", LanguagePolicy.resolve("en", shipped))
            assertEquals("en", LanguagePolicy.whisperLanguage("en", shipped))
        }
        assertEquals("es", LanguagePolicy.resolve("es", multiWhisper))
        assertEquals("es", LanguagePolicy.whisperLanguage("es", multiWhisper))
    }

    @Test
    fun autoOnPassesTheDetectionRequestThrough() {
        // sherpa-onnx Whisper auto-detects when its language is empty.
        assertEquals(LanguagePolicy.AUTO, LanguagePolicy.resolve(LanguagePolicy.AUTO, multiWhisper))
        assertEquals("", LanguagePolicy.whisperLanguage(LanguagePolicy.AUTO, multiWhisper))
    }

    @Test
    fun storedAutoOnAMonolingualModelFallsBackAndNeverErrors() {
        assertEquals("en", LanguagePolicy.resolve(LanguagePolicy.AUTO, englishWhisper))
        assertEquals("en", LanguagePolicy.whisperLanguage(LanguagePolicy.AUTO, englishWhisper))
    }

    @Test
    fun unknownStoredLanguageFallsBackToTheModelsLanguage() {
        assertEquals("en", LanguagePolicy.resolve("fr", englishWhisper))
        assertEquals("en", LanguagePolicy.whisperLanguage("fr", englishWhisper))
    }

    @Test
    fun detectedLanguageIsRecordedOnlyWhenAutoActuallyRan() {
        assertEquals("es", LanguagePolicy.detectedToRecord(LanguagePolicy.AUTO, multiWhisper, "es"))
        assertNull(LanguagePolicy.detectedToRecord("en", multiWhisper, "es"))
        assertNull(LanguagePolicy.detectedToRecord(LanguagePolicy.AUTO, multiWhisper, ""))
        assertNull(LanguagePolicy.detectedToRecord(LanguagePolicy.AUTO, multiWhisper, null))
        // Stored Auto on an English-only model fell back: nothing detected.
        assertNull(LanguagePolicy.detectedToRecord(LanguagePolicy.AUTO, englishWhisper, "es"))
    }

    @Test
    fun shippedWhisperBaseResolvesAutoAndChosenLanguagesForReal() {
        val base = ModelCatalog.spec("whisper-base")!!
        // Auto resolves to the detection request: resolve keeps AUTO,
        // and the string handed to sherpa-onnx Whisper is "".
        assertEquals(LanguagePolicy.AUTO, LanguagePolicy.resolve(LanguagePolicy.AUTO, base))
        assertEquals("", LanguagePolicy.whisperLanguage(LanguagePolicy.AUTO, base))
        // A chosen language in the model's set passes straight through.
        assertEquals("de", LanguagePolicy.resolve("de", base))
        assertEquals("de", LanguagePolicy.whisperLanguage("de", base))
        // The English-only sibling still forces English for every value.
        val baseEn = ModelCatalog.spec("whisper-base.en")!!
        assertEquals("en", LanguagePolicy.resolve(LanguagePolicy.AUTO, baseEn))
        assertEquals("en", LanguagePolicy.whisperLanguage(LanguagePolicy.AUTO, baseEn))
        assertEquals("en", LanguagePolicy.resolve("de", baseEn))
        assertEquals("en", LanguagePolicy.whisperLanguage("de", baseEn))
    }

    @Test
    fun historyEntryCarriesTheDetectedLanguageAdditively() {
        val legacy = HistoryJson.parse("""[{"id":1,"timestampMs":5,"text":"hi","durationMs":1,"modelId":"m","originalText":"hi"}]""").single()
        assertNull(legacy.detectedLanguage)
        val withLang = legacy.copy(detectedLanguage = "es")
        assertEquals("es", HistoryJson.parse(HistoryJson.format(listOf(withLang))).single().detectedLanguage)
    }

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
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, value: Set<String>?) = apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { values.remove(key) }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() { values.putAll(pending); pending.clear() }
        }
    }

    @Test
    fun prefsDefaultsReproduceTodaysBehaviour() {
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals("en", prefs.dictationLanguage)
        assertEquals(0, prefs.historyRetentionDays)
        prefs.dictationLanguage = LanguagePolicy.AUTO
        assertEquals(LanguagePolicy.AUTO, prefs.dictationLanguage)
        prefs.historyRetentionDays = 30
        assertEquals(30, prefs.historyRetentionDays)
        // A value outside the offered windows reads back as Keep forever.
        prefs.historyRetentionDays = 45
        assertEquals(0, prefs.historyRetentionDays)
        assertTrue(true)
    }
}
