package com.flowdictation.android

/**
 * Snapshot of Android 14-16 / Samsung One UI background reliability inputs
 * evaluated for the Settings › Automatic typing reliability section (ADR-005).
 */
data class PellinReliabilitySnapshot(
    val appName: String,
    val batteryExempt: Boolean,
    val samsungOneUi: Boolean,
    val overlayGranted: Boolean,
    val bubbleEnabled: Boolean,
    val allowDirectBatteryRequest: Boolean,
)

/**
 * Semantic presentation state for the Android background reliability card.
 * Mapped to localized `res/values/strings.xml` resources in [SettingsTypingActivity].
 */
data class PellinReliabilityUiState(
    val appName: String,
    val headline: Headline,
    val detail: Detail,
    val action: Action,
    val needsAttention: Boolean,
    val showSamsungChecklist: Boolean,
) {
    enum class Headline {
        BATTERY_OPTIMIZATION_WARNING,
        UNRESTRICTED_ACTIVE,
    }

    enum class Detail {
        NEEDS_UNRESTRICTED_ACTIVE,
        NEEDS_UNRESTRICTED_INACTIVE,
        READY_AUTO_START,
        READY_WHEN_FLOATING_MIC_ON,
    }

    enum class Action {
        ALLOW_UNRESTRICTED,
        OPEN_SETTINGS,
        BATTERY_SETTINGS,
    }
}

/**
 * Pure-Kotlin presentation model mirroring the battery-exemption and floating-microphone
 * auto-start conditions from `pellin-android-ffi::resilience` (ADR-005, Phase 2 Slice 6).
 */
object PellinReliabilityPresentation {

    fun describe(snapshot: PellinReliabilitySnapshot): PellinReliabilityUiState {
        val name = snapshot.appName.ifBlank { Brand.NAME }
        val autoStartReady = snapshot.bubbleEnabled && snapshot.overlayGranted
        return if (!snapshot.batteryExempt) {
            PellinReliabilityUiState(
                appName = name,
                headline = PellinReliabilityUiState.Headline.BATTERY_OPTIMIZATION_WARNING,
                detail = if (autoStartReady) {
                    PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_ACTIVE
                } else {
                    PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_INACTIVE
                },
                action = if (snapshot.allowDirectBatteryRequest) {
                    PellinReliabilityUiState.Action.ALLOW_UNRESTRICTED
                } else {
                    PellinReliabilityUiState.Action.OPEN_SETTINGS
                },
                needsAttention = true,
                showSamsungChecklist = snapshot.samsungOneUi,
            )
        } else {
            PellinReliabilityUiState(
                appName = name,
                headline = PellinReliabilityUiState.Headline.UNRESTRICTED_ACTIVE,
                detail = if (autoStartReady) {
                    PellinReliabilityUiState.Detail.READY_AUTO_START
                } else {
                    PellinReliabilityUiState.Detail.READY_WHEN_FLOATING_MIC_ON
                },
                action = PellinReliabilityUiState.Action.BATTERY_SETTINGS,
                needsAttention = false,
                showSamsungChecklist = snapshot.samsungOneUi,
            )
        }
    }
}
