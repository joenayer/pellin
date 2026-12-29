package com.flowdictation.android

/** One saved dictation. Kept independent of Android for text-operation tests. */
data class HistoryEntry(
    val id: Long,
    val timestampMs: Long,
    val text: String,
    val durationMs: Long,
    val modelId: String,
    /**
     * The words as dictated, before formatting. Empty means this entry
     * stored no original (SEED-11: saved while "Keep the original words
     * too" was off); readers must treat empty as absent, not as text.
     */
    val originalText: String = text,
    /** True when automatic delivery could not insert this take (Batch D, I-082). */
    val notInserted: Boolean = false,
    /**
     * C7 (Round 15): why the take was not inserted, in the plain words
     * of [CopiedReasonWords] ("the field refused paste", "the field
     * changed", …), so History says the same thing the outcome chip
     * said. Null for inserted takes and for entries saved before the
     * reason was carried.
     */
    val notInsertedReason: String? = null,
    /**
     * True when the take was ended by the silence auto-stop rather than by
     * the user (Round 4, OWN-1): an auto-stopped take must be attributable
     * in History, not indistinguishable from a manual Finish.
     */
    val endedByAutoStop: Boolean = false,
    /**
     * The language the engine detected for this take, recorded only when
     * the opt-in Auto language setting actually ran (Batch E, I-086).
     * Null for every explicit-language take and every pre-existing entry.
     */
    val detectedLanguage: String? = null,
)
