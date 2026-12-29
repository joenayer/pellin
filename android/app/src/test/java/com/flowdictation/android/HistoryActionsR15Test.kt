package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12 (Round 15, Stream G): the History row actions. A not-inserted
 * take offers "Copy again" (its first copy auto-cleared after 60
 * seconds); an inserted take offers the plain copy; Delete is last
 * in every form; "Show original" appears only with a stored original.
 */
class HistoryActionsR15Test {

    private fun entry(notInserted: Boolean, original: String) = HistoryEntry(
        id = 1, timestampMs = 0, text = "Finished text.", durationMs = 1_000,
        modelId = "m", originalText = original, notInserted = notInserted,
    )

    @Test fun notInsertedEntryOffersCopyAgainNotCopy() {
        val actions = HistoryActions.actionsFor(entry(notInserted = true, original = ""))
        assertTrue(actions.any { it.id == HistoryActions.Id.COPY_AGAIN })
        assertEquals("Copy again", actions.first { it.id == HistoryActions.Id.COPY_AGAIN }.label)
        assertFalse(actions.any { it.id == HistoryActions.Id.COPY })
    }

    @Test fun insertedEntryOffersPlainCopy() {
        val actions = HistoryActions.actionsFor(entry(notInserted = false, original = ""))
        assertTrue(actions.any { it.id == HistoryActions.Id.COPY })
        assertFalse(actions.any { it.id == HistoryActions.Id.COPY_AGAIN })
    }

    @Test fun deleteIsLastInEveryForm() {
        for (notInserted in listOf(true, false)) {
            for (original in listOf("", "As dictated.")) {
                val actions = HistoryActions.actionsFor(entry(notInserted, original))
                assertEquals(HistoryActions.Id.DELETE, actions.last().id)
                assertEquals(HistoryActions.Id.OPEN_AND_EDIT, actions.first().id)
            }
        }
    }

    @Test fun showOriginalOnlyWhenAnOriginalIsStored() {
        assertTrue(
            HistoryActions.actionsFor(entry(false, "As dictated."))
                .any { it.id == HistoryActions.Id.SHOW_ORIGINAL },
        )
        assertFalse(
            HistoryActions.actionsFor(entry(false, ""))
                .any { it.id == HistoryActions.Id.SHOW_ORIGINAL },
        )
        assertFalse(
            HistoryActions.actionsFor(entry(true, ""))
                .any { it.id == HistoryActions.Id.SHOW_ORIGINAL },
        )
    }

    @Test fun labelsMatchActionsInOrder() {
        val e = entry(notInserted = true, original = "As dictated.")
        assertEquals(
            listOf("Open and edit", "Copy again", "Share text", "Show original", "Delete"),
            HistoryActions.labelsFor(e).toList(),
        )
        assertEquals(
            listOf("Open and edit", "Copy text", "Share text", "Delete"),
            HistoryActions.labelsFor(entry(false, "")).toList(),
        )
    }
}
