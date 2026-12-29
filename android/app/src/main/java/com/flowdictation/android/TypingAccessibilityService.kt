package com.flowdictation.android

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Explicitly enabled by the user in Android settings. Observes the focused input only,
 * and modifies it only for a bubble dictation session. No clicks, submit actions,
 * clipboard writes, gesture injection, or automatic permission changes.
 */
class TypingAccessibilityService : AccessibilityService() {
    private data class Target(val id: Long, val node: AccessibilityNodeInfo, val snapshot: InputSnapshot)
    private var target: Target? = null
    private var invalidatedId: Long? = null
    // The last verified insertion, held only for its Undo interval.
    private var insertionNode: AccessibilityNodeInfo? = null
    private var insertionRecord: InsertionRecord? = null
    private var insertionInvalidated = false
    private var insertionStoredAtMs = 0L
    // C8/C13 (Round 15): the in-flight delivery's diagnostics context —
    // grade, route and drift class, set at the route decision in
    // insertTranscript — so every delivery exit, including the ones
    // inside verifiedInsertion, records against the same facts.
    private data class DeliveryContext(
        val grade: StartGrade,
        val route: DeliveryRoutePolicy.Route,
        val drift: DriftClass,
    )
    private var deliveryContext: DeliveryContext? = null

    private fun recordDiagnostics(
        verification: VerificationOutcome,
        settleAttempts: Int = 0,
        reason: CopiedReason? = null,
    ) {
        val ctx = deliveryContext ?: return
        DeliveryDiagnosticsStore.record(
            DeliveryDiagnosticsRecord(ctx.grade, ctx.route, settleAttempts, verification, ctx.drift, reason))
    }
    // BUG-7: when the last event-driven refresh ran (uptime millis);
    // negative means none has run yet. Only event-driven refreshes are
    // stamped here — explicit refreshes bypass the coalescing policy.
    private var lastEventRefreshMs = -1L
    // P0-WHATSAPP: the package whose unfocused tree candidate last
    // earned a DEFER from BubbleEligibilityPolicy, and the one-shot
    // re-check it scheduled. A second sighting of the same package's
    // candidate on that re-check is the stability corroboration the
    // policy accepts in place of an event or an IME window.
    private var deferredTreePackage: String? = null

    /**
     * P0-FLICKER: true while the bridge's current eligibility was
     * established by the unfocused tree route (a walk found the field;
     * no field holds input focus). A refresh that skips the walk has
     * no evidence about that route and must not tear its eligibility
     * down (see BubbleEligibilityPolicy.publishedEligible). Updated
     * only by refreshes that actually walked.
     */
    private var eligibilityFromTreeRoute = false
    private val deferredTreeRecheck = object : Runnable {
        override fun run() {
            val pkg = deferredTreePackage
            deferredTreePackage = null
            if (pkg != null) refresh(stableUnfocusedPackage = pkg)
        }
    }
    // P0-WHATSAPP-SETTLE (Round 6): the settle re-check. The DEFER
    // re-check above rescues a candidate that WAS found but not yet
    // corroborated; it cannot rescue the case Joel's phone proved —
    // the presentation event's single evaluation ran BEFORE the
    // composer attached, found no candidate at all, and nothing ever
    // looked again. When a presentation refresh finds no candidate,
    // SettleRecheckPolicy schedules one deferred re-evaluation of the
    // same window; a candidate found then arrives with
    // stableUnfocusedPackage set, the same stability corroboration the
    // DEFER path accepts. Bounded at two stages (see the policy).
    private var settleRecheckPackage: String? = null
    private var settlePendingStage = 0
    private val settleRecheck = object : Runnable {
        override fun run() {
            val pkg = settleRecheckPackage
            val stage = settlePendingStage
            settleRecheckPackage = null
            settlePendingStage = 0
            if (pkg != null) refresh(stableUnfocusedPackage = pkg, settleStage = stage)
        }
    }
    // P0-WHATSAPP-FOCUS-ASSIST (2.3.21): the one in-flight focus
    // assist (see captureTargetWithFocusAssist). The callback is held
    // only across the bounded retry schedule; the candidate node is
    // never held — each retry re-resolves its target through the
    // strict gate from the live tree, exactly like a fresh tap.
    private var focusAssistCallback: ((Long?) -> Unit)? = null
    private var focusAssistAttempt = 0
    private val focusAssistRetry = object : Runnable {
        override fun run() {
            if (focusAssistCallback == null) return
            val id = captureTarget()
            if (FocusAssistPolicy.resolve(
                    focusActionAccepted = true, capturedTarget = id != null,
                ) == FocusAssistPolicy.Resolution.START
            ) {
                finishFocusAssist(id)
                return
            }
            focusAssistAttempt++
            val delay = FocusAssistPolicy.retryDelayMs(focusAssistAttempt)
            if (delay != null) {
                main.postDelayed(this, delay)
            } else {
                finishFocusAssist(null)
            }
        }
    }

    private fun finishFocusAssist(id: Long?) {
        val callback = focusAssistCallback
        focusAssistCallback = null
        focusAssistAttempt = 0
        main.removeCallbacks(focusAssistRetry)
        callback?.invoke(id)
    }

    // The package of the application window the most recent refresh
    // actually walked (reset at the top of every refresh). Diagnostics
    // name it even when no candidate was found there, so a trace can
    // say WHICH app showed nothing instead of "no focused input".
    private var lastWindowPackage: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val monitor = object : Runnable {
        override fun run() {
            refresh()
            if (target != null || insertionNode != null) main.postDelayed(this, 250)
        }
    }

