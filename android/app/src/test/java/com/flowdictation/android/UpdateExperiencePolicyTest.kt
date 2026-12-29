package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.3.20 update experience: the pure decisions behind the automatic
 * check (throttle), the announcement (announce-once / snooze), and
 * the What's New sheet (top-items extraction, full-notes cleanup, and
 * the cached/fetched/plain fallback). The Android-bound callers are
 * thin; everything that can be wrong without a device is pinned here.
 */
class UpdateExperiencePolicyTest {

    // ---- Throttle -------------------------------------------------

    @Test fun autoCheckRunsWhenNeverCheckedBefore() {
        assertTrue(UpdateExperiencePolicy.shouldAutoCheck(nowMs = 1_000_000L, lastCheckMs = 0L))
    }

    @Test fun autoCheckIsThrottledInsideTheWindow() {
        val last = 10_000_000L
        assertFalse(UpdateExperiencePolicy.shouldAutoCheck(last + 1L, last))
        assertFalse(
            UpdateExperiencePolicy.shouldAutoCheck(
                last + UpdateExperiencePolicy.AUTO_CHECK_INTERVAL_MS - 1L,
                last,
            ),
        )
    }

    @Test fun autoCheckRunsAtAndAfterTheWindow() {
        val last = 10_000_000L
        assertTrue(
            UpdateExperiencePolicy.shouldAutoCheck(
                last + UpdateExperiencePolicy.AUTO_CHECK_INTERVAL_MS,
                last,
            ),
        )
        assertTrue(
            UpdateExperiencePolicy.shouldAutoCheck(
                last + UpdateExperiencePolicy.AUTO_CHECK_INTERVAL_MS * 3,
                last,
            ),
        )
    }

    @Test fun autoCheckNeverRunsEarlyWhenTheClockMovedBackwards() {
        val last = 10_000_000L
        assertFalse(UpdateExperiencePolicy.shouldAutoCheck(last - 1L, last))
        assertFalse(UpdateExperiencePolicy.shouldAutoCheck(0L, last))
    }

    // ---- Announce-once / snooze -----------------------------------

    @Test fun announceFiresForANewVersion() {
        assertTrue(UpdateExperiencePolicy.shouldAnnounce("2.3.20", announcedVersion = null, snoozedVersion = null))
        assertTrue(UpdateExperiencePolicy.shouldAnnounce("2.3.20", announcedVersion = "2.3.19", snoozedVersion = "2.3.18"))
    }

    @Test fun announceNeverRepeatsForTheAnnouncedVersion() {
        assertFalse(UpdateExperiencePolicy.shouldAnnounce("2.3.20", announcedVersion = "2.3.20", snoozedVersion = null))
    }

    @Test fun announceNeverFiresForTheSnoozedVersion() {
        assertFalse(UpdateExperiencePolicy.shouldAnnounce("2.3.20", announcedVersion = null, snoozedVersion = "2.3.20"))
        assertFalse(UpdateExperiencePolicy.shouldAnnounce("2.3.20", announcedVersion = "2.3.19", snoozedVersion = "2.3.20"))
    }

    @Test fun announceIgnoresAMissingVersion() {
        assertFalse(UpdateExperiencePolicy.shouldAnnounce(null, announcedVersion = null, snoozedVersion = null))
    }

    @Test fun aNewerVersionAnnouncesAgainAfterASnooze() {
        assertTrue(UpdateExperiencePolicy.shouldAnnounce("2.3.21", announcedVersion = "2.3.20", snoozedVersion = "2.3.20"))
    }

    // ---- Top-items extraction --------------------------------------

    private val curatedBody = """
        ## What's new in Pellin Preview 2.3.20

        Both apps move to **2.3.20** — the update-experience release.

        **Phone**
        - **Update pop-up.** Pellin now checks for updates on its own and offers them in the app.
        - **What's New.** After an update, the top changes are listed with a "See everything that changed" view.
        - Notification posted by the app itself when an update is found.

        **Windows**
        - Desktop mirrors the phone's update experience.

        [Full release](https://example.invalid/releases) · some closing prose.
    """.trimIndent()

    @Test fun topItemsExtractsHeadlineBulletsInOrder() {
        assertEquals(
            listOf(
                "Update pop-up. Pellin now checks for updates on its own and offers them in the app.",
                "What's New. After an update, the top changes are listed with a \"See everything that changed\" view.",
                "Notification posted by the app itself when an update is found.",
                "Desktop mirrors the phone's update experience.",
            ),
            UpdateExperiencePolicy.topItems(curatedBody),
        )
    }

