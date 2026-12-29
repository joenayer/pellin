package com.flowdictation.android

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** System or app lifecycle trigger that can start or revive [DictationService] (ADR-005). */
enum class PellinLifecycleTrigger {
    LOCKED_BOOT_COMPLETED,
    BOOT_COMPLETED,
    PACKAGE_REPLACED,
    ACCESSIBILITY_CONNECTED,
    TASK_REMOVED,
}

/** Runtime state used to decide whether idle `specialUse` FGS revival should run. */
data class PellinTriggerContext(
    val bubbleEnabled: Boolean,
    val overlayGranted: Boolean,
    val userUnlocked: Boolean,
    val foregroundServiceRunning: Boolean,
)

/** Deterministic Android 14-16 safe action for a [PellinLifecycleTrigger]. */
enum class PellinLifecycleAction {
    START_SPECIAL_USE_FGS,
    SCHEDULE_WORK_MANAGER_REVIVAL,
    WAIT_FOR_USER_UNLOCK,
    NO_OP,
}

/**
 * Pure-Kotlin mirror of `pellin-android-ffi::resilience` (ADR-005).
 * Keeps Android boot/revival decisions deterministic and JVM-testable.
 */
object PellinResiliencePolicy {

    const val MAX_REVIVAL_ATTEMPTS = 3

    /**
     * Fails closed when [UserManager] is unavailable so credential-encrypted preferences
     * are never read in an ambiguous lock state.
     */
    fun resolveUserUnlocked(userManagerPresent: Boolean, isUserUnlocked: Boolean): Boolean =
        userManagerPresent && isUserUnlocked

    /**
     * Caps WorkManager retries before falling back to a tap-to-resume notification.
     * `runAttemptCount` is 0-indexed (attempts 0, 1, 2 retry; attempt >= 3 falls back).
     */
    fun shouldRetryRevival(runAttemptCount: Int): Boolean =
        runAttemptCount in 0 until MAX_REVIVAL_ATTEMPTS

    fun evaluateTrigger(
        trigger: PellinLifecycleTrigger,
        ctx: PellinTriggerContext,
    ): PellinLifecycleAction {
        if (!ctx.bubbleEnabled || !ctx.overlayGranted) {
            return PellinLifecycleAction.NO_OP
        }
        if (!ctx.userUnlocked) {
            return if (trigger == PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED) {
                PellinLifecycleAction.WAIT_FOR_USER_UNLOCK
            } else {
                PellinLifecycleAction.NO_OP
            }
        }
        return when (trigger) {
            PellinLifecycleTrigger.TASK_REMOVED ->
                // When the service is already alive, rely on START_STICKY rather than
                // burning WorkManager quota on every Recents swipe.
                if (ctx.foregroundServiceRunning) {
                    PellinLifecycleAction.NO_OP
                } else {
                    PellinLifecycleAction.SCHEDULE_WORK_MANAGER_REVIVAL
                }
            PellinLifecycleTrigger.LOCKED_BOOT_COMPLETED ->
                PellinLifecycleAction.NO_OP
            PellinLifecycleTrigger.BOOT_COMPLETED,
            PellinLifecycleTrigger.PACKAGE_REPLACED,
            PellinLifecycleTrigger.ACCESSIBILITY_CONNECTED,
            -> if (ctx.foregroundServiceRunning) {
                PellinLifecycleAction.NO_OP
            } else {
                PellinLifecycleAction.START_SPECIAL_USE_FGS
            }
        }
    }
}

/**
 * Coordinates safe `specialUse` foreground service revival across boot, update,
 * Accessibility connect, and `onTaskRemoved` (ADR-005).
 */
object PellinServiceReviver {

    private const val TAG = "PellinServiceReviver"

    fun isUserUnlockedFailClosed(context: Context): Boolean {
        val um = context.getSystemService(UserManager::class.java)
        return PellinResiliencePolicy.resolveUserUnlocked(
            userManagerPresent = um != null,
            isUserUnlocked = um?.isUserUnlocked == true,
        )
    }

