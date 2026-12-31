package com.flowdictation.android

/**
 * Snapshot of Android runtime state evaluated by [PellinQuickSettingsTileService].
 */
data class PellinTileSnapshot(
    val userUnlocked: Boolean,
    val deviceLocked: Boolean,
    val overlayGranted: Boolean,
    val bubbleEnabled: Boolean,
    val dictState: DictState = DictState.IDLE,
) {
    val dictationActive: Boolean
        get() = dictState != DictState.IDLE
}

enum class PellinTileVisualState {
    UNAVAILABLE,
    INACTIVE,
    ACTIVE,
}

enum class PellinTileSubtitle {
    LOCKED,
    SETUP_NEEDED,
    OFF,
    READY,
    PREPARING,
    LISTENING,
    TRANSCRIBING,
    DISCARDING,
}

enum class PellinTileClickAction {
    REQUIRE_UNLOCK,
    OPEN_TYPING_SETTINGS,
    ENABLE_AND_REVIVE_BUBBLE,
    DISABLE_BUBBLE,
    IGNORE_WHILE_DICTATING,
}

data class PellinTileUiState(
    val visualState: PellinTileVisualState,
    val subtitle: PellinTileSubtitle,
)

/**
 * Pure-Kotlin state and click-routing policy for the Pellin Quick Settings Tile
 * (Phase 2 Slice 7, ADR-005).
 */
object PellinTilePolicy {

    fun present(snapshot: PellinTileSnapshot): PellinTileUiState = when {
        !snapshot.userUnlocked || snapshot.deviceLocked -> PellinTileUiState(
            visualState = PellinTileVisualState.UNAVAILABLE,
            subtitle = PellinTileSubtitle.LOCKED,
        )
        snapshot.dictState == DictState.PREPARING -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.PREPARING,
        )
        snapshot.dictState == DictState.RECORDING -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.LISTENING,
        )
        snapshot.dictState == DictState.TRANSCRIBING -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.TRANSCRIBING,
        )
        snapshot.dictState == DictState.DISCARDING -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.DISCARDING,
        )
        !snapshot.overlayGranted -> PellinTileUiState(
            visualState = PellinTileVisualState.INACTIVE,
            subtitle = PellinTileSubtitle.SETUP_NEEDED,
        )
        snapshot.bubbleEnabled -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.READY,
        )
        else -> PellinTileUiState(
            visualState = PellinTileVisualState.INACTIVE,
            subtitle = PellinTileSubtitle.OFF,
        )
    }

    fun onClickAction(snapshot: PellinTileSnapshot): PellinTileClickAction = when {
        !snapshot.userUnlocked || snapshot.deviceLocked -> PellinTileClickAction.REQUIRE_UNLOCK
        snapshot.dictationActive -> PellinTileClickAction.IGNORE_WHILE_DICTATING
        !snapshot.overlayGranted -> PellinTileClickAction.OPEN_TYPING_SETTINGS
        snapshot.bubbleEnabled -> PellinTileClickAction.DISABLE_BUBBLE
        else -> PellinTileClickAction.ENABLE_AND_REVIVE_BUBBLE
    }
}
