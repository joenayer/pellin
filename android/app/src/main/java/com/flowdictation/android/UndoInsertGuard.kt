package com.flowdictation.android

/**
 * What a verified insertion left in a field, kept only in memory for the Undo interval.
 * [insertStart]/[insertEnd] bound the exact words that were put in, including any joining
 * spaces that were added around them.
 */
internal data class InsertionRecord(
    val packageName: String,
    val windowId: Int,
    val textBefore: String,
    val insertedText: String,
    val textAfter: String,
    val fullTextAfterInsert: String,
    val insertStart: Int,
    val insertEnd: Int,
)

internal enum class UndoInsertDecision { REMOVE_EXACTLY, KEEP_AND_REVIEW }

/**
 * The safety check behind "Undo" after an insertion. The inserted words may be removed
 * only when the same field still holds exactly the same text, with the inserted range
 * untouched. Anything else (the person kept typing, the app switched, the message was
 * sent) keeps the words and offers Review instead. Pure and unit-tested.
 */
internal object UndoInsertGuard {
    fun evaluate(
        record: InsertionRecord,
        current: InputSnapshot,
        sameFieldFocused: Boolean,
        invalidatedByEvent: Boolean,
    ): UndoInsertDecision {
        if (invalidatedByEvent || !sameFieldFocused) return UndoInsertDecision.KEEP_AND_REVIEW
        if (current.packageName != record.packageName) return UndoInsertDecision.KEEP_AND_REVIEW
        if (current.windowId != record.windowId) return UndoInsertDecision.KEEP_AND_REVIEW
        val text = current.text
        if (text != record.fullTextAfterInsert) return UndoInsertDecision.KEEP_AND_REVIEW
        if (record.insertStart < 0 || record.insertEnd < record.insertStart ||
            record.insertEnd > text.length
        ) {
            return UndoInsertDecision.KEEP_AND_REVIEW
        }
        if (text.substring(0, record.insertStart) != record.textBefore) {
            return UndoInsertDecision.KEEP_AND_REVIEW
        }
        if (text.substring(record.insertStart, record.insertEnd) != record.insertedText) {
            return UndoInsertDecision.KEEP_AND_REVIEW
        }
        if (text.substring(record.insertEnd) != record.textAfter) {
            return UndoInsertDecision.KEEP_AND_REVIEW
        }
        return UndoInsertDecision.REMOVE_EXACTLY
    }

    /** The field contents after removing exactly the inserted range. */
    fun textAfterRemoval(record: InsertionRecord): String = record.textBefore + record.textAfter

    /**
     * Whether a text-changed event is only an echo of our own insertion (or of the
     * keyboard re-announcing the same contents), not a real edit. An event is an
     * echo only when it was stamped no later than the record being stored, or when
     * the text it carries still equals the inserted result exactly. A real edit
     * always shows different text in its event or in the final snapshot, and the
     * snapshot check in [evaluate] remains the hard gate either way.
     */
    fun isEcho(
        record: InsertionRecord,
        eventText: String,
        eventTimeMs: Long,
        storedAtMs: Long,
    ): Boolean = eventTimeMs <= storedAtMs || eventText == record.fullTextAfterInsert
}
