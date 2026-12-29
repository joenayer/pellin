package com.flowdictation.android

/**
 * Pure decisions for the 2.3.20 update experience: when the automatic
 * update check may run, when a found update may be announced, and how a
 * GitHub release-notes body becomes the What's New sheet. Everything
 * here is Android-free and unit-tested; the Android-bound callers
 * (MainActivity, DictationService, the github flavour's AppUpdater)
 * only gather inputs and act on the verdicts.
 *
 * The release notes are written curated — what ships on GitHub is what
 * users see — so the parsing below is deliberately small: headline
 * bullets in order, markdown emphasis stripped, nothing reworded.
 */
object UpdateExperiencePolicy {

    /** The automatic check runs at most once per ~20 hours. */
    const val AUTO_CHECK_INTERVAL_MS: Long = 20L * 60 * 60 * 1000

    /** The What's New sheet lists at most this many headline items. */
    const val MAX_TOP_ITEMS: Int = 5

    /**
     * G15 (Round 15, Stream G §4): may the update OFFER be shown now?
     * An offer never interrupts a take or transcription (recorder not
     * idle), a recovery/notice flow (any notice showing), or first-run
     * setup (mic-permission card or model-setup card up, or a model
     * import in progress). The manual Check-for-updates dialog is
     * user-initiated and deliberately NOT gated by this.
     */
    fun shouldOfferNow(
        recorderIdle: Boolean,
        anyNoticeShowing: Boolean,
        setupInProgress: Boolean,
    ): Boolean = recorderIdle && !anyNoticeShowing && !setupInProgress

    /**
     * May an automatic check run now? [lastCheckMs] is the persisted
     * time of the last completed check (0 = never). A wall clock that
     * moved backwards never makes a check due early — the stamp simply
     * ages out on its own.
     */
    fun shouldAutoCheck(nowMs: Long, lastCheckMs: Long): Boolean {
        if (lastCheckMs <= 0L) return true
        return nowMs - lastCheckMs >= AUTO_CHECK_INTERVAL_MS
    }

    /**
     * May [availableVersion] be announced (pop-up + notification)? A
     * version is announced at most once, and a version the user snoozed
     * with "Later" is never announced again; a newer version announces
     * afresh. Announcing is what the persisted announced/snoozed
     * versions record — this function only compares.
     */
    fun shouldAnnounce(
        availableVersion: String?,
        announcedVersion: String?,
        snoozedVersion: String?,
    ): Boolean =
        availableVersion != null &&
            availableVersion != announcedVersion &&
            availableVersion != snoozedVersion

    /**
     * The What's New sheet's headline items: the body's bullet lines in
     * order, markdown emphasis stripped, capped at [maxItems]. Accepts
     * `-`, `*` and `•` bullets (indented ones included); headings,
     * prose and numbered lines are not items. A null/blank body, or one
     * without bullets, yields an empty list — never an error.
     */
    fun topItems(notesBody: String?, maxItems: Int = MAX_TOP_ITEMS): List<String> {
        if (notesBody.isNullOrBlank() || maxItems <= 0) return emptyList()
        val items = mutableListOf<String>()
        for (rawLine in notesBody.lines()) {
            val bullet = BULLET_LINE.matchEntire(rawLine.trim()) ?: continue
            val text = cleanInline(bullet.groupValues[1])
            if (text.isNotBlank()) items += text
            if (items.size >= maxItems) break
        }
        return items
    }

    /**
     * The full notes as plain display text for the "See everything
     * that changed" view: heading markers and markdown emphasis
     * stripped, bullets normalised to `•`, blank runs collapsed. A
     * null/blank body cleans to "".
     */
    fun fullNotesText(notesBody: String?): String {
        if (notesBody.isNullOrBlank()) return ""
        val out = StringBuilder()
        for (rawLine in notesBody.lines()) {
            val line = rawLine.trim()
            val bullet = BULLET_LINE.matchEntire(line)
            when {
                bullet != null -> {
                    val text = cleanInline(bullet.groupValues[1])
                    if (text.isNotBlank()) out.append("• ").append(text).append('\n')
                }
                line.startsWith("#") -> {
                    val heading = cleanInline(line.trimStart('#').trim())
                    if (heading.isNotBlank()) out.append(heading).append('\n')
                }
                else -> out.append(cleanInline(line)).append('\n')
            }
        }
        return out.toString().replace(BLANK_RUN, "\n\n").trim()
    }

    /** How the post-update notice should present for [notesBody]. */
    enum class WhatsNewPresentation { PLAIN, SHEET }

    /**
     * SHEET (What's New title + items) when there are notes worth
     * showing; PLAIN (today's "You're updated" notice) when there are
     * none — a null/blank body, or one that cleans to nothing.
     */
    fun presentation(notesBody: String?): WhatsNewPresentation =
        if (notesBody.isNullOrBlank() || fullNotesText(notesBody).isBlank()) {
            WhatsNewPresentation.PLAIN
        } else {
            WhatsNewPresentation.SHEET
        }

    /**
     * The notes to show after an update: the body cached when the
     * update was found/downloaded wins; the body fetched for the
     * running version's own release is the fallback. Null when neither
     * exists — the caller then shows the plain notice (the
     * fetch-failure fallback).
     */
    fun notesToShow(cachedNotes: String?, fetchedNotes: String?): String? =
        cachedNotes?.takeIf { it.isNotBlank() } ?: fetchedNotes?.takeIf { it.isNotBlank() }

    private val BULLET_LINE = Regex("^[-*•]\\s+(.+)$")
    private val BLANK_RUN = Regex("\\n{3,}")
    private val LINK = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
    private val ITALIC = Regex("(?<!\\*)\\*([^*]+)\\*(?!\\*)")

    /** Markdown inline emphasis stripped; links collapse to their label. */
    private fun cleanInline(text: String): String =
        text.trim()
            .replace(LINK, "$1")
            .replace("**", "")
            .replace("__", "")
            .replace(ITALIC, "$1")
            .replace("`", "")
            .trim()
}
