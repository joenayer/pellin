package com.flowdictation.android

/**
 * A short memory of the mic levels the app actually delivered to its
 * listeners (Round 5, P0 support): the last [CAPACITY] samples of
 * [DictationEvents.emitLevel], taken at most one per [SAMPLE_EVERY_MS].
 *
 * Why this exists: the M6 disc's motion is driven by these values, and a
 * report of "the disc does not respond to my voice" cannot be chased
 * without knowing whether the levels moved. The Developer diagnostics
 * export prints this summary — counts and levels only, never audio — so
 * one export from the phone that shows the problem settles which hop is
 * flat: capture, dispatch, or the disc itself (whose loop counters ride
 * in the same export, see DiscLoopStats).
 *
 * Pure and clock-fed by the caller, so it is unit-tested without Android.
 */
internal object LevelTrace {

    const val CAPACITY = 240
    const val SAMPLE_EVERY_MS = 250L

    private val samples = ArrayDeque<Float>()
    private var lastSampleAtMs = 0L
    private var hasSample = false
    private var totalSeen = 0L

    @Synchronized
    fun record(level01: Float, nowMs: Long) {
        totalSeen++
        // The hasSample flag is load-bearing: a sentinel start value
        // (Long.MIN_VALUE) makes the first subtraction overflow and
        // throttle every sample forever — the gate's LevelTraceTest
        // caught exactly that.
        if (hasSample && nowMs - lastSampleAtMs < SAMPLE_EVERY_MS) return
        hasSample = true
        lastSampleAtMs = nowMs
        samples.addLast(level01.coerceIn(0f, 1f))
        while (samples.size > CAPACITY) samples.removeFirst()
    }

    @Synchronized
    fun clear() {
        samples.clear()
        lastSampleAtMs = 0L
        hasSample = false
        totalSeen = 0
    }

    /** One-line summary for the diagnostics export. */
    @Synchronized
    fun summary(): String {
        if (samples.isEmpty()) return "mic level trace: no samples recorded this process"
        val min = samples.min()
        val max = samples.max()
        val last = samples.last()
        val tail = samples.takeLast(12).joinToString(" ") { "%.2f".format(it) }
        return "mic level trace: ${samples.size} samples (of $totalSeen level updates) · " +
            "min %.2f · max %.2f · last %.2f · recent: $tail".format(min, max, last)
    }
}
