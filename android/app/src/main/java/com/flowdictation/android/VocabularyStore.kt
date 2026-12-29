package com.flowdictation.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class VocabularyEntry(
    val term: String,
    val aliases: List<String> = emptyList(),
    val boost: Double = 1.5,
    /**
     * Per-rule matching toggles (I-087, C21). Both default to the behaviour
     * every entry had before the toggles existed: the replacement's case
     * follows what was heard, and trailing punctuation does not block a
     * match. Turning one off changes only this rule's matching.
     */
    val preserveCase: Boolean = true,
    val stripTrailingPunctuation: Boolean = true,
)

/**
 * Portable text format deliberately rejects separators rather than silently
 * losing data. Line shape: term | aliases | boost, plus an optional 4th
 * field with the I-087 toggles (case:off / punct:off) when one is off.
 */
/** Singular/plural branches for the three vocabulary import count strings (I-078). */
object ImportCountText {
    /** Which resource variant a (words, corrections) pair needs. */
    enum class Form { PLURAL, ONE_WORD, ONE_CORRECTION, ONE_EACH }

    fun form(words: Int, corrections: Int): Form = when {
        words == 1 && corrections == 1 -> Form.ONE_EACH
        words == 1 -> Form.ONE_WORD
        corrections == 1 -> Form.ONE_CORRECTION
        else -> Form.PLURAL
    }

    fun entriesForm(count: Int): Form = if (count == 1) Form.ONE_WORD else Form.PLURAL
}

