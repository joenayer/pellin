package com.flowdictation.android

/**
 * SEED-6: the Settings choice for how much [PromptCleanup] tidies a
 * transcript ("Clean up my words" in Settings, where the old binary
 * "Remove filler words" switch lived). The presets are a choice of
 * strength over the stages that already exist in [PromptCleanup] — no
 * preset adds a formatting rule of its own:
 *
 * - [OFF] — cleanup does not run. This is the stored-cleanup-off
 *   behaviour every install has had.
 * - [LIGHT] — filler removal only: the line-leading and inline fillers
 *   (um / uh / erm) and the sentence-start discourse fillers
 *   ("so basically", "you know", "I mean", "like,"). Light skips
 *   everything Standard does after that point: the cut-off restart
 *   collapse, the pause-marked correction, and the spacing /
 *   missing-space tidy. Every edit Light makes is one Standard also
 *   makes, in the same order, so Light's output is Standard's work
 *   stopped early — never a different edit.
 * - [STANDARD] — today's cleanup, exactly: the full [PromptCleanup]
 *   stage list. A stored cleanup ON has always meant this. (Repeated
 *   words and phrases are not a stage in any preset: the fidelity
 *   fix removed their deletion from [PromptCleanup] — repeats stay
 *   as spoken.)
 * - [MORE_PARAGRAPHS] — modelled and round-tripped (Prefs + settings
 *   transfer) but NOT offered in Settings and NOT a distinct pipeline
 *   behaviour today: it runs as [STANDARD]. No existing stage can
 *   honestly back it — the only paragraph breaks in the formatter are
 *   the ones the speaker asks for (the "new paragraph" command, F04)
 *   and the email greeting/closing layout (F08); the formatting spec
 *   forbids generating breaks from length, breathing or topic
 *   (design/2.3/formatting/SPEC.md, F04: "Never generate breaks based
 *   on transcript length, breathing, topic guessing or visual
 *   wrapping"), and the phrase splitter's boundaries are audio-level —
 *   they never reach the text pipeline, whose input is one joined
 *   string. Rather than invent a sentence-grouping stage, the preset
 *   waits here, inert, until a real break stage exists.
 */
enum class CleanupStyle(val id: String) {
    OFF("off"),
    LIGHT("light"),
    STANDARD("standard"),
    MORE_PARAGRAPHS("more_paragraphs");

    /** True when cleanup runs at all — the old boolean, derived. */
    val cleanupEnabled: Boolean get() = this != OFF

    companion object {
        /**
         * Unknown or absent stored values fall back to [STANDARD]: a
         * value this build cannot read must not silently turn cleanup
         * off — and [STANDARD] is also the fresh-install behaviour
         * when cleanup is on (see [fromLegacy]).
         */
        fun fromId(id: String?): CleanupStyle =
            entries.firstOrNull { it.id == id } ?: STANDARD

        /** SEED-6 migration: a stored cleanup boolean, in preset terms. */
        fun fromLegacy(cleanupOn: Boolean): CleanupStyle =
            if (cleanupOn) STANDARD else OFF
    }
}
