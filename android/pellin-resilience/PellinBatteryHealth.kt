package com.flowdictation.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Android 14-16 & Samsung One UI battery-exemption health helper (ADR-005).
 */
object PellinBatteryHealth {

    fun isSamsungOneUi(): Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Opens the system battery-optimization exemption prompt when available, falling back
     * to the app's Battery settings page (where Samsung One UI exposes "Unrestricted").
     */
    fun buildBatteryExemptionIntent(context: Context): Intent {
        val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (requestIntent.resolveActivity(context.packageManager) != null) {
            requestIntent
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
