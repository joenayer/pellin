package com.flowdictation.android

/**
 * Live transcript preview (Round 4, wC): the display-only accumulation of
 * the phrases the incremental VAD path has already decoded while a take
 * is still being recorded.
 *
 * Separation contract — this type is the structural guarantee, not a
 * comment on some other type:
 *
 *  - A preview is a [LivePreview] value. It is a different type from the
 *    delivered-result values (`PendingTranscript.Result`, the
 *    `onResult` / `onAutoResult` payloads), it carries
 *    [LivePreview.delivered] which is always `false`, and it has no
 *    operation that publishes, delivers, saves or formats it. Final text
 *    reaches the editor, another app and history only through the
 *    unchanged `finishUtterance` → `FormattingPipeline` /
 *    `AutoInputDelivery` path in `DictationService.finishRecording`,
 *    which never reads a preview.
 *  - The accumulator only ever *appends* decoded segments, in the order
 *    the recognizer drained them — the same order the take's final
 *    assembly joins its segment list in — so the preview reads exactly
 *    like the words so far, never reordered or edited.
 *
 * Cadence: callers are segment boundaries (a VAD phrase was just
 * decoded), and [LivePreviewAccumulator.append] additionally coalesces
 * bursts: a segment arriving within [COALESCE_MS] of the last emitted
 * preview is held, not emitted, and is released by the next segment
 * after the interval or by [LivePreviewAccumulator.flush]. No timers,
 * no per-audio-chunk work, and nothing here touches the M6 disc level —
 * the listening animation stays driven by live mic RMS only
 * (`DictationEvents.emitLevel`), exactly as before.
 */

/** One live preview snapshot. [delivered] is invariantly false. */
data class LivePreview(
    val text: String,
    val segmentCount: Int,
) {
    /** A preview is never a delivery; there is no delivered preview. */
    val delivered: Boolean get() = false

    val isEmpty: Boolean get() = text.isEmpty()
}

/**
 * Joins decoded mid-take segments into the running preview and decides
 * when a new snapshot is worth emitting.
 *
 * @param enabled the "Show words as I speak" choice, frozen for the
 *   take (see `Prefs.livePreviewEnabled`). When false, [append] and
 *   [flush] are no-ops that emit nothing and retain nothing: with the
 *   toggle off there are no preview events at all.
 */
class LivePreviewAccumulator(private val enabled: Boolean) {

    private val segments = ArrayList<String>()
    private var lastEmittedAtMs: Long? = null
    private var lastEmittedText: String = ""
    private var heldChange = false

    /** The current preview, whether or not it has been emitted yet. */
    val current: LivePreview
        get() = LivePreview(
            text = segments.joinToString(" "),
            segmentCount = segments.size,
        )

    val isEnabled: Boolean get() = enabled

    /**
     * Appends one decoded segment, in drain order. Blank segments (a
     * VAD segment that decoded to nothing) change nothing and emit
     * nothing. Returns the preview to show, or null when nothing should
     * be emitted now: the toggle is off, the segment was blank, or this
     * segment landed inside the coalescing window and is held for
     * [flush] / the next segment.
     */
    fun append(segment: String, nowMs: Long): LivePreview? {
        if (!enabled) return null
        val clean = segment.trim()
        if (clean.isEmpty()) return null
        segments.add(clean)
        val last = lastEmittedAtMs
        if (last != null && nowMs - last < COALESCE_MS) {
            heldChange = true
            return null
        }
        return emit(nowMs)
    }

    /**
     * Releases a preview held by the coalescing window. Returns null
     * when there is nothing held (or the toggle is off). [force]
     * releases regardless of the interval — used when the surface is
     * going away and a final glance is better than a stale one; it is
     * never used to promote a preview into a result.
     */
    fun flush(nowMs: Long, force: Boolean = false): LivePreview? {
        if (!enabled || !heldChange) return null
        val last = lastEmittedAtMs
        if (!force && last != null && nowMs - last < COALESCE_MS) return null
        return emit(nowMs)
    }

    private fun emit(nowMs: Long): LivePreview {
        lastEmittedAtMs = nowMs
        heldChange = false
        val preview = current
        lastEmittedText = preview.text
        return preview
    }

    /** Drops every segment. A cleared preview emits nothing itself. */
    fun reset() {
        segments.clear()
        lastEmittedAtMs = null
        lastEmittedText = ""
        heldChange = false
    }

    /** The last text actually emitted, or "" when none was. */
    val lastEmitted: String get() = lastEmittedText

    companion object {
        /** Minimum spacing between emitted previews. */
        const val COALESCE_MS: Long = 150L
    }
}

/**
 * The forwarding gate on the segment→bus link, as a pure decision so
 * the wiring is JVM-testable: `DictationService` installs exactly this
 * check as the transcriber's segment callback, forwarding to
 * `DictationEvents.emitLivePreviewSegment`. A segment is forwarded
 * only while the service is alive, the take opted in at its start
 * (the frozen toggle), and the take is actually streaming — the three
 * facts that together mean "these words were decoded mid-take on the
 * incremental path".
 */
object LivePreviewGate {
    fun shouldForward(
        destroyed: Boolean,
        takeEnabled: Boolean,
        streamEnabled: Boolean,
    ): Boolean = !destroyed && takeEnabled && streamEnabled
}

/** Pure display shaping for the live preview surfaces. */
object LivePreviewPolicy {

    /**
     * Maximum characters of preview the bubble line can show. The
     * bubble talks over another app, so it stays one compact line: this
     * window is its whole budget (see [bubbleText]).
     */
    const val BUBBLE_MAX_CHARS: Int = 48

    /**
     * The bubble's live line: the *trailing* window of the preview —
     * the words just spoken are the ones a speaker checks — capped at
     * [maxChars]. When the head is cut, a leading "…" says so. A single
     * over-long word is hard-capped the same way. The full preview is
     * untouched; this shapes only what the small surface draws.
     */
    fun bubbleText(previewText: String, maxChars: Int = BUBBLE_MAX_CHARS): String {
        val text = previewText.trim()
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return "…"
        val tail = text.takeLast(maxChars - 1)
        // Prefer starting the window on a word boundary when one is
        // near the cut, so the line never opens mid-word if it can help
        // it; the leading ellipsis still marks the omission.
        val boundary = tail.indexOf(' ')
        val trimmed = if (boundary in 1..(tail.length / 3)) tail.substring(boundary + 1) else tail
        return "…" + trimmed
    }

    /**
     * Character budget for the main screen's preview (three lines).
     * Same trailing-window rule as the bubble (B9): the preview must
     * always end at the word just spoken, so a long take never leaves
     * the beginning frozen on screen while the tail scrolls away.
     */
    const val MAIN_MAX_CHARS: Int = 240

    /** The main screen's live line: the trailing window of the preview. */
    fun mainText(previewText: String, maxChars: Int = MAIN_MAX_CHARS): String =
        bubbleText(previewText, maxChars)

    /** True when a preview snapshot should be drawn at all. */
    fun shouldShow(preview: LivePreview, recording: Boolean): Boolean =
        recording && !preview.isEmpty
}
