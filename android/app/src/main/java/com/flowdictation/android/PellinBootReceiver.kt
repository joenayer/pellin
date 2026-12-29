package com.flowdictation.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Auto-starts [DictationService] in `specialUse` foreground mode after device boot,
 * first unlock, or APK update (ADR-005). Never starts `microphone` FGS on boot.
 */
class PellinBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val trigger = when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> PellinLifecycleTrigger.BOOT_COMPLETED
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED
            Intent.ACTION_MY_PACKAGE_REPLACED -> PellinLifecycleTrigger.PACKAGE_REPLACED
            else -> return
        }
        PellinServiceReviver.reviveIfEnabled(context, trigger)
    }
}
