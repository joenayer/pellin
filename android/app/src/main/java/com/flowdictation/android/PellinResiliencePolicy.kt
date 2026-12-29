package com.flowdictation.android

import android.content.Context
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters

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

    /**
     * Fails closed when [UserManager] is unavailable so credential-encrypted preferences
     * are never read in an ambiguous lock state.
     */
    fun resolveUserUnlocked(userManagerPresent: Boolean, isUserUnlocked: Boolean): Boolean =
        userManagerPresent && isUserUnlocked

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
                PellinLifecycleAction.SCHEDULE_WORK_MANAGER_REVIVAL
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
        } catch (err: RuntimeException) {
            // Android 15+ may block direct background FGS start when no overlay is currently visible;
            // enqueue WorkManager expedited revival so the floating capsule recovers cleanly.
            Log.w(TAG, "Direct FGS start blocked by OS ($trigger): ${err.message}; scheduling WorkManager revival")
            PellinRevivalWorker.enqueue(context)
        }
    }
}

/**
 * WorkManager revival fallback for `onTaskRemoved` and Android 15+ FGS start blocks (ADR-005).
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
        } catch (err: RuntimeException) {
            Log.w(TAG, "WorkManager revival start blocked: ${err.message}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "PellinRevivalWorker"
        private const val UNIQUE_WORK_NAME = "pellin_service_revival"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PellinRevivalWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            try {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            } catch (err: IllegalStateException) {
                Log.w(TAG, "WorkManager unavailable for revival scheduling: ${err.message}")
            }
        }
    }
}
