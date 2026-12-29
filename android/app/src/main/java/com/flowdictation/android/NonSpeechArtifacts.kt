package com.flowdictation.android

import java.util.Locale

/**
 * Round 15 Stream C (C9 + C10): "[ Silence ]" is not a dictation.
 *
 * Whisper-family recognizers answer a silent (or unintelligible) take
 * with a bracketed non-speech caption artifact — the literal text
 * "[ Silence ]" is F-07, confirmed on 2.3.22 + 2.3.23: it was saved to
 * History as a dictation, counted as "3 words · 11 characters", and on
 * a bubble take it would have been typed into the chat field. Parakeet
 * silent takes correctly produce nothing. These artifacts are treated
 * as EMPTY at the formatting layer: never delivered, never saved,
 * never word-counted.
 *
 * C10 — the filter can't eat real words. It fires ONLY when the
 * *entire* take is artifact (after trim / case / whitespace
 * normalisation): every bracketed or parenthesised group in the take
 * names a known non-speech caption, and nothing else remains. It never
 * edits text — it only answers "is this take an artifact?" — so:
 *
 * - "[sic]" inside a sentence survives (not an artifact token, and not
 *   the whole take anyway);
 * - a take literally saying the words "bracket silence bracket"
 *   survives (no brackets, nothing matches);
 * - mixed artifact + speech ("[ Silence ] hello") survives whole —
 *   the speech remainder means the take is not artifact-only.
 *
 * Pure, so the whole rule is JVM-testable.
 */
object NonSpeechArtifacts {

    /**
     * The known non-speech caption bodies, normalised (lowercase,
     * whitespace-collapsed). Bracketed Whisper-family captions seen in
     * the wild: silence markers, inaudible markers, the BLANK_AUDIO
     * token, and the standard sound-event captions.
     */
    private val ARTIFACT_BODIES = setOf(
        "silence",
        "inaudible",
        "blank_audio",
        "blank audio",
        "no speech",
        "no_speech",
        "music",
        "applause",
        "laughter",
        "laughing",
        "noise",
        "background noise",
        "cough",
        "coughing",
        "sigh",
        "silence.",
        "inaudible.",
    )

    /** One bracketed [...] or parenthesised (...) group. */
    private val GROUP = Regex("""[\[(]([^\[\]()]*?)[\])]""")

    /**
     * True when [raw], taken as a whole, is nothing but non-speech
     * caption artifacts. A blank take is empty already, not an
     * artifact — it returns false so callers keep distinguishing
     * "no output" from "artifact output" where they care.
     */
    fun isArtifactOnly(raw: String): Boolean {
        val normalised = raw.trim().lowercase(Locale.ROOT)
        if (normalised.isEmpty()) return false
        var foundArtifact = false
        val remainder = GROUP.replace(normalised) { match ->
            val body = match.groupValues[1].trim().replace(Regex("\\s+"), " ")
            if (body in ARTIFACT_BODIES) {
                foundArtifact = true
                ""
            } else {
                match.value
            }
        }
        // Only artifact groups (and the whitespace/punctuation spacing
        // between them) may remain: anything else — a word, a
        // non-artifact bracket group, stray punctuation with content —
        // means the take carries real dictation.
        return foundArtifact && remainder.all { it.isWhitespace() || it == '.' || it == ',' }
    }

    /** The text the formatting layer works on: an artifact-only take becomes empty. */
    fun effectiveText(raw: String): String = if (isArtifactOnly(raw)) "" else raw
}
