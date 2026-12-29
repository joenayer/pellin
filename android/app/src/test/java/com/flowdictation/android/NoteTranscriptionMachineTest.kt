package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteTranscriptionMachineTest {
    private val machine = NoteTranscriptionMachine
    private fun note(state: NoteTranscriptionState, attempts: Int = 0, error: String? = null) =
        VoiceNote(id = 1, createdMs = 100, durationMs = 60_000, audioFileName = "note-1.wav",
            state = state, attempts = attempts, error = error)

    @Test fun happyPathRecordingToReady() {
        val s = machine
        assertEquals(NoteTranscriptionState.PENDING,
            s.transition(NoteTranscriptionState.RECORDING, NoteTranscriptionMachine.Event.FinishRecording))
        assertEquals(NoteTranscriptionState.TRANSCRIBING,
            s.transition(NoteTranscriptionState.PENDING, NoteTranscriptionMachine.Event.Start))
        assertEquals(NoteTranscriptionState.READY,
            s.transition(NoteTranscriptionState.TRANSCRIBING, NoteTranscriptionMachine.Event.Succeed))
    }

    @Test fun recoveryMovesInterruptedStatesBackToPending() {
        assertEquals(NoteTranscriptionState.PENDING,
            machine.transition(NoteTranscriptionState.RECORDING, NoteTranscriptionMachine.Event.Recover))
        assertEquals(NoteTranscriptionState.PENDING,
            machine.transition(NoteTranscriptionState.TRANSCRIBING, NoteTranscriptionMachine.Event.Recover))
    }

    @Test fun retryIsOfferedFromFailedTranscribingAndReadyOnly() {
        assertEquals(NoteTranscriptionState.PENDING,
            machine.transition(NoteTranscriptionState.FAILED, NoteTranscriptionMachine.Event.Retry))
        assertEquals(NoteTranscriptionState.PENDING,
            machine.transition(NoteTranscriptionState.TRANSCRIBING, NoteTranscriptionMachine.Event.Retry))
        assertEquals(NoteTranscriptionState.PENDING,
            machine.transition(NoteTranscriptionState.READY, NoteTranscriptionMachine.Event.Retry))
        assertFalse(machine.canRetry(NoteTranscriptionState.RECORDING))
        assertFalse(machine.canRetry(NoteTranscriptionState.PENDING))
        assertTrue(machine.canRetry(NoteTranscriptionState.FAILED))
    }

    @Test fun illegalMovesAreRefused() {
        assertNull(machine.transition(NoteTranscriptionState.READY, NoteTranscriptionMachine.Event.Start))
        assertNull(machine.transition(NoteTranscriptionState.READY, NoteTranscriptionMachine.Event.Succeed))
        assertNull(machine.transition(NoteTranscriptionState.PENDING, NoteTranscriptionMachine.Event.Succeed))
        assertNull(machine.transition(NoteTranscriptionState.PENDING, NoteTranscriptionMachine.Event.Fail))
        assertNull(machine.transition(NoteTranscriptionState.FAILED, NoteTranscriptionMachine.Event.Start))
        assertNull(machine.transition(NoteTranscriptionState.RECORDING, NoteTranscriptionMachine.Event.Start))
        assertNull(machine.apply(note(NoteTranscriptionState.READY), NoteTranscriptionMachine.Event.Fail))
    }

    @Test fun applyCountsAttemptsAndManagesTheError() {
        val started = machine.apply(note(NoteTranscriptionState.PENDING, attempts = 2, error = "old"),
            NoteTranscriptionMachine.Event.Start)!!
        assertEquals(NoteTranscriptionState.TRANSCRIBING, started.state)
        assertEquals(3, started.attempts)
        assertNull(started.error)

        val failed = machine.apply(started, NoteTranscriptionMachine.Event.Fail, "model missing")!!
        assertEquals(NoteTranscriptionState.FAILED, failed.state)
        assertEquals("model missing", failed.error)
        assertEquals(3, failed.attempts)

        val failedNoMessage = machine.apply(started, NoteTranscriptionMachine.Event.Fail)!!
        assertEquals("Transcription failed.", failedNoMessage.error)

        val succeeded = machine.apply(started.copy(error = "stale"), NoteTranscriptionMachine.Event.Succeed)!!
        assertEquals(NoteTranscriptionState.READY, succeeded.state)
        assertNull(succeeded.error)
    }

    @Test fun settledMeansReadyOrFailed() {
        assertTrue(machine.isSettled(NoteTranscriptionState.READY))
        assertTrue(machine.isSettled(NoteTranscriptionState.FAILED))
        assertFalse(machine.isSettled(NoteTranscriptionState.RECORDING))
        assertFalse(machine.isSettled(NoteTranscriptionState.PENDING))
        assertFalse(machine.isSettled(NoteTranscriptionState.TRANSCRIBING))
    }
}
