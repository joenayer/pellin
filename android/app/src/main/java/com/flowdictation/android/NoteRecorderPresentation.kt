package com.flowdictation.android

/**
 * What the note recorder screen shows in each phase of its life.
 *
 * The capture itself has exactly four phases on this screen:
 * [Phase.PERMISSION] (no start requested yet — the microphone
 * permission prompt is up, or about to be), [Phase.STARTING] (a start
 * was requested and the foreground service has not reached
 * [NoteRecordingSession.began] yet — GAP-6's in-flight window),
 * [Phase.RECORDING] (capture is live), and [Phase.STOPPING] (Stop was
 * tapped; the service is finalizing the note on its background thread,
 * BUG-8). An error is not a phase here: it ends the session, and
 * [RecorderFinishPolicy] finishes the screen, which reports the error
 * (every session error already names the problem and the recovery).
 *
 * There is deliberately no paused phase: note recording has no pause —
 * the service exposes start and stop only — so the screen offers no
 * pause control rather than a dead one. The one primary action is
 * Stop and save; leaving is secondary and never stops the recording.
 *
 * Pure, so the per-phase contract is JVM-tested without a device
 * (NoteRecorderPresentationTest); [NoteRecorderActivity] owns the
 * phase and asks here, the same split as [RecorderFinishPolicy].
 * The level meter's motion is not described here at all: it is driven
 * frame by frame from the measured microphone level
 * ([NoteRecordingSession.level]) and by nothing else.
 *
 * Round 15 (H1) — parity with the dictation side's standards:
 *  - State names: every phase carries a [stateName] from the same
 *    vocabulary as dictation's DictState presentation (Preparing ·
 *    Recording · Finishing), so the two recorders never name the same
 *    moment two ways.
 *  - Copy: the preparing phase uses dictation's exact preparing copy
 *    ("Preparing microphone…", [RecorderPresentation] for
 *    DictState.PREPARING). The recording phase keeps "Recording" —
 *    dictation's "Listening" describes an ear waiting for a command;
 *    a note recorder is capturing, and the name-agreement rule says
 *    the word must match the act. The finishing phase keeps
 *    "Saving note…": a note is saved first and transcribed later, so
 *    dictation's "Transcribing…" would be a false claim here.
 *  - Feedback: earcon/haptic ELIGIBILITY follows the dictation
 *    feedback standard (Stream E's DictationFeedbackPolicy): a begin
 *    tone is eligible only on the transition INTO recording (capture
 *    actually live — never on the tap, never while preparing, and a
 *    failed start earns nothing), and a delivered tone only on a
 *    verified save. Eligibility is data on this presentation plus
 *    [NoteFeedbackPolicy]; the player itself is Stream E's
 *    EarconPlayer, wired by integration (see WIRING.md).
 */
internal data class NoteRecorderPresentation(
    val status: String,
    val hint: String,
    val stopEnabled: Boolean,
    val showLevel: Boolean,
    val showSaving: Boolean,
    val showLiveDot: Boolean,
    /** The phase's name in the shared recorder vocabulary (H1). */
    val stateName: String,
    /**
     * True only in the recording phase: entering it is the one moment
     * a begin tone/haptic may fire (capture is live). Every other
     * phase — including preparing — is ineligible, so a start that
     * fails before capture never sounds like a start that worked.
     */
    val beginFeedbackEligible: Boolean,
) {
    enum class Phase { PERMISSION, STARTING, RECORDING, STOPPING }

    companion object {
        fun forPhase(phase: Phase): NoteRecorderPresentation = when (phase) {
            Phase.PERMISSION -> NoteRecorderPresentation(
                status = "Starting\u2026",
                hint = "Allow the microphone to start recording.",
                stopEnabled = false, showLevel = false, showSaving = false, showLiveDot = false,
                stateName = "Preparing", beginFeedbackEligible = false,
            )
            Phase.STARTING -> NoteRecorderPresentation(
                // Dictation's preparing copy verbatim (RecorderPresentation,
                // DictState.PREPARING): one preparing moment, one wording.
                status = "Preparing microphone\u2026",
                hint = "Getting the microphone ready.",
                stopEnabled = false, showLevel = false, showSaving = false, showLiveDot = false,
                stateName = "Preparing", beginFeedbackEligible = false,
            )
            Phase.RECORDING -> NoteRecorderPresentation(
                status = "Recording",
                hint = "Tap Stop and save when you are done. You can leave this screen and the note keeps recording.",
                stopEnabled = true, showLevel = true, showSaving = false, showLiveDot = true,
                stateName = "Recording", beginFeedbackEligible = true,
            )
            Phase.STOPPING -> NoteRecorderPresentation(
                status = "Saving note\u2026",
                hint = "The note is transcribed in the background once it is saved.",
                stopEnabled = false, showLevel = false, showSaving = true, showLiveDot = false,
                stateName = "Finishing", beginFeedbackEligible = false,
            )
        }

        /** The phase the screen is in, from the facts only it can see. */
        fun phase(
            isRecording: Boolean,
            startRequested: Boolean,
            stopping: Boolean,
        ): Phase = when {
            stopping -> Phase.STOPPING
            isRecording -> Phase.RECORDING
            startRequested -> Phase.STARTING
            else -> Phase.PERMISSION
        }
    }
}

/**
 * H1: the note recorder's feedback eligibility, mirroring the
 * dictation standard (Stream E's DictationFeedbackPolicy) moment for
 * moment. This object decides ELIGIBILITY only — which tone a moment
 * earns, as data. Playing it is EarconPlayer's job (Stream E);
 * integration wires the session transitions
 * ([NoteRecordingSession.began] / the service's verified save) to
 * these decisions through the same gate dictation uses, so the two
 * recorders can never drift apart in what earns a sound.
 */
internal object NoteFeedbackPolicy {

    /** The tones a note moment can earn, named after dictation's. */
    enum class Tone { BEGIN, SAVED }

    /**
     * The begin tone fires on exactly one transition — INTO recording
     * from any other phase (capture actually live). Not on the tap
     * (PERMISSION), not while preparing (STARTING), and a failed start
     * (STARTING back to PERMISSION/an error) earns nothing.
     */
    fun isBeginMoment(
        previous: NoteRecorderPresentation.Phase?,
        new: NoteRecorderPresentation.Phase,
    ): Boolean =
        new == NoteRecorderPresentation.Phase.RECORDING &&
            previous != NoteRecorderPresentation.Phase.RECORDING

    /** The tone a phase transition earns: BEGIN on the begin moment, else none. */
    fun toneForTransition(
        previous: NoteRecorderPresentation.Phase?,
        new: NoteRecorderPresentation.Phase,
    ): Tone? = if (isBeginMoment(previous, new)) Tone.BEGIN else null

    /**
     * The saved tone — dictation's delivered tone — is eligible only
     * when the finish is verified: the service finalized the note in
     * the store (saved) AND no error rode along. An errored finish is
     * silence, exactly as a failed or discarded dictation take is.
     */
    fun savedToneEligible(saved: Boolean, error: String?): Boolean =
        saved && error == null

    /** The tone a finish earns: SAVED only on a verified save. */
    fun toneForFinish(saved: Boolean, error: String?): Tone? =
        if (savedToneEligible(saved, error)) Tone.SAVED else null
}
