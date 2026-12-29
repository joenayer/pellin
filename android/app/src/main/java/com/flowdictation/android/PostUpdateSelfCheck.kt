package com.flowdictation.android

/**
 * Post-update mic self-check (Round 15 Stream D: D4).
 *
 * The 2.3.23 lesson (mobile-2323-silence diagnosis, candidate C1): an
 * in-app update can leave the background microphone/FGS path refused
 * until the app has been foregrounded once, and the user experiences
 * total deafness with no in-product explanation. The cure was
 * folklore ("restart the app"); this state machine makes it a product
 * behaviour:
 *
 *  - on the first launch after a version change, while the app is in
 *    the foreground, the mic path is warmed once and verified to open;
 *  - the foregrounding itself completes the cure for the
 *    background-start state, so a passing check means bubble takes can
 *    start again;
 *  - the outcome feeds the post-update notice (D9), which names what
 *    was checked and anything the user still owes.
 *
 * Pure policy: the caller (MainActivity) gathers the version facts and
 * runs the probe; this object owns when a check is due, the step list,
 * and how probe facts become an outcome. A check is recorded per
 * version, so it runs exactly once per update — never on every resume.
 */
object PostUpdateSelfCheck {

    /** The warm-and-verify steps, in order. */
    enum class Step {
        /** Bring the app foreground (the activity resume itself). */
        FOREGROUND,
        /** Open the AudioRecord path once, the way a take's pre-warm does. */
        WARM_MIC_PATH,
        /** Confirm the recorder actually opened (state initialised). */
        VERIFY_OPEN,
    }

    enum class Outcome {
        /** Version unchanged, fresh install, or this version already checked. */
        NOT_NEEDED,
        /** The mic path opened while foregrounded: verified working. */
        PASSED,
        /**
         * A background start had failed since the update and the
         * foreground check now passes: the foregrounding completed
         * the cure the failure needed.
         */
        CURED_BY_FOREGROUNDING,
        /** The permission is gone; only the user can restore it. */
        FAILED_NEEDS_PERMISSION,
        /** Another app owns the microphone right now. */
        FAILED_MIC_BUSY,
        /** The path still did not open for any classifiable reason. */
        FAILED_TO_OPEN,
    }

    data class Plan(
        val needed: Boolean,
        val steps: List<Step>,
    )

    /**
     * Is a self-check due? Due exactly when the running version differs
     * from the previously settled one AND this version has not already
     * been checked. A fresh install (no previous version) never checks:
     * there is no post-update state to cure.
     */
    fun plan(
        previousVersion: String?,
        installedVersion: String?,
        alreadyCheckedVersion: String?,
    ): Plan {
        val needed =
            previousVersion != null &&
                installedVersion != null &&
                previousVersion != installedVersion &&
                alreadyCheckedVersion != installedVersion
        return Plan(
            needed = needed,
            steps = if (needed) Step.values().toList() else emptyList(),
        )
    }

    /** The facts one probe run gathers (MainActivity's warm attempt). */
    data class Probe(
        /** RECORD_AUDIO is granted. */
        val permissionGranted: Boolean,
        /** The recorder opened (warm-up succeeded). */
        val micOpened: Boolean,
        /** The capture layer reported the mic busy. */
        val micBusy: Boolean,
        /** A background mic start failed at least once since the update. */
        val backgroundStartFailedSinceUpdate: Boolean,
    )

    /** Probe facts → the outcome the update notice (D9) reports. */
    fun outcome(probe: Probe): Outcome = when {
        !probe.permissionGranted -> Outcome.FAILED_NEEDS_PERMISSION
        probe.micBusy && !probe.micOpened -> Outcome.FAILED_MIC_BUSY
        !probe.micOpened -> Outcome.FAILED_TO_OPEN
        probe.backgroundStartFailedSinceUpdate -> Outcome.CURED_BY_FOREGROUNDING
        else -> Outcome.PASSED
    }

    /** The one line the update notice carries for this outcome (D9). */
    fun noticeLine(outcome: Outcome): String = when (outcome) {
        Outcome.NOT_NEEDED -> ""
        Outcome.PASSED ->
            "Pellin checked the microphone after the update: it is working."
        Outcome.CURED_BY_FOREGROUNDING ->
            "The update had left the microphone unable to start in the background. " +
                "Opening Pellin fixed it, and Pellin checked the microphone: it is working."
        Outcome.FAILED_NEEDS_PERMISSION ->
            "Pellin checked the microphone after the update: microphone permission is off."
        Outcome.FAILED_MIC_BUSY ->
            "Pellin checked the microphone after the update: another app is using it right now."
        Outcome.FAILED_TO_OPEN ->
            "Pellin checked the microphone after the update: it did not open."
    }

    /** What the user still owes for this outcome; null when nothing is owed (D9). */
    fun actionOwed(outcome: Outcome): String? = when (outcome) {
        Outcome.FAILED_NEEDS_PERMISSION ->
            "Turn on microphone permission for Pellin in Android settings."
        Outcome.FAILED_MIC_BUSY ->
            "Close the other app using the microphone, then take a dictation to check."
        Outcome.FAILED_TO_OPEN ->
            "Take a dictation in Pellin once. If it still fails, restart your phone."
        else -> null
    }
}
