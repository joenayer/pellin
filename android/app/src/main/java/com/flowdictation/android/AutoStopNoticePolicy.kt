package com.flowdictation.android

/**
 * The one-time auto-stop notice: the first-run question that asks whether
 * a dictation should finish by itself after a long pause (shown by
 * MainActivity; the setting itself is [Prefs.autoStopSilenceEnabled]).
 *
 * The auto-stop defaults on, so the notice is owed to every install that
 * has not seen it — new installs and upgrades alike. Once shown, it never
 * appears again, whatever the person chose; the choice stays changeable
 * in Settings.
 *
 * The notice also never stacks on the history notice: when that notice
 * is still owed, it goes first and this one waits for a later resume.
 * MainActivity therefore passes [historyNoticeShown] as it stood when the
 * resume began, so a history notice dismissed moments earlier in the
 * same resume does not unlock this one until the next resume.
 */
object AutoStopNoticePolicy {
    /** The two answers the notice offers. */
    enum class Choice { STOP_FOR_ME, TAP_TO_FINISH }

    /** Show the notice unless it has already been shown and the history notice is out of the way. */
    fun shouldShow(shown: Boolean, historyNoticeShown: Boolean): Boolean =
        !shown && historyNoticeShown

    /** The auto-stop switch value a choice in the notice writes. */
    fun autoStopEnabled(choice: Choice): Boolean = choice == Choice.STOP_FOR_ME
}
