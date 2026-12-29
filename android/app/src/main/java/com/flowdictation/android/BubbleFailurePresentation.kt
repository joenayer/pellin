package com.flowdictation.android

/**
 * Dead-service truth at the bubble (Round 15 Stream D: D6).
 *
 * Day-10 #2 made the Settings page truthful about a dead accessibility
 * service ([AutomaticTypingPresentation]: the switch shows preference
 * AND live capability, and a re-enable banner appears). But a bubble
 * tap into the void — capture cannot start because the service is
 * gone — failed with no such guidance at the point of failure (F-04).
 *
 * This object is the bubble-side surface of the SAME presentation: it
 * consumes [AutomaticTypingPresentation]'s verdict (never a second
 * computation of the truth) and decides what the bubble shows when a
 * capture start fails for a service-side reason: the truthful status
 * line plus the re-enable action, as a chip the user can act on where
 * they stand. The display never rewrites the stored preference.
 */
internal object BubbleFailurePresentation {

    /** What the bubble surface should do for one failed capture start. */
    data class Presentation(
        /** Show the failure chip at all (false: stay silent / generic path). */
        val showChip: Boolean,
        /** The chip's line: the truthful state, in the settings page's own terms. */
        val message: String?,
        /** The chip's action label; tapping it opens the re-enable path. */
        val actionLabel: String?,
    )

    private val SILENT = Presentation(showChip = false, message = null, actionLabel = null)

    const val SERVICE_GONE_MESSAGE: String =
        "Automatic typing is off in Android. Pellin is still set to use it — " +
            "turn the accessibility service back on to keep dictating here."
    const val SERVICE_GONE_ACTION: String = "Turn it back on"
    const val OVERLAY_GONE_MESSAGE: String =
        "Pellin cannot show the bubble over this app. Allow display over other apps to dictate here."
    const val OVERLAY_GONE_ACTION: String = "Allow display"
    const val CONNECTING_MESSAGE: String =
        "Automatic typing is still connecting. Give it a moment, then tap again."

    /**
     * The bubble's failure surface for a capture start that failed
     * while automatic typing was the intended route.
     *
     * @param typing the SAME [AutomaticTypingPresentation] verdict the
     *   settings page renders — one source of truth for both surfaces
     * @param captureStarted whether capture actually started (a start
     *   that succeeded has no failure to surface)
     */
    fun forCaptureFailure(
        typing: AutomaticTypingPresentation.Presentation,
        captureStarted: Boolean,
    ): Presentation {
        if (captureStarted) return SILENT
        return when (typing.status) {
            AutomaticTypingPresentation.Status.SERVICE_NEEDED -> Presentation(
                showChip = true,
                message = SERVICE_GONE_MESSAGE,
                actionLabel = SERVICE_GONE_ACTION,
            )
            AutomaticTypingPresentation.Status.OVERLAY_NEEDED -> Presentation(
                showChip = true,
                message = OVERLAY_GONE_MESSAGE,
                actionLabel = OVERLAY_GONE_ACTION,
            )
            AutomaticTypingPresentation.Status.CONNECTING -> Presentation(
                showChip = true,
                message = CONNECTING_MESSAGE,
                actionLabel = null,
            )
            // OFF / PAUSED: the user turned it off or paused it — the
            // bubble must not nag about a state the user chose.
            // READY: the service side is fine; the failure lies
            // elsewhere (the mic taxonomy, D5, owns that surface).
            AutomaticTypingPresentation.Status.OFF,
            AutomaticTypingPresentation.Status.PAUSED,
            AutomaticTypingPresentation.Status.READY,
            -> SILENT
        }
    }
}
