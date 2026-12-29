package com.flowdictation.android

/**
 * Process-wide app-lock state: whether this process has been unlocked,
 * and when the app's screens last went fully into the background.
 *
 * The background stamp comes from [FlowUiVisibility] — the same signal
 * the dictation service uses — so moving between Pellin screens never
 * counts as backgrounding; only every screen stopping does.
 */
object AppLockState {
    @Volatile var unlockedThisProcess: Boolean = false
        private set

    @Volatile var backgroundedAtMs: Long = 0L
        private set

    @Volatile private var installed = false

    /** Wires the background stamp. Safe to call more than once. */
    @Synchronized fun install() {
        if (installed) return
        installed = true
        FlowUiVisibility.addListener {
            // Each full backgrounding re-stamps: the timeout is measured
            // from the most recent one, not the first.
            if (!FlowUiVisibility.isVisible) {
                backgroundedAtMs = System.currentTimeMillis()
            }
        }
    }

    /**
     * Records a successful unlock. Clearing the background stamp matters
     * as much as the flag: time spent on the lock screen itself is time
     * with no screen started, and without the clear it would count
     * against the timeout and re-lock the moment the gate closes.
     */
    fun markUnlocked() {
        unlockedThisProcess = true
        backgroundedAtMs = 0L
    }

    /** Test seam: back to a cold process. */
    fun reset() {
        unlockedThisProcess = false
        backgroundedAtMs = 0L
    }
}
