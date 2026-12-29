package com.flowdictation.android

import android.content.Context
import android.os.Looper

/** Outcome of one automatic insertion attempt; unverifiable failures fall back to the clipboard (I-082). */
data class DeliveryResult(
    val result: AutoInputResult,
    val inserted: Boolean,
    val copied: Boolean,
    val message: String,
    /**
     * C7 (Round 15): why a take was not inserted, in the plain-words
     * taxonomy [CopiedReasonWords] renders for the chip (C6) and the
     * History entry. Null for an inserted take. Best-effort at this
     * seam — the service's per-take diagnostics (C8/C13) carry the
     * precise reason where the route itself draws the distinction
     * (route NONE vs paste refused vs prepare failure all surface
     * here as UNSUPPORTED).
     */
    val reason: CopiedReason? = null,
)

/**
 * C7 (Round 15): the reason a take did not land in the field, carried
 * end to end — from the delivery outcome to the bubble chip (C6) and
 * the History entry — instead of every surface collapsing every
 * failure into one message.
 */
enum class CopiedReason {
    /** The route decision found no route: the focused field failed the eligibility floor at insert time. */
    ROUTE_NONE,
    /** The paste route was chosen and the editor refused the paste action. */
    PASTE_REFUSED,
    /** The target changed between capture/prepare and insert. */
    TARGET_CHANGED,
    /** No field was focused / no target existed at delivery. */
    NO_TARGET,
    /** Delivery preparation failed before any insert was attempted. */
    PREPARE_FAILURE,
    /** The accessibility bridge was not connected. */
    NOT_CONNECTED,
    /** A refusal this seam cannot classify further. */
    UNSUPPORTED,
    /** The words were sent but landing could not be confirmed (hands-off branch). */
    UNCONFIRMED,
}

/** The plain words each [CopiedReason] is shown in, shared by the chip and History (C7). */
object CopiedReasonWords {
    fun text(reason: CopiedReason): String = when (reason) {
        CopiedReason.ROUTE_NONE -> "the field would not take the words"
        CopiedReason.PASTE_REFUSED -> "the field refused paste"
        CopiedReason.TARGET_CHANGED -> "the field changed"
        CopiedReason.NO_TARGET -> "no field was focused"
        CopiedReason.PREPARE_FAILURE -> "the field was not ready"
        CopiedReason.NOT_CONNECTED -> "automatic typing is unavailable"
        CopiedReason.UNSUPPORTED -> "the field would not take the words"
        CopiedReason.UNCONFIRMED -> "landing could not be confirmed"
    }
}

/**
 * C7: the reason a delivery outcome carries, from what each seam
 * knows. A service-reported reason (from the per-take diagnostics,
 * where route NONE and paste-refused are distinguishable) wins; then
 * a prepare failure's own kind; then the insert result's kind.
 */
object CopiedReasonPolicy {
    fun reasonFor(
        prepareFailure: AutoInputResult?,
        result: AutoInputResult,
        serviceReason: CopiedReason? = null,
    ): CopiedReason? {
        if (result == AutoInputResult.INSERTED ||
            result == AutoInputResult.INSERTED_CURSOR_UNCONFIRMED ||
            result == AutoInputResult.EMPTY_TRANSCRIPT
        ) return null
        if (result == AutoInputResult.INSERTION_UNCONFIRMED ||
            result == AutoInputResult.PASTE_UNCONFIRMED
        ) return CopiedReason.UNCONFIRMED
        serviceReason?.let { return it }
        val source = prepareFailure ?: result
        return when (source) {
            AutoInputResult.TARGET_CHANGED -> CopiedReason.TARGET_CHANGED
            AutoInputResult.NO_TARGET -> CopiedReason.NO_TARGET
            AutoInputResult.NOT_CONNECTED -> CopiedReason.NOT_CONNECTED
            AutoInputResult.UNSUPPORTED ->
                if (prepareFailure != null) CopiedReason.PREPARE_FAILURE
                else CopiedReason.UNSUPPORTED
            else -> CopiedReason.UNSUPPORTED
        }
    }
}

/** Format and deliver to the currently active input without changing focus or submitting. */
object AutoInputDelivery {
    fun deliver(context: Context, targetId: Long, text: String): DeliveryResult {
        checkMain()
        // C8: a fresh per-take diagnostics slate before preparation,
        // so no earlier take's record can be read as this take's.
        DeliveryDiagnosticsStore.clear()
        // SEED-9: the manual-only clipboard choice is read here, at the
        // delivery seam, so every entry point honours the same stored
        // value; the policy below stays pure and testable.
        return deliverPrepared(context, AutoInputBridge.prepareDelivery(targetId), text,
            manualOnlyClipboard = Prefs(context).manualOnlyClipboard)
    }

