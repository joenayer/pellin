package com.flowdictation.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Android Quick Settings Tile ("Pellin") for 1-tap floating-microphone toggle and
 * user-initiated foreground service revival on Android 14-16 / Samsung One UI (ADR-005).
 */
class PellinQuickSettingsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val snap = snapshot()
        if (PellinTilePolicy.onClickAction(snap) == PellinTileClickAction.REQUIRE_UNLOCK) {
            unlockAndRun {
                handleUnlockedClick()
                refreshTile()
            }
            return
        }
        handleUnlockedClick()
        refreshTile()
    }

    private fun handleUnlockedClick() {
        val snap = snapshot()
        when (PellinTilePolicy.onClickAction(snap)) {
            PellinTileClickAction.REQUIRE_UNLOCK,
            PellinTileClickAction.IGNORE_WHILE_DICTATING,
            -> return
            PellinTileClickAction.OPEN_TYPING_SETTINGS -> openTypingSettingsCollapsed()
            PellinTileClickAction.ENABLE_AND_REVIVE_BUBBLE -> {
                val prefs = Prefs(this)
                prefs.bubbleEnabled = true
                try {
                    startForegroundService(DictationService.setBubbleIntent(this, true))
                } catch (err: IllegalStateException) {
                    // Covers Android 12+ ForegroundServiceStartNotAllowedException (subclass).
                    Log.w(TAG, "Quick Settings FGS start blocked; opening typing settings", err)
                    prefs.bubbleEnabled = false
                    openTypingSettingsCollapsed()
                } catch (err: SecurityException) {
                    Log.w(TAG, "Quick Settings FGS start denied; opening typing settings", err)
                    prefs.bubbleEnabled = false
                    openTypingSettingsCollapsed()
                }
            }
            PellinTileClickAction.DISABLE_BUBBLE -> {
                val prefs = Prefs(this)
                prefs.bubbleEnabled = false
                try {
                    startService(DictationService.setBubbleIntent(this, false))
                } catch (err: IllegalStateException) {
                    // Covers background start restriction when DictationService is not running.
                    Log.d(TAG, "DictationService not running during tile disable", err)
                } catch (err: SecurityException) {
                    Log.w(TAG, "SecurityException disabling bubble from tile", err)
                }
            }
        }
    }

    private fun openTypingSettingsCollapsed() {
        val intent = Intent(this, SettingsTypingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val pending = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_OPEN_SETTINGS,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (err: RuntimeException) {
            Log.w(TAG, "Could not launch SettingsTypingActivity from Quick Settings tile", err)
        }
    }

    private fun snapshot(): PellinTileSnapshot {
        val unlocked = PellinServiceReviver.isUserUnlockedFailClosed(this)
        val bubbleEnabled = if (unlocked) Prefs(this).bubbleEnabled else false
        return PellinTileSnapshot(
            userUnlocked = unlocked,
            deviceLocked = isLocked,
            overlayGranted = Settings.canDrawOverlays(this),
            bubbleEnabled = bubbleEnabled,
            dictState = DictationEvents.state,
        )
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val ui = PellinTilePolicy.present(snapshot())
        val labelText = getString(R.string.qs_tile_label)
        tile.label = labelText
        tile.state = when (ui.visualState) {
            PellinTileVisualState.UNAVAILABLE -> Tile.STATE_UNAVAILABLE
            PellinTileVisualState.INACTIVE -> Tile.STATE_INACTIVE
            PellinTileVisualState.ACTIVE -> Tile.STATE_ACTIVE
        }
        val subtitleRes = when (ui.subtitle) {
            PellinTileSubtitle.LOCKED -> R.string.qs_tile_subtitle_locked
            PellinTileSubtitle.SETUP_NEEDED -> R.string.qs_tile_subtitle_setup
            PellinTileSubtitle.OFF -> R.string.qs_tile_subtitle_off
            PellinTileSubtitle.READY -> R.string.qs_tile_subtitle_ready
            PellinTileSubtitle.PREPARING -> R.string.qs_tile_subtitle_preparing
            PellinTileSubtitle.LISTENING -> R.string.qs_tile_subtitle_listening
            PellinTileSubtitle.TRANSCRIBING -> R.string.qs_tile_subtitle_transcribing
            PellinTileSubtitle.DISCARDING -> R.string.qs_tile_subtitle_discarding
        }
        val subtitleText = getString(subtitleRes)
        tile.contentDescription = "$labelText, $subtitleText"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = subtitleText
        }
        if (Build.VERSION.SDK_INT >= 30) {
            tile.stateDescription = subtitleText
        }
        tile.updateTile()
    }

    companion object {
        private const val TAG = "PellinQsTile"
        private const val REQUEST_CODE_OPEN_SETTINGS = 7107

        fun requestRefresh(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, PellinQuickSettingsTileService::class.java),
                )
            } catch (err: RuntimeException) {
                Log.d(TAG, "Quick Settings tile refresh skipped", err)
            }
        }
    }
}
