package com.flowdictation.android

/**
 * The one-time "You're updated" notice (GAP-5): the confirmation shown
 * by MainActivity after an in-app update has installed.
 *
 * Before the install session starts, the github flavour's updater
 * records the version it is about to install under [KEY_PENDING_VERSION]
 * in the [PREFS_FILE] preferences file — the same file the install flow
 * already uses for its pending confirmation intent. The flag survives
 * the process death a successful self-update causes, which is what makes
 * the notice reachable at all: the install activity's own success path
 * cannot survive it (GAP-5). On a later resume MainActivity compares the
 * flag with the installed version: a match means the update the user
 * asked for is the version now running, so the notice shows exactly
 * once and the flag is cleared as part of showing; a mismatch means the
 * install did not land (it failed, was cancelled, or a different version
 * was installed another way), so the stale flag is cleared with no
 * notice. The flag is also cleared on the install flow's failure paths,
 * so a stale flag normally never reaches the comparison.
 *
 * The Play flavour never writes the flag (it has no in-app updater), so
 * this check is inert there — no flavour split is needed.
 */
object UpdatedNoticePolicy {
    /** Preferences file shared with the install flow (github flavour). */
    const val PREFS_FILE = "update_install_pending"

    /** Key holding the version an in-flight update is installing. */
    const val KEY_PENDING_VERSION = "pending_update_version"

    /** Show the notice only when a pending update is the version now installed. */
    fun shouldShow(pendingVersion: String?, installedVersion: String?): Boolean =
        pendingVersion != null && pendingVersion == installedVersion

    /**
     * What the post-update notice says (Round 15 Stream D: D9). After
     * 2.3.23, the one action that mattered — open Pellin once after
     * updating — was nowhere in the product. The notice now carries
     * three things, in order: what changed (one line), what the app
     * already self-checked (D4's outcome), and any action still owed —
     * or, explicitly, that nothing is owed. Copy rules: plain verbs,
     * sentence case, no numbers the app did not measure.
     */
    data class NoticeContent(
        /** One line naming what changed (the release's first headline item), if known. */
        val changedLine: String?,
        /** D4's self-check line, if a check ran for this update. */
        val selfCheckLine: String?,
        /** The action still owed, or [NOTHING_NEEDED]. Never null: silence is not an answer. */
        val actionLine: String,
    )

    /** The explicit all-clear (D9): the notice says it, it does not imply it. */
    const val NOTHING_NEEDED: String = "Nothing needed from you."

    fun noticeContent(
        topChange: String?,
        selfCheckOutcome: PostUpdateSelfCheck.Outcome,
    ): NoticeContent = NoticeContent(
        changedLine = topChange?.takeIf { it.isNotBlank() },
        selfCheckLine = PostUpdateSelfCheck.noticeLine(selfCheckOutcome).takeIf { it.isNotBlank() },
        actionLine = PostUpdateSelfCheck.actionOwed(selfCheckOutcome) ?: NOTHING_NEEDED,
    )

    /**
     * The plain notice's full message body: the installed line first,
     * then the content lines in order. (The What's New sheet renders
     * the same [NoticeContent] under its headline items.)
     */
    fun messageBody(installedVersion: String, content: NoticeContent): String =
        listOfNotNull(
            "Pellin $installedVersion is installed.",
            content.changedLine,
            content.selfCheckLine,
            content.actionLine,
        ).joinToString("\n")
}
