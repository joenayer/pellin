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
 * - `github` flavor may fire `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
 *   (paired with `src/github/AndroidManifest.xml`).
 * - `play` flavor opens `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` without
 *   holding the restricted permission.
 */
object PellinBatteryHealth {

    private const val TAG = "PellinBatteryHealth"

    fun isSamsungOneUiManufacturer(manufacturer: String?): Boolean =
        manufacturer?.trim()?.equals("samsung", ignoreCase = true) == true

    fun isSamsungOneUi(): Boolean = isSamsungOneUiManufacturer(Build.MANUFACTURER)

    fun allowsDirectBatteryRequest(flavor: String?): Boolean =
        flavor?.trim()?.equals("github", ignoreCase = true) == true

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun buildBatteryExemptionIntent(
        context: Context,
        allowDirectRequestPermission: Boolean = allowsDirectBatteryRequest(BuildConfig.FLAVOR),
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

    fun launchBatteryExemption(
        context: Context,
        allowDirectRequestPermission: Boolean = allowsDirectBatteryRequest(BuildConfig.FLAVOR),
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
