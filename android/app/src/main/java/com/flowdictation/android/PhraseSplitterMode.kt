package com.flowdictation.android

/**
 * The Settings choice for how aggressively [OpenPhraseSplitter] cuts an
 * unbroken stream of speech into phrases (Settings → Sound and touch →
 * "Phrase splitting"). Joel's accuracy investigation, Oct 2026: the
 * splitter force-cutting every 8–10 s is a prime suspect for the reported
 * accuracy regression, so the choice doubles as the accuracy rig's
 * override — the same audio can be re-run with splitting relaxed or off
 * and the word-error rates compared like for like.
 */
enum class PhraseSplitterMode(val id: String) {
    /** Today's behaviour: look for a quiet frame after 8 s, cut by 10 s. */
    ON("on"),

    /** Longer phrases: look after 20 s, cut by 30 s. */
    RELAXED("relaxed"),

    /** No forced cuts; only natural pauses (and the VAD's own cap) split. */
    OFF("off");

    companion object {
        /** Unknown or absent stored values fall back to [ON]: no silent change. */
        fun fromId(id: String?): PhraseSplitterMode =
            entries.firstOrNull { it.id == id } ?: ON
    }
}

/** The (soft, hard) open-phrase bounds a mode hands to [OpenPhraseSplitter]. */
internal object PhraseSplitterSettings {
    const val RELAXED_SOFT_SAMPLES = 20 * OpenPhraseSplitter.SAMPLE_RATE
    const val RELAXED_HARD_SAMPLES = 30 * OpenPhraseSplitter.SAMPLE_RATE

    fun softLimitSamples(mode: PhraseSplitterMode): Int = when (mode) {
        PhraseSplitterMode.ON -> OpenPhraseSplitter.DEFAULT_SOFT_LIMIT_SAMPLES
        PhraseSplitterMode.RELAXED -> RELAXED_SOFT_SAMPLES
        PhraseSplitterMode.OFF -> Int.MAX_VALUE
    }

    fun hardLimitSamples(mode: PhraseSplitterMode): Int = when (mode) {
        PhraseSplitterMode.ON -> OpenPhraseSplitter.DEFAULT_HARD_LIMIT_SAMPLES
        PhraseSplitterMode.RELAXED -> RELAXED_HARD_SAMPLES
        PhraseSplitterMode.OFF -> Int.MAX_VALUE
    }

    /** A splitter honouring [mode]; OFF is unbounded limits, never a cut. */
    fun create(mode: PhraseSplitterMode): OpenPhraseSplitter = OpenPhraseSplitter(
        softLimitSamples = softLimitSamples(mode),
        hardLimitSamples = hardLimitSamples(mode),
    )
}
