package com.flowdictation.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Android 14-16 & Samsung One UI battery-exemption health helper (ADR-005).
 *
 * Flavor-aware for Google Play policy compliance:
 * - `github` flavor (`allowDirectRequestPermission = true`) may use
 *   `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (paired with `AndroidManifest.github-resilience.xml`).
 * - `play` flavor (`allowDirectRequestPermission = false`) opens the standard system
 *   `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` screen (no restricted permission required).
 */
object PellinBatteryHealth {

    private const val TAG = "PellinBatteryHealth"

    fun isSamsungOneUi(): Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Builds the safest available battery-exemption intent for the active distribution flavor.
     */
    fun buildBatteryExemptionIntent(
        context: Context,
        allowDirectRequestPermission: Boolean = false,
    ): Intent {
        if (allowDirectRequestPermission) {
            val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (directIntent.resolveActivity(context.packageManager) != null) {
                return directIntent
            }
        }

        val settingsListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (settingsListIntent.resolveActivity(context.packageManager) != null) {
            return settingsListIntent
        }

        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Launches the battery-exemption screen safely, catching `ActivityNotFoundException`
     * on stripped OEM ROMs.
     */
    fun launchBatteryExemption(
        context: Context,
        allowDirectRequestPermission: Boolean = false,
    ): Boolean {
        val intent = buildBatteryExemptionIntent(context, allowDirectRequestPermission)
        return try {
            context.startActivity(intent)
            true
        } catch (err: ActivityNotFoundException) {
            Log.w(TAG, "Unable to launch battery settings activity: ${err.message}")
            false
        }
    }
}
