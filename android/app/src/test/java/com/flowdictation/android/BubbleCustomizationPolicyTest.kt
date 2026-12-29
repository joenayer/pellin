package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * wD (bubble customization page): the pure rules behind the page —
 * the glyph pairing, the transparency floor, the fill composition,
 * and the custom-colour HSV maths.
 */
class BubbleCustomizationPolicyTest {

    // -- Glyph pairing ---------------------------------------------------

    @Test
    fun defaultDiscPairsWithTheWhiteGlyphAsShipped() {
        assertEquals(
            BubbleCustomizationPolicy.GLYPH_WHITE,
            BubbleCustomizationPolicy.glyphColorFor(BubbleCustomizationPolicy.DEFAULT_DISC_COLOR),
        )
        assertEquals(0xFF141619.toInt(), BubbleCustomizationPolicy.DEFAULT_DISC_COLOR)
    }

    @Test
    fun paletteExtremesPairByLuminance() {
        // Darkest swatch -> white glyph; lightest swatches -> ink glyph.
        assertEquals(BubbleCustomizationPolicy.GLYPH_WHITE,
            BubbleCustomizationPolicy.glyphColorFor(0xFF141619.toInt()))
        assertEquals(BubbleCustomizationPolicy.GLYPH_INK,
            BubbleCustomizationPolicy.glyphColorFor(0xFFFCFCFB.toInt()))
        assertEquals(BubbleCustomizationPolicy.GLYPH_INK,
            BubbleCustomizationPolicy.glyphColorFor(0xFFD5E5EE.toInt()))
        // Wren red (lum ~0.182, under the threshold) keeps a white glyph.
        assertEquals(BubbleCustomizationPolicy.GLYPH_WHITE,
            BubbleCustomizationPolicy.glyphColorFor(0xFFE0330C.toInt()))
    }

    @Test
    fun pairingFlipsAtTheStatedThreshold() {
        // Greys straddling LUMINANCE_THRESHOLD = 0.197 (lum 0.1946 / 0.1981).
        assertEquals(BubbleCustomizationPolicy.GLYPH_WHITE,
            BubbleCustomizationPolicy.glyphColorFor(0xFF7A7A7A.toInt()))
        assertEquals(BubbleCustomizationPolicy.GLYPH_INK,
            BubbleCustomizationPolicy.glyphColorFor(0xFF7B7B7B.toInt()))
    }

    @Test
    fun pairedGlyphIsAlwaysTheHigherContrastChoiceForEverySwatch() {
        // The listening arcs and the delivered check draw in the glyph
        // colour, so this is the readability guarantee for those states
        // too — verified at every palette colour, extremes included.
        BubbleCustomizationPolicy.SWATCHES.forEach { swatch ->
            val glyph = BubbleCustomizationPolicy.glyphColorFor(swatch.color)
            val other = if (glyph == BubbleCustomizationPolicy.GLYPH_WHITE)
                BubbleCustomizationPolicy.GLYPH_INK else BubbleCustomizationPolicy.GLYPH_WHITE
            val chosen = BubbleCustomizationPolicy.contrastRatio(swatch.color, glyph)
            val rejected = BubbleCustomizationPolicy.contrastRatio(swatch.color, other)
            assertTrue("${swatch.name}: chosen $chosen must beat $rejected", chosen >= rejected)
            assertTrue("${swatch.name}: chosen $chosen must reach 4.5:1", chosen >= 4.5)
        }
    }