object VocabularyText {
    private fun phrase(value: String): String {
        val clean = value.trim().replace(Regex("\\s+"), " ")
        require(clean.isNotEmpty() && clean.length <= 200 && clean.none { it == '|' || it == ',' || it.isISOControl() }) {
            "Use a word or short phrase without commas or |."
        }
        return clean
    }
    fun normalize(entry: VocabularyEntry): VocabularyEntry {
        require(entry.boost.isFinite() && entry.boost in 1.0..3.0) { "Boost must be between 1.0 and 3.0." }
        val term = phrase(entry.term)
        return VocabularyEntry(term, entry.aliases.map(::phrase)
            .filterNot { it.equals(term, true) }.distinctBy { it.lowercase(Locale.ROOT) }, entry.boost,
            entry.preserveCase, entry.stripTrailingPunctuation)
    }
    /**
     * The one-namespace rule with snippets (S-4), as a standalone check
     * so the store's persist seam can enforce it on every write path:
     * no vocabulary term or alias may also be a snippet trigger, in any
     * case. The message matches the one the vocabulary dialog has
     * always shown for the same clash.
     */
    fun requireNoSnippetClash(entries: List<VocabularyEntry>, snippetTriggers: Collection<String>) {
        if (snippetTriggers.isEmpty()) return
        val taken = snippetTriggers.map { it.lowercase(Locale.ROOT) }.toSet()
        entries.forEach { entry ->
            (listOf(entry.term) + entry.aliases).forEach { spelling ->
                require(spelling.lowercase(Locale.ROOT) !in taken) {
                    "The phrase '$spelling' is already used by a snippet."
                }
            }
        }
    }
    /**
     * The persist seam's delta-scoped version of [requireNoSnippetClash]
     * (P0-B): only the entries this write adds or changes are checked, so
     * a clash that pre-dates the rule — written before the persist seam
     * enforced it, or left behind by a snippet created afterwards —
     * cannot freeze every later write (a delete persists the remaining
     * list, clash included, and must not fail for an entry it does not
     * touch). "Added or changed" is computed against [previous], the
     * currently persisted list: an entry counts as untouched only when
     * an exactly equal entry (term, aliases, boost and both matching
     * toggles) is already persisted, so re-saving the list unchanged,
     * deleting any entry, and editing other entries all pass, while
     * editing the clashing entry itself is checked on its new value —
     * a clean new value passes, another clash fails with the same error
     * [requireNoSnippetClash] has always thrown.
     */
    fun requireNoNewSnippetClash(
        previous: List<VocabularyEntry>,
        entries: List<VocabularyEntry>,
        snippetTriggers: Collection<String>,
    ) {
        if (snippetTriggers.isEmpty()) return
        val unchanged = previous.toSet()
        requireNoSnippetClash(entries.filterNot { it in unchanged }, snippetTriggers)
    }
    /**
     * How many vocabulary spellings (terms and aliases) collide with a
     * snippet trigger, under the same comparison as
     * [requireNoSnippetClash] (lowercase with [Locale.ROOT], no other
     * normalisation). Counts only, for the diagnostics export: it can
     * report that a pre-existing clash exists without naming it.
     */
    fun countSnippetClashes(entries: List<VocabularyEntry>, snippetTriggers: Collection<String>): Int {
        if (snippetTriggers.isEmpty()) return 0
        val taken = snippetTriggers.map { it.lowercase(Locale.ROOT) }.toSet()
        return entries.sumOf { entry ->
            (listOf(entry.term) + entry.aliases).count { it.lowercase(Locale.ROOT) in taken }
        }
    }
    fun validate(entries: List<VocabularyEntry>): List<VocabularyEntry> {
        require(entries.size <= 5000) { "Use at most 5,000 vocabulary entries." }
        val result = entries.map(::normalize)
        val owners = mutableMapOf<String, String>()
        result.forEach { entry ->
            (entry.aliases + entry.term).forEach { spelling ->
                val key = spelling.lowercase(Locale.ROOT)
                require(owners.put(key, entry.term) == null) { "The spelling '$spelling' is already used."
                }
            }
        }
        return result
    }
    // R13: line numbers in the error messages are the file's own line
    // numbers, so blank lines count: indexing must happen before the
    // blank-line filter, not after it (a bad boost on file line 3 was
    // reported as "Line 2" whenever a blank line preceded it).
    fun parse(text: String): List<VocabularyEntry> = validate(text.lineSequence().withIndex().filter { it.value.isNotBlank() }.map { (index, line) ->
        val parts = line.split('|')
        require(parts.size <= 4) { "Line ${index + 1}: use term | aliases | boost | options."
        }
        val aliases = parts.getOrNull(1)?.trim().orEmpty().let {
            if (it.isBlank()) emptyList() else it.split(',').map(String::trim)
        }
        val score = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            it.toDoubleOrNull() ?: throw IllegalArgumentException("Line ${index + 1}: invalid boost.")
        } ?: 1.5
        // Optional 4th field (R2-BUG-03): the I-087 toggles, written only
        // when one is off. Files without it keep the defaults, true/true.
        var preserveCase = true
        var stripTrailingPunctuation = true
        val options = parts.getOrNull(3)?.trim().orEmpty()
        if (options.isNotEmpty()) {
            options.split(',').map(String::trim).forEach { token ->
                when (token) {
                    "case:off" -> preserveCase = false
                    "case:on" -> preserveCase = true
                    "punct:off" -> stripTrailingPunctuation = false
                    "punct:on" -> stripTrailingPunctuation = true
                    else -> throw IllegalArgumentException("Line ${index + 1}: unknown option '$token'.")
                }
            }
        }
        val entry = VocabularyEntry(parts[0], aliases, score, preserveCase, stripTrailingPunctuation)
        // R13: phrase and boost-range errors surface only in normalize,
        // which validate() runs over the whole list at the end — so
        // without this per-line pass they reached the user with no line
        // number at all (an empty alias from a trailing comma, a boost
        // of 9), unlike the boost/option syntax errors above. Normalize
        // this line's entry now and attribute any failure to its line;
        // validate() still re-checks the whole list (duplicates, size).
        try {
            normalize(entry)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Line ${index + 1}: ${e.message}")
        }
        entry
    }.toList())
    fun format(entries: List<VocabularyEntry>): String = validate(entries).joinToString("\n", postfix = if (entries.isEmpty()) "" else "\n") {
        val base = "${it.term} | ${it.aliases.joinToString(", ")} | ${it.boost}"
        // Omitted when both toggles are at their defaults, so files written
        // before the field existed stay byte-identical.
        val off = buildList {
            if (!it.preserveCase) add("case:off")
            if (!it.stripTrailingPunctuation) add("punct:off")
        }
        if (off.isEmpty()) base else "$base | ${off.joinToString(",")}"
    }
}

