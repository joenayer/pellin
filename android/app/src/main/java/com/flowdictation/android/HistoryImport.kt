package com.flowdictation.android

/**
 * Pure merge for a history file brought back in (S-3a). The export that
 * feeds it is the store's own JSON (`HistoryJson.format`), so an import
 * is a round trip, not a new format.
 *
 * Merge policy, all deterministic: an incoming entry whose id is already
 * used — by the existing history or by an earlier incoming entry — is
 * re-ided to the next free id above the current maximum, in file order
 * (ids are only ordering keys; [HistoryStore.add] allocates the same
 * way). No existing entry is ever overwritten. The merged list is
 * sorted newest-first and capped at [maxEntries], keeping the newest;
 * the result counts how many incoming entries were kept and how many
 * the cap dropped.
 */
object HistoryImport {

    data class MergeResult(
        val entries: List<HistoryEntry>,
        val imported: Int,
        val skippedByCap: Int,
    )

    fun merge(
        existing: List<HistoryEntry>,
        incoming: List<HistoryEntry>,
        maxEntries: Int,
    ): MergeResult {
        val used = existing.map { it.id }.toMutableSet()
        var maxId = used.maxOrNull() ?: 0L
        val reided = incoming.map { entry ->
            if (entry.id !in used) {
                used += entry.id
                if (entry.id > maxId) maxId = entry.id
                entry
            } else {
                maxId += 1
                used += maxId
                entry.copy(id = maxId)
            }
        }
        // sortedByDescending is stable: on equal timestamps the existing
        // entries keep their place ahead of the imported ones.
        val merged = (existing + reided).sortedByDescending { it.timestampMs }
        val kept = merged.take(maxEntries)
        val imported = reided.count { candidate -> kept.any { it === candidate } }
        return MergeResult(kept, imported, incoming.size - imported)
    }
}
