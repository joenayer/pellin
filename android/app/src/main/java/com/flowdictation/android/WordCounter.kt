package com.flowdictation.android

/**
 * G13 (Round 15, Stream G): the ONE word counter. Every surface that
 * reports a word count — History totals, the Insights page, the review
 * card — counts through here, so two surfaces can never disagree about
 * the same text by construction.
 *
 * Rule (unchanged from the counter HistoryInsights shipped): runs split
 * on whitespace; a run counts only when it holds a letter or a digit.
 *
 * Artifact rule: a take whose whole text is one bracketed non-speech
 * caption ("[ Silence ]") is not dictation and counts 0. Stream C's
 * formatting-layer filter stops artifacts being saved at all; this is
 * the second line of defence for entries saved before that filter, and
 * it is deliberately narrow — only a whole-text bracketed caption from
 * the known non-speech set counts as an artifact, so real bracketed
 * dictation ("[see page 2] and then…") is never eaten.
 */
object WordCounter {

    private val WHITESPACE = Regex("\\s+")
    private val BRACKETED = Regex("^\\[\\s*([^\\]]*?)\\s*\\]$")

    /** Whole-text non-speech captions Whisper-family models emit. */
    private val ARTIFACT_WORDS = setOf(
        "silence", "silent", "music", "noise", "applause", "laughter",
        "inaudible", "blank audio", "no speech", "sound", "sounds",
    )

    /** True when [text] is exactly one bracketed non-speech artifact. */
    fun isArtifact(text: String): Boolean {
        val inner = BRACKETED.matchEntire(text.trim())?.groupValues?.get(1)
            ?.lowercase()?.trim().orEmpty()
        return inner in ARTIFACT_WORDS
    }

    fun count(text: String): Int {
        if (text.isBlank() || isArtifact(text)) return 0
        return text.split(WHITESPACE).count { run -> run.any { it.isLetterOrDigit() } }
    }
}
