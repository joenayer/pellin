package com.flowdictation.android

/**
 * The app lock's decisions, with no Android in them so they can be
 * unit-tested plainly. The lock guards the app's screens only — never
 * dictation: the bubble and the accessibility typing path are not
 * activities under FlowActivity, so they never meet this gate.
 */
object AppLockPolicy {
    /** How long the app may sit in the background before it locks again. */
    val TIMEOUT_OPTIONS_SECONDS: List<Int> = listOf(0, 60, 300, 900)

    const val DEFAULT_TIMEOUT_SECONDS = 60

    /** A stored value that is not one of the offered choices reads as the default. */
    fun clampTimeout(seconds: Int): Int =
        if (seconds in TIMEOUT_OPTIONS_SECONDS) seconds else DEFAULT_TIMEOUT_SECONDS

    /**
     * The lock may only be turned on when something can open it again:
     * the phone's own unlock (biometric or screen lock), or an app PIN.
     * Turning it on with neither would lock the person out for good.
     */
    fun canEnable(systemUnlockAvailable: Boolean, pinSet: Boolean): Boolean =
        systemUnlockAvailable || pinSet

    /**
     * Whether a screen coming to the front must be gated. A cold start
     * (never unlocked in this process) always locks. After that, only
     * time spent fully in the background counts, and a timeout of 0
     * locks as soon as the app has been backgrounded at all.
     */
    fun shouldLock(
        enabled: Boolean,
        unlockedThisProcess: Boolean,
        backgroundedAtMs: Long,
        nowMs: Long,
        timeoutSeconds: Int,
    ): Boolean {
        if (!enabled) return false
        if (!unlockedThisProcess) return true
        if (backgroundedAtMs <= 0L) return false
        val timeoutMs = clampTimeout(timeoutSeconds) * 1000L
        return nowMs - backgroundedAtMs >= timeoutMs
    }
}
