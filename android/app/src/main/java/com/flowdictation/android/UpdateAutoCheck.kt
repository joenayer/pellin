package com.flowdictation.android

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The automatic update check (2.3.20): triggered from MainActivity's
 * resume and from DictationService's start, throttled to one completed
 * check per ~20 hours by the persisted stamp (see
 * [UpdateExperiencePolicy.shouldAutoCheck]). A found update is cached
 * (with its release notes) so a later resume can offer it without a
 * new network check, and so the notification's tap — a plain
 * MainActivity launch — lands on the same offer.
 *
 * Surfaces: from a service start there is no UI, so the announcement
 * is the local notification alone, and only when posting it actually
 * succeeds (permission granted); otherwise the version stays
 * unannounced for the next MainActivity resume to pop up. From
 * MainActivity the announcement is the pop-up (which also posts the
 * notification when it can — see MainActivity.showUpdateOffer).
 *
 * The Play flavour stays inert: its AppUpdater's silent check reports
 * UpToDate and its announce always fails, so nothing here ever fires.
 */
object UpdateAutoCheck {
    private val inFlight = AtomicBoolean(false)

    /** DictationService start: notification-only announcement. */
    fun onServiceStart(context: Context) {
        val appContext = context.applicationContext
        val state = UpdateExperienceState(appContext)
        if (!UpdateExperiencePolicy.shouldAutoCheck(System.currentTimeMillis(), state.lastAutoCheckMs)) return
        if (!inFlight.compareAndSet(false, true)) return
        val updater = AppUpdater(appContext)
        updater.checkForUpdatesSilently { result ->
            inFlight.set(false)
            state.lastAutoCheckMs = System.currentTimeMillis()
            if (result is AppUpdater.CheckResult.Available) {
                state.cacheFoundUpdate(result.update)
                if (UpdateExperiencePolicy.shouldAnnounce(
                        result.update.versionName, state.announcedVersion, state.snoozedVersion,
                    ) && updater.announceUpdateAvailable(result.update)
                ) {
                    state.announcedVersion = result.update.versionName
                }
            }
        }
    }

    /**
     * MainActivity resume: offers a previously found update from the
     * cache when one is still due an announcement, otherwise runs the
     * throttled check. The offer itself is MainActivity's
     * (showUpdateOffer decides whether the moment is right — resumed,
     * idle, no one-time notice up); when it declines, the version
     * stays unannounced for a later resume and no check runs either.
     */
    fun onMainResume(activity: MainActivity) {
        val state = UpdateExperienceState(activity)
        val installed = installedVersion(activity) ?: return
        // A recorded find that is no longer newer than the installed
        // version (it was installed, or a newer one superseded it) is
        // dropped before it can be offered.
        state.foundUpdate()?.let { found ->
            if (AppUpdateVersion.newestAfter(installed, listOf(found.versionName to found)) == null) {
                state.clearFoundUpdate()
            }
        }
        val found = state.foundUpdate()
        if (found != null &&
            UpdateExperiencePolicy.shouldAnnounce(found.versionName, state.announcedVersion, state.snoozedVersion)
        ) {
            if (activity.showUpdateOffer(found)) {
                state.announcedVersion = found.versionName
            }
            return
        }
        if (!UpdateExperiencePolicy.shouldAutoCheck(System.currentTimeMillis(), state.lastAutoCheckMs)) return
        if (!inFlight.compareAndSet(false, true)) return
        val updater = AppUpdater(activity)
        updater.checkForUpdatesSilently { result ->
            inFlight.set(false)
            state.lastAutoCheckMs = System.currentTimeMillis()
            if (result is AppUpdater.CheckResult.Available) {
                state.cacheFoundUpdate(result.update)
                if (UpdateExperiencePolicy.shouldAnnounce(
                        result.update.versionName, state.announcedVersion, state.snoozedVersion,
                    ) && activity.showUpdateOffer(result.update)
                ) {
                    state.announcedVersion = result.update.versionName
                }
            }
        }
    }

    private fun installedVersion(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()
}
