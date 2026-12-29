package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

class UndoInsertGuardTest {
    // Field held "Hello world" with the cursor after "Hello "; dictation put
    // "spoken " in, leaving "Hello spoken world" with the range at 6..13.
    private val record = InsertionRecord(
        packageName = "example.editor", windowId = 4,
        textBefore = "Hello ", insertedText = "spoken ", textAfter = "world",
        fullTextAfterInsert = "Hello spoken world",
        insertStart = 6, insertEnd = 13,
    )

    private fun current(
        text: String = "Hello spoken world",
        packageName: String = "example.editor",
        windowId: Int = 4,
    ) = InputSnapshot(packageName, windowId, text, 13, 13, emptyEditable = true)

    private fun decide(
        snapshot: InputSnapshot = current(),
        focused: Boolean = true,
        invalidated: Boolean = false,
        rec: InsertionRecord = record,
    ) = UndoInsertGuard.evaluate(rec, snapshot, focused, invalidated)

    @Test fun untouchedFieldRemovesExactlyTheInsertedWords() {
        assertEquals(UndoInsertDecision.REMOVE_EXACTLY, decide())
        assertEquals("Hello world", UndoInsertGuard.textAfterRemoval(record))
    }

    @Test fun replacementRangeFromPolicyFeedsTheGuard() {
        val state = InputSnapshot("example.editor", 4, "Hello world", 6, 6, emptyEditable = true)
        val replacement = AutoInputPolicy.replacement(state, state, "spoken ")!!
        assertEquals(6, replacement.insertStart)
        assertEquals(13, replacement.insertEnd)
        assertEquals("spoken ", replacement.text.substring(replacement.insertStart, replacement.insertEnd))
        val fromPolicy = record.copy(
            textBefore = replacement.text.substring(0, replacement.insertStart),
            insertedText = replacement.text.substring(replacement.insertStart, replacement.insertEnd),
            textAfter = replacement.text.substring(replacement.insertEnd),
            fullTextAfterInsert = replacement.text,
            insertStart = replacement.insertStart,
            insertEnd = replacement.insertEnd,
        )
        assertEquals(UndoInsertDecision.REMOVE_EXACTLY, decide(rec = fromPolicy))
    }

    @Test fun typingInsideTheInsertedRangeKeepsTheWords() {
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("Hello spoken! world")))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("Hello spoke world")))
    }

    @Test fun typingAroundTheInsertedRangeKeepsTheWords() {
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("Hello spoken world again")))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("Well Hello spoken world")))
    }

    @Test fun sentOrClearedFieldKeepsTheWords() {
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("")))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current("A new message")))
    }

    @Test fun switchedAppOrWindowKeepsTheWords() {
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current(packageName = "other.app")))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(current(windowId = 9)))
    }

    @Test fun unfocusedFieldOrObservedEditKeepsTheWords() {
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW, decide(focused = false))
        assertEquals("An edit seen by the service invalidates even if the text matches again",
            UndoInsertDecision.KEEP_AND_REVIEW, decide(invalidated = true))
    }

    @Test fun echoesOfOurOwnInsertionAreRecognised() {
        assertEquals(true, UndoInsertGuard.isEcho(record, "anything", eventTimeMs = 90, storedAtMs = 100))
        assertEquals("Keyboard re-announcing the same text later is still an echo",
            true, UndoInsertGuard.isEcho(record, "Hello spoken world", eventTimeMs = 500, storedAtMs = 100))
        assertEquals("A later event carrying different text is a real edit",
            false, UndoInsertGuard.isEcho(record, "Hello spoken world!", eventTimeMs = 500, storedAtMs = 100))
        assertEquals(false, UndoInsertGuard.isEcho(record, "", eventTimeMs = 500, storedAtMs = 100))
    }

    @Test fun cursorMovesAloneDoNotBlockUndo() {
        val moved = current().copy(selectionStart = 0, selectionEnd = 0)
        assertEquals(UndoInsertDecision.REMOVE_EXACTLY, decide(moved))
    }
}