    @Test
    fun luminanceAndContrastMatchKnownValues() {
        assertEquals(0.0, BubbleCustomizationPolicy.relativeLuminance(0xFF000000.toInt()), 0.0001)
        assertEquals(1.0, BubbleCustomizationPolicy.relativeLuminance(0xFFFFFFFF.toInt()), 0.0001)
        assertEquals(21.0, BubbleCustomizationPolicy.contrastRatio(
            0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.01)
        assertEquals(1.0, BubbleCustomizationPolicy.contrastRatio(
            0xFF141619.toInt(), 0xFF141619.toInt()), 0.0001)
    }

    // -- Transparency ------------------------------------------------------

    @Test
    fun alphaClampsToTheFindableFloor() {
        assertEquals(0.35f, BubbleCustomizationPolicy.clampAlpha(0f), 0.0001f)
        assertEquals(0.35f, BubbleCustomizationPolicy.clampAlpha(0.1f), 0.0001f)
        assertEquals(0.35f, BubbleCustomizationPolicy.clampAlpha(-3f), 0.0001f)
        assertEquals(1f, BubbleCustomizationPolicy.clampAlpha(2f), 0.0001f)
        assertEquals(0.7f, BubbleCustomizationPolicy.clampAlpha(0.7f), 0.0001f)
        assertEquals(BubbleCustomizationPolicy.DEFAULT_ALPHA,
            BubbleCustomizationPolicy.clampAlpha(Float.NaN), 0.0001f)
        assertEquals(35, BubbleCustomizationPolicy.clampAlphaPercent(0))
        assertEquals(35, BubbleCustomizationPolicy.clampAlphaPercent(34))
        assertEquals(100, BubbleCustomizationPolicy.clampAlphaPercent(101))
        assertEquals(0.35f, BubbleCustomizationPolicy.alphaFactor(0), 0.0001f)
        assertEquals(1f, BubbleCustomizationPolicy.alphaFactor(100), 0.0001f)
    }

    @Test
    fun defaultFactorLeavesEveryAppearanceFillByteIdentical() {
        listOf(100, 94, 90, 88, 82, 62, 50, 45, 40, 35).forEach { fill ->
            assertEquals(
                BubbleAppearancePolicy.alpha(fill),
                BubbleCustomizationPolicy.fillAlpha255(fill, BubbleCustomizationPolicy.DEFAULT_ALPHA),
            )
        }
    }

    @Test
    fun floorFactorScalesFillsButNeverToInvisible() {
        assertEquals(89, BubbleCustomizationPolicy.fillAlpha255(100, 0.35f))
        assertEquals(79, BubbleCustomizationPolicy.fillAlpha255(88, 0.35f))
        assertTrue(BubbleCustomizationPolicy.fillAlpha255(100, 0f) >= 89)
    }

    // -- Custom colour -------------------------------------------------------

    @Test
    fun hsvPrimariesAndGreysAreExact() {
        assertEquals(0xFFFF0000.toInt(), BubbleCustomizationPolicy.hsvToArgb(0f, 1f, 1f))
        assertEquals(0xFF00FF00.toInt(), BubbleCustomizationPolicy.hsvToArgb(120f, 1f, 1f))
        assertEquals(0xFF0000FF.toInt(), BubbleCustomizationPolicy.hsvToArgb(240f, 1f, 1f))
        assertEquals(0xFFFF0000.toInt(), BubbleCustomizationPolicy.hsvToArgb(360f, 1f, 1f))
        assertEquals(0xFF0000FF.toInt(), BubbleCustomizationPolicy.hsvToArgb(-120f, 1f, 1f))
        assertEquals(0xFFFFFFFF.toInt(), BubbleCustomizationPolicy.hsvToArgb(0f, 0f, 1f))
        assertEquals(0xFF000000.toInt(), BubbleCustomizationPolicy.hsvToArgb(0f, 0f, 0f))
        assertEquals(0xFF808080.toInt(), BubbleCustomizationPolicy.hsvToArgb(0f, 0f, 0.5f))
    }

    @Test
    fun colourNameLabelUsesSwatchNamesAndFallsBackToCustom() {
        assertEquals("Ink", BubbleCustomizationPolicy.colourNameLabel(0xFF141619.toInt()))
        assertEquals("Wren red", BubbleCustomizationPolicy.colourNameLabel(0xFFE0330C.toInt()))
        assertEquals("Custom colour", BubbleCustomizationPolicy.colourNameLabel(0xFF123456.toInt()))
    }

    @Test
    fun sizeLabelIsAShareOfTheDefaultNotRawDp() {
        assertEquals("Default size (100%)",
            BubbleCustomizationPolicy.sizeLabel(BubbleSizePolicy.DEFAULT_DP))
        assertEquals("57% of default size", BubbleCustomizationPolicy.sizeLabel(32))
        assertEquals("200% of default size", BubbleCustomizationPolicy.sizeLabel(112))
    }

    @Test
    fun hexLabelsAreUppercaseRgb() {
        assertEquals("#141619", BubbleCustomizationPolicy.hexLabel(0xFF141619.toInt()))
        assertEquals("#E0330C", BubbleCustomizationPolicy.hexLabel(0xFFE0330C.toInt()))
        assertEquals("#FCFCFB", BubbleCustomizationPolicy.hexLabel(0xFFFCFCFB.toInt()))
    }
}
