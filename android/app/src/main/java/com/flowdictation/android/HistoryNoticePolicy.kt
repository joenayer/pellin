package com.flowdictation.android

/**
 * The one-time history notice: the disclosure that history is on, what it
 * keeps, and the choice to turn it off (shown by MainActivity).
 *
 * History has always defaulted on with no disclosure, so the notice is
 * owed to every install that has not seen it — new installs and upgrades
 * alike. Saved entries do not excuse an install: it has entries precisely
 * because nobody said what was being kept. Once shown, the notice never
 * appears again, whatever the person chose; the choice itself lives in
 * [Prefs.historyEnabled] and stays changeable in Settings.
 */
object HistoryNoticePolicy {
    /** The two answers the notice offers. */
    enum class Choice { KEEP_ON, TURN_OFF }

    /**
     * Show the notice unless it has already been shown. [hasSavedHistory]
     * is a decided input, not a loophole: an upgrade carrying entries gets
     * the notice exactly like a fresh install.
     */
    fun shouldShow(shown: Boolean, hasSavedHistory: Boolean): Boolean = !shown

    /** The history switch value a choice in the notice writes. */
    fun historyEnabled(choice: Choice): Boolean = choice == Choice.KEEP_ON
}
