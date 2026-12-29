package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleAppearancePolicyTest {
    @Test
    fun steadyPresetsMatchTheApprovedFillLayersInEveryState() {
        BubbleAppearanceState.entries.forEach { state ->
            assertEquals(BubbleAppearanceFills(100, 100, 100), BubbleAppearancePolicy.resolve(BubbleAppearance.SOLID, state))
            assertEquals(BubbleAppearanceFills(82, 88, 88), BubbleAppearancePolicy.resolve(BubbleAppearance.SOFT_TINT, state))
            assertEquals(BubbleAppearanceFills(40, 35, 50, true), BubbleAppearancePolicy.resolve(BubbleAppearance.CLEAR, state))
        }
    }

    @Test
    fun autoFadeUsesOnlyTheCurrentDictationState() {
        val expected = mapOf(
            BubbleAppearanceState.IDLE to BubbleAppearanceFills(45, 100, 60),
            BubbleAppearanceState.LISTENING to BubbleAppearanceFills(94, 98, 96),
            BubbleAppearanceState.PAUSED to BubbleAppearanceFills(62, 84, 72),
            BubbleAppearanceState.WORKING to BubbleAppearanceFills(90, 100, 100),
        )
        expected.forEach { (state, fills) ->
            assertEquals(fills, BubbleAppearancePolicy.resolve(BubbleAppearance.AUTO_FADE, state))
        }
    }

    @Test
    fun onlyClearNeedsSolidSymbolAndLabelBackings() {
        BubbleAppearance.entries.forEach { appearance ->
            BubbleAppearanceState.entries.forEach { state ->
                val fills = BubbleAppearancePolicy.resolve(appearance, state)
                if (appearance == BubbleAppearance.CLEAR) assertTrue(fills.solidBackings)
                else assertFalse(fills.solidBackings)
            }
        }
    }

    @Test
    fun opacityIsRoundedAndClampedToAnAndroidFillAlpha() {
        assertEquals(0, BubbleAppearancePolicy.alpha(-1))
        assertEquals(102, BubbleAppearancePolicy.alpha(40))
        assertEquals(209, BubbleAppearancePolicy.alpha(82))
        assertEquals(224, BubbleAppearancePolicy.alpha(88))
        assertEquals(255, BubbleAppearancePolicy.alpha(101))
    }

}
