package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2/E6 at the player seam: the player executes the pure plan against
 * fake device state — tones and haptics land in fake sinks, failures in
 * any sink can never escape, and a preview sounds on demand but never
 * over a call.
 */
class EarconPlayerTest {

    private class Rig(var device: EarconDeviceState) {
        val tones = mutableListOf<Earcon>()
        val haptics = mutableListOf<HapticEffectKind>()
        var failSinks = false
        val player = EarconPlayer(
            stateProvider = { device },
            vibrate = { if (failSinks) throw RuntimeException("vibrator gone") else haptics += it },
            toneSink = { if (failSinks) throw RuntimeException("track gone") else tones += it },
        )
    }

    private val settings = EarconSettings(
        soundsEnabled = true,
        vibrationEnabled = true,
        playSoundsOnSilent = false,
    )
    private val live = EarconDeviceState(AudioCallState.NORMAL, RingerMode.NORMAL, captureLive = true)

    @Test
    fun beginTransitionPlaysToneAndTick() {
        val rig = Rig(live)
        rig.player.onStateTransition(DictState.PREPARING, DictState.RECORDING, settings)
        assertEquals(listOf(Earcon.BEGIN), rig.tones)
        assertEquals(listOf(HapticEffectKind.TICK), rig.haptics)
    }

    @Test
    fun tapAndPreparingPlayNothing() {
        val rig = Rig(live)
        rig.player.onStateTransition(DictState.IDLE, DictState.PREPARING, settings)
        assertTrue(rig.tones.isEmpty())
        assertTrue(rig.haptics.isEmpty())
    }

    @Test
    fun outcomeExecutesThePlannedToneAndHaptic() {
        val rig = Rig(live)
        rig.player.onOutcome(TakeOutcome.VERIFIED_DELIVERED, settings)
        rig.player.onOutcome(TakeOutcome.COPIED_NOT_INSERTED, settings)
        rig.player.onOutcome(TakeOutcome.DISCARDED, settings)
        assertEquals(listOf(Earcon.END_DELIVERED, Earcon.END_HELD), rig.tones)
        assertEquals(listOf(HapticEffectKind.TICK), rig.haptics)
    }

    @Test
    fun silentRingerSuppressesToneButNotTick() {
        val rig = Rig(live.copy(ringerMode = RingerMode.SILENT))
        rig.player.onStateTransition(DictState.PREPARING, DictState.RECORDING, settings)
        assertTrue(rig.tones.isEmpty())
        assertEquals(listOf(HapticEffectKind.TICK), rig.haptics)
    }

    @Test
    fun brokenSinksNeverEscape() {
        val rig = Rig(live)
        rig.failSinks = true
        // Every entry point must swallow sink failures: a broken tone
        // path must never break a take (E2).
        rig.player.onStateTransition(DictState.PREPARING, DictState.RECORDING, settings)
        rig.player.onOutcome(TakeOutcome.VERIFIED_DELIVERED, settings)
        rig.player.preview(Earcon.BEGIN)
    }

    @Test
    fun previewPlaysOnDemandEvenWhenTheRingerIsSilent() {
        val rig = Rig(live.copy(ringerMode = RingerMode.SILENT))
        rig.player.preview(Earcon.END_HELD)
        assertEquals(listOf(Earcon.END_HELD), rig.tones)
    }

    @Test
    fun previewNeverSoundsOverACall() {
        val rig = Rig(live.copy(callState = AudioCallState.IN_CALL))
        rig.player.preview(Earcon.BEGIN)
        assertTrue(rig.tones.isEmpty())
    }

    @Test
    fun brokenStateProviderNeverEscapes() {
        val player = EarconPlayer(
            stateProvider = { throw RuntimeException("audio service gone") },
            vibrate = {},
            toneSink = {},
        )
        player.onStateTransition(DictState.PREPARING, DictState.RECORDING, settings)
        player.onOutcome(TakeOutcome.VERIFIED_DELIVERED, settings)
        player.preview(Earcon.BEGIN)
    }
}
