package com.flowdictation.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import android.util.AtomicFile

/** Serialization for the history file. Parsing damaged content throws. */
internal object HistoryJson {
    fun format(entries: List<HistoryEntry>): String {
        val arr = JSONArray()
        entries.forEach { arr.put(toJson(it)) }
        return arr.toString()
    }

    fun parse(text: String): List<HistoryEntry> {
        val arr = JSONArray(text)
        return List(arr.length()) { i -> fromJson(arr.getJSONObject(i)) }
    }

    private fun toJson(e: HistoryEntry): JSONObject {
        val json = JSONObject()
            .put("id", e.id)
            .put("timestampMs", e.timestampMs)
            .put("text", e.text)
            .put("durationMs", e.durationMs)
            .put("modelId", e.modelId)
            .put("notInserted", e.notInserted)
            .put("notInsertedReason", e.notInsertedReason)
            .put("endedByAutoStop", e.endedByAutoStop)
            .put("detectedLanguage", e.detectedLanguage)
        // SEED-11: an entry with no original text (saved while "Keep
        // the original words too" was off) omits the key entirely, so
        // the absence is what is stored — not a copy of the final text.
        if (e.originalText.isNotEmpty()) json.put("originalText", e.originalText)
        return json
    }

    private fun fromJson(o: JSONObject): HistoryEntry {
        // The store format always writes an id and a date (see toJson).
        // An entry missing either was not written by the store: refuse
        // it rather than manufacturing a blank entry dated 1970 with
        // id 0 (R3-08). The caller parses before touching the store,
        // so the refusal leaves the saved history unchanged.
        val id = (o.opt("id") as? Number)?.toLong()
            ?: throw IllegalArgumentException("A history entry is missing its id.")
        val timestampMs = (o.opt("timestampMs") as? Number)?.toLong()
            ?: throw IllegalArgumentException("A history entry is missing its date.")
        return HistoryEntry(
            id = id,
            timestampMs = timestampMs,
            text = o.optString("text", ""),
            durationMs = o.optLong("durationMs", 0L),
            modelId = o.optString("modelId", ""),
            // SEED-11: an absent/null originalText key means the entry
            // stored no original (see toJson) — it reads back as empty,
            // never as a manufactured copy of the final text. Every
            // file written before SEED-11 carries the key, so older
            // entries keep the original they were saved with.
            originalText = if (o.isNull("originalText")) "" else o.optString("originalText", ""),
            // Entries written before Batch D have no flag: they read as inserted.
            notInserted = o.optBoolean("notInserted", false),
            // Entries written before Round 15 have no reason: they read as null.
            notInsertedReason = if (o.isNull("notInsertedReason")) null
                else o.optString("notInsertedReason", "").takeIf { it.isNotEmpty() },
            // Entries written before Round 4 have no flag: they read as user-ended.
            endedByAutoStop = o.optBoolean("endedByAutoStop", false),
            // Entries written before Batch E have no detected language.
            detectedLanguage = if (o.isNull("detectedLanguage")) null else o.optString("detectedLanguage", "").takeIf { it.isNotEmpty() },
        )
    }
}

/**
 * Storage seam for the history file: production reads/writes through
 * [AtomicFile] exactly as before; JVM tests substitute a plain file.
 */
internal interface HistoryFileIo {
    /** File contents, or null when no history file (or backup) exists yet. */
    fun readTextOrNull(): String?
    fun writeText(text: String)
    fun delete()
}

private class AtomicHistoryFileIo(private val file: File) : HistoryFileIo {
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

    override fun delete() {
        AtomicFile(file).delete()
    }
}

/**
 * Simple file/JSON history store (internal storage, newest first, capped).
 *
 * A missing file reads as an empty history. A file that exists but cannot
 * be parsed fails visibly — [load] throws, and because [add], [update] and
 * [delete] all derive their new contents from [load], they refuse to save
 * over an unreadable file instead of silently wiping it (the rule
 * [VocabularyStore] already follows).
 */
class HistoryStore internal constructor(private val io: HistoryFileIo) {
    constructor(context: Context) : this(AtomicHistoryFileIo(File(context.filesDir, FILE_NAME)))

    fun load(): List<HistoryEntry> = synchronized(STORE_LOCK) {
        val text = io.readTextOrNull() ?: return@synchronized emptyList()
        try {
            HistoryJson.parse(text)
        } catch (e: Exception) {
            throw IllegalStateException(
                "History file is unreadable; refusing to use or overwrite it.",
                e,
            )
        }
    }

    fun add(text: String, durationMs: Long, modelId: String, originalText: String = text, notInserted: Boolean = false, detectedLanguage: String? = null, endedByAutoStop: Boolean = false, notInsertedReason: String? = null): HistoryEntry = synchronized(STORE_LOCK) {
        val entries = load().toMutableList()
        val entry = HistoryEntry(
            id = maxOf(System.currentTimeMillis(), (entries.maxOfOrNull { it.id } ?: 0) + 1),
            timestampMs = System.currentTimeMillis(),
            text = text,
            durationMs = durationMs,
            modelId = modelId,
            originalText = originalText,
            notInserted = notInserted,
            notInsertedReason = notInsertedReason,
            detectedLanguage = detectedLanguage,
            endedByAutoStop = endedByAutoStop,
        )
        entries.add(0, entry)
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(entries.lastIndex)
        }
        save(entries)
        entry
    }

    /**
     * Merges entries parsed from an exported history file (S-3a). The
     * caller parses first: a file that does not parse never reaches this
     * method, so a bad import leaves the store untouched. A corrupt
     * on-disk store refuses here too, through [load].
     */
    fun importEntries(incoming: List<HistoryEntry>): HistoryImport.MergeResult = synchronized(STORE_LOCK) {
        val result = HistoryImport.merge(load(), incoming, MAX_ENTRIES)
        save(result.entries)
        result
    }

    fun clear() = synchronized(STORE_LOCK) {
        io.delete()
    }

    fun update(id: Long, text: String) = synchronized(STORE_LOCK) {
        val entries = load()
        if (entries.none { it.id == id }) return@synchronized false
        save(entries.map { if (it.id == id) it.copy(text = text) else it })
        true
    }

    fun delete(id: Long) = synchronized(STORE_LOCK) {
        save(load().filterNot { it.id == id })
    }

    /** Removes every entry whose id is in [ids]; returns how many went. */
    fun prune(ids: Set<Long>): Int = synchronized(STORE_LOCK) {
        val entries = load()
        val kept = entries.filterNot { it.id in ids }
        val removed = entries.size - kept.size
        if (removed > 0) save(kept)
        removed
    }

    private fun save(entries: List<HistoryEntry>) {
        io.writeText(HistoryJson.format(entries))
    }

    companion object {
        private val STORE_LOCK = Any()
        private const val FILE_NAME = "history.json"
        internal const val MAX_ENTRIES = 200
    }
}
