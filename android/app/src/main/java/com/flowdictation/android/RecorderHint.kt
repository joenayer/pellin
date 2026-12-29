package com.flowdictation.android

/**
 * The hint line under the record disc: what a tap does next, given the
 * live state. Pure so the wording contract is unit-testable.
 *
 * F-01: this text used to be recomputed only on dictation-state
 * changes, so when first-run model setup finished (no state change)
 * the hint kept describing the setup-card jump while the header kept
 * saying no model was installed — and the disc tap, now enabled,
 * actually started recording. MainActivity now refreshes the idle
 * band from this policy whenever the model state is refreshed, so
 * the hint always matches what a tap will do.
 */
internal object RecorderHint {
    fun forState(state: DictState, modelReady: Boolean, holdToTalk: Boolean): String = when {
        state == DictState.RECORDING && holdToTalk ->
            "Release to finish. Recordings stop at 5 minutes."
        state == DictState.RECORDING ->
            "Tap the record button to finish. Recordings stop at 5 minutes."
        // B5: when the disc cannot record, the line under it says why —
        // the reason used to live only on the setup card, which can sit
        // below the fold.
        state == DictState.IDLE && !modelReady ->
            "The speech model isn't ready yet. Tap the disc to jump to its setup card."
        holdToTalk -> "Press and hold. Release to finish."
        else -> "Tap to start. Tap again to finish."
    }
}
