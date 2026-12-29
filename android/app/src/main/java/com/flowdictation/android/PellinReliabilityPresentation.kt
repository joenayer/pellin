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

/** Plain-language UI state for the Android background reliability card. */
data class PellinReliabilityUiState(
    val statusHeadline: String,
    val statusDetail: String,
    val actionLabel: String,
    val needsAttention: Boolean,
    val showSamsungChecklist: Boolean,
)

/**
 * Pure-Kotlin presentation model mirroring `pellin-android-ffi::resilience`
 * Samsung One UI / battery-exemption health guidance (ADR-005, Phase 2 Slice 6).
 */
object PellinReliabilityPresentation {

    fun describe(snapshot: PellinReliabilitySnapshot): PellinReliabilityUiState {
        val name = snapshot.appName.ifBlank { Brand.NAME }
        return if (!snapshot.batteryExempt) {
            val action = if (snapshot.allowDirectBatteryRequest) {
                "Allow unrestricted battery"
            } else {
                "Open battery settings"
            }
            val detail = if (snapshot.samsungOneUi) {
                "On Samsung phones, set Battery to Unrestricted and add $name to Never auto sleeping apps so the floating mic stays alive after reboot."
            } else {
                "Allow unrestricted background battery so Android keeps the floating mic ready after reboot."
            }
            PellinReliabilityUiState(
                statusHeadline = "Battery optimization can stop $name",
                statusDetail = detail,
                actionLabel = action,
                needsAttention = true,
                showSamsungChecklist = snapshot.samsungOneUi,
            )
        } else {
            val detail = if (snapshot.samsungOneUi) {
                "Auto-starts after reboot. On Samsung phones, also check Device care → Never auto sleeping apps if Android ever pauses it."
            } else {
                "Auto-starts after reboot and stays ready in the background."
            }
            PellinReliabilityUiState(
                statusHeadline = "Unrestricted battery active",
                statusDetail = detail,
                actionLabel = "Battery settings",
                needsAttention = false,
                showSamsungChecklist = snapshot.samsungOneUi,
            )
        }
    }
}
