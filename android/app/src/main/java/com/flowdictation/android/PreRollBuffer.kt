package com.flowdictation.android

/**
 * Rolling pre-roll for a warmed microphone (Batch D, I-084): holds the
 * last [capacityMs] of warm audio so a take that starts while the user is
 * already speaking keeps its first word.
 *
 * Pure: a fixed ring of samples. [drain] hands the held samples over
 * exactly once, oldest first; a second drain is empty. Not thread-safe —
 * [AudioCapture] calls it only under its capture lock.
 */
internal class PreRollBuffer(
    private val sampleRate: Int,
    val capacityMs: Int = CAPACITY_MS,
) {
    val capacitySamples: Int = sampleRate * capacityMs / 1000

    private val ring = ShortArray(capacitySamples)
    private var head = 0 // ring index of the oldest held sample

    var size: Int = 0
        private set

    /** Appends the first [count] samples of [chunk], dropping the oldest. */
    fun offer(chunk: ShortArray, count: Int = chunk.size) {
        val n = minOf(count, chunk.size)
        if (n <= 0 || capacitySamples == 0) return
        if (n >= capacitySamples) {
            // Only the chunk's own tail survives.
            chunk.copyInto(ring, 0, n - capacitySamples, n)
            head = 0
            size = capacitySamples
            return
        }
        var written = 0
        var tail = (head + size) % capacitySamples
        while (written < n) {
            val run = minOf(n - written, capacitySamples - tail)
            chunk.copyInto(ring, tail, written, written + run)
            written += run
            tail = (tail + run) % capacitySamples
        }
        val overflow = size + n - capacitySamples
        if (overflow > 0) head = (head + overflow) % capacitySamples
        size = minOf(size + n, capacitySamples)
    }

    /** Returns the held samples oldest-first and empties the buffer. */
    fun drain(): ShortArray {
        if (size == 0) return ShortArray(0)
        val out = ShortArray(size)
        val firstRun = minOf(size, capacitySamples - head)
        ring.copyInto(out, 0, head, head + firstRun)
        if (firstRun < size) ring.copyInto(out, firstRun, 0, size - firstRun)
        head = 0
        size = 0
        return out
    }

    /** Drops everything without handing it over (a warm that never began). */
    fun clear() {
        head = 0
        size = 0
    }

    companion object {
        /**
         * R4 P0: was 300 ms. Warm audio beyond the ring is discarded
         * outright (AudioCapture's warm branch offers to this ring only),
         * so any speech that began more than [CAPACITY_MS] before the
         * take committed — e.g. the user started talking while the model
         * was still loading in PREPARING — lost its onset permanently.
         * 1 s of 16 kHz PCM16 is 32 KB; the ring only ever holds audio
         * from inside the armed PREPARING window, after the user's
         * explicit start, so a longer ring captures more of the take the
         * user asked for and nothing from before it.
         */
        const val CAPACITY_MS = 1000
    }
}
