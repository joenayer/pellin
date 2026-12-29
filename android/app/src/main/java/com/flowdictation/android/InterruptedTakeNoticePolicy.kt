package com.flowdictation.android

import android.content.Context

/**
 * BUG-15: the one-time "the last recording was interrupted" notice.
 *
 * A dictation take exists only in memory (see AudioCapture), so if
 * Android kills the process mid-take the speech is gone. The minimum
 * honest fix is a signal: [DictationService] records a take in progress
 * in [TakeInProgressMarker] when a take starts and clears it on every
 * normal terminal path (finish, discard, cancel, error, the 5-minute
 * cap — the cap ends through the ordinary finish path). If the marker
 * is still present when MainActivity resumes and no take is live, the
 * take never reached a terminal path: it was interrupted, and this
 * notice says so, once.
 *
 * The decision is this pure function; the marker store below is only
 * its persistence. "Already shown" is per take, not per install:
 * [TakeInProgressMarker.markStarted] resets it for each new take, so a
 * later interruption is reported too, while the interruption that was
 * shown is never reported twice — MainActivity records it as shown
 * and clears the marker as part of showing, before the dialog opens,
 * so the notice shows exactly once even if the process dies with it
 * on screen (the [UpdatedNoticePolicy] discipline).
 */
object InterruptedTakeNoticePolicy {
    /** Dedicated preferences file holding only the take marker. */
    const val PREFS_FILE = "take_in_progress"

    /** True while a take has started and not yet reached a terminal path. */
    const val KEY_TAKE_IN_PROGRESS = "take_in_progress"

    /** True once the interrupted-take notice has been shown for the marked take. */
    const val KEY_NOTICE_SHOWN = "interrupted_take_notice_shown"

    /**
     * Show the notice only when a take was in progress, no take is
     * live now ([state] is IDLE — a live take in any other state must
     * never be reported as lost), and this interruption has not
     * already been shown.
     */
    fun shouldShow(takeInProgress: Boolean, state: DictState, noticeShown: Boolean): Boolean =
        takeInProgress && state == DictState.IDLE && !noticeShown
}

/**
 * BUG-15: the persistent take-in-progress marker (see
 * [InterruptedTakeNoticePolicy]).
 *
 * Writes use commit(), not the apply() the rest of the app uses: the
 * marker exists to survive the sudden process death it detects, and
 * commit() is the write that is on disk before capture starts. The
 * file holds two booleans, so the synchronous write is tiny.
 *
 * DictationService's sticky (null-intent) restart path deliberately
 * does NOT clear or consume the marker: the restart can run long
 * before the person opens the app, and clearing there would drop the
 * only signal before MainActivity could show it. The marker is
 * cleared by the take's own terminal paths, by a later take's start
 * resetting it, and by MainActivity as part of showing the notice.
 */
object TakeInProgressMarker {
    private fun prefs(context: Context) =
        context.getSharedPreferences(InterruptedTakeNoticePolicy.PREFS_FILE, Context.MODE_PRIVATE)

    /** A take is starting: mark it, and re-arm the one-time notice for this take. */
    fun markStarted(context: Context) {
        prefs(context).edit()
            .putBoolean(InterruptedTakeNoticePolicy.KEY_TAKE_IN_PROGRESS, true)
            .putBoolean(InterruptedTakeNoticePolicy.KEY_NOTICE_SHOWN, false)
            .commit()
    }

    /** A take reached a normal terminal path: nothing was lost. */
    fun clear(context: Context) {
        prefs(context).edit()
            .putBoolean(InterruptedTakeNoticePolicy.KEY_TAKE_IN_PROGRESS, false)
            .commit()
    }

    fun isInProgress(context: Context): Boolean =
        prefs(context).getBoolean(InterruptedTakeNoticePolicy.KEY_TAKE_IN_PROGRESS, false)

    fun noticeShown(context: Context): Boolean =
        prefs(context).getBoolean(InterruptedTakeNoticePolicy.KEY_NOTICE_SHOWN, false)

    /**
     * MainActivity is showing the notice: record it as shown and clear
     * the marker in the same write, so it can never show twice.
     */
    fun recordNoticeShown(context: Context) {
        prefs(context).edit()
            .putBoolean(InterruptedTakeNoticePolicy.KEY_NOTICE_SHOWN, true)
            .putBoolean(InterruptedTakeNoticePolicy.KEY_TAKE_IN_PROGRESS, false)
            .commit()
    }
}
