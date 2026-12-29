package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G5/G6 (Round 15, Stream G): truthful switches, generalized from
 * [AutomaticTypingPresentation]. Displayed = preference AND live
 * capability; the bubble row explains a permission-loss disable and
 * names the fix; no presentation ever rewrites the stored preference
 * (these objects are pure — there is nothing here that could).
 */
class TruthfulSwitchesR15Test {

    private fun bubble(pref: Boolean, overlay: Boolean, reason: String? = null) =
        BubbleSwitchPresentation.present(
            BubbleSwitchPresentation.Input(pref, overlay, reason),
        )

    @Test fun bubbleOnOnlyWhenPreferenceAndOverlayAgree() {
        val p = bubble(pref = true, overlay = true)
        assertTrue(p.switchChecked)
        assertEquals(BubbleSwitchPresentation.Status.ON, p.status)
        assertNull(p.reasonText)
        assertNull(p.fixActionLabel)
    }

    @Test fun bubblePreferenceOnButOverlayGoneShowsOffAndNamesTheFix() {
        val p = bubble(pref = true, overlay = false)
        assertFalse(p.switchChecked)
        assertEquals(BubbleSwitchPresentation.Status.OFF_OVERLAY_MISSING, p.status)
        assertTrue(p.reasonText!!.contains("appear on top"))
        assertEquals("Allow floating microphone", p.fixActionLabel)
    }

    @Test fun bubbleDisabledAfterPermissionLossExplainsItself() {
        val p = bubble(
            pref = false, overlay = false,
            reason = BubbleSwitchPresentation.REASON_OVERLAY_PERMISSION_REMOVED,
        )
        assertFalse(p.switchChecked)
        assertEquals(BubbleSwitchPresentation.Status.OFF_PERMISSION_REMOVED, p.status)
        assertEquals("Off — overlay permission was removed", p.reasonText)
        assertEquals("Allow floating microphone", p.fixActionLabel)
    }

    @Test fun bubbleOffByTheUserNeedsNoExplanation() {
        val p = bubble(pref = false, overlay = true)
        assertFalse(p.switchChecked)
        assertEquals(BubbleSwitchPresentation.Status.OFF, p.status)
        assertNull(p.reasonText)
        // An unrelated recorded value is not dressed up as this reason.
        val other = bubble(pref = false, overlay = true, reason = "something_else")
        assertEquals(BubbleSwitchPresentation.Status.OFF, other.status)
        assertNull(other.reasonText)
    }

    @Test fun capabilitySwitchShowsTheLiveTruth() {
        fun cap(pref: Boolean, available: Boolean) = CapabilitySwitchPresentation.present(
            CapabilitySwitchPresentation.Input(pref, available),
        )
        assertTrue(cap(true, true).switchChecked)
        assertEquals(CapabilitySwitchPresentation.Status.ON, cap(true, true).status)
        assertFalse(cap(true, true).showCapabilityNote)

        val missing = cap(true, false)
        assertFalse(missing.switchChecked)
        assertEquals(CapabilitySwitchPresentation.Status.OFF_CAPABILITY_MISSING, missing.status)
        assertTrue(missing.showCapabilityNote)

        val off = cap(false, false)
        assertFalse(off.switchChecked)
        assertEquals(CapabilitySwitchPresentation.Status.OFF, off.status)
        assertFalse(off.showCapabilityNote)
    }
}
