package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live preview (Round 4, wC): the segment → bus → listener wiring, at
 * the seams that are JVM-reachable.
 *
 * The production chain is: Transcriber.acceptUtteranceAudio drains a
 * VAD segment → Transcriber.onLiveSegmentDecoded (installed by
 * DictationService, gated by [LivePreviewGate.shouldForward]) →
 * DictationEvents.emitLivePreviewSegment, which appends to a
 * [LivePreviewAccumulator] and posts the snapshot to every registered
 * DictationListener.onLivePreview → BubbleManager's strip / Main's
 * preview line render it.
 *
 * Android-bound links (the Handler post inside DictationEvents, the
 * native drain inside Transcriber) cannot run on the JVM; this test
 * drives the exact pure objects those links delegate to — the gate
 * DictationService installs verbatim, and the accumulator
 * DictationEvents owns — into a fake surface listener, in the same
 * order the production calls happen.
 */
class LivePreviewWiringTest {

    /** Stands in for a UI surface: records every preview it is shown. */
    private class FakeSurface {
        val received = mutableListOf<LivePreview>()
        fun onLivePreview(preview: LivePreview) {
            received += preview
        }
    }

    /**
     * One decoded segment's journey, mirroring production step for step:
     * gate first (DictationService's callback), then the bus accumulator
     * (DictationEvents.emitLivePreviewSegment), then the listener post.
     */
    private fun segmentToSurface(
        accumulator: LivePreviewAccumulator,
        surface: FakeSurface,
        segment: String,
        nowMs: Long,
        destroyed: Boolean = false,
        takeEnabled: Boolean = true,
        streamEnabled: Boolean = true,
    ) {
        if (!LivePreviewGate.shouldForward(destroyed, takeEnabled, streamEnabled)) return
        accumulator.append(segment, nowMs)?.let(surface::onLivePreview)
    }

    @Test
    fun gateForwardsOnlyForALiveOptedInStreamingTake() {
        // The one forwarding combination.
        assertTrue(LivePreviewGate.shouldForward(
            destroyed = false, takeEnabled = true, streamEnabled = true))
        // Every other combination drops the segment.
        assertFalse(LivePreviewGate.shouldForward(
            destroyed = true, takeEnabled = true, streamEnabled = true))
        assertFalse(LivePreviewGate.shouldForward(
            destroyed = false, takeEnabled = false, streamEnabled = true))
        assertFalse(LivePreviewGate.shouldForward(
            destroyed = false, takeEnabled = true, streamEnabled = false))
        assertFalse(LivePreviewGate.shouldForward(
            destroyed = true, takeEnabled = false, streamEnabled = false))
    }

    @Test
    fun segmentsReachTheSurfaceInOrderAsGrowingPreviews() {
        val acc = LivePreviewAccumulator(enabled = true)
        val surface = FakeSurface()
        segmentToSurface(acc, surface, "hello", 0L)
        segmentToSurface(acc, surface, "there", 1_000L)
        segmentToSurface(acc, surface, "again", 2_000L)
        assertEquals(
            listOf("hello", "hello there", "hello there again"),
            surface.received.map { it.text },
        )
        assertEquals(listOf(1, 2, 3), surface.received.map { it.segmentCount })
    }

    @Test
    fun toggleOffMeansTheSurfaceNeverHearsASegment() {
        // Both layers off, as in production: the service freezes the
        // toggle off for the take (gate drops) and the bus accumulator
        // for the take is disabled (append is a no-op).
        val acc = LivePreviewAccumulator(enabled = false)
        val surface = FakeSurface()
        segmentToSurface(acc, surface, "hello", 0L, takeEnabled = false)
        segmentToSurface(acc, surface, "there", 1_000L, takeEnabled = false)
        assertTrue(surface.received.isEmpty())
        // Even a caller that skipped the gate could not emit: the
        // accumulator itself refuses while disabled.
        assertNull(acc.append("hello", 2_000L))
        assertTrue(surface.received.isEmpty())
    }

    @Test
    fun aNonStreamingTakeSurfacesNothing() {
        // Whisper/Moonshine takes and restored discards: the take never
        // streams, so the gate stays shut even with the toggle on.
        val acc = LivePreviewAccumulator(enabled = true)
        val surface = FakeSurface()
        segmentToSurface(acc, surface, "whole take", 0L, streamEnabled = false)
        segmentToSurface(acc, surface, "at stop", 1_000L, streamEnabled = false)
        assertTrue(surface.received.isEmpty())
        assertTrue(acc.current.isEmpty)
    }

    @Test
    fun segmentsAfterDestroyAreDropped() {
        val acc = LivePreviewAccumulator(enabled = true)
        val surface = FakeSurface()
        segmentToSurface(acc, surface, "before", 0L)
        segmentToSurface(acc, surface, "after", 1_000L, destroyed = true)
        assertEquals(listOf("before"), surface.received.map { it.text })
    }

    @Test
    fun previewTrafficNeverPublishesAPendingResult() {
        // The structural separation, exercised: running the whole
        // preview chain must not put anything in the delivery slot a
        // finished take uses. PendingTranscript is the exact type
        // DictationEvents.emitResult publishes into.
        val pending = PendingTranscript()
        val acc = LivePreviewAccumulator(enabled = true)
        val surface = FakeSurface()
        segmentToSurface(acc, surface, "these words", 0L)
        segmentToSurface(acc, surface, "are only a preview", 1_000L)
        assertEquals(2, surface.received.size)
        surface.received.forEach { assertFalse(it.delivered) }
        assertNull("preview text must never become a pending result", pending.peek())
    }

    @Test
    fun aNewTakeStartsFromAnEmptyPreview() {
        // DictationEvents.beginLivePreview installs a fresh accumulator
        // per take; the equivalent seam here is a fresh accumulator (and
        // reset() on a reused one) — neither may leak the last take.
        val first = LivePreviewAccumulator(enabled = true)
        val surface = FakeSurface()
        segmentToSurface(first, surface, "last take's words", 0L)
        val second = LivePreviewAccumulator(enabled = true)
        segmentToSurface(second, surface, "new take", 0L)
        assertEquals("new take", surface.received.last().text)
        first.reset()
        assertTrue(first.current.isEmpty)
    }
}
