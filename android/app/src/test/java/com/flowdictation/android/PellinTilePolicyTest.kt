package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

class PellinTilePolicyTest {

    @Test
    fun lockedUserShowsUnavailableAndRequiresUnlock() {
        val snap = PellinTileSnapshot(
            userUnlocked = false,
            deviceLocked = true,
            overlayGranted = true,
            bubbleEnabled = true,
            dictState = DictState.IDLE,
        )
        assertEquals(
            PellinTileUiState(PellinTileVisualState.UNAVAILABLE, PellinTileSubtitle.LOCKED),
            PellinTilePolicy.present(snap),
        )
        assertEquals(PellinTileClickAction.REQUIRE_UNLOCK, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun unlockedUserWithDeviceLockedShowsUnavailableAndRequiresUnlock() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = true,
            overlayGranted = true,
            bubbleEnabled = true,
            dictState = DictState.RECORDING,
        )
        assertEquals(
            PellinTileUiState(PellinTileVisualState.UNAVAILABLE, PellinTileSubtitle.LOCKED),
            PellinTilePolicy.present(snap),
        )
        assertEquals(PellinTileClickAction.REQUIRE_UNLOCK, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun missingOverlayShowsSetupNeededAndOpensTypingSettingsEvenIfBubblePrefTrue() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = false,
            bubbleEnabled = true,
            dictState = DictState.IDLE,
        )
        assertEquals(
            PellinTileUiState(PellinTileVisualState.INACTIVE, PellinTileSubtitle.SETUP_NEEDED),
            PellinTilePolicy.present(snap),
        )
        assertEquals(PellinTileClickAction.OPEN_TYPING_SETTINGS, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun bubbleOffShowsInactiveAndClickEnablesAndRevives() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = true,
            bubbleEnabled = false,
            dictState = DictState.IDLE,
        )
        assertEquals(
            PellinTileUiState(PellinTileVisualState.INACTIVE, PellinTileSubtitle.OFF),
            PellinTilePolicy.present(snap),
        )
        assertEquals(PellinTileClickAction.ENABLE_AND_REVIVE_BUBBLE, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun bubbleOnShowsActiveReadyAndClickDisables() {
        val snap = PellinTileSnapshot(
            userUnlocked = true,
            deviceLocked = false,
            overlayGranted = true,
            bubbleEnabled = true,
            dictState = DictState.IDLE,
        )
        assertEquals(
            PellinTileUiState(PellinTileVisualState.ACTIVE, PellinTileSubtitle.READY),
            PellinTilePolicy.present(snap),
        )
        assertEquals(PellinTileClickAction.DISABLE_BUBBLE, PellinTilePolicy.onClickAction(snap))
    }

    @Test
    fun activeDictationStatesMapToDistinctSubtitlesAndIgnoreClicks() {
        val expected = mapOf(
            DictState.PREPARING to PellinTileSubtitle.PREPARING,
            DictState.RECORDING to PellinTileSubtitle.LISTENING,
            DictState.TRANSCRIBING to PellinTileSubtitle.TRANSCRIBING,
            DictState.DISCARDING to PellinTileSubtitle.DISCARDING,
        )
        for ((state, subtitle) in expected) {
            val snap = PellinTileSnapshot(
                userUnlocked = true,
                deviceLocked = false,
                overlayGranted = false,
                bubbleEnabled = false,
                dictState = state,
            )
            assertEquals(
                PellinTileUiState(PellinTileVisualState.ACTIVE, subtitle),
                PellinTilePolicy.present(snap),
            )
            assertEquals(PellinTileClickAction.IGNORE_WHILE_DICTATING, PellinTilePolicy.onClickAction(snap))
        }
    }
}
