package com.flowdictation.android

/**
 * Round 15 Stream B (B9): the ONE dwell policy for every bubble chip.
 *
 * Before this policy the outcome chips, the no-Undo discarded chip, the
 * kept-discard Undo chip and the dictionary offer each ran their own
 * timer runnable in BubbleManager (insertedChipCheck,
 * shortDiscardChipCheck, discardChipCheck, offerCheck), each re-deriving
 * the same rules: wait for the window, extend while a screen reader has
 * focus, then expire through syncVisual. The timers still live in
 * BubbleManager (integration-owned), but every number and every decision
 * they need comes from here, so there is exactly one expiry path to pin:
 *
 *   expiresAt = shownAt + [baseDwellMs]
 *   while [shouldExtend] (expiry reached but the chip is being read)
 *       expiresAt += [READER_EXTEND_MS]
 *   expired = [isExpired] (expiry reached and not being read)
 *
 * Tap and swipe are dismiss gestures for every kind ([dismissesOnTap] /
 * [dismissesOnSwipe]); dismissing never triggers the chip's action (Undo
 * stays on its own button).
 */
internal object ChipDwellPolicy {

    /** Chip kinds, mirroring BubbleChipPolicy.Chip plus the dictionary offer. */
    enum class Kind {
        INSERTED,
        INSERTED_CURSOR_UNCONFIRMED,
        DISCARDED_WITH_UNDO,
        DISCARDED_WITHOUT_UNDO,
        DICTIONARY_OFFER,
    }

    /** Why a chip went away. EXPIRY is the only path the timers take. */
    enum class DismissReason { EXPIRY, TAP, SWIPE, REPLACED, ACTION }

    /** Minimum dwell for the Undo-bearing and confirmation chips (UndoTiming's floor). */
    const val MIN_DWELL_MS = 5_000L

    /** The dictionary offer's base dwell (BubbleManager's OFFER_WINDOW_MS today). */
    const val OFFER_BASE_DWELL_MS = 30_000L

    /** Extension granted per check while a screen reader holds the chip. */
    const val READER_EXTEND_MS = 2_000L

    /**
     * Hard ceiling for reader extensions on the service-window chips, so a
     * chip parked under a forgotten focus cannot live forever: the base
     * dwell plus ten reader extensions. The offer has its own ceiling.
     */
    const val MAX_READER_EXTENSIONS = 10

    /**
     * Base dwell for [kind]. [accessibilityRecommendedMs] is the system's
     * recommended timeout for this content (UndoTiming.recommendedWindowMs
     * at the call site): Undo-bearing chips never dwell less than it, and
     * never less than [MIN_DWELL_MS]. The offer keeps its fixed window —
     * it carries no Undo and must not outstay its welcome — but a longer
     * accessibility recommendation still wins.
     */
    fun baseDwellMs(kind: Kind, accessibilityRecommendedMs: Long): Long = when (kind) {
        Kind.DICTIONARY_OFFER -> maxOf(OFFER_BASE_DWELL_MS, accessibilityRecommendedMs)
        else -> maxOf(MIN_DWELL_MS, accessibilityRecommendedMs)
    }

    /** Minimum dwell: a chip never expires before its base dwell, read or not. */
    fun minDwellMs(kind: Kind, accessibilityRecommendedMs: Long): Long =
        baseDwellMs(kind, accessibilityRecommendedMs)

    /** Maximum dwell including every reader extension. */
    fun maxDwellMs(kind: Kind, accessibilityRecommendedMs: Long): Long =
        baseDwellMs(kind, accessibilityRecommendedMs) + MAX_READER_EXTENSIONS * READER_EXTEND_MS

    /** Expiry instant for a chip shown at [shownAtMs]. */
    fun expiresAtMs(kind: Kind, shownAtMs: Long, accessibilityRecommendedMs: Long): Long =
        shownAtMs + baseDwellMs(kind, accessibilityRecommendedMs)

    /**
     * The single expiry decision every timer runnable asks: at [nowMs],
     * with the current [expiresAtMs] and [extensionsUsed], should the chip
     * extend (being read, extensions left), expire, or keep waiting?
     */
    enum class ExpiryDecision { WAIT, EXTEND, EXPIRE }

    fun expiryDecision(
        nowMs: Long,
        expiresAtMs: Long,
        beingRead: Boolean,
        extensionsUsed: Int,
    ): ExpiryDecision = when {
        nowMs < expiresAtMs -> ExpiryDecision.WAIT
        beingRead && extensionsUsed < MAX_READER_EXTENSIONS -> ExpiryDecision.EXTEND
        else -> ExpiryDecision.EXPIRE
    }

    /** The extended expiry after one reader extension. */
    fun extendedExpiry(expiresAtMs: Long): Long = expiresAtMs + READER_EXTEND_MS

    /** Delay the timer should sleep before its next check. */
    fun checkDelayMs(nowMs: Long, expiresAtMs: Long): Long =
        (expiresAtMs - nowMs).coerceAtLeast(0L)

    /** Tap on the chip body dismisses (never activates Undo) for every kind. */
    fun dismissesOnTap(kind: Kind): Boolean = true

    /** Swipe dismisses for every kind. */
    fun dismissesOnSwipe(kind: Kind): Boolean = true

    /** Kinds whose dismissal must also clear the service-side offer/window. */
    fun hasExternalWindow(kind: Kind): Boolean =
        kind == Kind.DISCARDED_WITH_UNDO || kind == Kind.DICTIONARY_OFFER
}
