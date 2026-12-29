package com.flowdictation.android

/**
 * Disc frame-loop duty-cycle counters for the Developer diagnostics export
 * (P0-1 §9.2): how many frames the live disc's runnable has executed and
 * how much loop time it has accumulated, since process start. Written only
 * by LiveDiscDrawable's frame runnable (two plain field writes per frame,
 * no allocation); read by the diagnostics export. Counts only — no
 * dictation content, ever.
 */
internal object DiscLoopStats {

    /** Frames executed by the disc frame runnable since process start. */
    @Volatile
    var framesDrawn: Long = 0

    /** Accumulated frame time (dt between frames, clamped per frame). */
    @Volatile
    var loopActiveMs: Long = 0
}
