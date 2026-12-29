package com.flowdictation.android

/**
 * What the Automatic typing page shows, decided from the stored
 * preference AND the live accessibility-service state. Pure so the
 * mapping is unit-testable.
 *
 * F-04: a force-stop makes Android remove the service from the
 * enabled list permanently — it never comes back on its own — but
 * the page's switch used to mirror only the stored preference, so
 * it read ON beside a dead service. The switch now shows the live
 * truth (on only when the person turned it on AND the service is
 * actually enabled in Android); the stored preference is never
 * rewritten by display logic, and when the two disagree the page
 * says so with a re-enable banner instead of a silent lie.
 */
internal object AutomaticTypingPresentation {

    enum class Status { OFF, OVERLAY_NEEDED, SERVICE_NEEDED, PAUSED, CONNECTING, READY }

    data class Input(
        val prefEnabled: Boolean,
        val serviceEnabled: Boolean,
        val overlayGranted: Boolean,
        val bubbleEnabled: Boolean,
        val serviceConnected: Boolean,
    )

    data class Presentation(
        /** The switch as displayed: the live truth, not the stored wish. */
        val switchChecked: Boolean,
        val status: Status,
        /** Stored choice is on but the service is gone: say so, proactively. */
        val showReenableBanner: Boolean,
        /** The restricted-settings help belongs to the same dead-service state. */
        val showRestrictedHelp: Boolean,
    )

    fun present(input: Input): Presentation {
        val status = when {
            !input.prefEnabled -> Status.OFF
            !input.overlayGranted -> Status.OVERLAY_NEEDED
            !input.serviceEnabled -> Status.SERVICE_NEEDED
            !input.bubbleEnabled -> Status.PAUSED
            !input.serviceConnected -> Status.CONNECTING
            else -> Status.READY
        }
        val serviceGone = input.prefEnabled && !input.serviceEnabled
        return Presentation(
            switchChecked = input.prefEnabled && input.serviceEnabled,
            status = status,
            showReenableBanner = serviceGone,
            showRestrictedHelp = serviceGone,
        )
    }
}
