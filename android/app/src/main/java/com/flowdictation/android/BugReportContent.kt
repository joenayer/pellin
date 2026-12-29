package com.flowdictation.android

/**
 * What a bug report says (Settings → "Report a Bug"). A report is an
 * email the person writes in Pellin and sends themselves from their
 * mail app — nothing is ever sent from inside the app — so this object
 * is only the wording: where it goes, its subject, and a body made of
 * the person's own words, the app and device facts a developer needs,
 * and an honest line about the diagnostics bundle.
 *
 * The diagnostics text itself is the Share diagnostics document (bubble
 * and segment traces: package names and check outcomes, never dictation
 * or audio). It only exists while developer diagnostics are on; while
 * they are off nothing was recorded, and the body says so instead of
 * implying an attachment that is not there.
 */
object BugReportContent {
    /** Where reports go: the developer's inbox. */
    const val RECIPIENT = "joelnmayer@gmail.com"

    const val SUBJECT = "Pellin bug report"

    /** The diagnostics document's file name when it rides along. */
    const val DIAGNOSTICS_FILE_NAME = "pellin-diagnostics.txt"

    /** Whether the diagnostics document is part of this report. */
    enum class Diagnostics {
        /** Recorded and attached as [DIAGNOSTICS_FILE_NAME]. */
        ATTACHED,

        /** Developer diagnostics are off: nothing was recorded. */
        OFF,

        /** Diagnostics are on but the attachment could not be prepared. */
        UNAVAILABLE,

        /** Shared as plain text with the diagnostics included below the body. */
        INCLUDED_INLINE,
    }

    /**
     * The email body: the person's words (or a placeholder when they
     * wrote none), then the app version and device lines, then what
     * happened to the diagnostics.
     */
    fun body(
        userText: String,
        appVersionLine: String,
        deviceLine: String,
        diagnostics: Diagnostics,
    ): String = buildString {
        val words = userText.trim()
        append(if (words.isEmpty()) "(No description written.)" else words)
        append("\n\n—\n")
        append(appVersionLine).append('\n')
        append(deviceLine).append('\n')
        append(
            when (diagnostics) {
                Diagnostics.ATTACHED ->
                    "Diagnostics: attached ($DIAGNOSTICS_FILE_NAME) — how the app behaved, " +
                        "never your dictation or audio."
                Diagnostics.OFF ->
                    "Diagnostics: none attached — developer diagnostics are off, so nothing " +
                        "was recorded. The version and device lines above are what this report carries."
                Diagnostics.UNAVAILABLE ->
                    "Diagnostics: could not be attached this time. The version and device " +
                        "lines above are what this report carries."
                Diagnostics.INCLUDED_INLINE ->
                    "Diagnostics: included below — how the app behaved, " +
                        "never your dictation or audio."
            },
        )
    }
}
