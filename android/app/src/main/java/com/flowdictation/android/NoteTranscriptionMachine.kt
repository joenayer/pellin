package com.flowdictation.android

/**
 * Pure state machine for a voice note's transcription lifecycle. The store
 * persists states; every change goes through [transition] so an impossible
 * move (e.g. READY back to RECORDING) is refused instead of corrupting the
 * index. Kept free of Android types so the rules are unit-testable.
 *
 *   RECORDING   --FinishRecording--> PENDING
 *   RECORDING   --Recover---------> PENDING   (process died while recording)
 *   PENDING     --Start-----------> TRANSCRIBING
 *   TRANSCRIBING--Succeed---------> READY
 *   TRANSCRIBING--Fail------------> FAILED
 *   TRANSCRIBING--Recover---------> PENDING   (worker gone; safe to rerun)
 *   FAILED      --Retry-----------> PENDING   (manual, from the library)
 *   TRANSCRIBING--Retry-----------> PENDING   (manual restart of a stuck job)
 *   READY       --Retry-----------> PENDING   (transcribe again, e.g. new model)
 *
 * There is deliberately no automatic-retry transition: the failures this job
 * can hit (no model installed, unreadable audio) are deterministic, so the
 * WorkManager worker reports failure and the person retries from the library
 * once the cause is fixed. [attempts] still counts every Start so support
 * can see how often transcription was tried.
 */
object NoteTranscriptionMachine {

    enum class Event { FinishRecording, Recover, Start, Succeed, Fail, Retry }

    private val transitions: Map<NoteTranscriptionState, Map<Event, NoteTranscriptionState>> = mapOf(
        NoteTranscriptionState.RECORDING to mapOf(
            Event.FinishRecording to NoteTranscriptionState.PENDING,
            Event.Recover to NoteTranscriptionState.PENDING,
        ),
        NoteTranscriptionState.PENDING to mapOf(
            Event.Start to NoteTranscriptionState.TRANSCRIBING,
        ),
        NoteTranscriptionState.TRANSCRIBING to mapOf(
            Event.Succeed to NoteTranscriptionState.READY,
            Event.Fail to NoteTranscriptionState.FAILED,
            Event.Recover to NoteTranscriptionState.PENDING,
            Event.Retry to NoteTranscriptionState.PENDING,
        ),
        NoteTranscriptionState.FAILED to mapOf(
            Event.Retry to NoteTranscriptionState.PENDING,
        ),
        NoteTranscriptionState.READY to mapOf(
            Event.Retry to NoteTranscriptionState.PENDING,
        ),
    )

    /** The state after [event], or null when the move is not allowed. */
    fun transition(state: NoteTranscriptionState, event: Event): NoteTranscriptionState? =
        transitions[state]?.get(event)

    fun canTransition(state: NoteTranscriptionState, event: Event): Boolean =
        transition(state, event) != null

    /**
     * Applies [event] to [note], returning the updated note or null when the
     * move is illegal. Side data follows the move: Start counts an attempt
     * and clears the old error, Fail records the new error, Succeed clears it.
     */
    fun apply(note: VoiceNote, event: Event, error: String? = null): VoiceNote? {
        val next = transition(note.state, event) ?: return null
        return note.copy(
            state = next,
            attempts = if (event == Event.Start) note.attempts + 1 else note.attempts,
            error = when (event) {
                Event.Fail -> error ?: "Transcription failed."
                Event.Start, Event.Succeed -> null
                else -> note.error
            },
        )
    }

    /** True for states the library offers a "transcribe (again)" action on. */
    fun canRetry(state: NoteTranscriptionState): Boolean = canTransition(state, Event.Retry)

    /** States with no background work outstanding and nothing to recover. */
    fun isSettled(state: NoteTranscriptionState): Boolean =
        state == NoteTranscriptionState.READY || state == NoteTranscriptionState.FAILED
}
