package com.flowdictation.android

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure rules for the bubble customization page (Round 4, wD): the disc
 * colour, its paired glyph colour, and the disc transparency factor.
 *
 * No Android types beyond plain Int colours, so every rule here is
 * pinned by JVM tests (BubbleCustomizationPolicyTest).
 */
internal object BubbleCustomizationPolicy {

    // -- Transparency ---------------------------------------------------
    /**
     * The lowest disc alpha factor the page can set: 0.35. Below this a
     * 56 dp disc over a busy host app is easy to lose — the bubble is the
     * only dictation entry point in other apps, so it must never be set
     * unfindable. The factor multiplies the appearance fills (see
     * [fillAlpha255]); it never touches the shell's labels or buttons.
     */
    const val MIN_ALPHA = 0.35f
    const val MAX_ALPHA = 1f
    const val DEFAULT_ALPHA = MAX_ALPHA
    const val MIN_ALPHA_PERCENT = 35
    const val MAX_ALPHA_PERCENT = 100
    const val DEFAULT_ALPHA_PERCENT = 100

    fun clampAlpha(value: Float): Float =
        if (value.isNaN()) DEFAULT_ALPHA else value.coerceIn(MIN_ALPHA, MAX_ALPHA)

    fun clampAlphaPercent(percent: Int): Int =
        percent.coerceIn(MIN_ALPHA_PERCENT, MAX_ALPHA_PERCENT)

    fun alphaFactor(percent: Int): Float = clampAlphaPercent(percent) / 100f

    /**
     * One appearance fill (a percent, as [BubbleAppearancePolicy] works
     * in) seen through the user's transparency factor, as a 0..255 paint
     * alpha. At the default factor (1.0) this is exactly
     * [BubbleAppearancePolicy.alpha] of the fill — an untouched install
     * renders byte-identically.
     */
    fun fillAlpha255(fillPercent: Int, alphaFactor: Float): Int =
        BubbleAppearancePolicy.alpha((fillPercent * clampAlpha(alphaFactor)).roundToInt())

    // -- Disc colour and the paired glyph -------------------------------
    /**
     * The shipped floating disc colour: the core the floating
     * LiveDiscDrawable has always drawn (R.color.wren_float_outline,
     * the Wren ink). The default, so an untouched install is unchanged.
     */
    const val DEFAULT_DISC_COLOR = 0xFF141619.toInt()

    /** The two M6 glyph colours (logo-mic/final: white and ink variants). */
    const val GLYPH_WHITE = 0xFFFFFFFF.toInt()
    const val GLYPH_INK = 0xFF141619.toInt()

    /**
     * White/ink crossover: the relative luminance at which white and ink
     * give the SAME WCAG contrast against the disc (both ≈ 4.26:1, from
     * ink's own luminance ≈ 0.0079). At or below it the disc is dark
     * enough that the white glyph contrasts at least as well; above it
     * the ink glyph does. Either side of the threshold the chosen glyph
     * is the higher-contrast of the two, so the listening arcs and the
     * delivered check — drawn in the glyph colour — stay as readable as
     * the glyph itself at every palette extreme.
     */
    const val LUMINANCE_THRESHOLD = 0.197

    /** WCAG 2.x relative luminance of an opaque ARGB colour. */
    fun relativeLuminance(argb: Int): Double {
        fun linear(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear((argb shr 16) and 0xFF) +
            0.7152 * linear((argb shr 8) and 0xFF) +
            0.0722 * linear(argb and 0xFF)
    }

    /** WCAG contrast ratio between two opaque ARGB colours, 1.0..21.0. */
    fun contrastRatio(first: Int, second: Int): Double {
        val a = relativeLuminance(first)
        val b = relativeLuminance(second)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    /** White glyph on a dark disc, ink glyph on a light disc. */
    fun glyphColorFor(discColor: Int): Int =
        if (relativeLuminance(discColor) <= LUMINANCE_THRESHOLD) GLYPH_WHITE else GLYPH_INK

    // -- Brand swatches ---------------------------------------------------
    data class Swatch(val name: String, val color: Int)

    /**
     * The page's swatches, taken from design/2.0.1/tokens.json: each
     * colour scheme's light accent, the Wren disc-idle ink, and the two
     * light Wren surfaces (Mist, Paper) as the light extremes. No colour
     * here is invented; the custom picker covers everything else.
     */
    val SWATCHES: List<Swatch> = listOf(
        Swatch("Ink", 0xFF141619.toInt()),
        Swatch("Wren red", 0xFFE0330C.toInt()),
        Swatch("Kingfisher", 0xFF0B6B8C.toInt()),
        Swatch("Iris", 0xFF5A3FD1.toInt()),
        Swatch("Indigo", 0xFF3B45BF.toInt()),
        Swatch("Pine", 0xFF1C7A5C.toInt()),
        Swatch("Linen green", 0xFF226652.toInt()),
        Swatch("Slate", 0xFF35597A.toInt()),
        Swatch("Mist", 0xFFD5E5EE.toInt()),
        Swatch("Paper", 0xFFFCFCFB.toInt()),
    )

    // -- Custom colour (HSV) ---------------------------------------------
    /**
     * Pure HSV -> opaque ARGB (hue in degrees 0..360, saturation and
     * value 0..1), the standard sector algorithm — the custom-colour
     * dialog's maths, testable without Android's Color.
     */
    fun hsvToArgb(hue: Float, saturation: Float, value: Float): Int {
        val h = ((hue % 360f) + 360f) % 360f
        val s = saturation.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)
        val c = v * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = v - c
        val (r, g, b) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun channel(component: Float) = ((component + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
    }

    /** "#RRGGBB" for a colour, for the picker's readout and content descriptions. */
    fun hexLabel(argb: Int): String = "#%02X%02X%02X".format(
        (argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF,
    )

    /**
     * J3: the persistent colour label in words — the swatch's name
     * when the colour is one of them, "Custom colour" otherwise. The
     * hex readout stays inside the custom picker, where it belongs.
     */
    fun colourNameLabel(argb: Int): String =
        SWATCHES.firstOrNull { it.color == argb }?.name ?: "Custom colour"

    /**
     * J2: the size label as a share of the default instead of raw dp —
     * "Default size" at 100%, a percentage either side of it.
     */
    fun sizeLabel(sizeDp: Int): String {
        val percent = (sizeDp * 100f / BubbleSizePolicy.DEFAULT_DP).roundToInt()
        return if (sizeDp == BubbleSizePolicy.DEFAULT_DP) {
            "Default size (100%)"
        } else {
            "$percent% of default size"
        }
    }
}