    override fun onServiceConnected() {
        AutoInputBridge.attach(this)
        refresh()
        // ADR-005: when Android binds our AccessibilityService (on boot or after OS kill),
        // revive DictationService in idle specialUse mode if the user enabled the floating capsule.
        PellinServiceReviver.reviveIfEnabled(this, PellinLifecycleTrigger.ACCESSIBILITY_CONNECTED)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Detect transient edits/focus moves too, even if the field returns to its
        // old value before the next scan. Ignore nonfocusable overlay/IME sources.
        val held = target
        if (held != null) {
            val source = event.source
            try {
                when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                        // A node refresh can already expose restored text. The
                        // change event itself invalidates the snapshot permanently.
                        if (source != null && source == held.node) invalidate()
                    }
                    AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                        if (source != null && source == held.node &&
                            (snapshot(source) != held.snapshot ||
                                event.fromIndex != held.snapshot.selectionStart ||
                                event.toIndex != held.snapshot.selectionEnd)) invalidate()
                    }
                    AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                        if (source != null && source != held.node) invalidate()
                    }
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                        val eventWindows = windows
                        try {
                            if (event.packageName != null && event.packageName.toString() != held.snapshot.packageName &&
                                eventWindows.any { it.id == event.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }) invalidate()
                        } finally { eventWindows.forEach { it.recycle() } }
                    }
                }
            } finally { source?.recycle() }
        }
        val insertedNode = insertionNode
        if (insertedNode != null) {
            val source = event.source
            try {
                when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                        // Our insertion (and the keyboard re-announcing it) echoes
                        // back as change events carrying the same text; only an
                        // event whose text has actually moved makes Undo unsafe.
                        val record = insertionRecord
                        if (source != null && source == insertedNode && record != null) {
                            val currentText = fieldText(source)
                            if (!UndoInsertGuard.isEcho(
                                    record, currentText, event.eventTime, insertionStoredAtMs,
                                )) {
                                insertionInvalidated = true
                                // The user's own hand on the delivered text, in
                                // the one window this service already watches:
                                // where the dictionary prompt learns of
                                // corrections and repeatedly typed words.
                                DictionaryPrompter.onDeliveredFieldEdited(this, record, currentText)
                            }
                        }
                    }
                    AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                        if (source != null && source != insertedNode) insertionInvalidated = true
                    }
                }
            } finally { source?.recycle() }
        }
        refreshForEvent(event.eventType)
    }

    /**
     * BUG-7: the refresh at the end of [onAccessibilityEvent], coalesced
     * by [AccessibilityRefreshPolicy]. The invalidation checks above run
     * for every event exactly as before; only this refresh is coalesced,
     * and a content-change-driven refresh skips the custom-input
     * fallback walk (see the policy). Explicit refreshes elsewhere in
     * this service (connect, monitor, capture, delivery) call
     * [refresh] directly and are never coalesced.
     */
    private fun refreshForEvent(eventType: Int) {
        val nowMs = android.os.SystemClock.uptimeMillis()
        if (!AccessibilityRefreshPolicy.shouldRefresh(lastEventRefreshMs, nowMs, eventType)) return
        lastEventRefreshMs = nowMs
        refresh(allowCustomInputFallback =
            AccessibilityRefreshPolicy.allowsCustomInputFallback(eventType),
            eventType = eventType)
    }

    override fun onInterrupt() {
        invalidate()
        clearInsertion()
        AutoInputBridge.publish(this, false, null)
    }

    override fun onDestroy() {
        main.removeCallbacks(deferredTreeRecheck)
        deferredTreePackage = null
        main.removeCallbacks(settleRecheck)
        settleRecheckPackage = null
        settlePendingStage = 0
        main.removeCallbacks(focusAssistRetry)
        focusAssistCallback = null
        focusAssistAttempt = 0
        clearTarget()
        clearInsertion()
        AutoInputBridge.detach(this)
        super.onDestroy()
    }

    internal fun refresh(
        allowCustomInputFallback: Boolean = true,
        eventType: Int? = null,
        stableUnfocusedPackage: String? = null,
        settleStage: Int = 0,
    ) {
        // Do not inspect fields until both opt-ins are enabled. The service's system
        // toggle alone grants permission, but does not activate the product feature.
        val prefs = Prefs(this)
        if (!prefs.autoInputEnabled || !prefs.bubbleEnabled) {
            invalidate()
            eligibilityFromTreeRoute = false
            insertionInvalidated = true
            if (prefs.devDiagnosticsEnabled) {
                BubbleDiagnostics.record(BubbleGateTrace(
                    System.currentTimeMillis(), null,
                    listOf(
                        "automatic typing on" to prefs.autoInputEnabled,
                        "bubble on" to prefs.bubbleEnabled,
                    ),
                    eligible = false,
                ))
            }
            AutoInputBridge.publish(this, false, null)
            return
        }
        // BUG-7: a content-change-driven refresh passes
        // allowCustomInputFallback = false, so no window-tree walk runs
        // when findFocus finds nothing (see AccessibilityRefreshPolicy).
        // D7: lastWindowPackage reflects only this refresh's walks, and
        // walkStats records what the tree search did for the trace note.
        lastWindowPackage = null
        val walkStats = WalkStats()
        val focused = focusedInput(allowCustomInputFallback = allowCustomInputFallback, stats = walkStats)
        // P0-WHATSAPP: when no input focus exists, look once for an
        // editable that is present in the foreground tree but not yet
        // focused (WhatsApp's composer on a freshly opened chat). The
        // same fallback allowance gates this walk, so content-change
        // refreshes still never walk a tree. The candidate is only an
        // offer signal for BubbleEligibilityPolicy below; capture and
        // delivery keep resolving their target through focusedInput
        // and the strict gate, exactly as before.
        val treeCandidate = if (focused == null && allowCustomInputFallback) {
            unfocusedEditableInput(walkStats)
        } else null
        try {
            val held = target
            if (held != null && (focused == null || focused != held.node ||
                    !held.node.refresh() || !safe(held.node) || snapshot(held.node) != held.snapshot)) {
                invalidate()
            }
            val inserted = insertionNode
            if (inserted != null && insertionRecord != null &&
                (!inserted.refresh() || fieldText(inserted) != insertionRecord!!.fullTextAfterInsert)) {
                // Selection moves are harmless; any text drift makes Undo unsafe.
                insertionInvalidated = true
            }
            // Apps the user excluded in Settings never get the bubble, even over
            // a perfectly good text field (trading, banking, ...). The decision
            // also covers whole categories and number fields, with per-app
            // choices beating both (see BubbleCategoryPolicy). Hard safety
            // blocks stay in the gate checks and apply on top of an "allowed"
            // decision, so an always-on app still gets no bubble over a
            // password field.
            // Suppression resolves against whichever candidate this
            // refresh is judging — the focused field when there is
            // one, otherwise the unfocused tree candidate — so an
            // excluded app wins over the late-focus route too.
            val gateNode = focused ?: treeCandidate
            val focusedPackage = gateNode?.packageName?.toString()
            val decision = if (gateNode == null) null else prefs.bubbleGateDecision(
                focusedPackage, appLabel(focusedPackage),
                FieldClassifier.isNumericInputType(gateNode.inputType),
            )
            val suppressed = decision?.allowed == false
            val imeTop = keyboardTop()
            // P0-WHATSAPP: the show / hide / defer decision itself is
            // the pure BubbleEligibilityPolicy's. "Blocked" means the
            // focused candidate itself failed a hard check; a tree
            // candidate can never be blocked here, because the walk
            // only returns candidates that already passed every check
            // but focus.
            val policyDecision = BubbleEligibilityPolicy.decide(BubbleEligibilityPolicy.Input(
                bubbleEnabled = true, autoInputEnabled = true,
                eventType = eventType,
                isOwnPackage = gateNode != null && focusedPackage == packageName,
                excluded = suppressed,
                candidateBlocked = focused != null &&
                    (focused.isPassword ||
                        !AutoInputPolicy.safeInputType(focused.inputType) ||
                        (Build.VERSION.SDK_INT >= 34 && focused.isAccessibilityDataSensitive)),
                hasEditableFocused = focused != null && eligible(focused),
                hasEditableInTree = treeCandidate != null,
                imeWindowPresent = imeTop != null,
                unfocusedCandidateStable = treeCandidate != null &&
                    stableUnfocusedPackage != null && stableUnfocusedPackage == focusedPackage,
            ))
            // P0-FLICKER: DEFER is not a negative verdict, and
            // neither is a HIDE from a refresh that never walked the
            // tree while the tree route owns the current eligibility —
            // both republish the bridge's current state instead of
            // tearing it down (see BubbleEligibilityPolicy
            // .publishedEligible).
            val treeRouteUnobserved = !allowCustomInputFallback &&
                focused == null && eligibilityFromTreeRoute
            val eligibleNow = BubbleEligibilityPolicy.publishedEligible(
                policyDecision, AutoInputBridge.eligible, treeRouteUnobserved,
            )
            if (allowCustomInputFallback) {
                eligibilityFromTreeRoute =
                    focused == null && treeCandidate != null && eligibleNow
            }
            if (policyDecision == BubbleEligibilityPolicy.Decision.DEFER) {
                // One re-check per candidate package. A candidate
                // still present then counts as stable and shows; one
                // that vanished decides HIDE there instead of
                // re-deferring, so this cannot loop.
                if (deferredTreePackage != focusedPackage) {
                    deferredTreePackage = focusedPackage
                    main.removeCallbacks(deferredTreeRecheck)
                    main.postDelayed(deferredTreeRecheck, DEFER_RECHECK_MS)
                }
            } else if (deferredTreePackage != null) {
                deferredTreePackage = null
                main.removeCallbacks(deferredTreeRecheck)
            }
            // P0-WHATSAPP-SETTLE: a presentation refresh that found no
            // candidate at all may simply have raced the surface's
            // settle — the composer attaches a beat after the window
            // event that triggered the evaluation (Joel's WhatsApp:
            // bubble absent on open, present once typing manufactured
            // fresh events). Schedule the bounded settle re-check for
            // this window; any candidate cancels a pending one. See
            // SettleRecheckPolicy for the rules; the re-check itself
            // arrives with settleStage > 0 and eventType = null.
            val candidateFound = focused != null || treeCandidate != null
            var settleScheduled = false
            if (candidateFound) {
                if (settlePendingStage > 0 || settleRecheckPackage != null) {
                    main.removeCallbacks(settleRecheck)
                    settleRecheckPackage = null
                    settlePendingStage = 0
                }
            } else if (SettleRecheckPolicy.shouldSchedule(
                    eventType = eventType,
                    candidateFound = false,
                    pendingStage = settlePendingStage,
                    fromSettleRecheck = settleStage > 0,
                    settleStage = settleStage,
                ) && lastWindowPackage != null
            ) {
                val baseStage = if (settleStage > 0) settleStage else 0
                settleRecheckPackage = lastWindowPackage
                settlePendingStage = SettleRecheckPolicy.nextStage(baseStage)
                main.removeCallbacks(settleRecheck)
                main.postDelayed(settleRecheck, SettleRecheckPolicy.delayAfterStage(baseStage))
                settleScheduled = true
            }
            if (prefs.devDiagnosticsEnabled) {
                BubbleDiagnostics.record(BubbleGateTrace(
                    System.currentTimeMillis(),
                    focusedPackage ?: lastWindowPackage,
                    if (gateNode == null || decision == null) listOf("focused input found" to false)
                    else listOf("focused input found" to (focused != null)) + suppressionChecks(decision) +
                        gateChecks(gateNode, eligibility = true) +
                        listOf("unfocused tree candidate" to (treeCandidate != null),
                            "bubble shown by policy" to eligibleNow),
                    eligibleNow,
                    note = gateNote(gateNode, focused != null, policyDecision,
                        walkStats, allowCustomInputFallback, settleStage, settleScheduled),
                ))
            }
            // A1 (Round 15): a mature hide — published eligibility
            // falling from true on a HIDE decision — is recorded with
            // its cause, so the dwell vanish (F-03) leaves evidence
            // in the app's own data: which decision, which refresh
            // kind, whether the walk ran, and whether the target was
            // still alive when it hid. Same dev-diagnostics gate and
            // in-memory-only posture as the gate traces above.
            if (prefs.devDiagnosticsEnabled &&
                policyDecision == BubbleEligibilityPolicy.Decision.HIDE &&
                AutoInputBridge.eligible && !eligibleNow
            ) {
                BubbleDiagnostics.recordHide(BubbleHideRecord(
                    timeMs = System.currentTimeMillis(),
                    packageName = focusedPackage ?: lastWindowPackage,
                    decision = policyDecision,
                    refreshKind = BubbleDiagnostics.refreshKindFor(
                        eventType = eventType,
                        stableUnfocusedPackage = stableUnfocusedPackage,
                        settleStage = settleStage,
                    ),
                    walkRan = walkStats.ran,
                    latchState = BubbleHideRecord.LatchState.DISPLAYED,
                    targetAlive = gateNode != null,
                ))
            }
            AutoInputBridge.publish(this, eligibleNow, imeTop)
        } catch (_: IllegalStateException) {
            invalidate()
            AutoInputBridge.publish(this, false, null)
        } finally { focused?.recycle(); treeCandidate?.recycle() }
    }

    /**
     * What one tree walk did, for the D7 trace note: whether it ran,
     * how many nodes it visited, and whether it died on its budget.
     * Three fields, allocated per refresh — cheaper than the walk.
     */
    internal class WalkStats {
        var ran = false
        var visited = 0
        var budgetExhausted = false
    }

    /**
     * D7: the trace note for one refresh — the candidate's identity
     * (view id + class, never field text) when one was judged, or the
     * walk summary when none was found, so a diagnostics export can
     * distinguish "composer not in the tree yet, re-check scheduled"
     * from "surface genuinely has no editable". A judged candidate also
     * carries privacy-safe field-state scalars (text length, raw
     * selection, advertised actions, hint relation) for the same reason.
     */
    private fun gateNote(
        gateNode: AccessibilityNodeInfo?,
        hasFocused: Boolean,
        policyDecision: BubbleEligibilityPolicy.Decision,
        walkStats: WalkStats,
        allowCustomInputFallback: Boolean,
        settleStage: Int,
        settleScheduled: Boolean,
    ): String {
        val decisionLabel = policyDecision.name.lowercase()
        return if (gateNode != null) {
            val viewId = gateNode.viewIdResourceName ?: "no view id"
            val className = gateNode.className?.toString()?.substringAfterLast('.') ?: "unknown class"
            val route = if (hasFocused) "focused field" else "unfocused tree candidate"
            val foundBy = if (settleStage > 0) " · found by settle re-check (stage $settleStage)" else ""
            // Privacy-safe field state (lengths, positions and booleans
            // only, never the text itself): enough to tell apart an empty
            // field, a hint shown as text, and an editor that has not
            // published its selection or actions yet \u2014 the three states
            // that have all presented as "supports text actions: FAIL".
            val judgedText = fieldText(gateNode)
            val judgedHint = hintText(gateNode)
            val hintState = when {
                judgedHint == null -> "none"
                judgedText == judgedHint -> "eq"
                else -> "diff"
            }
            val canSetText = gateNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            val canSetSelection = gateNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }
            val scalars = " · textLen=${judgedText.length}" +
                " · sel=${gateNode.textSelectionStart},${gateNode.textSelectionEnd}" +
                " · setText=$canSetText · setSel=$canSetSelection" +
                " · hint=$hintState · showingHint=${gateNode.isShowingHintText}"
            "candidate $viewId ($className) · $route · $decisionLabel$foundBy$scalars"
        } else {
            val walk = when {
                !allowCustomInputFallback -> "walk skipped (content-changed refresh)"
                walkStats.ran && walkStats.budgetExhausted ->
                    "walked ${walkStats.visited} nodes · walk budget exhausted"
                walkStats.ran -> "walked ${walkStats.visited} nodes"
                else -> "no application window walked"
            }
            val settle = when {
                settleScheduled -> " · settle re-check scheduled"
                settleStage > 0 -> " · settle re-check (stage $settleStage) found nothing"
                else -> ""
            }
            "no candidate · $walk$settle"
        }
    }

    internal fun captureTarget(): Long? {
        clearInsertion()
        clearTarget()
        refresh()
        if (!AutoInputBridge.eligible) return null
        val node = focusedInput() ?: return null
        // P0-WHATSAPP-ROUTE (2.3.21): the start gate is the
        // safeForStart floor, not the strict proof — a focused,
        // otherwise fully checked field whose editor has not
        // published its selection / SET_TEXT metadata yet may start
        // recording; delivery proves its route at insert time.
        if (!safeForStart(node)) { node.recycle(); return null }
        val state = snapshot(node)
        if (AutoInputPolicy.replacement(state, state, "x") == null) { node.recycle(); return null }
        val id = ++sequence
        target = Target(id, node, state)
        main.postDelayed(monitor, 250)
        return id
    }

    /**
     * P0-WHATSAPP-FOCUS-ASSIST (2.3.21): [captureTarget] plus the one
     * rescue [FocusAssistPolicy] allows. A bubble tap whose strict
     * capture failed *only* because no field held input focus — the
     * freshly opened WhatsApp chat, whose composer is present and
     * eligible but unfocused — used to dead-end at "Tap into a text
     * field first, then dictate.", costing the user a tap on the field
     * and a second tap on the bubble. Here the service focuses the
     * eligible unfocused candidate itself (one ACTION_FOCUS), then
     * re-runs the unchanged strict [captureTarget] on the policy's
     * bounded retry schedule; the result arrives through [onResult]
     * (synchronously whenever the answer is already known, otherwise
     * after the last retry).
     *
     * The strict gate is not weakened: the assist starts dictation
     * only with an id the strict gate itself issued for a genuinely
     * focused field. Nothing is captured, snapshotted or written
     * through the unfocused candidate, and the candidate is focused
     * only after re-passing, on the live node, every check the
     * eligibility gate applies bar focus (see [eligibleExceptFocus])
     * plus the caller's exclusion decision — never a password,
     * data-sensitive, excluded or number-field target. When a focused
     * target existed and the strict gate refused *it*, no assist is
     * attempted at all: that failure is not about focus, and focusing
     * another field would move the user's context.
     */
    internal fun captureTargetWithFocusAssist(onResult: (Long?) -> Unit) {
        // The ordinary strict attempt first — the normal tap, unchanged.
        captureTarget()?.let { onResult(it); return }
        // One assist at a time; a request that arrives while one is
        // resolving (the bubble guards this too) resolves as a plain
        // failure rather than queueing a second focus action.
        if (focusAssistCallback != null) { onResult(null); return }
        val prefs = Prefs(this)
        val focused = focusedInput()
        if (focused != null) {
            // A focused target existed and the strict gate refused it:
            // not a focus problem. Today's answer stands.
            focused.recycle()
            onResult(null)
            return
        }
        val candidate = unfocusedEditableInput()
        if (candidate == null) { onResult(null); return }
        try {
            val pkg = candidate.packageName?.toString()
            val decision = prefs.bubbleGateDecision(
                pkg, appLabel(pkg),
                FieldClassifier.isNumericInputType(candidate.inputType),
            )
            val input = FocusAssistPolicy.Input(
                autoInputEnabled = prefs.autoInputEnabled,
                bubbleEnabled = prefs.bubbleEnabled,
                focusedTargetPresent = false,
                candidatePresent = true,
                candidateOtherApp = pkg != null && pkg != packageName &&
                    pkg != "com.flowdictation.android" &&
                    pkg != "com.flowdictation.android.preview",
                candidateEffectivelyEditable = effectivelyEditable(candidate),
                candidateEnabled = candidate.isEnabled,
                candidateVisible = candidate.isVisibleToUser,
                candidatePassword = candidate.isPassword,
                candidateSafeInputType =
                    AutoInputPolicy.safeInputType(candidate.inputType),
                candidateDataSensitive = Build.VERSION.SDK_INT >= 34 &&
                    candidate.isAccessibilityDataSensitive,
                candidateGatePassedExceptFocus = eligibleExceptFocus(candidate),
                excluded = decision.allowed == false,
            )
            if (FocusAssistPolicy.decide(input) !=
                FocusAssistPolicy.Decision.ATTEMPT_FOCUS
            ) {
                onResult(null)
                return
            }
            val accepted = try {
                candidate.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } catch (_: RuntimeException) { false }
            if (!accepted) { onResult(null); return }
            // Focus is in flight. The retries re-run captureTarget()
            // from the live tree; the candidate node itself is
            // released with this call and never held across them.
            focusAssistCallback = onResult
            focusAssistAttempt = 0
            main.postDelayed(
                focusAssistRetry,
                FocusAssistPolicy.retryDelayMs(0) ?: 0L,
            )
        } finally { candidate.recycle() }
    }

    /** Resolve the input that is active now, consuming the recording's original token once. */
    internal fun prepareDelivery(id: Long): DeliveryTarget {
        if (target?.id != id && invalidatedId != id) {
            recordPrepareFailure(CopiedReason.TARGET_CHANGED)
            return DeliveryTarget(failure = AutoInputResult.TARGET_CHANGED)
        }
        clearTarget()
        clearInsertion()
        val prefs = Prefs(this)
        if (!prefs.autoInputEnabled || !prefs.bubbleEnabled) {
            recordPrepareFailure(CopiedReason.PREPARE_FAILURE)
            return DeliveryTarget(failure = AutoInputResult.UNSUPPORTED)
        }
        var node: AccessibilityNodeInfo? = null
        try {
            // An unreadable application window is unknown, never proof that no input is active.
            node = focusedInput(requireReadableWindow = true)
            if (node == null || (!node.isEditable && !node.isPassword && node.inputType == 0 &&
                    node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })) {
                recordPrepareFailure(CopiedReason.NO_TARGET)
                return DeliveryTarget(failure = AutoInputResult.NO_TARGET)
            }
            // P0-WHATSAPP-ROUTE (2.3.21): delivery preparation gates
            // on the same safeForStart floor as capture; the strict
            // proof is re-run at insert time by the route decision in
            // insertTranscript, which falls back to the verified
            // paste-at-cursor route when only the floor passes.
            if (!safeForStart(node)) {
                recordPrepareFailure(CopiedReason.PREPARE_FAILURE)
                return DeliveryTarget(failure = AutoInputResult.UNSUPPORTED)
            }
            val state = snapshot(node)
            val deliveryId = ++sequence
            target = Target(deliveryId, node, state)
            node = null // The guarded delivery now owns this node.
            return DeliveryTarget(targetId = deliveryId)
        } catch (_: RuntimeException) {
            recordPrepareFailure(CopiedReason.PREPARE_FAILURE)
            return DeliveryTarget(failure = AutoInputResult.UNSUPPORTED)
        } finally { node?.recycle() }
    }

    /**
     * C8/C13 (Round 15): a prepare failure is still a per-take
     * diagnostics record — no insert was attempted, and the C7 reason
     * says why. The insert-time records (route, grade, settle count)
     * overwrite this when an insert does run.
     */
    private fun recordPrepareFailure(reason: CopiedReason) {
        DeliveryDiagnosticsStore.record(DeliveryDiagnosticsRecord(
            StartGrade.FLOOR, DeliveryRoutePolicy.Route.NONE, 0,
            VerificationOutcome.NOT_ATTEMPTED, DriftClass.NONE, reason))
    }

    /**
     * Field facts for the freshly captured delivery target. Caret text is
     * attached only after classification says the field is neither a password nor excluded,
     * and only up to a small bound. Nothing is persisted.
     */
    internal fun targetFacts(id: Long): FieldFacts? {
        refresh()
        val held = target?.takeIf { it.id == id } ?: return null
        val node = held.node
        return try {
            val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString() else null
            val facts = FieldFacts(
                packageName = held.snapshot.packageName,
                inputType = node.inputType,
                multiLine = node.isMultiLine,
                password = node.isPassword,
                className = node.className?.toString(),
                hint = hint,
                sensitive = Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive,
            )
            if (FieldClassifier.classify(facts).blocked) return facts
            val text = held.snapshot.text
            val start = held.snapshot.selectionStart.coerceIn(0, text.length)
            val end = held.snapshot.selectionEnd.coerceIn(start, text.length)
            facts.copy(
                textBefore = text.substring(0, start).takeLast(FieldFacts.CARET_TEXT_BOUND),
                textAfter = text.substring(end).take(FieldFacts.CARET_TEXT_BOUND),
            )
        } catch (_: RuntimeException) { null }
    }

    /**
     * The host a known browser shows in its address bar, read by view id in one call. Only for
     * packages in the browser table, only while the captured target belongs to that package, and
     * never when the address bar itself is the focused field. The text is reduced to a host and
     * then dropped.
     */
    internal fun browserHost(id: Long): String? {
        val held = target?.takeIf { it.id == id } ?: return null
        val packageName = held.snapshot.packageName
        val viewId = AppStyles.BROWSER_URL_BARS[packageName] ?: return null
        val windowList = windows
        try {
            val application = windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            } ?: return null
            val root = application.root ?: return null
            try {
                if (root.packageName?.toString() != packageName) return null
                val bars = root.findAccessibilityNodeInfosByViewId(viewId)
                try {
                    val bar = bars.firstOrNull() ?: return null
                    if (bar.isFocused || bar == held.node) return null
                    return AppStyles.hostOf(bar.text?.toString())
                } finally { bars.forEach { it.recycle() } }
            } finally { root.recycle() }
        } catch (_: RuntimeException) {
            return null
        } finally { windowList.forEach { it.recycle() } }
    }

    internal fun insertTranscript(id: Long, transcript: String): AutoInputResult {
        refresh()
        val held = target
        if (held == null || held.id != id) {
            val result = if (invalidatedId == id) AutoInputResult.TARGET_CHANGED else AutoInputResult.NO_TARGET
            DeliveryDiagnosticsStore.record(DeliveryDiagnosticsRecord(
                StartGrade.FLOOR, DeliveryRoutePolicy.Route.NONE, 0,
                VerificationOutcome.NOT_ATTEMPTED, DriftClass.NONE,
                if (result == AutoInputResult.TARGET_CHANGED) CopiedReason.TARGET_CHANGED
                else CopiedReason.NO_TARGET))
            return result
        }
        if (transcript.isBlank()) { clearTarget(id); return AutoInputResult.EMPTY_TRANSCRIPT }
        var current = snapshot(held.node)
        // C3 (Round 15): drift between the prepare snapshot and now is
        // classified before it is judged. Selection-publication-only
        // drift — the cold field publishing the selection capture had
        // to record as a normalised guess — earns ONE re-resolution
        // against the fresh snapshot; content/window/package drift
        // keeps today's immediate TARGET_CHANGED.
        var driftClass = DriftClassifier.classify(held.snapshot, current)
        var base = held.snapshot
        if (driftClass == DriftClass.SELECTION_PUBLICATION) {
            base = current
        }
        var replacement = AutoInputPolicy.replacement(base, current, transcript)
        if (replacement == null) {
            DeliveryDiagnosticsStore.record(DeliveryDiagnosticsRecord(
                StartGrade.FLOOR, DeliveryRoutePolicy.Route.NONE, 0,
                VerificationOutcome.NOT_ATTEMPTED, driftClass, CopiedReason.TARGET_CHANGED))
            return AutoInputResult.TARGET_CHANGED.also { invalidate() }
        }
        if (held.node.maxTextLength >= 0 && replacement.text.length > held.node.maxTextLength) {
            clearTarget(id)
            return AutoInputResult.UNSUPPORTED
        }
        // P0-WHATSAPP-ROUTE (2.3.21): the delivery route is decided
        // here, at insert time, by the pure DeliveryRoutePolicy. The
        // strict route below is the pre-2.3.21 delivery unchanged and
        // is chosen whenever its proof passes; the paste-at-cursor
        // route serves the focused field whose editor has not
        // published that proof yet; no route keeps today's refusal.
        var strictProof = safe(held.node)
        var route = DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
            focusedTargetPresent = held.node.isFocused,
            strictProofPassed = strictProof,
            focusedEligibilityPassed = safeForStart(held.node),
        ))
        // C2 (Round 15): a floor-grade target first gets the warming
        // interaction a user's tap causes — cold editors publish their
        // actions when warmed — and the route is then re-decided on
        // fresh facts: STRICT may open; if not, the paste below runs
        // against the warmed editor instead of the cold one.
        if (FieldWarmingPolicy.shouldWarm(route)) {
            warmField(held.node)
            val warmed = snapshot(held.node)
            val warmedDrift = DriftClassifier.classify(base, warmed)
            val warmedBase =
                if (warmedDrift == DriftClass.SELECTION_PUBLICATION) warmed else base
            val warmedReplacement = AutoInputPolicy.replacement(warmedBase, warmed, transcript)
            if (warmedReplacement != null) {
                current = warmed
                base = warmedBase
                replacement = warmedReplacement
                if (warmedDrift != DriftClass.NONE) driftClass = warmedDrift
                strictProof = safe(held.node)
                route = DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                    focusedTargetPresent = held.node.isFocused,
                    strictProofPassed = strictProof,
                    focusedEligibilityPassed = safeForStart(held.node),
                ))
            }
        }
        deliveryContext = DeliveryContext(
            grade = if (strictProof) StartGrade.STRICT else StartGrade.FLOOR,
            route = route, drift = driftClass)
        if (route == DeliveryRoutePolicy.Route.PASTE_AT_CURSOR) {
            return insertViaPaste(held, current, replacement)
        }
        if (route != DeliveryRoutePolicy.Route.STRICT) {
            // NONE — or FOCUS_FIRST, which a held delivery target can
            // never take: the focus phase belongs to the start path,
            // and a target that reaches insert time unfocused is not
            // a surface to write into.
            recordDiagnostics(VerificationOutcome.REFUSED, reason = CopiedReason.ROUTE_NONE)
            return AutoInputResult.UNSUPPORTED
        }
        // Retain the original node only for this action; events produced by our own
        // write cannot invalidate a completed session. Never restore or force focus.
        target = null
        main.removeCallbacks(monitor)
        var delivered = false
        var confirmed = false
        try {
            val changed = held.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replacement.text)
            })
            if (!changed) {
                recordDiagnostics(VerificationOutcome.REFUSED, reason = CopiedReason.UNSUPPORTED)
                return AutoInputResult.UNSUPPORTED
            }
            delivered = true
            // A widget may acknowledge SET_TEXT asynchronously. Never retry/replace
            // again: that could duplicate output or overwrite subsequent user edits.
            if (!held.node.refresh() || fieldText(held.node) != replacement.text) {
                recordDiagnostics(VerificationOutcome.UNCONFIRMED, reason = CopiedReason.UNCONFIRMED)
                return AutoInputResult.INSERTION_UNCONFIRMED
            }
            confirmed = true
            if (!held.node.isFocused) {
                return verifiedInsertion(held, replacement, AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
            }
            // Native EditText's SET_TEXT already moves the cursor to the end.
            // SET_SELECTION returns false for a no-op even when that cursor is correct.
            if (held.node.textSelectionStart == replacement.cursor &&
                held.node.textSelectionEnd == replacement.cursor) {
                return verifiedInsertion(held, replacement, AutoInputResult.INSERTED)
            }
            held.node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, replacement.cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, replacement.cursor)
            })
            if (!held.node.refresh()) {
                return verifiedInsertion(held, replacement, AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
            }
            if (fieldText(held.node) != replacement.text) {
                recordDiagnostics(VerificationOutcome.UNCONFIRMED, reason = CopiedReason.UNCONFIRMED)
                return AutoInputResult.INSERTION_UNCONFIRMED
            }
            return verifiedInsertion(held, replacement,
                if (held.node.isFocused && held.node.textSelectionStart == replacement.cursor &&
                    held.node.textSelectionEnd == replacement.cursor) AutoInputResult.INSERTED
                else AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
        } catch (_: RuntimeException) {
            return when {
                confirmed -> verifiedInsertion(held, replacement, AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
                delivered -> AutoInputResult.INSERTION_UNCONFIRMED.also {
                    recordDiagnostics(VerificationOutcome.UNCONFIRMED, reason = CopiedReason.UNCONFIRMED)
                }
                else -> AutoInputResult.UNSUPPORTED.also {
                    recordDiagnostics(VerificationOutcome.REFUSED, reason = CopiedReason.UNSUPPORTED)
                }
            }
        } finally {
            // A verified insertion keeps its node for the Undo interval.
            if (insertionNode !== held.node) held.node.recycle()
        }
    }

    /**
     * C2 (Round 15): the warming interaction a user's tap causes —
     * focus the target if it has lost focus, otherwise click it —
     * then the codebase's first settle stage, so a cold editor can
     * publish the actions it was withholding before the route is
     * re-decided. A refused warming action is not fatal: the
     * re-decision simply runs on whatever facts the field now offers.
     */
    private fun warmField(node: AccessibilityNodeInfo) {
        try {
            if (!node.isFocused) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } else {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        } catch (_: RuntimeException) { }
        android.os.SystemClock.sleep(FieldWarmingPolicy.SETTLE_MS)
    }

    /**
     * P0-WHATSAPP-ROUTE (2.3.21): the paste-at-cursor delivery. The
     * insertion slice [replacement] computed (joining spaces included)
     * is written as a paste clip through the existing I-083 machinery
     * — the user's clipboard is snapshotted first, and the snapshot is
     * restored after a verified paste — and ACTION_PASTE drops it at
     * the editor's own cursor, which does the positioning the field's
     * unpublished selection metadata could not describe. The paste is
     * believed only when the settle read-back shows the field grown
     * by exactly the pasted text ([PasteVerification]). A refused
     * paste action is UNSUPPORTED, so the caller's fallback puts the
     * words on the clipboard exactly as today; an accepted-but-
     * unverified paste is INSERTION_UNCONFIRMED, hands-off like the
     * strict route's equivalent, because the text may already be in
     * the field and copying it could duplicate it into a later paste.
     *
     * C1 (Round 15): the read-back is patient — a bounded
     * settle-and-recheck on [SettleRecheckPolicy]'s staged delays
     * ([PasteSettlePolicy]), so an editor that applies the paste
     * asynchronously is verified when it lands instead of declared
     * unconfirmed on the first look. C5 (Round 15): when that patience
     * PROVES the paste absent (field byte-identical at the window's
     * end, collapsed selection), the user's prior clip is restored —
     * the clipboard state stops pretending the words are on it — and
     * the result is the plain INSERTION_UNCONFIRMED, whose message
     * points at Pellin. When presence stays unknown, the paste clip
     * stays (the words may be in the field; nothing is overwritten)
     * and the result is PASTE_UNCONFIRMED, whose message says the
     * words are on the clipboard if the field does not hold them.
     */
    private fun insertViaPaste(
        held: Target,
        current: InputSnapshot,
        replacement: InputReplacement,
    ): AutoInputResult {
        val insertion = replacement.text.substring(replacement.insertStart, replacement.insertEnd)
        if (insertion.isEmpty()) return AutoInputResult.UNSUPPORTED
        // Retain the original node only for this action, exactly as
        // on the strict route; events produced by our own paste
        // cannot invalidate a completed session.
        target = null
        main.removeCallbacks(monitor)
        var pasteAccepted = false
        var verified = false
        var settleAttempts = 0
        try {
            val clip = TextOutput.PasteDeliveryClip.write(this, insertion)
                ?: return AutoInputResult.UNSUPPORTED.also {
                    recordDiagnostics(VerificationOutcome.REFUSED, reason = CopiedReason.UNSUPPORTED)
                }
            pasteAccepted = try {
                held.node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: RuntimeException) { false }
            if (!pasteAccepted) {
                // The fallback copy (I-082) will own the clipboard from
                // here; the diagnostics name the reason plainly (C7).
                recordDiagnostics(VerificationOutcome.REFUSED, reason = CopiedReason.PASTE_REFUSED)
                return AutoInputResult.UNSUPPORTED
            }
            val settle = PasteSettlePolicy.verify(
                before = current.text,
                inserted = insertion,
                selectionStart = current.selectionStart,
                selectionEnd = current.selectionEnd,
                readBack = { if (held.node.refresh()) fieldText(held.node) else null },
                wait = { delay -> android.os.SystemClock.sleep(delay) },
            )
            settleAttempts = settle.attemptsUsed
            return when (settle.outcome) {
                PasteSettlePolicy.Outcome.VERIFIED -> {
                    verified = true
                    // Only a verified paste arms the snapshot's restore.
                    clip.scheduleRestore()
                    val afterText = settle.finalText!!
                    val point = settle.insertionPoint!!
                    val record = InputReplacement(afterText, point + insertion.length).apply {
                        insertStart = point
                        insertEnd = point + insertion.length
                    }
                    verifiedInsertion(held, record,
                        if (point == replacement.insertStart) AutoInputResult.INSERTED
                        else AutoInputResult.INSERTED_CURSOR_UNCONFIRMED)
                        .also {
                            // Re-record over verifiedInsertion's entry
                            // with the settle attempts C1 actually used.
                            recordDiagnostics(VerificationOutcome.VERIFIED,
                                settleAttempts = settleAttempts)
                        }
                }
                PasteSettlePolicy.Outcome.ABSENT_PROVEN -> {
                    // C5: absence is proven, so the honest clipboard
                    // state is the user's prior clip back in place.
                    if (PasteSettlePolicy.shouldRestorePriorClip(settle.outcome)) {
                        clip.scheduleRestore()
                    }
                    recordDiagnostics(VerificationOutcome.UNCONFIRMED_ABSENT,
                        settleAttempts = settleAttempts, reason = CopiedReason.UNCONFIRMED)
                    PasteSettlePolicy.unconfirmedResult(settle.outcome)!!
                }
                PasteSettlePolicy.Outcome.UNKNOWN -> {
                    // C5: presence stays unknown — the no-copy policy
                    // stands and the message says where the words are.
                    recordDiagnostics(VerificationOutcome.UNCONFIRMED_UNKNOWN,
                        settleAttempts = settleAttempts, reason = CopiedReason.UNCONFIRMED)
                    PasteSettlePolicy.unconfirmedResult(settle.outcome)!!
                }
            }
        } catch (_: RuntimeException) {
            return when {
                verified -> AutoInputResult.INSERTED_CURSOR_UNCONFIRMED
                pasteAccepted -> AutoInputResult.INSERTION_UNCONFIRMED.also {
                    recordDiagnostics(VerificationOutcome.UNCONFIRMED,
                        settleAttempts = settleAttempts, reason = CopiedReason.UNCONFIRMED)
                }
                else -> AutoInputResult.UNSUPPORTED.also {
                    recordDiagnostics(VerificationOutcome.REFUSED,
                        settleAttempts = settleAttempts, reason = CopiedReason.UNSUPPORTED)
                }
            }
        } finally {
            // A verified insertion keeps its node for the Undo interval.
            if (insertionNode !== held.node) held.node.recycle()
        }
    }

    /** Remembers a verified insertion so Undo can remove exactly those words. */
    private fun verifiedInsertion(
        held: Target,
        replacement: InputReplacement,
        result: AutoInputResult,
    ): AutoInputResult {
        // C8/C13: a verified insertion is the diagnostics' VERIFIED
        // outcome (the paste route re-records with its settle count).
        recordDiagnostics(VerificationOutcome.VERIFIED)
        clearInsertion()
        insertionNode = held.node
        insertionRecord = InsertionRecord(
            packageName = held.snapshot.packageName,
            windowId = held.snapshot.windowId,
            textBefore = replacement.text.substring(0, replacement.insertStart),
            insertedText = replacement.text.substring(replacement.insertStart, replacement.insertEnd),
            textAfter = replacement.text.substring(replacement.insertEnd),
            fullTextAfterInsert = replacement.text,
            insertStart = replacement.insertStart,
            insertEnd = replacement.insertEnd,
        )
        insertionInvalidated = false
        insertionStoredAtMs = android.os.SystemClock.uptimeMillis()
        main.postDelayed(monitor, 250)
        return result
    }

    /**
     * Removes exactly the inserted words when the guard passes. The record is
     * consumed either way; a refused Undo never touches the field again.
     */
    internal fun undoInsertion(): UndoInsertOutcome {
        val node = insertionNode ?: return UndoInsertOutcome.UNAVAILABLE
        val record = insertionRecord ?: return UndoInsertOutcome.UNAVAILABLE
        try {
            if (!node.refresh()) return UndoInsertOutcome.KEEP_REVIEW
            val current = snapshot(node)
            val decision = UndoInsertGuard.evaluate(
                record, current, node.isFocused, insertionInvalidated,
            )
            if (decision != UndoInsertDecision.REMOVE_EXACTLY) return UndoInsertOutcome.KEEP_REVIEW
            val removedText = UndoInsertGuard.textAfterRemoval(record)
            val changed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, removedText)
            })
            if (!changed) return UndoInsertOutcome.KEEP_REVIEW
            if (!node.refresh() || fieldText(node) != removedText) return UndoInsertOutcome.KEEP_REVIEW
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, record.insertStart)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, record.insertStart)
            })
            return UndoInsertOutcome.REMOVED
        } catch (_: RuntimeException) {
            return UndoInsertOutcome.KEEP_REVIEW
        } finally {
            clearInsertion()
        }
    }

    internal fun clearInsertion() {
        insertionNode?.recycle()
        insertionNode = null
        insertionRecord = null
        insertionInvalidated = false
        if (target == null) main.removeCallbacks(monitor)
    }

    internal fun clearTarget(id: Long? = null) {
        if (id != null && target?.id != id) return
        target?.node?.recycle()
        target = null
        invalidatedId = null
        main.removeCallbacks(monitor)
    }

    private fun invalidate() {
        val held = target ?: return
        invalidatedId = held.id
        held.node.recycle()
        target = null
        main.removeCallbacks(monitor)
    }

    private fun snapshot(node: AccessibilityNodeInfo) = InputSnapshot(
        node.packageName?.toString().orEmpty(), node.windowId,
        fieldText(node), effectiveSelectionStart(node), effectiveSelectionEnd(node),
        effectivelyEditable(node),
    )

    private fun fieldText(node: AccessibilityNodeInfo): String =
        AutoInputPolicy.fieldText(node.text?.toString(), node.isShowingHintText)

    // Custom editors (WhatsApp's message composer is one) may leave the editable
    // flag unset while still advertising the SET_TEXT action this service delivers
    // through, together with a real text input type. prepareDelivery already treats
    // that combination as a target (see its NO_TARGET check); detection must agree,
    // or such a field can never become eligible and the bubble never shows for it.
    // This cannot promote a read-only view: supportsTextActions below still requires
    // ACTION_SET_TEXT in every case, and labels/buttons never advertise it.
    private fun effectivelyEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || (node.inputType != 0 &&
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })

    // An empty field has exactly one insertion position, 0, whatever selection the
    // widget reports. A hint-showing field reports its hint as node.text, and its
    // selection can point inside that hint (or sit unset at -1/-1 on a custom
    // editor); fieldText strips the hint, leaving selection bounds past the end of
    // the real, empty text, which AutoInputPolicy.selectionBounds then rejects.
    // Typing the first character makes the reported selection legal, which is why
    // such a field only became eligible once typing started.
    //
    // P0-WHATSAPP-ROUTE (2.3.21) adds the second case in
    // AutoInputPolicy.effectiveSelection: a fully unpublished selection
    // (-1/-1) on a field with content is recorded as the end of the
    // text. Every other non-empty field keeps its raw selection, so a
    // real cursor move still invalidates a captured target exactly as
    // before — and if the editor later publishes a position other
    // than the end, that publication invalidates it the same way.
    private fun effectiveSelectionStart(node: AccessibilityNodeInfo): Int =
        AutoInputPolicy.effectiveSelection(
            fieldText(node), node.textSelectionStart, node.textSelectionEnd,
        ).first

    private fun effectiveSelectionEnd(node: AccessibilityNodeInfo): Int =
        AutoInputPolicy.effectiveSelection(
            fieldText(node), node.textSelectionStart, node.textSelectionEnd,
        ).second

    /**
     * The bubble gate as named checks, in the order [safe] has always applied
     * them. [safe] is exactly "every check passes"; the names exist so the
     * developer diagnostics (see BubbleDiagnostics) can say which check kept
     * the bubble away instead of leaving the gate a black box.
     *
     * With [requireFocus] unset (the P0-WHATSAPP tree walk only), only
     * the "focused" check changes: it passes regardless of focus, so a
     * candidate is judged on every other check (see
     * [eligibleExceptFocus]).
     *
     * With [eligibility] set, only the "supports text actions" check changes:
     * it uses the eligibility variant (see
     * [AutoInputPolicy.supportsTextActionsForEligibility]), which forgives a
     * still-empty field for not advertising SET_TEXT yet, for selection
     * metadata that points into its hint, and for an editor that has not
     * published any selection metadata yet. That mode decides whether the
     * bubble is OFFERED (refresh, and the focusedCustomInput candidate walk)
     * and — since 2.3.21 (P0-WHATSAPP-ROUTE), as [safeForStart] — whether
     * recording may start and delivery may proceed to its route decision.
     * [safe] stays strict and keeps gating the strict delivery route, which
     * proves the field's capability again before anything is written to it
     * through ACTION_SET_TEXT.
     */
    private fun gateChecks(
        node: AccessibilityNodeInfo,
        eligibility: Boolean = false,
        requireFocus: Boolean = true,
    ): List<Pair<String, Boolean>> {
        val pkg = node.packageName?.toString()
        val canSetText = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        val canSetSelection = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }
        val textActions = if (eligibility) {
            AutoInputPolicy.supportsTextActionsForEligibility(
                fieldText(node), hintText(node), effectiveSelectionStart(node), effectiveSelectionEnd(node),
                canSetText, canSetSelection, effectivelyEditable(node),
                rawSelectionStart = node.textSelectionStart, rawSelectionEnd = node.textSelectionEnd,
            )
        } else {
            AutoInputPolicy.supportsTextActions(
                fieldText(node), effectiveSelectionStart(node), effectiveSelectionEnd(node),
                canSetText, canSetSelection, effectivelyEditable(node),
            )
        }
        return listOf(
            "target is another app" to (pkg != null && pkg != packageName &&
                pkg != "com.flowdictation.android" && pkg != "com.flowdictation.android.preview"),
            "effectively editable" to effectivelyEditable(node),
            "enabled" to node.isEnabled,
            "visible" to node.isVisibleToUser,
            "focused" to (!requireFocus || node.isFocused),
            "not a password field" to !node.isPassword,
            "safe input type" to AutoInputPolicy.safeInputType(node.inputType),
            "not data-sensitive" to
                !(Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive),
            "supports text actions" to textActions,
        )
    }

    private fun safe(node: AccessibilityNodeInfo): Boolean = gateChecks(node).all { it.second }

    /**
     * P0-WHATSAPP-ROUTE (2.3.21): the start/delivery floor. Every
     * [gateChecks] check at strict strictness except the text-action
     * proof, which is taken at eligibility grade — the same checks
     * [eligible] computes, applied to the focused field that capture
     * and delivery actually hold. Recording may start, and delivery
     * may proceed to its route decision, over a focused field whose
     * editor has not published its selection / SET_TEXT metadata yet
     * (WhatsApp's composer until the first keystroke); the strict
     * proof is re-run at insert time, where [DeliveryRoutePolicy]
     * chooses the strict route when it passes and the verified
     * paste-at-cursor route when only this floor does. A field that
     * fails any other check — password, data-sensitive, unsafe input
     * type, disabled, invisible, not editable, not another app's —
     * fails this floor exactly as it fails [safe].
     */
    private fun safeForStart(node: AccessibilityNodeInfo): Boolean =
        gateChecks(node, eligibility = true).all { it.second }

    /** May the bubble be offered over this field? See [gateChecks]. */
    private fun eligible(node: AccessibilityNodeInfo): Boolean =
        gateChecks(node, eligibility = true).all { it.second }

    /**
     * P0-WHATSAPP: may this node stand as evidence of a typing surface
     * before it has taken focus? Every [gateChecks] check except
     * "focused", at eligibility strictness. Used only by the unfocused
     * tree walk that feeds [BubbleEligibilityPolicy]; nothing is ever
     * captured or written through a node judged this way — capture and
     * delivery keep using the strict [safe] gate through [eligible]'s
     * focused route.
     */
    private fun eligibleExceptFocus(node: AccessibilityNodeInfo): Boolean =
        gateChecks(node, eligibility = true, requireFocus = false).all { it.second }

    /** Diagnostics wording for the category resolution behind one refresh. */
    private fun suppressionChecks(decision: BubbleGateDecision): List<Pair<String, Boolean>> {
        val checks = mutableListOf(
            "not an app you excluded" to (decision.reason != BubbleSuppression.APP_EXCLUDED),
        )
        when (decision.reason) {
            BubbleSuppression.NUMBER_FIELD ->
                checks += "not a number field (number fields stay off)" to false
            BubbleSuppression.CATEGORY ->
                checks += "not in a category you turned off (${decision.category?.label ?: "category"})" to false
            BubbleSuppression.APP_ALLOWED ->
                checks += "an app you set to always show the bubble" to true
            else -> Unit
        }
        return checks
    }

    private val labelCache = mutableMapOf<String, String?>()

    /**
     * The focused app's display label, for the category keyword fallback in
     * [BubbleCategories]. Looked up at most once per package and cached;
     * purely best-effort — an unresolvable label just means the curated
     * package lists decide alone.
     */
    private fun appLabel(packageName: String?): String? {
        if (packageName == null) return null
        if (packageName !in labelCache) {
            if (labelCache.size > 64) labelCache.clear()
            labelCache[packageName] = runCatching {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(packageName, 0),
                ).toString()
            }.getOrNull()
        }
        return labelCache[packageName]
    }

    private fun hintText(node: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString() else null

    /** Read only the active application window's input focus, never all screen text. */
    private fun focusedInput(
        requireReadableWindow: Boolean = false,
        allowCustomInputFallback: Boolean = true,
        stats: WalkStats? = null,
    ): AccessibilityNodeInfo? {
        val windowList = windows
        try {
            val application = windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            } ?: windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            } ?: return if (requireReadableWindow) error("No readable application window") else null
            val root = application.root
                ?: return if (requireReadableWindow) error("No readable application root") else null
            try {
                lastWindowPackage = root.packageName?.toString()
                val byFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (byFocus != null) return byFocus
                // BUG-7: with the fallback disallowed (a content-change
                // event), a null findFocus result is the answer — the
                // focusedCustomInput tree walk does not run.
                return if (allowCustomInputFallback) focusedCustomInput(root, stats = stats) else null
            } finally { root.recycle() }
        } finally { windowList.forEach { it.recycle() } }
    }

    /**
     * Fallback for a custom editor that holds view focus and accepts text but never
     * takes input focus, so findFocus(FOCUS_INPUT) returns null for it — the other
     * way an empty WhatsApp-style composer stayed invisible until typing gave it
     * input focus. A node only qualifies by passing the eligibility gate
     * ([eligible]) — focused, enabled, visible, non-password, effectively
     * editable, and able to accept text — so a chat history bubble, a photo, or
     * any other non-text view cannot be picked up instead. Only the active
     * application window's tree is walked, as before.
     *
     * Round 6 rework — breadth-first, pre-filtered, deeper budget. The
     * old walk was a last-sibling-first DFS with a 1024-node budget:
     * child order decided which subtrees the budget was spent on, and
     * a deep message list (a ScrollView-style surface materialises
     * every row) could exhaust the budget before the walk ever reached
     * the shallow composer bar. BFS visits by depth, so the entry bar
     * — always a shallow node, a direct child of the window's frame —
     * is reached before deep list content at ANY tree size; child
     * order within a depth cannot starve it. The expensive nine-check
     * gate now runs only on nodes that pass [looksEditable], a strict
     * superset of the gate's own effectively-editable check, so no
     * qualifying node is filtered out; and the budget rises to
     * [MAX_WALK_VISITED_NODES] because the pre-filter makes each visit
     * cheap. [stats], when given, records the walk for diagnostics.
     *
     * The walk deliberately uses the eligibility gate, not the strict one: a
     * composer whose empty field fails strict check 9 (no SET_TEXT advertised
     * yet, hint-as-text) is exactly the field this walk exists to find. That
     * is safe because nothing is written on this path — captureTarget and
     * prepareDelivery re-run the gate ([safeForStart], the strict [safe]
     * proof deciding the delivery route at insert time) on the resolved
     * node before any insertion is attempted.
     */
    private fun focusedCustomInput(
        root: AccessibilityNodeInfo,
        requireFocus: Boolean = true,
        stats: WalkStats? = null,
    ): AccessibilityNodeInfo? {
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        fun enqueueChildren(parent: AccessibilityNodeInfo) {
            for (index in 0 until parent.childCount) {
                try { parent.getChild(index)?.let { pending.addLast(it) } }
                catch (_: RuntimeException) { }
            }
        }
        enqueueChildren(root)
        stats?.ran = true
        var current: AccessibilityNodeInfo? = null
        var visited = 0
        try {
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                current = node
                if (++visited > MAX_WALK_VISITED_NODES) {
                    stats?.budgetExhausted = true
                    node.recycle()
                    current = null
                    return null
                }
                if (looksEditable(node) &&
                    (if (requireFocus) eligible(node) else eligibleExceptFocus(node))) {
                    current = null
                    return node
                }
                enqueueChildren(node)
                node.recycle()
                current = null
            }
            return null
        } catch (_: RuntimeException) {
            current?.recycle()
            return null
        } finally {
            stats?.visited = (stats?.visited ?: 0) + visited
            pending.forEach { it.recycle() }
        }
    }

    /**
     * The cheap pre-filter for the tree walk: could this node conceivably
     * be a text field? A strict superset of the gate's effectively-editable
     * check (editable, OR a non-zero input type together with SET_TEXT):
     * anything the full gate could pass passes this too, so the filter
     * only ever saves work, never a candidate.
     */
    private fun looksEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.inputType != 0 ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    /**
     * P0-WHATSAPP: the late-focus candidate — an editable present in
     * the focused/active application window's tree that has not taken
     * focus yet (WhatsApp's composer when a chat first opens). Mirrors
     * [focusedInput]'s window choice, and the walk is
     * [focusedCustomInput] with the focus check waived, so the
     * candidate still passes every other eligibility check: another
     * app's node, effectively editable, enabled, visible, non-password,
     * safe input type, not data-sensitive, and the eligibility variant
     * of the text-action check. A surface with no editable node —
     * read-only text, a message list alone, a photo — has no candidate
     * and stays hidden, exactly as before this route existed.
     */
    private fun unfocusedEditableInput(stats: WalkStats? = null): AccessibilityNodeInfo? {
        val windowList = windows
        try {
            val application = windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            } ?: windowList.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            } ?: return null
            val root = application.root ?: return null
            try {
                lastWindowPackage = root.packageName?.toString()
                return focusedCustomInput(root, requireFocus = false, stats = stats)
            } finally { root.recycle() }
        } finally { windowList.forEach { it.recycle() } }
    }

    private fun keyboardTop(): Int? {
        val windowList = windows
        try {
            val keyboard = windowList.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?: return null
            return Rect().also { keyboard.getBoundsInScreen(it) }.takeUnless { it.isEmpty }?.top
        } finally { windowList.forEach { it.recycle() } }
    }

    companion object {
        // Unique across accessibility service reconnections in this process.
        private var sequence = 0L

        /**
         * Bound on the focusedCustomInput fallback walk, in nodes
         * visited. 1024 under the old DFS; raised under the Round 6
         * BFS + pre-filter rework — BFS reaches shallow entry bars
         * before deep content at any size, and the pre-filter makes
         * each visit cheap, so the bound now only stops pathological
         * trees.
         */
        private const val MAX_WALK_VISITED_NODES = 4096

        /** P0-WHATSAPP: delay before the one deferred late-focus re-check. */
        private const val DEFER_RECHECK_MS = 400L
    }
}