object VocabularyJson {
    fun format(entries: List<VocabularyEntry>): String = JSONArray().apply {
        VocabularyText.validate(entries).forEach { entry ->
            put(JSONObject().put("term", entry.term).put("aliases", JSONArray(entry.aliases)).put("boost", entry.boost)
                .put("preserveCase", entry.preserveCase).put("stripTrailingPunctuation", entry.stripTrailingPunctuation))
        }
    }.toString(2)
    fun parse(text: String): List<VocabularyEntry> {
        val array = JSONArray(text)
        return VocabularyText.validate((0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            val aliases = if (row.has("aliases")) row.getJSONArray("aliases") else JSONArray()
            VocabularyEntry(row.getString("term"), (0 until aliases.length()).map(aliases::getString),
                if (row.has("boost")) row.getDouble("boost") else 1.5,
                // Entries written before the I-087 toggles read with both
                // at today's behaviour.
                if (row.has("preserveCase")) row.getBoolean("preserveCase") else true,
                if (row.has("stripTrailingPunctuation")) row.getBoolean("stripTrailingPunctuation") else true)
        })
    }
}

/** A damaged file fails visibly; no operation overwrites it with an empty fallback. */
class VocabularyStore(private val context: Context) {
    private val file = AtomicFile(File(context.filesDir, "vocabulary.json"))
    fun load(): List<VocabularyEntry> = synchronized(LOCK) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) emptyList()
        else file.openRead().bufferedReader(Charsets.UTF_8).use { VocabularyJson.parse(it.readText()) }
    }
    fun save(entries: List<VocabularyEntry>) = synchronized(LOCK) {
        // The shared persist seam (R3-09): every vocabulary write path
        // — single edit, bulk add, file import, Wispr import, learned
        // words, and delete (which persists the remaining list through
        // here) — funnels through this save, so the one-namespace rule
        // with snippets is checked here, not only in the one dialog
        // that remembered. An unreadable snippet file checks against
        // nothing, the tolerance the vocabulary dialog already uses.
        // The check is delta-scoped (P0-B): only entries this write adds
        // or changes can fail it, against the currently persisted list,
        // so a clash that pre-dates the rule cannot freeze every write.
        // An unreadable vocabulary file loads as no previous list, which
        // makes every entry count as new — the whole-list scope the seam
        // had before, rather than no check at all.
        val snippetTriggers = runCatching { SnippetStore(context).load().map { it.trigger } }
            .getOrDefault(emptyList())
        val previous = runCatching { load() }.getOrDefault(emptyList())
        VocabularyText.requireNoNewSnippetClash(previous, entries, snippetTriggers)
        val bytes = VocabularyJson.format(entries).toByteArray(Charsets.UTF_8)
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Throwable) { file.failWrite(stream); throw error }
    }
    fun upsert(entry: VocabularyEntry, previousTerm: String = entry.term) = synchronized(LOCK) {
        save(load().filterNot { it.term.equals(previousTerm, true) } + entry)
    }
    /** Rechecks conflicts under the store lock, then atomically applies new words and aliases. */
    fun importWispr(transfer: WisprDictionaryTransfer): WisprDictionaryPreview = synchronized(LOCK) {
        val current = load()
        val preview = WisprDictionaryPortableImport.preview(current, transfer)
        if (preview.hasChanges) save(WisprDictionaryPortableImport.apply(current, preview))
        preview
    }
    fun delete(term: String) = synchronized(LOCK) { save(load().filterNot { it.term.equals(term, true) }) }
    fun revision(): Long = file.baseFile.lastModified()
    companion object { private val LOCK = Any() }
}
