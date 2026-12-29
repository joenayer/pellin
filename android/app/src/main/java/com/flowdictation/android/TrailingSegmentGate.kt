package com.flowdictation.android

import kotlin.math.sqrt

/** Facts about one decoded VAD segment of a take, in drain order. */
internal data class SegmentSignal(
    val durationSamples: Int,
    val rms: Float,
    val text: String,
    /**
     * Peak absolute amplitude of the segment. A voiced word peaks far above
     * its RMS (high crest factor); breath/room/tap noise sits close to its
     * RMS. Defaults to [rms] (a flat, noise-shaped segment) so facts built
     * without audio access read as noise, never as voice.
     */
    val peak: Float = rms,
)

/**
 * Decides whether the last text-producing segment of a take is a phantom
 * trailing filler (Oct 21, 2026 bug: dictations gained a short word at the
 * very end — "okay", "oh" — although the speaker made no sound after
 * finishing the sentence).
 *
 * Root cause (see ~/phantom-word investigation): the take's tail is retained
 * verbatim, the VAD's still-open fragment is force-flushed at stop, and the
 * only acceptance test a segment ever faced was non-emptiness — so a
 * near-silent tail fragment (breath, room sound, the stop tap) decoded by
 * the model as a lone filler was joined onto the sentence. This gate is the
 * missing acceptance test, deliberately conservative: a segment is dropped
 * only when ALL of these hold —
 *  (a) it is the last segment of the take that produced text, with at least
 *      one real segment before it,
 *  (b) it is short (< [MAX_TRAILING_SAMPLES]) AND quiet (its RMS is under
 *      [MAX_TRAILING_RMS_RATIO] of the take's speech level),
 *  (c) its decoded text is exactly one word from [FILLER_WORDS],
 *  (d) its waveform is noise-shaped: its peak stays within
 *      [MAX_NOISE_CREST] of its RMS (a voiced word crests far above its
 *      RMS however quietly it is spoken; breath/room noise does not).
 * Anything failing even one condition is kept untouched: a real trailing
 * word spoken with energy, or for longer than the cap, always survives.
 * Pure logic over segment facts so it is JVM-testable without native libs.
 */
internal object TrailingSegmentGate {

    /** 0.6 s at 16 kHz: longer than any breath/tap blip, shorter than a spoken phrase. */
    const val MAX_TRAILING_SAMPLES = 9_600

    /** ~10.5 dB below the take's speech level counts as quiet tail, not speech. */
    const val MAX_TRAILING_RMS_RATIO = 0.3f

    /**
     * A segment is only phantom-shaped when its peak stays within this
     * multiple of its RMS. Voiced speech — even spoken softly — crests well
     * above it; breath and room noise do not.
     */
    const val MAX_NOISE_CREST = 2.5f

    /** The closed filler set from the bug report; keep tight, one place. */
    val FILLER_WORDS: Set<String> = setOf("oh", "okay", "ok", "uh", "um", "hmm", "ah", "eh")

    /** Energy-weighted RMS over [segments] (a take's speech level). 0 when empty. */
    fun speechLevelRms(segments: List<SegmentSignal>): Float {
        var energy = 0.0
        var total = 0L
        for (segment in segments) {
            if (segment.durationSamples > 0) {
                energy += segment.rms.toDouble() * segment.rms * segment.durationSamples
                total += segment.durationSamples
            }
        }
        return if (total == 0L) 0f else sqrt(energy / total).toFloat()
    }

    /**
     * The single word [text] decodes to, stripped of case and surrounding
     * punctuation — or null when it is not exactly one word ("thank you",
     * "okay then", "" are all null, so they can never be dropped).
     */
    fun singleWord(text: String): String? {
        val cleaned = text.trim().lowercase().trim { !it.isLetterOrDigit() }
        if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() }) return null
        return cleaned
    }

    /**
     * Index of the segment to drop from [segments], or null to keep all.
     * [segments] are one take's segments in decode order, aligned with the
     * texts that would be joined.
     */
    fun dropIndex(segments: List<SegmentSignal>): Int? {
        if (segments.size < 2) return null
        val index = segments.indexOfLast { it.text.isNotBlank() }
        // The trailing text must have at least one real segment before it;
        // a take whose only words are the candidate is kept whole.
        if (index <= 0) return null
        val last = segments[index]
        val word = singleWord(last.text) ?: return null
        if (word !in FILLER_WORDS) return null
        if (last.durationSamples >= MAX_TRAILING_SAMPLES) return null
        val speech = speechLevelRms(segments.subList(0, index))
        if (speech <= 0f) return null
        if (last.rms >= speech * MAX_TRAILING_RMS_RATIO) return null
        // RMS alone cannot tell a breath-noise phantom from a real word
        // spoken softly — the crest factor can. A segment that peaks like
        // voice is kept however quiet it is. (A zero-energy segment has no
        // crest to judge and stays phantom-shaped, as before.)
        if (last.rms > 0f && last.peak >= last.rms * MAX_NOISE_CREST) return null
        return index
    }
}
