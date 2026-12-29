package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1/D2 (Round 15, Stream D): the state matrix for the ONE
 * [RecorderPresentation]. Every DictState × model state must yield one
 * coherent (status, hint, disc) triple — above all, the F-02 pair
 * ("Preparing microphone…" over "Tap to start") must be unreachable.
 */
class RecorderPresentationR15Test {

    private enum class ModelCase { READY, NOT_INSTALLED, LOADING, FIRST_LOADING }

    private fun present(state: DictState, model: ModelCase, elapsedMs: Long = 0L, progress: Int = -1) =
        RecorderPresentation.forState(
            state,
            modelReady = model != ModelCase.NOT_INSTALLED,
            modelLoading = model == ModelCase.LOADING || model == ModelCase.FIRST_LOADING,
            firstLoad = model == ModelCase.FIRST_LOADING,
            loadProgressPercent = progress,
            loadElapsedMs = elapsedMs,
        )

    @Test fun everyStateHasACoherentTripleForEveryModelCase() {
        for (state in DictState.values()) {
            for (model in ModelCase.entries) {
                val p = present(state, model)
                assertTrue("$state/$model status blank", p.status.isNotBlank())
                assertTrue("$state/$model hint blank", p.hint.isNotBlank())
                // The F-02 incoherence, in both directions: a surface may
                // only invite a starting tap in IDLE with a ready model.
                val invitesStart = p.hint.startsWith("Tap to start") || p.hint.startsWith("Press and hold")
                assertEquals(
                    "$state/$model hint invites a start tap exactly when idle+ready",
                    state == DictState.IDLE && model != ModelCase.NOT_INSTALLED,
                    invitesStart,
                )
                if (state != DictState.IDLE) {
                    assertFalse(
                        "$state/$model must not pair a busy header with a start hint",
                        p.status.startsWith("Preparing") && invitesStart,
                    )
                }
            }
        }
    }

    @Test fun f02PairIsUnreachableDuringFirstLoad() {
        val p = present(DictState.PREPARING, ModelCase.FIRST_LOADING)
        assertEquals("Loading the speech model…", p.status)
        assertFalse(p.hint.contains("Tap to start"))
        assertEquals(RecorderDiscState.FIRST_LOAD, p.discState)
        assertTrue(p.firstLoad)
        assertTrue(p.showProcessing)
    }

    @Test fun preparingOrdinaryLoadNamesTheMicAndTheCancel() {
        val p = present(DictState.PREPARING, ModelCase.LOADING)
        assertEquals("Loading the speech model…", p.status)
        assertEquals(RecorderDiscState.PREPARING, p.discState)
        assertFalse(p.firstLoad)
        val micOnly = RecorderPresentation.forState(DictState.PREPARING)
        assertEquals("Preparing microphone…", micOnly.status)
        assertEquals("Preparing the microphone. Tap the disc to cancel.", micOnly.hint)
    }

    @Test fun busyStateHintsNeverDescribeStarting() {
        assertEquals(
            "Turning your words into text…",
            present(DictState.TRANSCRIBING, ModelCase.READY).hint,
        )
        assertEquals(
            "Throwing that take away. Your previous text is kept.",
            present(DictState.DISCARDING, ModelCase.READY).hint,
        )
    }

    @Test fun discStateCoversEveryDictState() {
        assertEquals(RecorderDiscState.IDLE, present(DictState.IDLE, ModelCase.READY).discState)
        assertEquals(RecorderDiscState.PREPARING, present(DictState.PREPARING, ModelCase.READY).discState)
        assertEquals(RecorderDiscState.RECORDING, present(DictState.RECORDING, ModelCase.READY).discState)
        assertEquals(
            RecorderDiscState.PAUSED,
            RecorderPresentation.forState(DictState.RECORDING, paused = true).discState,
        )
        assertEquals(RecorderDiscState.TRANSCRIBING, present(DictState.TRANSCRIBING, ModelCase.READY).discState)
        assertEquals(RecorderDiscState.DISCARDING, present(DictState.DISCARDING, ModelCase.READY).discState)
    }

    @Test fun discEnabledMirrorsTheBusyAndNoModelRules() {
        assertTrue(present(DictState.IDLE, ModelCase.READY).discEnabled)
        assertFalse(present(DictState.IDLE, ModelCase.NOT_INSTALLED).discEnabled)
        assertTrue(present(DictState.PREPARING, ModelCase.LOADING).discEnabled)
        assertTrue(present(DictState.RECORDING, ModelCase.READY).discEnabled)
        assertFalse(present(DictState.TRANSCRIBING, ModelCase.READY).discEnabled)
        assertFalse(present(DictState.DISCARDING, ModelCase.READY).discEnabled)
    }

    @Test fun idleAndRecordingHintsStillComeFromRecorderHint() {
        // Day-10 #1 wording is delegated, not forked: the presentation's
        // idle/recording hints equal RecorderHint's for the same inputs.
        for (hold in listOf(false, true)) {
            for (ready in listOf(false, true)) {
                assertEquals(
                    RecorderHint.forState(DictState.IDLE, ready, hold),
                    RecorderPresentation.forState(
                        DictState.IDLE, modelReady = ready, holdToTalk = hold,
                    ).hint,
                )
                assertEquals(
                    RecorderHint.forState(DictState.RECORDING, ready, hold),
                    RecorderPresentation.forState(
                        DictState.RECORDING, modelReady = ready, holdToTalk = hold,
                    ).hint,
                )
            }
        }
    }

    // ---- D2: first-load progress + elapsed hint ----

    @Test fun firstLoadCarriesDeterminateProgressOnlyWhilePreparing() {
        val p = present(DictState.PREPARING, ModelCase.FIRST_LOADING, progress = 42)
        assertEquals(42, p.loadProgressPercent)
        // Out-of-range loader reports collapse to indeterminate (null).
        assertNull(present(DictState.PREPARING, ModelCase.FIRST_LOADING, progress = -1).loadProgressPercent)
        assertNull(present(DictState.PREPARING, ModelCase.FIRST_LOADING, progress = 101).loadProgressPercent)
        // No other state carries load progress.
        assertNull(present(DictState.IDLE, ModelCase.FIRST_LOADING, progress = 42).loadProgressPercent)
        assertNull(present(DictState.RECORDING, ModelCase.FIRST_LOADING, progress = 42).loadProgressPercent)
    }

    @Test fun elapsedHintAppearsOnlyPastTenSecondsOfFirstLoad() {
        val early = present(DictState.PREPARING, ModelCase.FIRST_LOADING, elapsedMs = 9_999L)
        assertNull(early.loadElapsedHint)
        assertEquals("The speech model is loading. Tap the disc to cancel.", early.hint)

        val late = present(
            DictState.PREPARING, ModelCase.FIRST_LOADING,
            elapsedMs = RecorderPresentation.FIRST_LOAD_ELAPSED_HINT_MS,
        )
        assertEquals(RecorderPresentation.FIRST_LOAD_ELAPSED_HINT, late.loadElapsedHint)
        assertEquals(
            "First load takes a little longer — later takes are fast.",
            late.hint,
        )

        // A later (non-first) load never earns the elapsed line.
        val laterLoad = present(DictState.PREPARING, ModelCase.LOADING, elapsedMs = 120_000L)
        assertNull(laterLoad.loadElapsedHint)
        assertFalse(laterLoad.hint.contains("later takes are fast"))
    }
}
