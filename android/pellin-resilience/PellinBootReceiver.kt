package com.flowdictation.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log

/**
 * Auto-starts [DictationService] in `specialUse` foreground mode after device boot,
 * first unlock, or APK update (ADR-005). Never starts `microphone` FGS on boot.
 *
 * Enforces user opt-out via persisted `bubble_enabled` preference and routes OS-blocked
 * foreground-service starts (Android 15+ `SYSTEM_ALERT_WINDOW` tightening) to a
 * WorkManager / tap-to-resume fallback rather than silently dropping revival.
 */
class PellinBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val userManager = context.getSystemService(UserManager::class.java)
        val isUnlocked = userManager == null || userManager.isUserUnlocked
        if (!isUnlocked) {
            Log.i(TAG, "Deferring Pellin auto-start until user unlocks credential-encrypted storage ($action)")
            return
        }
        // Once the user is already unlocked, BOOT_COMPLETED is the canonical boot trigger.
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            return
        }

        if (!isBubbleEnabled(context)) {
            Log.i(TAG, "Skipping Pellin auto-start: floating bubble disabled by user ($action)")
            return
        }

        if (!Settings.canDrawOverlays(context)) {
            Log.i(TAG, "Skipping Pellin auto-start: overlay permission not granted ($action)")
            return
        }

        val serviceIntent = Intent(context, DictationService::class.java).apply {
            this.action = ACTION_AUTO_START_IDLE
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (err: RuntimeException) {
            Log.w(TAG, "Auto-start foreground service blocked by OS ($action): ${err.message}")
            onFgsBlockedFallback(context, action)
        }
    }

    private fun isBubbleEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BUBBLE_ENABLED, false)
    }

    companion object {
        private const val TAG = "PellinBootReceiver"
        const val PREFS_NAME = "flow_dictation_prefs"
        const val KEY_BUBBLE_ENABLED = "bubble_enabled"
        const val ACTION_AUTO_START_IDLE = "com.flowdictation.android.action.AUTO_START_IDLE"

        /**
         * Host-overridable fallback invoked when Android 15+ blocks direct FGS start from
         * a broadcast receiver. Default broadcasts an internal revival action that the host
         * wires to `WorkManager` expedited revival / tap-to-resume notification.
         */
        @Volatile
        var onFgsBlockedFallback: (Context, String) -> Unit = { ctx, triggerAction ->
            val fallback = Intent(ACTION_SCHEDULE_REVIVAL_FALLBACK).apply {
                setPackage(ctx.packageName)
                putExtra(EXTRA_TRIGGER_ACTION, triggerAction)
            }
            ctx.sendBroadcast(fallback)
        }

        const val ACTION_SCHEDULE_REVIVAL_FALLBACK =
            "com.flowdictation.android.action.SCHEDULE_REVIVAL_FALLBACK"
        const val EXTRA_TRIGGER_ACTION = "trigger_action"
    }
}
