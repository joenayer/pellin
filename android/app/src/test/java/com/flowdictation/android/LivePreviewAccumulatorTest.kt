package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live preview (Round 4, wC): the pure accumulator behind the bubble
 * strip and Main's preview line (see LivePreview.kt). Everything here
 * is the JVM-reachable seam — DictationEvents delegates its segment
 * handling to this class, and both surfaces render its snapshots.
 */
class LivePreviewAccumulatorTest {

    @Test
    fun segmentsAppendInDrainOrderAndJoinWithSingleSpaces() {
        val acc = LivePreviewAccumulator(enabled = true)
        val first = acc.append("  hello there ", 0L)
        val second = acc.append("general kenobi", 1_000L)
        assertEquals("hello there", first!!.text)
        assertEquals(1, first.segmentCount)
        assertEquals("hello there general kenobi", second!!.text)
        assertEquals(2, second.segmentCount)
        assertEquals("hello there general kenobi", acc.current.text)
        assertEquals("hello there general kenobi", acc.lastEmitted)
    }

    @Test
    fun blankSegmentsChangeNothingAndEmitNothing() {
        val acc = LivePreviewAccumulator(enabled = true)
        assertNull(acc.append("", 0L))
        assertNull(acc.append("   ", 1_000L))
        assertTrue(acc.current.isEmpty)
        assertEquals("", acc.lastEmitted)
        val real = acc.append("words", 2_000L)
        assertEquals("words", real!!.text)
        assertEquals(1, real.segmentCount)
    }

    @Test
    fun aPreviewIsNeverDelivered() {
        val acc = LivePreviewAccumulator(enabled = true)
        val emitted = listOfNotNull(
            acc.append("one", 0L),
            acc.append("two", 1_000L),
            acc.flush(2_000L, force = true),
        )
        assertTrue(emitted.isNotEmpty())
        emitted.forEach { preview ->
            assertFalse("a preview snapshot must never read as delivered", preview.delivered)
        }
        assertFalse(acc.current.delivered)
    }

    @Test
    fun toggleOffEmitsNoEventsAndRetainsNothing() {
        val acc = LivePreviewAccumulator(enabled = false)
        assertFalse(acc.isEnabled)
        assertNull(acc.append("hello", 0L))
        assertNull(acc.append("there", 1_000L))
        assertNull(acc.flush(2_000L, force = true))
        assertTrue(acc.current.isEmpty)
        assertEquals(0, acc.current.segmentCount)
        assertEquals("", acc.lastEmitted)
    }

    @Test
    fun burstsInsideTheCoalesceWindowAreHeldThenReleasedTogether() {
        val acc = LivePreviewAccumulator(enabled = true)
        assertEquals("first", acc.append("first", 0L)!!.text)
        // 100 ms later: inside the 150 ms window, so held, not emitted.
        assertNull(acc.append("second", 100L))
        assertEquals("first", acc.lastEmitted)
        // The held words are in the accumulator, just not yet emitted.
        assertEquals("first second", acc.current.text)
        // A flush before the interval still holds them…
        assertNull(acc.flush(120L))
        // …and a flush after it releases the combined preview.
        assertEquals("first second", acc.flush(200L)!!.text)
        // Nothing left held: a second flush is a no-op.
        assertNull(acc.flush(400L))
    }

    @Test
    fun forceFlushReleasesAHeldBurstImmediately() {
        val acc = LivePreviewAccumulator(enabled = true)
        acc.append("first", 0L)
        assertNull(acc.append("second", 50L))
        assertEquals("first second", acc.flush(60L, force = true)!!.text)
    }

    @Test
    fun theNextSegmentAfterTheWindowCarriesTheHeldWordsWithIt() {
        val acc = LivePreviewAccumulator(enabled = true)
        acc.append("one", 0L)
        assertNull(acc.append("two", 100L))
        val third = acc.append("three", 1_000L)
        assertEquals("one two three", third!!.text)
    }

    @Test
    fun resetDropsEverySegmentAndTheEmissionClock() {
        val acc = LivePreviewAccumulator(enabled = true)
        acc.append("gone", 0L)
        acc.reset()
        assertTrue(acc.current.isEmpty)
        assertEquals("", acc.lastEmitted)
        // After a reset the next segment emits at once, even inside what
        // would have been the old take's coalesce window.
        assertEquals("fresh", acc.append("fresh", 10L)!!.text)
    }

    @Test
    fun bubbleTextKeepsShortPreviewsUntouched() {
        assertEquals("hello there", LivePreviewPolicy.bubbleText("hello there"))
        assertEquals("", LivePreviewPolicy.bubbleText(""))
        assertEquals("", LivePreviewPolicy.bubbleText("   "))
    }

    @Test
    fun bubbleTextCapsLongPreviewsToTheTrailingWindow() {
        val long = "one two three four five six seven eight nine ten eleven twelve"
        val shown = LivePreviewPolicy.bubbleText(long)
        assertTrue(shown.length <= LivePreviewPolicy.BUBBLE_MAX_CHARS)
        assertTrue("a cut head is marked", shown.startsWith("…"))
        assertTrue("the newest words are the ones kept", shown.endsWith("eleven twelve"))
        assertFalse(shown.contains("one two"))
    }

    @Test
    fun mainTextKeepsTheTrailingWindowAtTheMainBudget() {
        val words = (1..80).joinToString(" ") { "word$it" }
        val shown = LivePreviewPolicy.mainText(words)
        assertTrue(shown.length <= LivePreviewPolicy.MAIN_MAX_CHARS)
        assertTrue("a cut head is marked", shown.startsWith("…"))
        assertTrue("the preview ends at the current word", shown.endsWith("word80"))
        assertFalse(shown.contains("word1 "))
        // A take that fits the budget is shown whole, head included.
        assertEquals("short take", LivePreviewPolicy.mainText("short take"))
    }

    @Test
    fun bubbleTextHardCapsASingleOverLongWord() {
        val shown = LivePreviewPolicy.bubbleText("x".repeat(200))
        assertTrue(shown.length <= LivePreviewPolicy.BUBBLE_MAX_CHARS)
        assertTrue(shown.startsWith("…"))
    }

    @Test
    fun shouldShowNeedsRecordingAndWords() {
        val words = LivePreview("hello", 1)
        val empty = LivePreview("", 0)
        assertTrue(LivePreviewPolicy.shouldShow(words, recording = true))
        assertFalse(LivePreviewPolicy.shouldShow(words, recording = false))
        assertFalse(LivePreviewPolicy.shouldShow(empty, recording = true))
        assertFalse(LivePreviewPolicy.shouldShow(empty, recording = false))
    }
}