    /** Capture, destination formatting and the guarded write run in one main-thread turn. */
    internal fun deliverFormatted(
        context: Context,
        recordingTargetId: Long,
        raw: String,
        vocabulary: List<VocabularyEntry>,
        settings: PipelineSettings,
        snippets: List<SnippetEntry> = emptyList(),
    ): Pair<String, DeliveryResult> {
        checkMain()
        // C8: fresh per-take diagnostics slate (see [deliver]).
        DeliveryDiagnosticsStore.clear()
        val target = AutoInputBridge.prepareDelivery(recordingTargetId)
        val destination = target.targetId?.let { AutoInputBridge.destination(context, it) }
        // SEED-8: FormattingPipeline.run already applies the
        // review-before-insert policy when a destination was resolved;
        // applying it here as well covers the automatic take whose
        // destination could not be resolved (destination == null), which
        // is still automatic typing. The policy is idempotent, so a take
        // the pipeline already held back is returned unchanged.
        val formatted = ReviewBeforeInsertPolicy.apply(
            FormattingPipeline.run(raw, vocabulary, settings, destination, snippets),
            settings.reviewBeforeInsert)
        if (!formatted.insert) {
            target.targetId?.let { AutoInputBridge.clearTarget(it) }
            // I-082 names "field changed" as a fallback case: when the
            // pipeline refused because the target moved, the transcript is
            // copied like any other unverifiable delivery. The other
            // review-only refusals keep today's hands-off behaviour — a
            // blocked (protected) field never causes a copy, and a one-line
            // field's words stay on the review surface only.
            // SEED-9: with the manual-only clipboard option on, this
            // automatic copy does not happen either — the words wait in
            // Pellin until the person taps Copy.
            if (!settings.manualOnlyClipboard &&
                destination?.targetUnchanged == false && formatted.text.isNotEmpty()) {
                val copied = try { TextOutput.copy(context, formatted.text) } catch (_: Exception) { false }
                if (copied) {
                    return formatted.text to DeliveryResult(AutoInputResult.UNSUPPORTED,
                        inserted = false, copied = true, message = AutoInputDeliveryPolicy.COPIED_MESSAGE)
                }
            }
            return formatted.text to DeliveryResult(AutoInputResult.UNSUPPORTED,
                inserted = false, copied = false, message = formatted.message)
        }
        return formatted.text to deliverPrepared(context, target, formatted.text,
            manualOnlyClipboard = settings.manualOnlyClipboard)
    }

    private fun deliverPrepared(
        context: Context,
        target: DeliveryTarget,
        text: String,
        manualOnlyClipboard: Boolean,
    ): DeliveryResult {
        // C7/C8: the per-take diagnostics for THIS take were written
        // by prepareDelivery (on failure) or by insertTranscript during
        // the insert below; the slate was cleared before preparation
        // by the entry points above, so whatever the store holds after
        // the insert lambda runs is this take's record.
        var serviceReason: CopiedReason? = null
        return AutoInputDeliveryPolicy.deliver(text,
            insert = {
                val result = target.failure
                    ?: AutoInputBridge.insertTranscript(requireNotNull(target.targetId), text)
                serviceReason = DeliveryDiagnosticsStore.last?.copyReason
                result
            },
            copy = { value -> TextOutput.copy(context, value) },
            manualOnlyClipboard = manualOnlyClipboard,
            prepareFailure = target.failure,
            serviceReason = { serviceReason })
    }

    /**
     * Clipboard-paste delivery with clipboard preservation (Batch D, I-083):
     * the transcript is written as a paste clip (snapshotting the user's
     * prior clipboard), and only a verified paste arms the restore of that
     * prior clip ~0.5 s later. An unverified paste falls back to the I-082
     * failure copy, which owns the clipboard — no restore is armed.
     */
    internal fun deliverViaPaste(context: Context, target: DeliveryTarget, text: String): DeliveryResult {
        checkMain()
        var clip: TextOutput.PasteDeliveryClip? = null
        return AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = {
                val written = TextOutput.PasteDeliveryClip.write(context, text)
                if (written == null) AutoInputResult.UNSUPPORTED
                else {
                    clip = written
                    target.failure ?: AutoInputBridge.insertTranscript(requireNotNull(target.targetId), text)
                }
            },
            copy = { value -> TextOutput.copy(context, value) },
            scheduleRestore = { clip?.scheduleRestore() },
            // SEED-9: the paste write itself is the insertion attempt,
            // not the fallback; only the failure copy below is gated.
            manualOnlyClipboard = Prefs(context).manualOnlyClipboard)
    }

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Automatic insertion must be requested on the main thread"
        }
    }
}

/** Injectable orchestration core for policy tests; it never retries insertion. */
internal object AutoInputDeliveryPolicy {
    /** Shown when a failed delivery leaves the transcript on the clipboard (I-082). COPY-6. */
    const val COPIED_MESSAGE = "Could not insert. Your words are copied. Paste within a minute. The copy then clears."

