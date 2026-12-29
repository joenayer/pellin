package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-model language memory (Round 16 SPEC §5, Day 13 #2): each model
 * remembers the language selection made for it; switching models
 * restores that model's selection. The stored value is the user's
 * explicit selection only — a detection result never writes memory.
 * Storage returns the raw selection; resolution against a model's
 * supported languages stays [LanguagePolicy.resolve]'s job.
 */
class PerModelLanguageMemoryTest {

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

    private val modelA = "whisper-base"
    private val modelB = "nemo-parakeet-tdt-0.6b-v2-int8"
    private val modelC = "moonshine-tiny-en-int8"

    @Test
    fun freshInstallFallsBackToTheFixedDefault() {
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(Prefs.LANGUAGE, prefs.languageForModel(modelA))
        assertTrue(prefs.languagesByModel().isEmpty())
    }

    @Test
    fun legacyGlobalSeedsAModelWithNoMemoryOfItsOwn() {
        val prefs = Prefs(FakeSharedPreferences())
        // An install from before per-model memory: only the global exists.
        prefs.dictationLanguage = "es"
        assertEquals("es", prefs.languageForModel(modelA))
        assertEquals("es", prefs.languageForModel(modelB))
        // Reading the seed writes nothing: the chain is the migration.
        assertTrue(prefs.languagesByModel().isEmpty())
    }

    @Test
    fun explicitPickForOneModelNeverLeaksIntoAnother() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.setLanguageForModel(modelA, "fr")
        prefs.setLanguageForModel(modelB, "de")
        // B's later pick must not disturb A's memory (SPEC §5.4), even
        // though the legacy global now mirrors B as the latest writer.
        assertEquals("fr", prefs.languageForModel(modelA))
        assertEquals("de", prefs.languageForModel(modelB))
        assertEquals(mapOf(modelA to "fr", modelB to "de"), prefs.languagesByModel())
    }

    @Test
    fun setMirrorsToTheLegacyGlobalForExportCompat() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.setLanguageForModel(modelA, "fr")
        assertEquals("fr", prefs.dictationLanguage)
        assertEquals("fr", prefs.snapshot()["dictation_language"])
    }

    @Test
    fun autoIsStoredAsASelectionNotResolvedAway() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.setLanguageForModel(modelA, LanguagePolicy.AUTO)
        // Storage keeps the selection verbatim; LanguagePolicy.resolve
        // decides what Auto means for a given model (SPEC §5.4).
        assertEquals(LanguagePolicy.AUTO, prefs.languageForModel(modelA))
    }

    @Test
    fun readsAndGlobalWritesCreateNoPerModelKeys() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake)
        // Detection results flow through reads and, historically, the
        // global — never through setLanguageForModel. Neither path may
        // manufacture per-model memory (SPEC §5: detection never writes).
        repeat(3) { prefs.languageForModel(modelA) }
        prefs.dictationLanguage = "es"
        assertFalse(fake.values.keys.any { it.startsWith("dictation_language.") })
        assertTrue(prefs.languagesByModel().isEmpty())
    }

    @Test
    fun snapshotCarriesOnlyModelsThatHaveMemory() {
        val prefs = Prefs(FakeSharedPreferences())
        assertEquals(emptyMap<String, String>(), prefs.snapshot()["dictation_language_by_model"])
        prefs.setLanguageForModel(modelB, "de")
        assertEquals(
            mapOf(modelB to "de"),
            prefs.snapshot()["dictation_language_by_model"],
        )
    }

    @Test
    fun snapshotApplyRoundTripRestoresPerModelMemory() {
        val source = Prefs(FakeSharedPreferences())
        source.setLanguageForModel(modelA, "fr")
        source.setLanguageForModel(modelB, LanguagePolicy.AUTO)

        val target = Prefs(FakeSharedPreferences())
        val applied = target.applySnapshot(source.snapshot())
        assertTrue(applied > 0)
        assertEquals("fr", target.languageForModel(modelA))
        assertEquals(LanguagePolicy.AUTO, target.languageForModel(modelB))
        // A model the file says nothing about keeps the seed behaviour.
        assertEquals(target.dictationLanguage, target.languageForModel(modelC))
    }

    @Test
    fun applyByModelMapNeverClobbersTheGlobalFromTheFile() {
        val target = Prefs(FakeSharedPreferences())
        // The by-model entry applies per-model keys only; the file's own
        // "dictation_language" entry owns the global, in either order.
        target.applySnapshot(
            linkedMapOf<String, Any?>(
                "dictation_language_by_model" to mapOf(modelA to "fr"),
                "dictation_language" to "es",
            ),
        )
        assertEquals("es", target.dictationLanguage)
        assertEquals("fr", target.languageForModel(modelA))
    }

    @Test
    fun oldFileWithoutTheByModelEntryImportsExactlyAsBefore() {
        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(mapOf<String, Any?>("dictation_language" to "es"))
        assertEquals("es", target.dictationLanguage)
        assertTrue(target.languagesByModel().isEmpty())
        assertEquals("es", target.languageForModel(modelA))
    }

    @Test
    fun transferCodecCarriesTheByModelMap() {
        val prefs = Prefs(FakeSharedPreferences())
        prefs.setLanguageForModel(modelA, "fr")
        prefs.setLanguageForModel(modelB, "de")

        val decoded = SettingsTransfer.decode(SettingsTransfer.encode(prefs.snapshot()))
        assertEquals(
            mapOf(modelA to "fr", modelB to "de"),
            decoded.values["dictation_language_by_model"],
        )

        val target = Prefs(FakeSharedPreferences())
        target.applySnapshot(decoded.values)
        assertEquals("fr", target.languageForModel(modelA))
        assertEquals("de", target.languageForModel(modelB))
    }
}
