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

    /**
     * Ordered Settings actions to attempt when requesting battery exemption.
     * Pure helper for JVM unit testing without Android framework dependencies.
     */
    fun fallbackActionOrder(allowDirectRequestPermission: Boolean): List<String> = buildList {
        if (allowDirectRequestPermission) {
            add(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        }
        add(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        add(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }

    fun buildBatteryExemptionIntents(
        context: Context,
        allowDirectRequestPermission: Boolean = allowsDirectBatteryRequest(BuildConfig.FLAVOR),
    ): List<Intent> = fallbackActionOrder(allowDirectRequestPermission).map { action ->
        Intent(action).apply {
            if (action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ||
                action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            ) {
                data = Uri.parse("package:${context.packageName}")
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launchBatteryExemption(
        context: Context,
        allowDirectRequestPermission: Boolean = allowsDirectBatteryRequest(BuildConfig.FLAVOR),
    ): Boolean {
        for (intent in buildBatteryExemptionIntents(context, allowDirectRequestPermission)) {
            try {
                context.startActivity(intent)
                return true
            } catch (err: ActivityNotFoundException) {
                Log.w(TAG, "Battery settings action unavailable (${intent.action}): ${err.message}")
            }
        }
        return false
    }
}