    fun deliver(
        text: String,
        insert: () -> AutoInputResult,
        copy: (String) -> Boolean,
        // SEED-9: true when the person chose manual-only clipboard
        // fallback — a failed insert then never writes the clipboard.
        // Default false keeps the I-082 fallback exactly as it was.
        manualOnlyClipboard: Boolean = false,
        // C7: the prepare failure this delivery already carries, and
        // the service's own reason from the per-take diagnostics —
        // both feed [CopiedReasonPolicy]. Defaults keep every existing
        // caller and test on the result-only mapping.
        prepareFailure: AutoInputResult? = null,
        serviceReason: () -> CopiedReason? = { null },
    ): DeliveryResult {
        val result = try { insert() } catch (_: Exception) { AutoInputResult.UNSUPPORTED }
        return outcome(text, result, copy, manualOnlyClipboard, prepareFailure, serviceReason())
    }

    /**
     * Paste-delivery outcome (I-083): a verified paste (the field confirms
     * the insertion) arms exactly one clipboard restore via [scheduleRestore];
     * anything else is judged exactly like a direct insertion in [deliver],
     * and the restore never arms — on the failure path the I-082 copy owns
     * the clipboard. ([copy] is only consulted on that failure path.)
     */
    fun deliverViaPaste(
        text: String,
        paste: () -> AutoInputResult,
        copy: (String) -> Boolean = { false },
        scheduleRestore: () -> Unit,
        // SEED-9: same manual-only gate as [deliver] — it governs the
        // failure copy only. The paste clip write is the insertion
        // attempt itself and is not gated here.
        manualOnlyClipboard: Boolean = false,
    ): DeliveryResult {
        val result = try { paste() } catch (_: Exception) { AutoInputResult.UNSUPPORTED }
        val inserted = result == AutoInputResult.INSERTED ||
            result == AutoInputResult.INSERTED_CURSOR_UNCONFIRMED
        if (inserted) {
            try { scheduleRestore() } catch (_: Exception) { }
            return DeliveryResult(result, inserted = true, copied = false, message = result.message)
        }
        return outcome(text, result, copy, manualOnlyClipboard)
    }

    private fun outcome(
        text: String,
        result: AutoInputResult,
        copy: (String) -> Boolean,
        manualOnlyClipboard: Boolean = false,
        prepareFailure: AutoInputResult? = null,
        serviceReason: CopiedReason? = null,
    ): DeliveryResult {
        val inserted = result == AutoInputResult.INSERTED ||
            result == AutoInputResult.INSERTED_CURSOR_UNCONFIRMED
        if (inserted) return DeliveryResult(result, inserted = true, copied = false, message = result.message)

        // C7: every non-inserted outcome carries its reason in plain
        // words for the chip (C6) and History.
        val reason = CopiedReasonPolicy.reasonFor(prepareFailure, result, serviceReason)

        // Delivery-failure fallback (I-082): when insertion cannot be
        // verified — the field changed, the target is gone or unsupported,
        // or the bridge is disconnected — the formatted transcript goes to
        // the clipboard so the user always walks away with their words one
        // paste away, and the take is kept in history flagged not-inserted
        // (the flag is applied by the caller from [DeliveryResult.inserted]).
        // INSERTION_UNCONFIRMED is the one carve-out: the target accepted
        // the text and may hold it, so copying could duplicate it into a
        // later paste; it keeps the hands-off review behaviour.
        // PASTE_UNCONFIRMED (C5, Round 15) is the same carve-out on the
        // paste route: the words are already physically on the clipboard
        // as the paste clip, so a second copy would only re-mint it.
        // EMPTY_TRANSCRIPT never copies either: there is nothing to rescue.
        // SEED-9: manual-only clipboard fallback is a third carve-out —
        // with it on, [copy] is never consulted on this path at all; the
        // words wait in Pellin and the message below falls through to
        // the result's own wording, which already says the text is
        // available in Pellin. A copy the person later taps for on the
        // review card goes through TextOutput.copy directly, with the
        // same sensitive marking and 60-second clear as any copy today.
        val copied = if (!manualOnlyClipboard &&
            result != AutoInputResult.INSERTION_UNCONFIRMED &&
            result != AutoInputResult.PASTE_UNCONFIRMED &&
            result != AutoInputResult.EMPTY_TRANSCRIPT && text.isNotEmpty()) {
            try { copy(text) } catch (_: Exception) { false }
        } else false
        val message = when {
            result == AutoInputResult.INSERTION_UNCONFIRMED -> result.message
            result == AutoInputResult.PASTE_UNCONFIRMED -> result.message
            copied -> COPIED_MESSAGE
            text.isEmpty() -> "There was no text to copy."
            else -> result.message
        }
        return DeliveryResult(result, inserted = false, copied = copied, message = message, reason = reason)
    }
}
