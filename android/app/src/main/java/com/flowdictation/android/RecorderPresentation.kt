package com.flowdictation.android

/** The disc's visual state, as the presentation names it (D1/D2). */
internal enum class RecorderDiscState {
    IDLE,
    /** Mic opening / model already warm: the short, ordinary prepare. */
    PREPARING,
    /** A first-ever model load is in progress (D2): progress + elapsed hint live here. */
    FIRST_LOAD,
    RECORDING,
    PAUSED,
    TRANSCRIBING,
    DISCARDING,
}

/**
 * Text and live-color contract for the native recorder band — and, since
 * Round 15 Stream D (D1), the ONE presentation every recorder surface
 * draws from: header ([status]), hint line ([hint]) and disc
 * ([discState] + [loadProgressPercent]) are computed together here, so
 * no pair of surfaces can disagree again.
 *
 * F-02 was exactly such a disagreement: during a first model load the
 * header read "Preparing microphone…" while the hint already read
 * "Tap to start. Tap again to finish." — the load path was multi-sourced
 * (the header from this class, the hint from [RecorderHint]'s idle
 * fallthrough). The presentation now carries the hint for EVERY state:
 * [RecorderHint] still owns the idle/recording wording (Day-10 #1), and
 * this object completes it for the preparing / transcribing /
 * discarding states and for the first-load case (D2). Display logic
 * here never rewrites any stored preference — it only describes.
 *
 * Rendering contract for the disc (D2): when [discState] is
 * [RecorderDiscState.FIRST_LOAD], the disc surface (Stream B's PREPARING
 * visual) draws a determinate arc from [loadProgressPercent] when it is
 * non-null and its indeterminate treatment otherwise; past
 * [FIRST_LOAD_ELAPSED_HINT_MS] of elapsed load, [hint] becomes
 * [FIRST_LOAD_ELAPSED_HINT] and [loadElapsedHint] carries the same line
 * for surfaces that render it separately.
 */
internal data class RecorderPresentation(
    val status: String,
    val live: Boolean,
    val showPauseAction: Boolean,
    val pauseAction: String,
    /** The hint line under the disc: what a tap does next, in this state. */
    val hint: String,
    /** The disc's visual state; surfaces map this to their drawable. */
    val discState: RecorderDiscState,
    /** Mirrors the disc's enabled state: busy states and no-model idle disable it. */
    val discEnabled: Boolean,
    /** The indeterminate processing bar shows in exactly these states. */
    val showProcessing: Boolean,
    /** True only while a first-ever model load is being prepared (D2). */
    val firstLoad: Boolean = false,
    /** Determinate first-load progress 0..100 when the loader reports one, else null. */
    val loadProgressPercent: Int? = null,
    /** The past-10 s first-load elapsed line, once it applies (D2). */
    val loadElapsedHint: String? = null,
) {
    companion object {
        /** Past this elapsed first-load time the hint names the wait (D2). */
        const val FIRST_LOAD_ELAPSED_HINT_MS: Long = 10_000L

        /** The elapsed line itself (D2's exact wording). */
        const val FIRST_LOAD_ELAPSED_HINT: String =
            "First load takes a little longer — later takes are fast."

        fun forState(
            state: DictState,
            paused: Boolean = false,
            modelReady: Boolean = true,
            hasTranscript: Boolean = false,
            holdToTalk: Boolean = false,
            /** The model itself is loading (not just the mic opening). */
            modelLoading: Boolean = false,
            /** This load is the first one this install has ever done. */
            firstLoad: Boolean = false,
            /** Loader-reported progress for the load, -1 when none. */
            loadProgressPercent: Int = -1,
            /** Elapsed time in the current preparing state. */
            loadElapsedMs: Long = 0L,
        ): RecorderPresentation {
            val loadingFirst = state == DictState.PREPARING && firstLoad
            val elapsedHint =
                if (loadingFirst && loadElapsedMs >= FIRST_LOAD_ELAPSED_HINT_MS) {
                    FIRST_LOAD_ELAPSED_HINT
                } else {
                    null
                }
            val status = when (state) {
                DictState.IDLE -> when {
                    hasTranscript -> "Review your text"
                    modelReady -> "Ready to record"
                    else -> "No speech model installed"
                }
                DictState.PREPARING ->
                    if (modelLoading) "Loading the speech model…" else "Preparing microphone…"
                DictState.RECORDING -> if (paused) "Paused" else "Listening"
                DictState.TRANSCRIBING -> "Transcribing…"
                DictState.DISCARDING -> "Discarding…"
            }
            val hint = when (state) {
                DictState.IDLE, DictState.RECORDING ->
                    RecorderHint.forState(state, modelReady, holdToTalk)
                DictState.PREPARING -> when {
                    elapsedHint != null -> elapsedHint
                    modelLoading ->
                        "The speech model is loading. Tap the disc to cancel."
                    else -> "Preparing the microphone. Tap the disc to cancel."
                }
                DictState.TRANSCRIBING -> "Turning your words into text…"
                DictState.DISCARDING -> "Throwing that take away. Your previous text is kept."
            }
            return RecorderPresentation(
                status = status,
                live = state == DictState.RECORDING && !paused,
                showPauseAction = state == DictState.RECORDING,
                pauseAction = if (paused) "Resume" else "Pause",
                hint = hint,
                discState = when (state) {
                    DictState.IDLE -> RecorderDiscState.IDLE
                    DictState.PREPARING ->
                        if (loadingFirst) RecorderDiscState.FIRST_LOAD else RecorderDiscState.PREPARING
                    DictState.RECORDING ->
                        if (paused) RecorderDiscState.PAUSED else RecorderDiscState.RECORDING
                    DictState.TRANSCRIBING -> RecorderDiscState.TRANSCRIBING
                    DictState.DISCARDING -> RecorderDiscState.DISCARDING
                },
                discEnabled = modelReady &&
                    state != DictState.TRANSCRIBING && state != DictState.DISCARDING,
                showProcessing = state == DictState.PREPARING || state == DictState.TRANSCRIBING,
                firstLoad = loadingFirst,
                loadProgressPercent =
                    if (state == DictState.PREPARING) {
                        loadProgressPercent.takeIf { it in 0..100 }
                    } else {
                        null
                    },
                loadElapsedHint = elapsedHint,
            )
        }
    }
}
