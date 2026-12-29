package com.flowdictation.android

/** Only the current input field is inspected; snapshots are never persisted or logged. */
internal data class InputSnapshot(
    val packageName: String,
    val windowId: Int,
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val emptyEditable: Boolean = false,
)

internal data class InputReplacement(val text: String, val cursor: Int) {
    /** Range of [text] that the dictation added (including joining spaces), for Undo. */
    var insertStart: Int = cursor
    var insertEnd: Int = cursor
}

internal object AutoInputPolicy {
    // TextView exposes its hint as node.text when the actual field is empty.
    fun fieldText(exposedText: String?, showingHint: Boolean): String =
        if (showingHint) "" else exposedText.orEmpty()

    fun supportsTextActions(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        canSetText: Boolean,
        canSetSelection: Boolean,
        emptyEditable: Boolean = false,
    ): Boolean {
        val selection = selectionBounds(text, selectionStart, selectionEnd, emptyEditable) ?: return false
        return canSetText && (canSetSelection ||
            // Editable widgets may advertise SET_SELECTION only once text is nonempty.
            // Empty content has only one legal insertion position.
            (emptyEditable && text.isEmpty() && selection.first == 0 && selection.second == 0))
    }

    /**
     * Eligibility-only relaxation of [supportsTextActions]: may the bubble be
     * OFFERED over this field? Custom editors (WhatsApp's message composer is
     * one) can leave a genuinely empty field looking incapable until the first
     * keystroke: the SET_TEXT action may not be advertised yet, and the hint
     * may be exposed as the field's text without the hint flag, which leaves
     * the reported selection pointing inside the hint or unset at -1/-1, so
     * [selectionBounds] rightfully rejects it. An empty field has exactly one
     * insertion position, 0, so neither fact says anything about the field's
     * real capability. This variant therefore accepts an effectively editable
     * field whose content is empty \u2014 or is exactly the hint, i.e. still
     * empty \u2014 without the advertised actions or valid selection bounds.
     *
     * The same editor behaviour has a second form, seen on a real phone with
     * content already present (a saved draft, or a hint rendered as text with
     * no hint metadata to match it against): the editor has not published ANY
     * selection metadata yet \u2014 the raw selection is still -1/-1 \u2014 and
     * only starts publishing it after the first keystroke, which is why such
     * a field became eligible only once typing started. An unpublished
     * selection on an effectively editable field says nothing about the
     * field's capability either, so this variant also accepts that case
     * regardless of the exposed text. Anything else with real content \u2014
     * in particular a field whose selection IS published \u2014 keeps the full
     * strict requirements.
     *
     * Eligibility decides whether the bubble appears. Since 2.3.21
     * (P0-WHATSAPP-ROUTE) it is also the start/delivery floor: capture
     * and delivery preparation gate on this grade, because the strict
     * proof cannot exist yet on an editor that publishes its metadata
     * only after the first keystroke \u2014 requiring it up front is
     * what kept dictation from starting at all. The strict
     * [supportsTextActions] still runs at insert time, where
     * DeliveryRoutePolicy chooses the strict SET_TEXT route when it
     * passes and the verified paste-at-cursor route when only this
     * grade does, failing safe to the existing fallback when neither
     * route verifies \u2014 so an offer a field cannot fulfil still
     * never inserts blind.
     */
    fun supportsTextActionsForEligibility(
        text: String,
        hintText: String?,
        selectionStart: Int,
        selectionEnd: Int,
        canSetText: Boolean,
        canSetSelection: Boolean,
        emptyEditable: Boolean = false,
        rawSelectionStart: Int = selectionStart,
        rawSelectionEnd: Int = selectionEnd,
    ): Boolean {
        if (supportsTextActions(text, selectionStart, selectionEnd, canSetText, canSetSelection, emptyEditable)) {
            return true
        }
        if (!emptyEditable) return false
        // Still empty: no content at all, or only the hint showing as the text.
        if (text.isEmpty() || (hintText != null && text == hintText)) return true
        // Editor has not published selection metadata yet (see KDoc): the
        // raw selection is unset at -1/-1 whatever the exposed text holds.
        return rawSelectionStart == -1 && rawSelectionEnd == -1
    }

    /**
     * The selection a snapshot records for a field, normalised only
     * where the raw metadata says nothing about capability
     * (P0-WHATSAPP-ROUTE, 2.3.21):
     *
     * - Empty text has exactly one insertion position: (0, 0), whatever
     *   the widget reports (its selection can point inside the hint it
     *   exposes as text, or sit unset at -1/-1).
     * - A fully unpublished selection (-1/-1) on a field WITH content —
     *   the editor that starts publishing selection/SET_TEXT metadata
     *   only after the first keystroke (WhatsApp's composer with a
     *   saved draft) — is recorded as the end of the text, where a
     *   composer's cursor rests on its draft. If the editor later
     *   publishes a different position, snapshot comparisons see a
     *   changed selection and invalidate the captured target exactly
     *   as they do for a real cursor move, so a wrong guess here can
     *   only ever cost the take its target, never misplace its words:
     *   delivery re-reads the field and decides its route then.
     * - Anything else — a published selection, or a half-published one
     *   (only one bound at -1) — is recorded raw, untouched.
     */
    fun effectiveSelection(text: String, rawStart: Int, rawEnd: Int): Pair<Int, Int> = when {
        text.isEmpty() -> 0 to 0
        rawStart == -1 && rawEnd == -1 -> text.length to text.length
        else -> rawStart to rawEnd
    }

