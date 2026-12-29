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
        if (userManager != null && !userManager.isUserUnlocked) {
            Log.i(TAG, "Deferring Pellin auto-start until user unlocks credential-encrypted storage ($action)")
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
        }
    }

    companion object {
        private const val TAG = "PellinBootReceiver"
        const val ACTION_AUTO_START_IDLE = "com.flowdictation.android.action.AUTO_START_IDLE"
    }
}
