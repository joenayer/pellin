package com.flowdictation.android

import java.io.File

/**
 * SC-D3: how long local dictation history is kept. Keep forever is the
 * default and the pre-existing behaviour; a window deletes entries older
 * than it, together with any retained audio file belonging to an entry.
 */
enum class HistoryRetention(val days: Int, val label: String) {
    FOREVER(0, "Keep forever"),
    DAYS_7(7, "7 days"),
    DAYS_30(30, "30 days"),
    DAYS_90(90, "90 days"),
    ;

    companion object {
        /** Any value outside the offered windows reads as Keep forever. */
        fun fromDays(days: Int): HistoryRetention =
            HistoryRetention.entries.firstOrNull { it.days == days } ?: FOREVER
    }
}

/** Which entries a retention window has outlived. Pure; JVM-tested. */
object HistoryRetentionPolicy {
    private const val DAY_MS = 86_400_000L

    /** Entries strictly older than the window; empty for Keep forever. */
    fun expired(entries: List<HistoryEntry>, retention: HistoryRetention, nowMs: Long): List<HistoryEntry> {
        if (retention == HistoryRetention.FOREVER) return emptyList()
        val cutoff = nowMs - retention.days * DAY_MS
        return entries.filter { it.timestampMs < cutoff }
    }
}

/**
 * The retained-audio file an entry would own, by naming convention.
 * Dictation entries retain no audio today (only voice notes do, in their
 * own store), so in production this names a file that does not exist; the
 * sweep still removes it whenever one is present, so an entry and its
 * audio can never be left half-deleted.
 */
object HistoryAudioFiles {
    fun fileFor(filesDir: File, entry: HistoryEntry): File = File(filesDir, "history-${entry.id}.wav")

    fun deleteFor(filesDir: File, entry: HistoryEntry) {
        val file = fileFor(filesDir, entry)
        if (file.exists()) file.delete()
    }
}

/**
 * One retention sweep: delete the expired entries and, through
 * [deleteAudio], each entry's retained audio. Returns how many entries
 * were deleted, so the caller can report the count once; a sweep that
 * deletes nothing returns 0 and stays silent.
 */
object HistoryRetentionSweep {
    fun sweep(
        store: HistoryStore,
        retention: HistoryRetention,
        nowMs: Long,
        deleteAudio: (HistoryEntry) -> Unit,
    ): Int {
        val doomed = HistoryRetentionPolicy.expired(store.load(), retention, nowMs)
        if (doomed.isEmpty()) return 0
        doomed.forEach(deleteAudio)
        // D3-03: report what prune actually removed (its before/after
        // count under the store lock), not what this sweep requested —
        // a concurrent sweep may already have removed some of them.
        return store.prune(doomed.map { it.id }.toSet())
    }
}
