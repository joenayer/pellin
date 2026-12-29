package com.flowdictation.android

/**
 * Turns arbitrary audio chunks into complete Silero windows without padding.
 * Only [finishWindow] may return a zero-padded final window.
 */
internal class IncrementalVadAudioBuffer(private val windowSize: Int = WINDOW_SIZE) {
    init { require(windowSize > 0) }

    private val pending = FloatArray(windowSize)
    private var pendingCount = 0

    /**
     * Running FNV-1a hash over every sample appended so far, in order.
     * [reconcile] uses it to verify the streamed samples really are the
     * prefix of the final capture — a count alone cannot tell (a seeded /
     * restored take streams only the post-restore suffix; a dropped chunk
     * leaves a gap), and assuming a prefix that is not there feeds the VAD
     * re-ordered, duplicated audio.
     */
    private var streamHash: Long = FNV_OFFSET_BASIS

    /** Number of real samples accepted so far, excluding any final padding. */
    var sampleCount: Int = 0
        private set

    /** Add samples and call [onWindow] once for each newly completed window. */
    fun append(samples: FloatArray, onWindow: (FloatArray) -> Unit) {
        appendRange(samples, 0, samples.size, onWindow)
    }

    /**
     * Reconcile the streamed input with the final captured audio. If streaming
     * received more samples than the final capture contains, or the streamed
     * samples are not exactly the capture's prefix (a seeded take streams
     * only the post-restore suffix; a dropped chunk leaves a gap), return
     * false and leave the caller to restart with the full batch. Otherwise
     * only the missing suffix is appended, exactly once.
     */
    fun reconcile(fullSamples: FloatArray, onWindow: (FloatArray) -> Unit): Boolean {
        if (sampleCount > fullSamples.size) return false
        if (hashOf(fullSamples, 0, sampleCount) != streamHash) return false
        appendRange(fullSamples, sampleCount, fullSamples.size, onWindow)
        return true
    }

    /** Return a padded final window only when a real partial window remains. */
    fun finishWindow(): FloatArray? {
        if (pendingCount == 0) return null
        return pending.copyOf()
    }

    fun reset() {
        pending.fill(0f)
        pendingCount = 0
        sampleCount = 0
        streamHash = FNV_OFFSET_BASIS
    }

    private fun hashOf(samples: FloatArray, startIndex: Int, endIndex: Int): Long {
        var hash = FNV_OFFSET_BASIS
        for (i in startIndex until endIndex) {
            hash = (hash xor samples[i].toRawBits().toLong()) * FNV_PRIME
        }
        return hash
    }

    private fun appendRange(
        samples: FloatArray,
        startIndex: Int,
        endIndex: Int,
        onWindow: (FloatArray) -> Unit,
    ) {
        require(startIndex in 0..endIndex && endIndex <= samples.size)
        for (i in startIndex until endIndex) {
            streamHash = (streamHash xor samples[i].toRawBits().toLong()) * FNV_PRIME
        }
        sampleCount += endIndex - startIndex
        var sourceIndex = startIndex
        while (sourceIndex < endIndex) {
            val count = minOf(windowSize - pendingCount, endIndex - sourceIndex)
            samples.copyInto(
                destination = pending,
                destinationOffset = pendingCount,
                startIndex = sourceIndex,
                endIndex = sourceIndex + count,
            )
            pendingCount += count
            sourceIndex += count
            if (pendingCount == windowSize) {
                onWindow(pending.copyOf())
                pending.fill(0f)
                pendingCount = 0
            }
        }
    }

    companion object {
        const val WINDOW_SIZE = 512
        private const val FNV_OFFSET_BASIS: Long = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME: Long = 1099511628211L // 0x100000001b3
    }
}

/** Per-take state kept separate so a failed or cancelled take cannot leak words. */
internal class IncrementalVadSession(
    val splitter: OpenPhraseSplitter = OpenPhraseSplitter(),
) {
    val audio = IncrementalVadAudioBuffer()
    val text = ArrayList<String>()
    var failure: Throwable? = null
        private set

    val requiresBatchFallback: Boolean get() = failure != null

    fun fail(cause: Throwable) {
        if (failure == null) failure = cause
    }

    fun clear() {
        audio.reset()
        splitter.reset()
        text.clear()
        failure = null
    }
}