    fun replacement(original: InputSnapshot, current: InputSnapshot, transcript: String): InputReplacement? {
        if (original != current || transcript.isBlank()) return null
        val (start, end) = selectionBounds(original.text, original.selectionStart,
            original.selectionEnd, original.emptyEditable) ?: return null
        val before = original.text.substring(0, start)
        val after = original.text.substring(end)
        // Dictation returns trimmed phrases. Join separate phrases at a collapsed
        // cursor while leaving selected-range replacements exactly as dictated.
        val insertion = if (start == end) {
            (if (needsSeparator(before, transcript)) " " else "") + transcript +
                (if (needsSeparator(transcript, after)) " " else "")
        } else transcript
        return InputReplacement(before + insertion + after, start + insertion.length).apply {
            insertStart = start
            insertEnd = start + insertion.length
        }
    }

    fun safeInputType(inputType: Int): Boolean {
        val klass = inputType and 0x0f
        val variation = inputType and 0x0ff0
        return !(klass == 1 && variation in setOf(0x80, 0x90, 0xe0)) &&
            !(klass == 2 && variation == 0x10)
    }

    private fun splitsSurrogate(text: String, offset: Int): Boolean =
        offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun selectionBounds(text: String, rawStart: Int, rawEnd: Int, emptyEditable: Boolean): Pair<Int, Int>? {
        // Editable widgets can omit selection metadata while their actual text is empty.
        // Its unique insertion position is 0; retain raw -1/-1 in the snapshot so
        // subsequent metadata changes still invalidate the captured target.
        if (emptyEditable && text.isEmpty() && rawStart == -1 && rawEnd == -1) return 0 to 0
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        if (start < 0 || end > text.length) return null
        // Android selections count UTF-16 units. Reject positions inside a surrogate pair.
        if (splitsSurrogate(text, start) || splitsSurrogate(text, end)) return null
        return start to end
    }

    private fun needsSeparator(left: String, right: String): Boolean {
        val previous = left.lastOrNull() ?: return false
        val next = right.firstOrNull() ?: return false
        if (!next.isLetterOrDigit()) return false
        if (previous.isLetter()) return true
        if (previous.isDigit()) return next.isLetter() // Preserve numeric continuations.
        if (previous !in ".!?") return false
        if (previous == '.' && next.isDigit() && left.getOrNull(left.lastIndex - 1)?.isDigit() == true) return false
        return true
    }
}

/** How a delivery target's snapshot drifted between prepare and insert (C3, Round 15). */
enum class DriftClass { NONE, SELECTION_PUBLICATION, CONTENT, WINDOW, PACKAGE }

/**
 * C3 (Round 15): not all snapshot drift is a changed target.
 *
 * Before this, ANY drift between the prepare snapshot and the insert
 * snapshot — text, selection, window, package — made
 * [AutoInputPolicy.replacement] return null and the take fell back to
 * the clipboard as TARGET_CHANGED, including the drift that is merely
 * the cold field warming up: the editor publishing a real selection
 * where capture had recorded the normalised guess (end-of-text for a
 * fully unpublished -1/-1, or (0,0) for an empty field) — see
 * [AutoInputPolicy.effectiveSelection]. That publication drift now
 * triggers ONE re-resolution and route re-decision in the service;
 * content, window and package drift still fall back immediately.
 *
 * Publication-only is recognised conservatively, so a real cursor
 * move can never slip through it: text, window, package and the
 * editable shape are identical; the earlier selection is exactly the
 * normalised guess an unpublished editor produces (empty text at
 * (0,0), or end-of-text); and the new selection is a legal position
 * in the unchanged text. A drift from a genuinely published selection
 * to another one is CONTENT-class — the user's cursor may have moved,
 * and the take falls back exactly as before.
 *
 * Pure, so both fake classes are pinned on the JVM. Internal, like
 * [AutoInputPolicy] itself: its currency is the internal
 * [InputSnapshot].
 */
internal object DriftClassifier {

    fun classify(original: InputSnapshot, current: InputSnapshot): DriftClass = when {
        original == current -> DriftClass.NONE
        original.packageName != current.packageName -> DriftClass.PACKAGE
        original.windowId != current.windowId -> DriftClass.WINDOW
        original.text != current.text -> DriftClass.CONTENT
        isPublicationOnly(original, current) -> DriftClass.SELECTION_PUBLICATION
        else -> DriftClass.CONTENT
    }

    /** True when [classify] says this drift may be re-resolved once (C3). */
    fun isReResolvable(original: InputSnapshot, current: InputSnapshot): Boolean =
        classify(original, current) == DriftClass.SELECTION_PUBLICATION

    private fun isPublicationOnly(original: InputSnapshot, current: InputSnapshot): Boolean {
        if (original.emptyEditable != current.emptyEditable) return false
        val length = original.text.length
        // The earlier selection must be the normalised guess
        // effectiveSelection records for an unpublished editor.
        val start = minOf(original.selectionStart, original.selectionEnd)
        val end = maxOf(original.selectionStart, original.selectionEnd)
        val wasNormalisedGuess = (length == 0 && start == 0 && end == 0) ||
            (start == length && end == length)
        if (!wasNormalisedGuess) return false
        // The newly published selection must be a legal position in
        // the unchanged text.
        val newStart = minOf(current.selectionStart, current.selectionEnd)
        val newEnd = maxOf(current.selectionStart, current.selectionEnd)
        return newStart >= 0 && newEnd <= length
    }
}
