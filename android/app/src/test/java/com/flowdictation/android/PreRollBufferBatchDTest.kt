package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test

/**
 * Batch D — I-084 (mic pre-warm + ring buffer), at the ring-buffer seam
 * the plan names. The buffer holds the last [PreRollBuffer.CAPACITY_MS]
 * of warm audio; [PreRollBuffer.drain] hands it over exactly once, in
 * order.
 *
 * R4 P0: capacity was 300 ms at Batch D and is 1 s now — warm audio
 * beyond the ring is discarded, so a 300 ms ring permanently lost the
 * onset of any speech that began during the model load in PREPARING.
 */
class PreRollBufferBatchDTest {

    @Test fun capacityIsExactlyOneSecondAtTheCaptureRate() {
        val buffer = PreRollBuffer(sampleRate = 16000)
        assertEquals(16000, buffer.capacitySamples)
        assertEquals(1000, buffer.capacityMs)
    }

    @Test fun holdsExactlyTheCapacityAndDropsTheOldestFirst() {
        val buffer = PreRollBuffer(sampleRate = 1000) // 1000 samples capacity
        buffer.offer(ShortArray(600) { it.toShort() })
        buffer.offer(ShortArray(600) { (600 + it).toShort() })
        assertEquals(1000, buffer.size)
        val drained = buffer.drain()
        assertEquals(1000, drained.size)
        // The first 200 samples were pushed out; order is preserved.
        assertArrayEquals(ShortArray(1000) { (200 + it).toShort() }, drained)
    }

    @Test fun speechOnsetAlmostASecondBeforeTheTakeSurvives() {
        // The loss the 300 ms ring made permanent: the onset sits ~900 ms
        // before the take commits (the user started speaking while the
        // model loaded). Every one of those samples must drain, in order.
        val buffer = PreRollBuffer(sampleRate = 16000)
        val warm = ShortArray(16000) { it.toShort() } // 1 s, index = value
        buffer.offer(warm)
        val drained = buffer.drain()
        assertEquals(16000, drained.size)
        assertArrayEquals(warm, drained)
    }

    @Test fun drainReturnsInOrderAndExactlyOnce() {
        val buffer = PreRollBuffer(sampleRate = 16000)
        buffer.offer(shortArrayOf(1, 2, 3))
        buffer.offer(shortArrayOf(4, 5))
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5), buffer.drain())
        assertEquals(0, buffer.size)
        assertArrayEquals(ShortArray(0), buffer.drain())
    }

    @Test fun chunkBoundariesDoNotDuplicateOrDropSamples() {
        val buffer = PreRollBuffer(sampleRate = 16000)
        val source = ShortArray(20000) { (it % 30000).toShort() }
        var offset = 0
        while (offset < source.size) {
            val n = minOf(512, source.size - offset)
            buffer.offer(source.copyOfRange(offset, offset + n))
            offset += n
        }
        val drained = buffer.drain()
        assertEquals(16000, drained.size)
        assertArrayEquals(source.copyOfRange(source.size - 16000, source.size), drained)
    }

    @Test fun partialChunkOffersRespectTheCount() {
        val buffer = PreRollBuffer(sampleRate = 16000)
        val chunk = shortArrayOf(9, 8, 7, 6, 5)
        buffer.offer(chunk, 3)
        assertArrayEquals(shortArrayOf(9, 8, 7), buffer.drain())
    }

    @Test fun clearDropsEverythingWithoutDraining() {
        val buffer = PreRollBuffer(sampleRate = 16000)
        buffer.offer(shortArrayOf(1, 2, 3))
        buffer.clear()
        assertEquals(0, buffer.size)
        assertArrayEquals(ShortArray(0), buffer.drain())
    }
}
