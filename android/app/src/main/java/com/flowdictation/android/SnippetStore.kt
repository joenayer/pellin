package com.flowdictation.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** One voice-trigger snippet (S-4): say [trigger], insert [expansion]. */
data class SnippetEntry(
    val trigger: String,
    val expansion: String,
)

/**
 * Snippet validation. A trigger follows the vocabulary phrase rules —
 * a word or short phrase, no separators — but caps at 60 characters:
 * a trigger is something a person says in one breath. An expansion is
 * free text up to 1,000 characters: commas, full stops and new lines
 * are the point of a snippet. Control characters other than the new
 * line are rejected, because an expansion is inserted verbatim.
 */
object SnippetText {
    const val MAX_TRIGGER_CHARS = 60
    const val MAX_EXPANSION_CHARS = 1000

    fun trigger(value: String): String {
        val clean = value.trim().replace(Regex("\\s+"), " ")
        require(clean.isNotEmpty() && clean.length <= MAX_TRIGGER_CHARS &&
            clean.none { it == '|' || it == ',' || it.isISOControl() }) {
            "Use a word or short phrase without commas or |."
        }
        return clean
    }

    fun expansion(value: String): String {
        // Measured on the trimmed text (R3-18): padding alone is not
        // content, so a whitespace-only expansion is empty and is
        // refused, and padding does not eat into the character limit.
        // The stored value itself stays verbatim, padding included.
        val trimmedLength = value.trim().length
        // R13: '\r' rides along with '\n' — an expansion pasted from a
        // Windows-style source carries CRLF line endings, and refusing
        // the whole expansion over the carriage return rejects exactly
        // the multi-line text snippets exist for. Other control
        // characters stay refused.
        require(trimmedLength > 0 && trimmedLength <= MAX_EXPANSION_CHARS &&
            value.none { it.isISOControl() && it != '\n' && it != '\r' }) {
            "Use up to 1,000 characters of plain text."
        }
        return value
    }

    fun normalize(entry: SnippetEntry): SnippetEntry =
        SnippetEntry(trigger(entry.trigger), expansion(entry.expansion))

    /** One field's validation message for the add/edit dialog; null means valid. */
    data class FieldErrors(val trigger: String?, val expansion: String?)

    /**
     * Per-field errors for the snippet add/edit dialog (R3-14): the
     * trigger and the expansion are validated independently, so an
     * expansion problem is reported as an expansion problem — never
     * shown on the trigger field, and never hidden behind a trigger
     * error that happens to be checked first (or the reverse).
     * Cross-field checks (duplicate triggers, vocabulary clashes) stay
     * with [validate]; they are about the trigger phrase.
     */
    fun fieldErrors(triggerValue: String, expansionValue: String): FieldErrors = FieldErrors(
        trigger = runCatching { trigger(triggerValue) }.exceptionOrNull()?.message,
        expansion = runCatching { expansion(expansionValue) }.exceptionOrNull()?.message,
    )

    /**
     * Normalizes and checks uniqueness: a trigger may be used by only
     * one snippet, and a phrase cannot be both a snippet trigger and a
     * vocabulary spelling ([reservedSpellings] are the vocabulary's
     * terms and aliases, any case) — the two systems would fight over
     * the same spoken words.
     */
    fun validate(
        entries: List<SnippetEntry>,
        reservedSpellings: Collection<String> = emptyList(),
    ): List<SnippetEntry> {
        val result = entries.map(::normalize)
        val owners = mutableMapOf<String, String>()
        reservedSpellings.forEach { owners[it.lowercase(Locale.ROOT)] = "vocabulary" }
        result.forEach { entry ->
            val key = entry.trigger.lowercase(Locale.ROOT)
            require(owners.put(key, entry.trigger) == null) {
                "The phrase '${entry.trigger}' is already used."
            }
        }
        return result
    }
}

object SnippetJson {
    fun format(entries: List<SnippetEntry>): String = JSONArray().apply {
        SnippetText.validate(entries).forEach { entry ->
            put(JSONObject().put("trigger", entry.trigger).put("expansion", entry.expansion))
        }
    }.toString(2)

    fun parse(text: String): List<SnippetEntry> {
        val array = JSONArray(text)
        return SnippetText.validate((0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            SnippetEntry(row.getString("trigger"), row.getString("expansion"))
        })
    }
}

/** Storage seam for the snippets file, mirroring [HistoryFileIo]. */
internal interface SnippetFileIo {
    /** File contents, or null when no snippets file (or backup) exists yet. */
    fun readTextOrNull(): String?
    fun writeText(text: String)
}

private class AtomicSnippetFileIo(private val file: File) : SnippetFileIo {
    override fun readTextOrNull(): String? {
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        return AtomicFile(file).openRead().bufferedReader().use { it.readText() }
    }

    override fun writeText(text: String) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }
}

/**
 * File/JSON store for snippets, mirroring [VocabularyStore]'s contract:
 * a damaged file fails visibly; no operation overwrites it with an
 * empty fallback.
 */
class SnippetStore internal constructor(private val io: SnippetFileIo) {
    constructor(context: Context) : this(
        AtomicSnippetFileIo(File(context.filesDir, FILE_NAME)),
    )

    fun load(): List<SnippetEntry> = synchronized(LOCK) {
        val text = io.readTextOrNull() ?: return@synchronized emptyList()
        try {
            SnippetJson.parse(text)
        } catch (e: Exception) {
            throw IllegalStateException(
                "Snippet file is unreadable; refusing to use or overwrite it.",
                e,
            )
        }
    }

    fun save(entries: List<SnippetEntry>) = synchronized(LOCK) {
        io.writeText(SnippetJson.format(entries))
    }

    fun upsert(entry: SnippetEntry, previousTrigger: String = entry.trigger) = synchronized(LOCK) {
        save(load().filterNot { it.trigger.equals(previousTrigger, true) } + entry)
    }

    fun delete(trigger: String) = synchronized(LOCK) {
        save(load().filterNot { it.trigger.equals(trigger, true) })
    }

    companion object {
        private val LOCK = Any()
        private const val FILE_NAME = "snippets.json"
    }
}
