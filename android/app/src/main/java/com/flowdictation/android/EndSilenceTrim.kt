package com.flowdictation.android

/**
 * Trims the below-floor tail from the end of a take before its final decode
 * (part of the Oct 21, 2026 phantom-trailing-word fix): the seconds between
 * the end of the last sentence and the stop tap — breath, room sound, tap
 * noise — otherwise reach the model, which can render them as a spurious
 * trailing word.
 *
 * The boundary is computed from per-window RMS (reusing
 * [OpenPhraseSplitter.windowRms]): a window counts as speech when its RMS
 * reaches [FLOOR_RATIO] of the take's reference level (the energy mean of
 * the loudest quartile of windows, a robust stand-in for speech level that
 * works whether the take is mostly speech or mostly tail). Everything up to
 * the last above-floor window is always kept, plus a [PAD_MS] pad after it;
 * only the tail beyond that is cut. Pure function over sample arrays.
 */
internal object EndSilenceTrim {

    /** Kept after the last above-floor window, so a soft final syllable survives. */
    const val PAD_MS = 150

    /** ~14 dB below the reference level counts as silence. */
    const val FLOOR_RATIO = 0.2f

    /** A below-floor window is voiced at this multiple of the silence floor. */
    const val VOICED_RATIO = 4f

    /** Shortest below-floor run treated as a voiced word, not a blip (2 x 32 ms). */
    const val MIN_VOICED_RUN = 2

    fun padSamples(sampleRate: Int): Int = sampleRate * PAD_MS / 1000

    /**
     * The end index (exclusive) the take should be decoded up to: the full
     * size when nothing trims, otherwise the end of the last above-floor
     * window plus the pad, clamped to the array. Never 0: a take with no
     * above-floor window at all keeps its first [PAD_MS] rather than being
     * emptied.
     */
    fun trimmedEnd(samples: FloatArray, sampleRate: Int = 16_000): Int {
        val pad = padSamples(sampleRate)
        if (samples.size <= pad) return samples.size
        val windowSize = OpenPhraseSplitter.WINDOW_SAMPLES
        val windowCount = (samples.size + windowSize - 1) / windowSize
        val window = FloatArray(windowSize)
        val rms = FloatArray(windowCount)
        for (i in 0 until windowCount) {
            val start = i * windowSize
            val count = minOf(windowSize, samples.size - start)
            samples.copyInto(window, destinationOffset = 0, startIndex = start, endIndex = start + count)
            rms[i] = OpenPhraseSplitter.windowRms(window, count)
        }
        val reference = referenceLevel(rms)
        if (reference <= 0f) return minOf(samples.size, pad)
        val floor = reference * FLOOR_RATIO
        val lastSpeech = rms.indexOfLast { it >= floor }
        if (lastSpeech < 0) return minOf(samples.size, pad)
        var end = (lastSpeech + 1) * windowSize + pad
        // A genuine final word is often spoken below the floor (the natural
        // sentence-final volume drop): when a run of below-floor windows
        // after the last loud window is still clearly above the take's
        // silence floor, it is voiced content, not tail noise, and the
        // keep-boundary extends through it. Uniform tail noise calibrates
        // the silence floor to itself, so the phantom tail still trims
        // exactly as before.
        val voicedEnd = lastVoicedBelowFloorEnd(rms, floor, lastSpeech)
        if (voicedEnd >= 0) end = maxOf(end, (voicedEnd + 1) * windowSize + pad)
        return minOf(samples.size, end)
    }

    /**
     * End index of the last run of at least [MIN_VOICED_RUN] consecutive
     * below-floor windows after [lastSpeech] whose RMS exceeds
     * [VOICED_RATIO] x the take's silence floor (the median RMS of its
     * below-floor windows), or -1 when no such run exists. A lone blip
     * (a tap) never forms a run; a softly spoken word does.
     */
    private fun lastVoicedBelowFloorEnd(rms: FloatArray, floor: Float, lastSpeech: Int): Int {
        val belowFloor = rms.filter { it < floor }
        if (belowFloor.isEmpty()) return -1
        val sorted = belowFloor.sorted()
        val silenceFloor = sorted[sorted.size / 2]
        val voicedThreshold = silenceFloor * VOICED_RATIO
        var runLength = 0
        var lastRunEnd = -1
        for (i in lastSpeech + 1 until rms.size) {
            if (rms[i] > voicedThreshold) {
                runLength++
                if (runLength >= MIN_VOICED_RUN) lastRunEnd = i
            } else {
                runLength = 0
            }
        }
        return lastRunEnd
    }

    /** [samples] cut to [trimmedEnd]; the original array when nothing trims. */
    fun trim(samples: FloatArray, sampleRate: Int = 16_000): FloatArray {
        val end = trimmedEnd(samples, sampleRate)
        return if (end >= samples.size) samples else samples.copyOf(end)
    }

    /** Energy mean of the loudest quartile of window RMS values. */
    private fun referenceLevel(windowRms: FloatArray): Float {
        if (windowRms.isEmpty()) return 0f
        val sorted = windowRms.sortedDescending()
        val topCount = maxOf(1, (windowRms.size + 3) / 4)
        var energy = 0.0
        for (i in 0 until topCount) energy += sorted[i].toDouble() * sorted[i]
        return kotlin.math.sqrt(energy / topCount).toFloat()
    }
}