    fun reviveIfEnabled(context: Context, trigger: PellinLifecycleTrigger) {
        val unlocked = isUserUnlockedFailClosed(context)
        if (!unlocked) {
            Log.i(TAG, "Deferring Pellin revival until user unlocks credential-encrypted storage ($trigger)")
            return
        }

        val ctx = PellinTriggerContext(
            bubbleEnabled = Prefs(context).bubbleEnabled,
            overlayGranted = Settings.canDrawOverlays(context),
            userUnlocked = true,
            foregroundServiceRunning = DictationService.isRunning,
        )
        when (PellinResiliencePolicy.evaluateTrigger(trigger, ctx)) {
            PellinLifecycleAction.START_SPECIAL_USE_FGS -> startIdleForegroundService(context, trigger)
            PellinLifecycleAction.SCHEDULE_WORK_MANAGER_REVIVAL -> PellinRevivalWorker.enqueue(context)
            PellinLifecycleAction.WAIT_FOR_USER_UNLOCK,
            PellinLifecycleAction.NO_OP,
            -> Unit
        }
    }

    fun onTaskRemoved(context: Context) {
        reviveIfEnabled(context, PellinLifecycleTrigger.TASK_REMOVED)
    }

    internal fun startIdleForegroundService(context: Context, trigger: PellinLifecycleTrigger) {
        val intent = DictationService.autoStartIdleIntent(context)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (err: SecurityException) {
            Log.w(TAG, "FGS start denied by SecurityException ($trigger): ${err.message}")
        } catch (err: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException on API 31+ (subclass of IllegalStateException).
            Log.w(TAG, "Direct FGS start blocked by OS ($trigger): ${err.message}; scheduling WorkManager revival")
            PellinRevivalWorker.enqueue(context)
        }
    }
}

/**
 * WorkManager revival fallback for `onTaskRemoved` and Android 15+ FGS start blocks (ADR-005).
 * Retries up to [PellinResiliencePolicy.MAX_REVIVAL_ATTEMPTS] times with exponential backoff,
 * then posts a tap-to-resume notification if background FGS start remains blocked.
 */
class PellinRevivalWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (!PellinServiceReviver.isUserUnlockedFailClosed(applicationContext)) {
            return Result.success()
        }
        val ctx = PellinTriggerContext(
            bubbleEnabled = Prefs(applicationContext).bubbleEnabled,
            overlayGranted = Settings.canDrawOverlays(applicationContext),
            userUnlocked = true,
            foregroundServiceRunning = DictationService.isRunning,
        )
        if (PellinResiliencePolicy.evaluateTrigger(PellinLifecycleTrigger.BOOT_COMPLETED, ctx)
            != PellinLifecycleAction.START_SPECIAL_USE_FGS
        ) {
            return Result.success()
        }
        val intent = DictationService.autoStartIdleIntent(applicationContext)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(intent)
            } else {
                applicationContext.startService(intent)
            }
            Result.success()
        } catch (err: SecurityException) {
            Log.w(TAG, "WorkManager revival permanently denied by SecurityException: ${err.message}")
            Result.failure()
        } catch (err: IllegalStateException) {
            // Covers ForegroundServiceStartNotAllowedException (API 31+) and background start blocks.
            val blocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                err is ForegroundServiceStartNotAllowedException
            Log.w(TAG, "WorkManager revival start blocked (fgsDenied=$blocked, attempt=$runAttemptCount): ${err.message}")
            if (PellinResiliencePolicy.shouldRetryRevival(runAttemptCount)) {
                Result.retry()
            } else {
                postTapToResumeNotification(applicationContext)
                Result.failure()
            }
        }
    }

    private fun postTapToResumeNotification(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(DictationService.CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                DictationService.CHANNEL_ID,
                context.getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
            nm.createNotificationChannel(channel)
        }
        val openApp = PendingIntent.getActivity(
            context,
            NOTIF_REVIVAL_FALLBACK_ID,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, DictationService.CHANNEL_ID)
            .setContentTitle(context.getString(R.string.notif_ready, Brand.NAME))
            .setContentText(context.getString(R.string.tap_to_open, Brand.NAME))
            .setSmallIcon(R.drawable.ic_stat_wren)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()
        nm.notify(NOTIF_REVIVAL_FALLBACK_ID, notification)
    }

    companion object {
        private const val TAG = "PellinRevivalWorker"
        private const val UNIQUE_WORK_NAME = "pellin_service_revival"
        private const val NOTIF_REVIVAL_FALLBACK_ID = 2

        fun enqueue(context: Context) {
            val builder = OneTimeWorkRequestBuilder<PellinRevivalWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            // Only request expedited execution on API 31+ where WorkManager uses expedited jobs
            // natively without requiring getForegroundInfo() on API 26-30.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            val request = builder.build()
            try {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            } catch (err: IllegalStateException) {
                Log.w(TAG, "WorkManager unavailable for revival scheduling: ${err.message}")
            }
        }
    }
}
