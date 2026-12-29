package com.flowdictation.android

/**
 * Snapshot of Android runtime state evaluated by [PellinQuickSettingsTileService].
 */
data class PellinTileSnapshot(
    val userUnlocked: Boolean,
    val deviceLocked: Boolean,
    val overlayGranted: Boolean,
    val bubbleEnabled: Boolean,
    val dictationActive: Boolean,
)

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
    LISTENING,
}

enum class PellinTileClickAction {
    REQUIRE_UNLOCK,
    OPEN_OVERLAY_SETTINGS,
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
        !snapshot.userUnlocked -> PellinTileUiState(
            visualState = PellinTileVisualState.UNAVAILABLE,
            subtitle = PellinTileSubtitle.LOCKED,
        )
        snapshot.dictationActive -> PellinTileUiState(
            visualState = PellinTileVisualState.ACTIVE,
            subtitle = PellinTileSubtitle.LISTENING,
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
        !snapshot.overlayGranted -> PellinTileClickAction.OPEN_OVERLAY_SETTINGS
        snapshot.bubbleEnabled -> PellinTileClickAction.DISABLE_BUBBLE
        else -> PellinTileClickAction.ENABLE_AND_REVIVE_BUBBLE
    }
}
