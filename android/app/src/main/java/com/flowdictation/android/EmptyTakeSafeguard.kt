package com.flowdictation.android

/**
 * Round 15 Stream C — C11: empty-take safeguard (mobile).
 *
 * A take whose audio carries real speech levels but whose engine
 * output is empty used to be declared empty as-is: one decode hiccup
 * (a cold model, a borderline VAD split) threw away words the user
 * demonstrably spoke. Now, on speech-levels-but-empty-output, the
 * decode runs ONCE more before the take is declared empty, and the
 * safeguard's firing is reported through [onSafeguardFired] so its
 * rate is measurable in diagnostics.
 *
 * The bounds are the safety: at most ONE re-decode, only when the
 * audio actually carried speech levels (a genuinely silent take is
 * empty on the first decode and stays empty — no wasted work, and no
 * chance of hallucinating a retry into existence), and the retry's
 * output is judged exactly like the first decode's — empty again
 * means empty.
 *
 * Pure orchestration over a decode seam so fake transcribers pin
 * every case on the JVM; the DictationService call-site wiring is the
 * C11 hand-off in this stream's WIRING.md.
 */
object EmptyTakeSafeguardPolicy {

    /** The safeguard retries exactly once — never a loop. */
    const val MAX_RETRIES = 1

    /**
     * May the safeguard fire? Only for a speech-bearing take whose
     * decode came back empty, and only while the one retry is unspent.
     */
    fun shouldRetry(
        audioHadSpeechLevels: Boolean,
        decodedText: String,
        retriesUsed: Int,
    ): Boolean =
        audioHadSpeechLevels && decodedText.isBlank() && retriesUsed < MAX_RETRIES

    /**
     * Decode with the safeguard: run [decode]; if it comes back empty
     * for a speech-bearing take, report the firing via
     * [onSafeguardFired] and decode once more. The second result is
     * returned whatever it holds — text recovers the take, empty stays
     * empty.
     */
    fun transcribe(
        audioHadSpeechLevels: Boolean,
        decode: () -> String,
        onSafeguardFired: () -> Unit = {},
    ): String {
        val first = decode()
        if (!shouldRetry(audioHadSpeechLevels, first, retriesUsed = 0)) return first
        onSafeguardFired()
        return decode()
    }
}
