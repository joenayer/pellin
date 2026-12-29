package com.flowdictation.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Auto-starts [DictationService] in `specialUse` foreground mode after device boot
 * (once user storage is unlocked) or APK update (ADR-005). Never starts `microphone` FGS on boot.
 *
 * `BOOT_COMPLETED` is intentionally the sole post-unlock boot trigger so credential-encrypted
 * preferences are never touched during Direct Boot.
 */
class PellinBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val trigger = mapActionToTrigger(intent?.action) ?: return
        PellinServiceReviver.reviveIfEnabled(context, trigger)
    }

    companion object {
        internal fun mapActionToTrigger(action: String?): PellinLifecycleTrigger? = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> PellinLifecycleTrigger.BOOT_COMPLETED
            Intent.ACTION_MY_PACKAGE_REPLACED -> PellinLifecycleTrigger.PACKAGE_REPLACED
            else -> null
        }
    }
}
