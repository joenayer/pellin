package com.flowdictation.android

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityManager

/**
 * Which discarded takes are still offered for Undo. At most two takes are retained:
 * the one on screen ([active]) and the newest one waiting behind it ([pending]).
 *
 * A take that is on screen is never overwritten. If another take is discarded while
 * the chip is showing, it waits as [pending] and is offered when the current offer
 * clears (restored or expired) and no take is active. If a third take is discarded
 * while both slots are full, the older waiting take is dropped (its audio deleted);
 * the offered take and the newest waiting take are kept. Pure and unit-tested; the
 * service maps take ids to audio and owns the expiry clock for [active].
 */
internal class DiscardUndoSlots {
    var active: Long? = null
        private set
    var pending: Long? = null
        private set

    /**
     * Records a freshly discarded take. Returns the id of a dropped waiting take
     * whose audio must be deleted, or null.
     */
    fun offer(takeId: Long): Long? {
        // R13 (wave 2): a take that is already retained — on screen or
        // waiting — is not offered twice. Without this guard a repeat
        // offer of the waiting take reported that same take as dropped
        // (so the caller deleted its audio while it was still being
        // retained), and a repeat offer of the shown take parked it in
        // [pending] too, so it was offered a second time after expiring.
        if (takeId == active || takeId == pending) return null
        // R13: the free-slot check must look at [active] alone. The state
        // (active == null, pending != null) is reachable — the offered take
        // expired while the service was not idle, so nothing promoted the
        // waiting take — and the old both-null check then dropped the
        // waiting take (deleting its audio) even though a slot was free,
        // and parked the new take in [pending] with nothing on screen to
        // ever offer or expire it. A free active slot takes the new take;
        // the waiting take keeps waiting.
        if (active == null) {
            active = takeId
            return null
        }
        val dropped = pending
        pending = takeId
        return dropped
    }

    /** The offered take expired: clear it without touching a waiting take. */
    fun expireActive(): Long? {
        val expired = active
        active = null
        return expired
    }

    /** The offered take was restored: consume it; a waiting take keeps waiting. */
    fun takeActiveForRestore(): Long? {
        val restored = active
        active = null
        return restored
    }

    /**
     * Offers the waiting take once nothing is on screen and no take is active.
     * Returns the newly offered take id, or null when there is nothing to offer.
     */
    fun promoteIfFree(): Long? {
        if (active != null) return null
        val next = pending ?: return null
        pending = null
        active = next
        return next
    }

    /** Every retained take id (for cleanup when the service stops). */
    fun clearAll(): List<Long> {
        val all = listOfNotNull(active, pending)
        active = null
        pending = null
        return all
    }
}

internal object UndoTiming {
    const val MIN_WINDOW_MS = 5_000L

    /** At least five seconds, extended to the person's accessibility timeout. */
    fun recommendedWindowMs(context: Context): Long {
        if (Build.VERSION.SDK_INT < 29) return MIN_WINDOW_MS
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return MIN_WINDOW_MS
        val recommended = manager.getRecommendedTimeoutMillis(
            MIN_WINDOW_MS.toInt(),
            AccessibilityManager.FLAG_CONTENT_ICONS or AccessibilityManager.FLAG_CONTENT_CONTROLS,
        ).toLong()
        return maxOf(MIN_WINDOW_MS, recommended)
    }
}