    @Test fun topItemsCapsAtTheMaximum() {
        val body = (1..9).joinToString("\n") { "- Item $it" }
        assertEquals(
            (1..UpdateExperiencePolicy.MAX_TOP_ITEMS).map { "Item $it" },
            UpdateExperiencePolicy.topItems(body),
        )
        assertEquals(listOf("Item 1", "Item 2"), UpdateExperiencePolicy.topItems(body, maxItems = 2))
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems(body, maxItems = 0))
    }

    @Test fun topItemsAcceptsStarAndRoundBulletsAndIndentation() {
        val body = "* Star item\n  - Indented dash\n• Round item"
        assertEquals(
            listOf("Star item", "Indented dash", "Round item"),
            UpdateExperiencePolicy.topItems(body),
        )
    }

    @Test fun topItemsStripsMarkdownEmphasisAndLinks() {
        val body = "- **Bold lead** with `code`, __strong__, *italic* and a [link label](https://example.invalid/x)."
        assertEquals(
            listOf("Bold lead with code, strong, italic and a link label."),
            UpdateExperiencePolicy.topItems(body),
        )
    }

    @Test fun topItemsSkipsEmptyBulletsAndNonBullets() {
        val body = "Intro prose.\n- \n1. Numbered, not a bullet\n- Real item\n## A heading"
        assertEquals(listOf("Real item"), UpdateExperiencePolicy.topItems(body))
    }

    @Test fun topItemsHandlesMalformedBodies() {
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems(null))
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems(""))
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems("   \n  \n"))
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems("No bullets here at all."))
        // Unclosed emphasis and CRLF endings stay readable, never crash.
        assertEquals(
            listOf("Unclosed bold item", "Second line"),
            UpdateExperiencePolicy.topItems("- **Unclosed bold item\r\n- Second line\r\n"),
        )
        // A dash that is not a bullet (no following space) is prose.
        assertEquals(emptyList<String>(), UpdateExperiencePolicy.topItems("-not a bullet"))
    }

    // ---- Full-notes cleanup ----------------------------------------

    @Test fun fullNotesTextCleansHeadingsAndBullets() {
        val text = UpdateExperiencePolicy.fullNotesText(curatedBody)
        assertTrue(text.startsWith("What's new in Pellin Preview 2.3.20"))
        assertTrue(text.contains("• Update pop-up. Pellin now checks"))
        assertTrue(text.contains("Phone"))
        assertFalse(text.contains("**"))
        assertFalse(text.contains("##"))
        assertFalse(text.contains("\n\n\n"))
    }

    @Test fun fullNotesTextOfBlankBodiesIsBlank() {
        assertEquals("", UpdateExperiencePolicy.fullNotesText(null))
        assertEquals("", UpdateExperiencePolicy.fullNotesText(""))
        assertEquals("", UpdateExperiencePolicy.fullNotesText("  \n \n"))
        // A body of only markers cleans to nothing.
        assertEquals("", UpdateExperiencePolicy.fullNotesText("## \n**\n"))
    }

    // ---- Fallback decision ------------------------------------------

    @Test fun notesToShowPrefersTheCachedBody() {
        assertEquals("cached", UpdateExperiencePolicy.notesToShow("cached", "fetched"))
        assertEquals("cached", UpdateExperiencePolicy.notesToShow("cached", null))
    }

    @Test fun notesToShowFallsBackToTheFetchedBody() {
        assertEquals("fetched", UpdateExperiencePolicy.notesToShow(null, "fetched"))
        assertEquals("fetched", UpdateExperiencePolicy.notesToShow("", "fetched"))
        assertEquals("fetched", UpdateExperiencePolicy.notesToShow("  ", "fetched"))
    }

    @Test fun notesToShowIsNullWhenNeitherExists() {
        assertNull(UpdateExperiencePolicy.notesToShow(null, null))
        assertNull(UpdateExperiencePolicy.notesToShow("", ""))
        assertNull(UpdateExperiencePolicy.notesToShow(null, ""))
    }

    @Test fun presentationIsSheetOnlyWithShowableNotes() {
        assertEquals(
            UpdateExperiencePolicy.WhatsNewPresentation.SHEET,
            UpdateExperiencePolicy.presentation(curatedBody),
        )
        // Notes without bullets still sheet: the cleaned body is the content.
        assertEquals(
            UpdateExperiencePolicy.WhatsNewPresentation.SHEET,
            UpdateExperiencePolicy.presentation("Just one prose line about the update."),
        )
        assertEquals(
            UpdateExperiencePolicy.WhatsNewPresentation.PLAIN,
            UpdateExperiencePolicy.presentation(null),
        )
        assertEquals(
            UpdateExperiencePolicy.WhatsNewPresentation.PLAIN,
            UpdateExperiencePolicy.presentation(""),
        )
        assertEquals(
            UpdateExperiencePolicy.WhatsNewPresentation.PLAIN,
            UpdateExperiencePolicy.presentation("## \n**\n"),
        )
    }
}
