package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G15 (Round 15, Stream G §4 — pin applied at integration): the update
 * offer never interrupts a take, a notice flow, or first-run setup.
 */
class UpdateOfferGuardR15Test {

    @Test
    fun offersOnlyWhenIdleNoticeFreeAndSetupDone() {
        assertTrue(
            UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = true, anyNoticeShowing = false, setupInProgress = false,
            ),
        )
    }

    @Test
    fun aTakeRefusesTheOffer() {
        assertFalse(
            UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = false, anyNoticeShowing = false, setupInProgress = false,
            ),
        )
    }

    @Test
    fun aNoticeFlowRefusesTheOffer() {
        assertFalse(
            UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = true, anyNoticeShowing = true, setupInProgress = false,
            ),
        )
    }

    @Test
    fun firstRunSetupRefusesTheOffer() {
        // The gap G15 found: recorder idle + no notice, but the
        // mic-permission or model-setup card is up.
        assertFalse(
            UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = true, anyNoticeShowing = false, setupInProgress = true,
            ),
        )
    }

    @Test
    fun combinedInterruptionsRefuseTheOffer() {
        assertFalse(
            UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = false, anyNoticeShowing = true, setupInProgress = true,
            ),
        )
    }
}
