package com.flowdictation.android

import kotlin.math.sqrt

/**
 * Bounds how much speech the VAD may hold as one open phrase, so the decode
 * left after Stop stays short even when the speaker never pauses.
 *
 * Silero's own maxSpeechDuration only makes the detector stricter (threshold
 * 0.9, 0.1 s silence) once its buffer passes the limit; on loud unbroken
 * speech the probability may never dip, so no split happens (verified on
 * device: a dense 26 s clip stays one segment at maxSpeechDuration 8). This
 * splitter instead watches window energy: once the open phrase passes
 * [softLimitSamples], the first window that is the quietest of the trailing
 * [lookbackWindows] windows triggers a split before that window is fed, so
 * the cut lands at a low-energy frame rather than mid-word. [hardLimitSamples]
 * guarantees the bound even if no dip occurs.
 *
 * Pure logic over per-window RMS values; the caller owns the VAD and performs
 * the actual flush/drain. Windows are the 512-sample Silero windows.
 */
internal class OpenPhraseSplitter(
    private val softLimitSamples: Int = DEFAULT_SOFT_LIMIT_SAMPLES,
    private val hardLimitSamples: Int = DEFAULT_HARD_LIMIT_SAMPLES,
    private val lookbackWindows: Int = DEFAULT_LOOKBACK_WINDOWS,
) {
    init {
        require(softLimitSamples > 0 && hardLimitSamples >= softLimitSamples)
        require(lookbackWindows > 0)
    }

    private val recentRms = FloatArray(lookbackWindows)
    private var recentCount = 0
    private var recentIndex = 0

    /** Real samples fed while the VAD has had a phrase open, since it last closed. */
    var openSamples: Int = 0
        private set

    /** True when the caller should flush the VAD before feeding this window. */
    fun shouldSplitBefore(windowRms: Float): Boolean {
        if (openSamples >= hardLimitSamples) return true
        if (openSamples < softLimitSamples || recentCount == 0) return false
        var min = Float.MAX_VALUE
        for (i in 0 until recentCount) {
            if (recentRms[i] < min) min = recentRms[i]
        }
        return windowRms <= min
    }

    /**
     * Record a fed window. [samples] is its real (unpadded) sample count.
     * [speechOpen] is the VAD's state after the window: silence does not count
     * toward the bound, so a long think before speaking cannot force a hard
     * cut a few seconds into the first sentence.
     */
    fun onWindowFed(windowRms: Float, samples: Int, speechOpen: Boolean = true) {
        recentRms[recentIndex] = windowRms
        recentIndex = (recentIndex + 1) % lookbackWindows
        if (recentCount < lookbackWindows) recentCount++
        openSamples = if (speechOpen) openSamples + samples else 0
    }

    /** A phrase completed (natural pause or our flush): the bound restarts. */
    fun onPhraseClosed() {
        openSamples = 0
    }

    fun reset() {
        recentRms.fill(0f)
        recentCount = 0
        recentIndex = 0
        openSamples = 0
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW_SAMPLES = 512

        /** Start looking for a quiet frame after 8 s of open phrase. */
        const val DEFAULT_SOFT_LIMIT_SAMPLES = 8 * SAMPLE_RATE

        /** Never let an open phrase exceed 10 s, dip or not. */
        const val DEFAULT_HARD_LIMIT_SAMPLES = 10 * SAMPLE_RATE

        /** 47 windows of 32 ms ≈ 1.5 s of trailing energy history. */
        const val DEFAULT_LOOKBACK_WINDOWS = 47

        fun windowRms(samples: FloatArray): Float = windowRms(samples, samples.size)

        /** RMS over the first [count] real samples of a (possibly padded) window. */
        fun windowRms(samples: FloatArray, count: Int): Float {
            val n = minOf(count, samples.size)
            if (n <= 0) return 0f
            var sum = 0.0
            for (i in 0 until n) sum += (samples[i] * samples[i]).toDouble()
            return sqrt(sum / n).toFloat()
        }
    }
}

/**
 * Recognizer thread policy for phones: half the cores, at least 2, at most 4.
 * On big.LITTLE phones half the cores approximates the big cluster; the cap
 * leaves cores for the UI, audio capture, and the single decode executor, and
 * matches the measured knee (2→4 threads still helps, beyond the core count
 * does not). The VAD stays at 1 thread: it is tiny and runs per 32 ms window.
 */
internal fun recognizerThreadCount(processors: Int): Int =
    minOf(4, maxOf(2, processors / 2))
