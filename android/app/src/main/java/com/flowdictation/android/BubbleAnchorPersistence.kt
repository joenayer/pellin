package com.flowdictation.android

/**
 * A15 (Round 15): persistence for the bubble's parked position.
 *
 * Today the position lives in `BubbleManager.savedAnchors`, in memory
 * only — the 2.3.22→2.3.23 upgrade reset Joel's dragged bubble to the
 * default dock because the process (and with it the map) went away.
 * This helper is the pure half of the fix: serialize an anchor to the
 * string Prefs stores, parse it back, and re-clamp it to the display
 * the bubble is actually restored on (a phone rotated since, a fold
 * posture change, a different device restoring a settings file must
 * never resurrect an off-screen anchor).
 *
 * Anchors are window-centre based, exactly as BubbleManager keeps
 * them: (centreX px, topY px) for one mode (automatic / manual).
 * Serialization is `"x,y"` in plain decimal — human-readable in a
 * diagnostics dump, and parse failures read as "no stored anchor"
 * (null), never as a position.
 */
object BubbleAnchorPersistence {

    /** Encode one anchor for storage; null stays null (nothing parked yet). */
    fun encode(anchor: Pair<Int, Int>?): String? =
        anchor?.let { "${it.first},${it.second}" }

    /** Decode a stored value; anything malformed or negative reads as no anchor. */
    fun decode(stored: String?): Pair<Int, Int>? {
        if (stored.isNullOrBlank()) return null
        val parts = stored.split(",")
        if (parts.size != 2) return null
        val x = parts[0].trim().toIntOrNull() ?: return null
        val y = parts[1].trim().toIntOrNull() ?: return null
        if (x < 0 || y < 0) return null
        return x to y
    }

    /**
     * Re-clamp a restored anchor to the current display. The centre X
     * must keep at least half the disc on screen horizontally; the top
     * Y must keep the whole disc on screen vertically. Displays
     * smaller than the disc clamp to the origin rather than to a
     * negative coordinate.
     *
     * [displayWidthPx]/[displayHeightPx] <= 0 (metrics unavailable)
     * returns the anchor unchanged — clamping against an unknown
     * display must not move the user's bubble on a guess.
     */
    fun clamp(
        anchor: Pair<Int, Int>,
        displayWidthPx: Int,
        displayHeightPx: Int,
        discPx: Int,
    ): Pair<Int, Int> {
        if (displayWidthPx <= 0 || displayHeightPx <= 0) return anchor
        val halfDisc = (discPx.coerceAtLeast(0)) / 2
        val maxCenterX = (displayWidthPx - halfDisc).coerceAtLeast(halfDisc)
        val maxY = (displayHeightPx - discPx.coerceAtLeast(0)).coerceAtLeast(0)
        return anchor.first.coerceIn(halfDisc, maxCenterX) to
            anchor.second.coerceIn(0, maxY)
    }

    /** Decode + clamp in one step: what a restore on service start should call. */
    fun restore(
        stored: String?,
        displayWidthPx: Int,
        displayHeightPx: Int,
        discPx: Int,
    ): Pair<Int, Int>? = decode(stored)?.let {
        clamp(it, displayWidthPx, displayHeightPx, discPx)
    }

    /**
     * Decode a Prefs-stored anchor *value* already parsed to a pair
     * (the Prefs property does the string hop), then clamp — kept so
     * call sites that hold the pair never re-serialize it.
     */
    fun restore(
        anchor: Pair<Int, Int>?,
        displayWidthPx: Int,
        displayHeightPx: Int,
        discPx: Int,
    ): Pair<Int, Int>? = anchor?.let {
        clamp(it, displayWidthPx, displayHeightPx, discPx)
    }
}
