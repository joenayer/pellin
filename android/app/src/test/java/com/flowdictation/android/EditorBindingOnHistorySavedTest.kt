package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BUG-07: the editor resolved its history entry by TEXT match at result
 * time. The service saves history only after delivery, so dictating a text
 * identical to an earlier one bound the editor to the OLD entry; a fast
 * edit then wrote into the old entry (mixing two takes' raw + edited pair)
 * while the new entry kept the unedited text. The editor now leaves its id
 * unset and binds to the id onHistorySaved delivers — including when the
 * user started editing before that callback landed — with a watermark
 * fallback at Save time for a callback missed entirely (result replayed
 * after the activity was away).
 */
class EditorBindingOnHistorySavedTest {

    private fun entry(id: Long, text: String) = HistoryEntry(
        id = id, timestampMs = id, text = text, durationMs = 0,
        modelId = "parakeet", originalText = text,
    )

    @Test
    fun identicalTextsBindToTheArrivingNewId() {
        // An identical older entry (id 1) exists in history; the callback
        // delivers the NEW entry's id (2) and the editor must take it.
        val bound = editorBindingOnHistorySaved(
            pendingText = "Yes.",
            editorText = "Yes.",
            dirty = false,
            savedText = "Yes.",
            savedId = 2L,
            currentId = null,
        )
        assertEquals(2L, bound)
    }

    @Test
    fun editMadeBeforeTheSaveLandsStillBindsToTheNewId() {
        // The user typed before the save callback arrived (the old code
        // repaired the id only when !dirty, so this edit went to the old
        // entry). The pending take's id wins regardless of dirty.
        val bound = editorBindingOnHistorySaved(
            pendingText = "Yes.",
            editorText = "Yes. Send it today.",
            dirty = true,
            savedText = "Yes.",
            savedId = 2L,
            currentId = null,
        )
        assertEquals(2L, bound)
    }

    @Test
    fun anUnrelatedSaveDoesNotBind() {
        val bound = editorBindingOnHistorySaved(
            pendingText = "Hello.",
            editorText = "Hello.",
            dirty = false,
            savedText = "Something else",
            savedId = 9L,
            currentId = null,
        )
        assertNull(bound)
    }

    @Test
    fun noPendingTakeUntouchedEditorBindsAsBefore() {
        val bound = editorBindingOnHistorySaved(
            pendingText = null,
            editorText = "Yes.",
            dirty = false,
            savedText = "Yes.",
            savedId = 5L,
            currentId = null,
        )
        assertEquals(5L, bound)
    }

    @Test
    fun noPendingTakeDirtyEditorDoesNotBindByTextAlone() {
        val bound = editorBindingOnHistorySaved(
            pendingText = null,
            editorText = "Yes.",
            dirty = true,
            savedText = "Yes.",
            savedId = 5L,
            currentId = null,
        )
        assertNull(bound)
    }

    @Test
    fun boundDirtyEditorIsNeverReboundByAnotherTakesSave() {
        // Editor already bound to entry 1 and being edited; a second,
        // identical dictation saves as entry 2. Its callback must not
        // steal the binding — the edits belong to entry 1's take.
        val bound = editorBindingOnHistorySaved(
            pendingText = "Yes.",
            editorText = "Yes. Edited.",
            dirty = true,
            savedText = "Yes.",
            savedId = 2L,
            currentId = 1L,
        )
        assertNull(bound)
    }

    @Test
    fun saveTimeFallbackPicksTheFirstEntryAboveTheWatermark() {
        // Newest first: a LATER identical dictation (9), the pending
        // take's own entry (7), an older identical entry (3). The
        // watermark (5) was the newest id when the take was delivered.
        val entries = listOf(entry(9, "Yes."), entry(7, "Yes."), entry(3, "Yes."))
        assertEquals(7L, editorBindingAtSaveTime(entries, "Yes.", watermarkId = 5L))
    }

    @Test
    fun saveTimeFallbackFindsThePendingEntryWhenItIsTheNewest() {
        val entries = listOf(entry(7, "Yes."), entry(3, "Yes."))
        assertEquals(7L, editorBindingAtSaveTime(entries, "Yes.", watermarkId = 5L))
    }

    @Test
    fun saveTimeFallbackBindsNothingWhenNoEntryCameAfterTheWatermark() {
        val entries = listOf(entry(3, "Yes."))
        assertNull(editorBindingAtSaveTime(entries, "Yes.", watermarkId = 5L))
        assertNull(editorBindingAtSaveTime(entries, null, watermarkId = 0L))
        assertNull(editorBindingAtSaveTime(entries, "Other.", watermarkId = 0L))
    }
}
