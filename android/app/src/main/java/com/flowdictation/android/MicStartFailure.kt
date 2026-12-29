package com.flowdictation.android

/**
 * Mic-start failure taxonomy (Round 15 Stream D: D5; D8's naming rides
 * the same classifier).
 *
 * Three DictationService call sites (the foreground-service-type call
 * and the capture start, on both the normal and the seeded/restore
 * paths) used to collapse every start failure into "Could not start
 * the microphone. Try again." — and "try again" is wrong advice for
 * two of the three real causes (silence diagnosis §3):
 *
 *  - permission gone: trying again fails identically until the
 *    permission is turned back on in Android settings;
 *  - background-start refused: the post-update state (2.3.23) where a
 *    microphone foreground service started from the background is
 *    refused until the app is foregrounded once — the recovery is
 *    "open Pellin once", not "try again";
 *  - mic busy: another app owns the microphone; the recovery is to
 *    close that app.
 *
 * This classifier is pure: call sites gather the facts (which step
 * failed, the capture layer's error text, whether the permission is
 * currently granted, whether this start came from the background) and
 * the taxonomy owns the cause, the message and the recovery action.
 * Unknown failures keep the legacy generic message — the taxonomy
 * never invents a cause it cannot support.
 */
internal object MicStartFailure {

    enum class Cause {
        PERMISSION_GONE,
        MIC_BUSY,
        BACKGROUND_START_REFUSED,
        UNSUPPORTED_FORMAT,
        UNKNOWN,
    }

    /** What the user should do next; surfaces render the matching action. */
    enum class RecoveryAction {
        /** Deep-link to Android's app settings for Pellin (permission lives there). */
        OPEN_APP_SETTINGS,
        /** Close the other app that owns the microphone. */
        CLOSE_OTHER_APP,
        /** Bring Pellin to the foreground once; that completes the cure (D4). */
        OPEN_APP_ONCE,
        /** No guided recovery: trying again is genuinely the advice. */
        TRY_AGAIN,
    }

    /** Which start step failed. The service-type step and capture disagree in what they prove. */
    enum class Site {
        /** foreground(mic = true) threw before AudioRecord was touched. */
        SERVICE_TYPE,
        /** AudioCapture.start()/warmUp() reported failure via its error text. */
        CAPTURE,
    }

    data class Diagnosis(
        val cause: Cause,
        val message: String,
        val recoveryAction: RecoveryAction,
    )

    const val GENERIC_MESSAGE: String = "Could not start the microphone. Try again."
    const val PERMISSION_MESSAGE: String =
        "Microphone permission is off. Turn it on for Pellin in Android settings, then try again."
    const val BUSY_MESSAGE: String =
        "The microphone is busy. Close the other app using it, then try again."
    const val BACKGROUND_MESSAGE: String =
        "Android stopped Pellin from starting the microphone in the background. " +
            "Open Pellin once, then try again."
    const val UNSUPPORTED_MESSAGE: String =
        "Microphone does not support 16 kHz mono PCM16."

    /**
     * Classifies one start failure.
     *
     * @param site which step failed
     * @param errorText the capture layer's error text (AudioCapture.lastError), if any
     * @param permissionGranted whether RECORD_AUDIO is granted right now
     * @param startedFromBackground whether this take was started without
     *   the app in the foreground (bubble take vs in-app take)
     */
    fun classify(
        site: Site,
        errorText: String?,
        permissionGranted: Boolean,
        startedFromBackground: Boolean,
    ): Diagnosis {
        // A capture-layer verdict we can read beats every inference:
        // AudioCapture already distinguishes busy and unsupported.
        val text = errorText?.lowercase().orEmpty()
        when {
            text.contains("microphone is busy") ->
                return Diagnosis(Cause.MIC_BUSY, BUSY_MESSAGE, RecoveryAction.CLOSE_OTHER_APP)
            text.contains("does not support 16 khz") ->
                return Diagnosis(Cause.UNSUPPORTED_FORMAT, UNSUPPORTED_MESSAGE, RecoveryAction.TRY_AGAIN)
        }
        // Permission state is a fact, not an inference: when it is gone,
        // it is the cause whatever step tripped first.
        if (!permissionGranted) {
            return Diagnosis(Cause.PERMISSION_GONE, PERMISSION_MESSAGE, RecoveryAction.OPEN_APP_SETTINGS)
        }
        // The service-type step failing on a background start, with the
        // permission granted, is the post-update refusal (silence-dx C1).
        if (site == Site.SERVICE_TYPE && startedFromBackground) {
            return Diagnosis(
                Cause.BACKGROUND_START_REFUSED, BACKGROUND_MESSAGE, RecoveryAction.OPEN_APP_ONCE,
            )
        }
        return Diagnosis(Cause.UNKNOWN, GENERIC_MESSAGE, RecoveryAction.TRY_AGAIN)
    }

    /**
     * D8: permission revoked mid-session. The session knew the
     * permission granted ([grantedAtSessionStart]) and a later check
     * finds it gone: the failure is named as permission — through this
     * same taxonomy — at the next interaction, not as a generic start
     * failure. Returns null when nothing changed.
     */
    fun permissionRevokedDiagnosis(
        grantedAtSessionStart: Boolean,
        grantedNow: Boolean,
    ): Diagnosis? =
        if (grantedAtSessionStart && !grantedNow) {
            Diagnosis(Cause.PERMISSION_GONE, PERMISSION_MESSAGE, RecoveryAction.OPEN_APP_SETTINGS)
        } else {
            null
        }
}
