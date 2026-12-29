package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Strict RED -> GREEN TDD tests for Phase 2 Slice 7: Android Quick Settings Tile
 * (`PellinTilePolicy`) state mapping and click-action invariants.
 */
class PellinTilePolicyTest {

    @Test
    fun lockedDirectBootUserShowsUnavailableAndRequiresUnlock() {
        val snap = PellinTileSnapshot(
            userUnlocked = false,
            deviceLocked = true,
            overlayGranted = true,
            bubbleEnabled = true,
            dictationActive = false,
        )
        val ui = PellinTilePolicy.present(snap)
        assertEquals(PellinTileVisualState.UNAVAILABLE, ui.visualState)
        assertEquals(PellinTileSubtitle.LOCKED, ui.subtitle)
        assertEquals(PellinTileClickAction.REQUIRE_UNLOCK, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun unlockedUserOnLockscreenStillRequiresUnlockBeforeToggling() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = true,
            overlayGranted = true,
            bubbleEnabled = false,
            dictationActive = false,
        )
        assertEquals(PellinTileClickAction.REQUIRE_UNLOCK, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun activeDictationShowsListeningAndIgnoresDisableTapMidTake() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = true,
            bubbleEnabled = true,
            dictationActive = true,
        )
        val ui = PellinTilePolicy.present(snap)
        assertEquals(PellinTileVisualState.ACTIVE, ui.visualState)
        assertEquals(PellinTileSubtitle.LISTENING, ui.subtitle)
        assertEquals(PellinTileClickAction.IGNORE_WHILE_DICTATING, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun missingOverlayPermissionShowsSetupNeededAndOpensSettings() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = false,
            bubbleEnabled = false,
            dictationActive = false,
        )
        val ui = PellinTilePolicy.present(snap)
        assertEquals(PellinTileVisualState.INACTIVE, ui.visualState)
        assertEquals(PellinTileSubtitle.SETUP_NEEDED, ui.subtitle)
        assertEquals(PellinTileClickAction.OPEN_OVERLAY_SETTINGS, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun bubbleOffWithOverlayGrantedShowsOffAndEnablesOnTap() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = true,
            bubbleEnabled = false,
            dictationActive = false,
        )
        val ui = PellinTilePolicy.present(snap)
        assertEquals(PellinTileVisualState.INACTIVE, ui.visualState)
        assertEquals(PellinTileSubtitle.OFF, ui.subtitle)
        assertEquals(PellinTileClickAction.ENABLE_AND_REVIVE_BUBBLE, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun bubbleOnWithOverlayGrantedShowsReadyAndDisablesOnTap() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = true,
            bubbleEnabled = true,
            dictationActive = false,
        )
        val ui = PellinTilePolicy.present(snap)
        assertEquals(PellinTileVisualState.ACTIVE, ui.visualState)
        assertEquals(PellinTileSubtitle.READY, ui.subtitle)
        assertEquals(PellinTileClickAction.DISABLE_BUBBLE, PellinTilePolicy.onClickAction(snap))
    }
}
