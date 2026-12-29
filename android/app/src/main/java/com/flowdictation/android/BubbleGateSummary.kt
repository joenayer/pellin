package com.flowdictation.android

/**
 * Plain-language verdict for one recorded bubble-gate evaluation
 * (see [BubbleGateTrace]): what the bubble did, and — when it stayed
 * away — the single check that decided it, said the way the Advanced
 * diagnostics page says it to the person holding the phone, with the
 * place to change it when there is one.
 *
 * The raw trace (BubbleDiagnostics.format) stays as the detail view;
 * this is the headline above it. The mapping is by check name, in a
 * deliberate priority order: a feature switched off or an app the user
 * excluded is the story even when later checks also failed, and the
 * structural "no field found" verdict only lands when neither the
 * focused route nor the unfocused tree route found anything.
 */
internal object BubbleGateSummary {

    data class Verdict(val headline: String, val detail: String?)

    /**
     * [appLabel] is the foreground app's display name when the caller
     * could resolve one (package manager), else null and the package
     * name — or nothing — is used.
     */
    fun summarize(trace: BubbleGateTrace, appLabel: String?): Verdict {
        val where = appLabel ?: trace.packageName
        if (trace.eligible) {
            return Verdict(
                headline = if (where != null) "Bubble shown in $where" else "Bubble shown",
                detail = "Every check passed, so the floating microphone was offered.",
            )
        }
        val failed = trace.checks.filter { !it.second }.map { it.first }
        val reason = reasonFor(failed)
        return Verdict(
            headline = if (where != null) "Bubble hidden in $where" else "Bubble hidden",
            detail = reason,
        )
    }

    /** The latest trace's verdict, or null when nothing is recorded. */
    fun latest(traces: List<BubbleGateTrace>, appLabel: String?): Verdict? =
        traces.lastOrNull()?.let { summarize(it, appLabel) }

    /**
     * A7 (Round 15): the plain-language dwell verdict. When the A1
     * hide telemetry shows a mature hide while the target was still
     * alive — a field was still focused and nothing had proven it
     * left — the headline says exactly that, names it as the known
     * chat-app case (the F-03 dwell vanish: open a chat, pause, reach
     * for a bubble that is no longer there), and attaches the A1
     * cause chain so the report carries its own evidence.
     *
     * A hide whose target was gone is a genuine leave, correctly
     * hidden, and gets no dwell verdict (null).
     */
    fun dwellVerdict(record: BubbleHideRecord, appLabel: String?): Verdict? {
        if (!record.targetAlive) return null
        val where = appLabel ?: record.packageName
        return Verdict(
            headline = if (where != null) {
                "Bubble went away while a field was still focused in $where"
            } else {
                "Bubble went away while a field was still focused"
            },
            detail = "This is the known chat-app case: the field was still " +
                "there, but the bubble hid anyway. Cause: ${record.causeCode()}.",
        )
    }

    /** The newest hide record's dwell verdict, or null when there is none. */
    fun dwellVerdict(records: List<BubbleHideRecord>, appLabel: String?): Verdict? =
        records.lastOrNull()?.let { dwellVerdict(it, appLabel) }

    private fun reasonFor(failed: List<String>): String {
        fun has(name: String) = failed.any { it == name }
        fun hasPrefix(prefix: String) = failed.firstOrNull { it.startsWith(prefix) }

        if (has("automatic typing on")) {
            return "Automatic typing is off, so the bubble never appears. " +
                "Turn it on from Settings \u2192 Automatic typing."
        }
        if (has("bubble on")) {
            return "The floating microphone is off. " +
                "Turn it on from the main screen or Settings."
        }
        if (has("not an app you excluded")) {
            return "You set this app to keep the floating microphone off. " +
                "Change it in Settings \u2192 Floating microphone \u2192 " +
                "Apps where the floating microphone stays off."
        }
        if (hasPrefix("not a number field") != null) {
            return "The field is a number field, and number fields keep the bubble off. " +
                "Change it in Settings \u2192 Floating microphone \u2192 " +
                "Apps where the floating microphone stays off \u2192 Categories \u2192 Number fields."
        }
        val category = hasPrefix("not in a category you turned off")
        if (category != null) {
            val label = category.substringAfter('(', "").substringBefore(')')
            val named = if (label.isNotBlank()) " ($label)" else ""
            return "This app is in a category you turned off$named. " +
                "Change it in Settings \u2192 Floating microphone \u2192 " +
                "Apps where the floating microphone stays off \u2192 Categories."
        }
        if (has("not a password field")) {
            return "Password fields never show the bubble. That is by design, " +
                "so nothing needs changing."
        }
        if (has("not data-sensitive")) {
            return "The app marked this field private, so the bubble stays away. " +
                "That is by design, so nothing needs changing."
        }
        if (has("safe input type")) {
            return "This kind of field is not one the bubble can type into."
        }
        val noField = has("focused input found") && has("unfocused tree candidate")
        if (noField) {
            return "No text field was found on this screen, so there was " +
                "nowhere for the bubble to type."
        }
        if (has("focused input found")) {
            return "No focused text field was found on this screen."
        }
        if (has("supports text actions")) {
            return "The field is there, but it is not ready to accept typed " +
                "text yet. Tapping into it and typing a character usually " +
                "makes it ready."
        }
        if (has("focused")) {
            return "The text field had not been tapped into yet."
        }
        if (has("effectively editable")) {
            return "The field cannot be typed into."
        }
        if (has("enabled")) {
            return "The field is turned off (disabled) by its app."
        }
        if (has("visible")) {
            return "The field is not visible on screen."
        }
        if (has("target is another app")) {
            return "The field is inside Pellin itself, where the bubble " +
                "does not appear."
        }
        if (has("unfocused tree candidate")) {
            return "No usable text field was found on this screen yet."
        }
        if (has("bubble shown by policy")) {
            return "Every check passed, but the bubble was held back while " +
                "it was still deciding. Open the app again and tap into " +
                "the field; if it stays away, this page will name the check " +
                "that failed."
        }
        val first = failed.firstOrNull()
        return if (first != null) {
            "One of the bubble's checks failed: $first."
        } else {
            "The bubble was held back, and no single failed check was recorded."
        }
    }
}
