package com.flowdictation.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.widget.TextViewCompat
import com.google.android.material.button.MaterialButton
import kotlin.math.hypot

/**
 * Pure chip/disc decisions for the bubble (W5: SEED-4, COPY-5, COPY-7).
 *
 * This is the JVM-testable seam for the outcome chip: which chip a finished
 * take gets, what it says, whether it offers Undo, whether the M6 disc may
 * draw its DELIVERED check for it, and on which bubble surfaces the disc
 * stays visible. [BubbleManager] feeds it the facts it holds (inserted
 * text, the discard Undo deadline, the short-discard flag) and renders the
 * answer; the Android-bound rendering itself is gated on device.
 */
internal object BubbleChipPolicy {

    /** The outcome a chip can report. */
    enum class Chip {
        /** Insertion read back and confirmed, cursor included. */
        INSERTED,
        /** COPY-7: insertion read back, cursor position not confirmed. */
        INSERTED_CURSOR_UNCONFIRMED,
        /** COPY-5: discarded, audio kept, Undo offered for a few seconds. */
        DISCARDED_WITH_UNDO,
        /** COPY-5: discarded with nothing kept (too-short take); no Undo. */
        DISCARDED_WITHOUT_UNDO,
        /** C6 (Round 15): copied instead of inserted; wording is CopiedOutcomeChipPolicy's. */
        COPIED,
        /** D6 (Round 15): a capture start failed for a service-side reason; wording is BubbleFailurePresentation's. */
        FAILURE,
    }

    /** The bubble surfaces, mirroring BubbleManager's modes by name. */
    enum class Surface { IDLE, ROW, WORKING, CHIP, OFFER }

    // COPY-5 / COPY-7: the exact chip wording lives here so the JVM tests
    // pin it. The plain inserted label still comes from resources.
    const val INSERTED_CURSOR_UNCONFIRMED_LABEL = "Inserted. Check the cursor."
    const val DISCARDED_WITH_UNDO_LABEL = "Discarded. Undo ends in a few seconds."
    const val DISCARDED_WITHOUT_UNDO_LABEL = "Discarded."

    /**
     * Which chip the current facts earn, in priority order: an insertion
     * (the newest result) beats a discard offer, and a kept discard with a
     * live Undo deadline beats the short-discard confirmation.
     */
    fun chipFor(
        insertedTextPresent: Boolean,
        cursorUnconfirmed: Boolean,
        discardUndoOffered: Boolean,
        shortDiscard: Boolean,
        // C6: a copied outcome is a real outcome of the newest take, but
        // it never outranks the insertion/discard facts above.
        copiedOutcomePresent: Boolean = false,
        // D6: a service-side start failure is the weakest claim on the
        // chip — any real outcome of a take beats it.
        failurePresent: Boolean = false,
    ): Chip? = when {
        insertedTextPresent && cursorUnconfirmed -> Chip.INSERTED_CURSOR_UNCONFIRMED
        insertedTextPresent -> Chip.INSERTED
        discardUndoOffered -> Chip.DISCARDED_WITH_UNDO
        shortDiscard -> Chip.DISCARDED_WITHOUT_UNDO
        copiedOutcomePresent -> Chip.COPIED
        failurePresent -> Chip.FAILURE
        else -> null
    }

    /** Undo is offered on every chip except the nothing-kept discard. */
    fun showsUndo(chip: Chip?): Boolean =
        chip == Chip.INSERTED || chip == Chip.INSERTED_CURSOR_UNCONFIRMED ||
            chip == Chip.DISCARDED_WITH_UNDO

    /**
     * SEED-4 / COPY-7: the DELIVERED check may be drawn only for a fully
     * verified insertion. A cursor-unconfirmed insertion is not verified,
     * and a discard never is.
     */
    fun isVerifiedInserted(chip: Chip?): Boolean = chip == Chip.INSERTED

    /**
     * SEED-4: the disc stays visible in WORKING (so THINKING can render)
     * and in CHIP (so DELIVERED can render), as it already did in IDLE and
     * ROW. The dictionary OFFER keeps hiding it, as today.
     */
    fun discVisible(surface: Surface): Boolean = surface != Surface.OFFER

    /**
     * COPY-5: a locally sent discard that reached IDLE with no Undo
     * offered and no insertion on screen was a discard that kept nothing
     * (the service keeps audio only at or above its minimum take length),
     * so it earns the no-Undo "Discarded." chip.
     */
    fun shortDiscardChipApplies(
        localDiscardPending: Boolean,
        discardUndoOffered: Boolean,
        insertedTextPresent: Boolean,
    ): Boolean = localDiscardPending && !discardUndoOffered && !insertedTextPresent
}

/**
 * The Wren floating microphone (2.2, "Compact Done"): a 56 dp disc that unfolds into a
 * 200 x 56 dp row [discard | Done | live disc] while listening, without the disc ever
 * moving. The row unfolds away from the screen edge and mirrors at the left edge.
 *
 * - Idle taps/holds keep the 2.1 behaviour (mic opens on touch-down; release before
 *   300 ms latches hands-free; a held release finishes; an idle drag moves silently).
 * - While listening hands-free, a short tap on the live disc finishes, a 400 ms hold
 *   pauses (and stays paused), and a drag moves the row keeping the take.
 * - After the mic closes, Transcribing replaces the row; a verified insertion or an
 *   explicit discard shows a chip with a guarded Undo. Since W5 (SEED-4) the disc
 *   stays visible beside the working pill and the chip, so the M6 THINKING orbit
 *   and the verified-only DELIVERED check render on the bubble as well.
 *
 * Window is content-sized, non-focusable and not touch-modal; nothing is resized,
 * moved or swapped under a held finger. All methods run on the main thread;
 * dictation itself lives in [DictationService].
 */
class BubbleManager(private val appContext: Context) : DictationListener {

    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())

    /** The one place the bubble's themed context is made: the saved colour scheme. */
    private fun bubbleThemedContext(): Context = WrenScheme.themedContext(appContext)

    private fun bubbleInflater() = LayoutInflater.from(bubbleThemedContext())
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
    private val controls = BubbleControlsPrefs(appContext)
    private val prefs = Prefs(appContext)
    private val modelImportRepository = ModelImportRepository(appContext)

    private var collapsed: View? = null
    private var expanded: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var micButton: LiveDiscView? = null
    private var touchTarget: FrameLayout? = null
    private var pill: LinearLayout? = null
    private var pillSpacer: Space? = null
    private var discardButton: ImageButton? = null
    private var doneButton: MaterialButton? = null
    private var workingPill: LinearLayout? = null
    private var workingLabel: TextView? = null
    private var workingContent: LinearLayout? = null
    private var chip: LinearLayout? = null
    private var chipLabel: TextView? = null
    private var undoButton: MaterialButton? = null
    private var offerChip: LinearLayout? = null
    private var offerLabel: TextView? = null
    private var offerAddButton: MaterialButton? = null
    private var offerDismissButton: ImageButton? = null
    private var resizeHint: TextView? = null
    // wC live preview: the compact strip under the disc in the recording
    // row, plus whether it is currently shown (drives modeHeightPx).
    private var livePreviewLabel: TextView? = null
    private var livePreviewShown = false

    private enum class BubbleMode { IDLE, ROW, WORKING, CHIP, OFFER }

    private var mode = BubbleMode.IDLE
    // W5 (SEED-4/COPY-5/COPY-7): the chip kind is BubbleChipPolicy's, so the
    // selection, wording, Undo and DELIVERED-check decisions stay testable.
    private var chipKind: BubbleChipPolicy.Chip? = null
    private var mirrored = false
    private var paused = false
    private var quiet = false
    var onPause: () -> Unit = {}
    var onResume: () -> Unit = {}

    fun setPaused(value: Boolean) {
        paused = value && DictationEvents.state == DictState.RECORDING
        if (paused) setQuiet(false)
        syncVisual(DictationEvents.state)
    }

    fun setQuiet(value: Boolean) {
        // Loudness hints are out of scope for the 2.2 bubble; the level bars show input.
        quiet = value && !paused && DictationEvents.state == DictState.RECORDING
    }

    private var resizeMode = false
    private var pinchDistancePx = 0f
    private var pinchStartSizeDp = BubbleSizePolicy.DEFAULT_DP
    private var didPinch = false
    private var collapsedAnchor: Pair<Int, Int>? = null
    private var bubbleCenterX: Int? = null
    private val savedAnchors = mutableMapOf<Boolean, Pair<Int, Int>>()

    /**
     * A15 (Round 15): [savedAnchors] persists to Prefs per mode, so an
     * upgrade or process death no longer resets the user's parked
     * bubble to the default dock. Restored lazily on the first show()
     * of each mode, re-clamped to the current display by
     * [BubbleAnchorPersistence]; every in-memory save writes through.
     */
    private val restoredAnchorModes = mutableSetOf<Boolean>()

    private fun restoreAnchorIfNeeded(forAutomatic: Boolean) {
        if (!restoredAnchorModes.add(forAutomatic)) return
        if (savedAnchors.containsKey(forAutomatic)) return
        val stored = if (forAutomatic) prefs.bubbleAnchorAutomatic else prefs.bubbleAnchorManual
        val metrics = appContext.resources.displayMetrics
        BubbleAnchorPersistence.restore(
            stored, metrics.widthPixels, metrics.heightPixels, discPx(),
        )?.let { savedAnchors[forAutomatic] = it }
    }

    private fun saveAnchor(forAutomatic: Boolean, anchor: Pair<Int, Int>) {
        savedAnchors[forAutomatic] = anchor
        if (forAutomatic) prefs.bubbleAnchorAutomatic = anchor
        else prefs.bubbleAnchorManual = anchor
    }

    private var automatic = false
    private var keyboardTop: Int? = null
    private var previewSizeDp: Int? = null
    private val tapSequence = BubbleTapSequence()
    private val resizeModeTimeout = Runnable { exitResizeMode() }

    // Guards one finish (or discard) per take, however it was asked for.
    private var endSent = false
    private var insertedChipText: String? = null
    // COPY-7: true when the insertion on the chip was read back but its
    // cursor position was not confirmed. Set through
    // onCursorUnconfirmedAutoResult (wired from the service via
    // DictationEvents.emitAutoResultCursorUnconfirmed).
    private var insertedCursorUnconfirmed = false
    private var insertedExpiresAtMs = 0L
    // B9 (Round 15): reader-extension counters for the ChipDwellPolicy
    // decisions (the policy caps extensions; the runnables count).
    private var insertedExtensionsUsed = 0
    private var shortDiscardExtensionsUsed = 0
    private var discardExtensionsUsed = 0
    private var offerExtensionsUsed = 0
    // C6 (Round 15): the copied-outcome chip's facts. The expiry is the
    // clipboard copy's own 60 s clear deadline; the label's window line
    // counts down to it.
    private var copiedChipReason: CopiedReason? = null
    private var copiedChipExpiresAtMs = 0L
    // D6 (Round 15): the service-side failure chip's facts.
    private var failureChipMessage: String? = null
    private var failureChipActionLabel: String? = null
    private var failureChipExpiresAtMs = 0L
    // D5: the revocation chip's tap opens the app settings page; the
    // D6 service chip's tap opens Pellin itself.
    private var failureChipOpensAppSettings = false
    // D6/D5 (Round 15): whether the most recent bubble-initiated start
    // reached RECORDING, and whether any take this session has (which
    // proves the mic permission was granted at session start).
    private var lastBubbleStartReachedRecording = true
    private var micGrantedAtSessionStart = false
    // B1 (Round 15): the mirrored exit animator for hide().
    private var exitAnimator: android.animation.ValueAnimator? = null
    // B2/B3 (Round 15): release-velocity tracking + the edge-settle animator.
    private val velocityTracker = BubbleVelocityTracker()
    private var settleAnimator: android.animation.ValueAnimator? = null
    private var settleVelocityPxPerSec = 0f
    // B11 (Round 15): the pressed-state animator.
    private var pressedAnimator: android.animation.ValueAnimator? = null
    // B5: set when a settle flight is cancelled by a grab, so the
    // flight's end listener does not snap the bubble to the edge.
    private var settleGrabbed = false
    // D-M1 (Round 15): the idle-collapse (quiet dock) state.
    private var restSinceMs = 0L
    private var collapsedQuiet = false
    private var idleCollapseAnimator: android.animation.ValueAnimator? = null
    // BUG-3: the review card's current text. expand() overwrites this on
    // every call and the card's listeners read it, never a captured
    // parameter, so a second result cannot leave the buttons acting on
    // the first result's words.
    private var expandedText: String? = null
    // COPY-5: a discard this bubble sent, and whether its DISCARDING state
    // has been seen, so reaching IDLE can tell a kept discard (Undo was
    // offered) from a too-short one that kept nothing (no chip today).
    private var localDiscardPending = false
    private var localDiscardSawDiscarding = false
    private var shortDiscardExpiresAtMs = 0L
    // BUG-4: set while the window-failure cleanup runs, so a second
    // failure raised by that cleanup cannot re-enter it.
    private var windowFailureHandling = false
    private val insertedChipCheck = object : Runnable {
        override fun run() {
            if (insertedChipText == null) return
            val now = SystemClock.uptimeMillis()
            // B9: the one expiry path — every number and the decision
            // itself come from ChipDwellPolicy.
            when (ChipDwellPolicy.expiryDecision(now, insertedExpiresAtMs, chipBeingRead(), insertedExtensionsUsed)) {
                ChipDwellPolicy.ExpiryDecision.WAIT -> {
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, insertedExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXTEND -> {
                    insertedExpiresAtMs = ChipDwellPolicy.extendedExpiry(insertedExpiresAtMs)
                    insertedExtensionsUsed++
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, insertedExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXPIRE -> Unit
            }
            insertedChipText = null
            insertedCursorUnconfirmed = false
            insertedExtensionsUsed = 0
            AutoInputBridge.clearInsertion()
            syncVisual(DictationEvents.state)
        }
    }
    // COPY-5: the no-Undo discarded chip's own expiry. Nothing is kept, so
    // there is no service window to extend; a chip being read aloud only
    // extends this local deadline, mirroring the inserted chip's rule.
    private val shortDiscardChipCheck = object : Runnable {
        override fun run() {
            if (shortDiscardExpiresAtMs == 0L) return
            val now = SystemClock.uptimeMillis()
            // B9: same ChipDwellPolicy expiry path as every chip.
            val beingRead = chipKind == BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO &&
                mode == BubbleMode.CHIP && chipBeingRead()
            when (ChipDwellPolicy.expiryDecision(now, shortDiscardExpiresAtMs, beingRead, shortDiscardExtensionsUsed)) {
                ChipDwellPolicy.ExpiryDecision.WAIT -> {
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, shortDiscardExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXTEND -> {
                    shortDiscardExpiresAtMs = ChipDwellPolicy.extendedExpiry(shortDiscardExpiresAtMs)
                    shortDiscardExtensionsUsed++
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, shortDiscardExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXPIRE -> Unit
            }
            shortDiscardExpiresAtMs = 0L
            shortDiscardExtensionsUsed = 0
            syncVisual(DictationEvents.state)
        }
    }
    private val discardChipCheck = object : Runnable {
        override fun run() {
            val expires = DictationEvents.discardUndoExpiresAtMs
            if (expires == 0L) return
            val now = SystemClock.uptimeMillis()
            if (now < expires) {
                main.postDelayed(this, expires - now)
                return
            }
            // B9: the DECISION is ChipDwellPolicy's (extend only while
            // being read, capped — the round's flagged behaviour change:
            // extensions used to be unbounded). The service window stays
            // authoritative for the Undo itself, so an EXTEND still goes
            // through the service intent that extends it.
            val beingRead = chipKind == BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO &&
                mode == BubbleMode.CHIP && chipBeingRead()
            if (ChipDwellPolicy.expiryDecision(now, expires, beingRead, discardExtensionsUsed) ==
                ChipDwellPolicy.ExpiryDecision.EXTEND
            ) {
                try {
                    appContext.startService(DictationService.extendDiscardUndoIntent(appContext))
                } catch (_: Exception) {
                }
                discardExtensionsUsed++
                main.postDelayed(this, ChipDwellPolicy.READER_EXTEND_MS)
                return
            }
            discardExtensionsUsed = 0
            syncVisual(DictationEvents.state)
        }
    }

    private fun chipBeingRead(): Boolean =
        chip?.isAccessibilityFocused == true ||
            undoButton?.isAccessibilityFocused == true ||
            chipLabel?.isAccessibilityFocused == true

    // C6 (Round 15): the copied chip lives until the clipboard copy's
    // own clear deadline; while it lives, a 1 s tick refreshes the
    // label's paste-window line through syncVisual.
    private val copiedChipCheck = object : Runnable {
        override fun run() {
            if (copiedChipExpiresAtMs == 0L) return
            val now = SystemClock.uptimeMillis()
            if (now >= copiedChipExpiresAtMs) {
                copiedChipExpiresAtMs = 0L
                copiedChipReason = null
                syncVisual(DictationEvents.state)
                return
            }
            syncVisual(DictationEvents.state)
            main.postDelayed(this, 1_000L)
        }
    }

    // D6 (Round 15): the failure chip's expiry — a plain dwell on the
    // recommended window; a screen reader holding it extends it once
    // per check, the B9 pattern, counted locally.
    private var failureExtensionsUsed = 0
    private val failureChipCheck = object : Runnable {
        override fun run() {
            if (failureChipExpiresAtMs == 0L) return
            val now = SystemClock.uptimeMillis()
            val beingRead = chipKind == BubbleChipPolicy.Chip.FAILURE &&
                mode == BubbleMode.CHIP && chipBeingRead()
            when (ChipDwellPolicy.expiryDecision(now, failureChipExpiresAtMs, beingRead, failureExtensionsUsed)) {
                ChipDwellPolicy.ExpiryDecision.WAIT -> {
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, failureChipExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXTEND -> {
                    failureChipExpiresAtMs = ChipDwellPolicy.extendedExpiry(failureChipExpiresAtMs)
                    failureExtensionsUsed++
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, failureChipExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXPIRE -> Unit
            }
            failureChipExpiresAtMs = 0L
            failureChipMessage = null
            failureChipActionLabel = null
            failureChipOpensAppSettings = false
            failureExtensionsUsed = 0
            syncVisual(DictationEvents.state)
        }
    }

    // -- Dictionary offer -----------------------------------------------------
    // A word the user corrected (or keeps typing) is offered a dictionary
    // entry on a chip of its own, after any insertion chip has had its
    // moment: the offer outlives the Undo window, but never interrupts a
    // take, and the policy behind it (DictionaryPromptPolicy) makes it rare.

    private var pendingOffer: VocabularySuggestion? = null
    private var offerExpiresAtMs = 0L
    private val offerCheck = object : Runnable {
        override fun run() {
            if (pendingOffer == null) return
            val now = SystemClock.uptimeMillis()
            // B9: same ChipDwellPolicy expiry path as every chip.
            when (ChipDwellPolicy.expiryDecision(now, offerExpiresAtMs, offerBeingRead(), offerExtensionsUsed)) {
                ChipDwellPolicy.ExpiryDecision.WAIT -> {
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, offerExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXTEND -> {
                    offerExpiresAtMs = ChipDwellPolicy.extendedExpiry(offerExpiresAtMs)
                    offerExtensionsUsed++
                    main.postDelayed(this, ChipDwellPolicy.checkDelayMs(now, offerExpiresAtMs))
                    return
                }
                ChipDwellPolicy.ExpiryDecision.EXPIRE -> Unit
            }
            // Fading unanswered is neither an acceptance nor a dismissal:
            // the word stays claimed (once per word, ever) and no cooldown runs.
            pendingOffer = null
            offerExtensionsUsed = 0
            DictionaryOfferBridge.clear()
            syncVisual(DictationEvents.state)
        }
    }
    private val offerListener: () -> Unit = {
        val offer = DictionaryOfferBridge.pending
        if (offer != null && offer != pendingOffer) {
            pendingOffer = offer
            offerExtensionsUsed = 0
            // B9: the offer's base dwell comes from ChipDwellPolicy
            // (30 s fixed window; a longer accessibility recommendation wins).
            offerExpiresAtMs = ChipDwellPolicy.expiresAtMs(
                ChipDwellPolicy.Kind.DICTIONARY_OFFER,
                SystemClock.uptimeMillis(),
                UndoTiming.recommendedWindowMs(appContext),
            )
            main.removeCallbacks(offerCheck)
            main.postDelayed(offerCheck, ChipDwellPolicy.checkDelayMs(SystemClock.uptimeMillis(), offerExpiresAtMs))
        } else if (offer == null && pendingOffer != null) {
            pendingOffer = null
            main.removeCallbacks(offerCheck)
        }
        syncVisual(DictationEvents.state)
    }

    private fun offerBeingRead(): Boolean =
        offerChip?.isAccessibilityFocused == true ||
            offerLabel?.isAccessibilityFocused == true ||
            offerAddButton?.isAccessibilityFocused == true ||
            offerDismissButton?.isAccessibilityFocused == true

    private fun onDictionaryOfferAccepted() {
        val offer = pendingOffer ?: return
        pendingOffer = null
        main.removeCallbacks(offerCheck)
        DictionaryOfferBridge.clear()
        // Same write the in-app suggestion dialog makes: the term, with the
        // heard form kept as an alias so the next dictation lands it.
        Thread {
            runCatching {
                val store = VocabularyStore(appContext)
                val previous = store.load().firstOrNull { it.term.equals(offer.term, true) }
                store.upsert(VocabularyEntry(
                    previous?.term ?: offer.term,
                    (previous?.aliases.orEmpty() + offer.heard).distinct(),
                    previous?.boost ?: 1.5,
                ))
            }.onSuccess {
                main.post {
                    Toast.makeText(appContext, R.string.vocabulary_added, Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                // COPY-3: a failed add must not look like a missed success.
                // The chip is already dismissed, so the failure is said out
                // loud, with the in-app route that can still add the word.
                main.post {
                    Toast.makeText(
                        appContext,
                        "Could not add the word. Open Pellin, then Settings, then Vocabulary to add it.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
        syncVisual(DictationEvents.state)
    }

    private fun onDictionaryOfferDismissed() {
        val offer = pendingOffer ?: return
        pendingOffer = null
        main.removeCallbacks(offerCheck)
        DictionaryOfferBridge.clear()
        // Remembered, and it starts the all-words cooldown.
        val promptPrefs = Prefs(appContext)
        promptPrefs.saveDictionaryPromptState(DictionaryPromptPolicy.markDismissed(
            promptPrefs.dictionaryPromptState(), offer.term, System.currentTimeMillis(),
        ))
        syncVisual(DictationEvents.state)
    }

    private fun dp(value: Int) = (value * appContext.resources.displayMetrics.density).toInt()
    private fun discDp(): Int =
        BubbleSizePolicy.clamp(previewSizeDp ?: controls.bubbleSizeDp).coerceIn(MIN_DISC_DP, MAX_DISC_DP)
    private fun discPx(): Int = dp(discDp())
    private fun rowWidthPx(): Int = discPx() + dp(ROW_EXTRA_DP)

    val isShowing: Boolean
        get() = collapsed != null || expanded != null

    fun canShow(): Boolean = Settings.canDrawOverlays(appContext)

    @SuppressLint("InflateParams")
    fun show(autoInput: Boolean = false, keyboardTop: Int? = null): Boolean {
        // B1 (Round 15): a show during the exit animation cancels it and
        // restores the disc — the bubble never tears down under a re-show.
        exitAnimator?.cancel()
        exitAnimator = null
        collapsed?.let { it.scaleX = 1f; it.scaleY = 1f; it.alpha = 1f }
        if (automatic != autoInput && isShowing) hide()
        automatic = autoInput
        restoreAnchorIfNeeded(autoInput)
        this.keyboardTop = if (autoInput) keyboardTop else null
        if (!canShow()) return false
        if (collapsed != null || expanded != null) {
            refreshSize()
            return true
        }
        DictationEvents.register(this)
        DictionaryOfferBridge.addListener(offerListener)
        DictionaryOfferBridge.pending?.let { offerListener() }
        val p = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            if (autoInput) {
                flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            }
            format = PixelFormat.TRANSLUCENT
            gravity = Gravity.START or Gravity.TOP
            bubbleCenterX = savedAnchors[automatic]?.first
                ?: (appContext.resources.displayMetrics.widthPixels - dp(36))
            x = bubbleCenterX!! - discPx() / 2
            y = if (autoInput) dp(72) else
                (appContext.resources.displayMetrics.heightPixels - dp(160)).coerceAtLeast(dp(72))
            savedAnchors[automatic]?.let { (_, savedY) -> y = savedY }
        }
        mirrored = (bubbleCenterX ?: 0) < appContext.resources.displayMetrics.widthPixels / 2
        val view = bubbleInflater().inflate(R.layout.bubble_collapsed, null) as FrameLayout
        configureCollapsed(view)
        attachGestureHandlers()
        try {
            windowManager.addView(view, p)
        } catch (_: RuntimeException) {
            DictationEvents.unregister(this)
            clearCollapsedRefs()
            return false
        }
        collapsed = view
        params = p
        view.addOnLayoutChangeListener { _, _, _, _, _, oldLeft, oldTop, oldRight, oldBottom ->
            if ((oldRight - oldLeft) != view.width || (oldBottom - oldTop) != view.height) constrainPlacement()
        }
        constrainPlacement()
        hideActiveUntilIdle = false
        syncVisual(DictationEvents.state)
        animateArrival(view)
        return true
    }

    /**
     * Arrival (motion spec v2): the bubble springs in from scale 0.9 with a
     * single soft overshoot to 1.045 over ~450 ms — never from scale 0.
     * The keyframe curve is [M6MotionPolicy.arrivalScale] (the spec pop
     * curve's entrance segment); only scale and opacity move. Reduced
     * motion skips it entirely: the bubble simply appears.
     */
    private var arrivalAnimator: android.animation.ValueAnimator? = null

    private fun animateArrival(view: View) {
        if (LiveMotion.reduced(appContext)) return
        arrivalAnimator?.cancel()
        view.post {
            if (collapsed !== view) return@post
            val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = M6MotionPolicy.ARRIVAL_DURATION_MS
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { anim ->
                    if (view.width > 0) {
                        view.pivotX = view.width / 2f
                        view.pivotY = view.height / 2f
                    }
                    val p = anim.animatedFraction
                    val scale = M6MotionPolicy.arrivalScale(p)
                    view.scaleX = scale
                    view.scaleY = scale
                    view.alpha = (p / 0.44f).coerceIn(0f, 1f)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        view.scaleX = 1f
                        view.scaleY = 1f
                        view.alpha = 1f
                    }
                    override fun onAnimationCancel(animation: android.animation.Animator) {
                        view.scaleX = 1f
                        view.scaleY = 1f
                        view.alpha = 1f
                    }
                })
            }
            arrivalAnimator = animator
            animator.start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachGestureHandlers() {
        touchTarget?.setOnTouchListener { v, event -> onBubbleTouch(v, event) }
        touchTarget?.setOnClickListener { acceptTap() }
    }

    /**
     * B1 (Round 15): hide() is now a gate — the actual teardown lives in
     * [hideNow], reached when the mirrored exit animation ends (or
     * immediately when nothing is on screen to animate). The exit is
     * the arrival reversed in spirit: scale eases from the CURRENT
     * scale toward 0.92× (never 0) and alpha to 0 over 180 ms; reduced
     * motion crossfades at the final scale over 120 ms.
     */
    fun hide() {
        arrivalAnimator?.cancel()
        arrivalAnimator = null
        val view = collapsed ?: expanded
        if (view == null) {
            hideNow()
            return
        }
        val fromScale = view.scaleX
        val fromAlpha = view.alpha
        val reduced = LiveMotion.reduced(appContext)
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (reduced) M6MotionPolicy.REDUCED_EXIT_DURATION_MS
            else M6MotionPolicy.EXIT_DURATION_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val elapsed = (anim.animatedFraction *
                    (if (reduced) M6MotionPolicy.REDUCED_EXIT_DURATION_MS
                    else M6MotionPolicy.EXIT_DURATION_MS)).toLong()
                val progress = M6MotionPolicy.exitProgress(elapsed)
                if (reduced) {
                    view.scaleX = M6MotionPolicy.exitScaleReduced(fromScale)
                    view.scaleY = M6MotionPolicy.exitScaleReduced(fromScale)
                } else {
                    val s = M6MotionPolicy.exitScale(progress, fromScale)
                    view.scaleX = s
                    view.scaleY = s
                }
                view.alpha = M6MotionPolicy.exitAlpha(progress, fromAlpha)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    exitAnimator = null
                    hideNow()
                }
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    // A cancel is a re-show (show() restores the disc),
                    // never a teardown.
                    exitAnimator = null
                }
            })
        }
        exitAnimator = animator
        animator.start()
    }

    private fun hideNow() {
        if (resizeMode) exitResizeMode()
        if (earlyStart) commandCancel()
        earlyStart = false
        hideActiveUntilIdle = false
        pauseFired = false
        touchActive = false
        params?.let { p -> saveAnchor(automatic, (bubbleCenterX ?: (p.x + (collapsed?.width ?: 0) / 2)) to (collapsedAnchor?.second ?: p.y)) }
        DictationEvents.unregister(this)
        DictionaryOfferBridge.removeListener(offerListener)
        pendingOffer = null
        main.removeCallbacksAndMessages(null)
        removeView(collapsed)
        removeView(expanded)
        collapsed = null
        expanded = null
        params = null
        clearCollapsedRefs()
        collapsedAnchor = null
        bubbleCenterX = null
        insertedChipText = null
        insertedCursorUnconfirmed = false
        expandedText = null
        localDiscardPending = false
        localDiscardSawDiscarding = false
        shortDiscardExpiresAtMs = 0L
        chipKind = null
        // Round 15: the new surfaces die with the bubble too.
        copiedChipExpiresAtMs = 0L
        copiedChipReason = null
        failureChipExpiresAtMs = 0L
        failureChipMessage = null
        failureChipActionLabel = null
        settleAnimator?.cancel()
        settleAnimator = null
        pressedAnimator?.cancel()
        pressedAnimator = null
        idleCollapseAnimator?.cancel()
        idleCollapseAnimator = null
        restSinceMs = 0L
        collapsedQuiet = false
        coachMarkView?.let { (collapsed as? FrameLayout)?.removeView(it) }
        coachMarkView = null
    }

    private fun clearCollapsedRefs() {
        micButton = null
        touchTarget = null
        pill = null
        pillSpacer = null
        discardButton = null
        doneButton = null
        workingPill = null
        workingLabel = null
        workingContent = null
        chip = null
        chipLabel = null
        undoButton = null
        offerChip = null
        offerLabel = null
        offerAddButton = null
        offerDismissButton = null
        resizeHint = null
        livePreviewLabel = null
        livePreviewShown = false
    }

    // -- View construction ---------------------------------------------------

    private fun themedColor(attr: Int): Int {
        val value = TypedValue()
        bubbleThemedContext().theme.resolveAttribute(attr, value, true)
        return value.data
    }

    private fun controlFeedback() = RippleDrawable(
        ColorStateList.valueOf(0x28141619), null,
        GradientDrawable().apply {
            setColor(android.graphics.Color.WHITE)
            cornerRadius = dp(12).toFloat()
        },
    )

    private fun configureCollapsed(root: FrameLayout) {
        val themed = bubbleThemedContext()
        val discSize = discPx()
        val side = if (mirrored) Gravity.START else Gravity.END

        val disc = LiveDiscView(themed)
        disc.id = R.id.bubble_mic
        micButton = disc
        val target = FrameLayout(themed).apply {
            id = R.id.bubble_touch_target
            isClickable = true
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = themed.getString(R.string.bubble_start)
            addView(disc, FrameLayout.LayoutParams(discSize, discSize, Gravity.CENTER))
            layoutParams = FrameLayout.LayoutParams(discSize, discSize, side or Gravity.TOP)
        }
        touchTarget = target
        installAccessibilityActions(target)

        val pillBg = BubbleAppearanceDrawable(themed, BubbleAppearanceDrawable.Kind.SHELL)
        val row = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(rowWidthPx(), discSize, side or Gravity.TOP)
        }
        pill = row
        discardButton = AppCompatImageButton(themed).apply {
            setImageResource(R.drawable.wi_close)
            imageTintList = ColorStateList.valueOf(themed.getColor(R.color.wren_float_outline))
            background = BubbleAppearanceDrawable(themed, BubbleAppearanceDrawable.Kind.DISCARD)
            foreground = controlFeedback()
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            val pad = dp(13)
            setPadding(pad, pad, pad, pad)
            contentDescription = themed.getString(R.string.bubble_discard_action)
            setOnClickListener { discardFromButton() }
        }
        doneButton = MaterialButton(themed).apply {
            text = themed.getString(R.string.bubble_done)
            setIconResource(R.drawable.wi_check)
            iconGravity = MaterialButton.ICON_GRAVITY_TOP
            iconPadding = 0
            iconSize = dp(18)
            val onPrimary = android.graphics.Color.WHITE
            // Custom fill keeps the symbol/label backing opaque in Clear.
            backgroundTintList = null
            background = BubbleAppearanceDrawable(themed, BubbleAppearanceDrawable.Kind.DONE)
            foreground = controlFeedback()
            setTextColor(onPrimary)
            iconTint = ColorStateList.valueOf(onPrimary)
            cornerRadius = dp(12)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, dp(2), 0, dp(2))
            textSize = 14f
            maxLines = 1
            isAllCaps = false
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 10, 14, 1, TypedValue.COMPLEX_UNIT_SP,
            )
            setOnClickListener { finishFromButton() }
        }
        pillSpacer = Space(themed)
        buildPillChildren()

        val working = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = BubbleAppearanceDrawable(themed, BubbleAppearanceDrawable.Kind.SHELL)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(rowWidthPx(), discSize, side or Gravity.TOP)
        }
        val progress = ProgressBar(themed).apply {
            isIndeterminate = !LiveMotion.reduced(themed)
            if (!isIndeterminate) progress = 70
            indeterminateTintList = ColorStateList.valueOf(themed.getColor(R.color.wren_float_outline))
            progressTintList = ColorStateList.valueOf(themed.getColor(R.color.wren_float_outline))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        val workingContents = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            minimumHeight = dp(38)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(12); marginEnd = dp(12) }
            background = BubbleAppearanceDrawable(themed, BubbleAppearanceDrawable.Kind.WORKING_BACKING)
        }
        workingContent = workingContents
        workingContents.addView(progress)
        workingLabel = TextView(themed).apply {
            setTextAppearance(R.style.Wren_Row)
            text = themed.getString(R.string.bubble_transcribing_label)
            setTextColor(themed.getColor(R.color.wren_float_outline))
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 10, 14, 1, TypedValue.COMPLEX_UNIT_SP,
            )
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f,
            ).apply { marginStart = dp(8) }
            gravity = Gravity.CENTER_VERTICAL
        }
        workingContents.addView(workingLabel)
        working.addView(workingContents)
        workingPill = working

        val chipRow = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = themed.getDrawable(R.drawable.bubble_pill)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(208), dp(48), side or Gravity.TOP)
        }
        chipLabel = TextView(themed).apply {
            setTextAppearance(R.style.Wren_Row)
            setPadding(dp(16), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        chipRow.addView(chipLabel)
        undoButton = MaterialButton(themed).apply {
            text = themed.getString(R.string.bubble_undo)
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(WrenColors.accentText(themed))
            cornerRadius = dp(12)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(48))
            setOnClickListener { onUndoClicked() }
        }
        chipRow.addView(undoButton)
        chip = chipRow
        // C6/D6 (Round 15): the copied and failure chips are tap targets
        // (no Undo button on either). Copied → the take in History;
        // failure → Pellin's main screen, where the re-enable path lives.
        chipRow.setOnClickListener {
            when (chipKind) {
                BubbleChipPolicy.Chip.COPIED -> {
                    if (CopiedOutcomeChipPolicy.tapAction() ==
                        CopiedOutcomeChipPolicy.TapAction.OPEN_HISTORY_TAKE
                    ) {
                        try {
                            appContext.startActivity(
                                Intent(appContext, HistoryActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        } catch (_: Exception) {
                        }
                        copiedChipExpiresAtMs = 0L
                        copiedChipReason = null
                        main.removeCallbacks(copiedChipCheck)
                        syncVisual(DictationEvents.state)
                    }
                }
                BubbleChipPolicy.Chip.FAILURE -> {
                    if (failureChipActionLabel != null) {
                        val toAppSettings = failureChipOpensAppSettings
                        failureChipExpiresAtMs = 0L
                        failureChipMessage = null
                        failureChipActionLabel = null
                        failureChipOpensAppSettings = false
                        main.removeCallbacks(failureChipCheck)
                        if (toAppSettings) {
                            try {
                                appContext.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts("package", appContext.packageName, null),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            } catch (_: Exception) {
                                openFlow()
                            }
                        } else {
                            openFlow()
                        }
                        syncVisual(DictationEvents.state)
                    }
                }
                else -> Unit
            }
        }

        // The dictionary offer chip: same pill shape as the outcome chip,
        // wider — it carries a question, an Add button and a dismiss cross.
        val offerRow = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = themed.getDrawable(R.drawable.bubble_pill)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(240), dp(48), side or Gravity.TOP)
        }
        offerLabel = TextView(themed).apply {
            setTextAppearance(R.style.Wren_Row)
            setPadding(dp(16), 0, dp(4), 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        offerRow.addView(offerLabel)
        offerAddButton = MaterialButton(themed).apply {
            text = themed.getString(R.string.vocabulary_add)
            backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(WrenColors.accentText(themed))
            cornerRadius = dp(12)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            setPadding(dp(6), 0, dp(6), 0)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48),
            )
            setOnClickListener { onDictionaryOfferAccepted() }
        }
        offerRow.addView(offerAddButton)
        offerDismissButton = AppCompatImageButton(themed).apply {
            setImageResource(R.drawable.wi_close)
            imageTintList = ColorStateList.valueOf(themed.getColor(R.color.wren_float_outline))
            backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            val pad = dp(11)
            setPadding(pad, pad, pad, pad)
            contentDescription = themed.getString(R.string.dictionary_offer_dismiss)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { onDictionaryOfferDismissed() }
        }
        offerRow.addView(offerDismissButton)
        offerChip = offerRow

        resizeHint = TextView(themed).apply {
            text = "Pinch to resize"
            setTextAppearance(R.style.Wren_Meta)
            gravity = Gravity.CENTER
            setTextColor(WrenColors.ink(themed))
            background = themed.getDrawable(R.drawable.bubble_pill)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            minHeight = dp(32)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                side or Gravity.TOP,
            ).apply { topMargin = discSize + dp(4) }
        }

        // wC live preview strip: one line under the disc, as wide as
        // the recording row (so the window never widens for it), capped
        // text via LivePreviewPolicy.bubbleText plus an end ellipsis as
        // backstop. Hidden unless recording with a non-empty preview
        // (see onLivePreview). It is not touchable and never takes
        // focus; the disc stays topmost via applyMirrorOrder.
        livePreviewLabel = TextView(themed).apply {
            setTextAppearance(R.style.Wren_Meta)
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(WrenColors.ink(themed))
            background = themed.getDrawable(R.drawable.bubble_pill)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                rowWidthPx(), dp(LIVE_PREVIEW_STRIP_HEIGHT_DP),
                side or Gravity.TOP,
            ).apply { topMargin = discSize + dp(4) }
        }

        root.addView(row)
        root.addView(working)
        root.addView(chipRow)
        root.addView(offerRow)
        root.addView(livePreviewLabel)
        root.addView(target)
        root.addView(resizeHint)
        applyMirrorOrder(root)
    }

    private fun buildPillChildren() {
        val row = pill ?: return
        val discard = discardButton ?: return
        val done = doneButton ?: return
        val spacer = pillSpacer ?: return
        row.removeAllViews()
        val discardParams = LinearLayout.LayoutParams(dp(48), dp(48))
        val doneParams = LinearLayout.LayoutParams(dp(72), dp(48))
        if (mirrored) {
            spacer.layoutParams = LinearLayout.LayoutParams(discPx() + dp(8), dp(1))
            discardParams.marginStart = dp(8)
            discardParams.marginEnd = dp(8)
            row.addView(spacer)
            row.addView(done, doneParams)
            row.addView(discard, discardParams)
        } else {
            discardParams.marginStart = dp(8)
            doneParams.marginStart = dp(8)
            spacer.layoutParams = LinearLayout.LayoutParams(dp(8) + discPx(), dp(1))
            row.addView(discard, discardParams)
            row.addView(done, doneParams)
            row.addView(spacer)
        }
    }

    /** Mirrors gravities and pill order; the disc stays the topmost child so the
     * pill can never cover it, and reading order is set explicitly instead. */
    private fun applyMirrorOrder(rootFrame: FrameLayout? = collapsed as? FrameLayout) {
        val root = rootFrame ?: return
        val target = touchTarget ?: return
        val side = if (mirrored) Gravity.START else Gravity.END
        listOf(pill, workingPill, chip, target).forEach { child ->
            val lp = child?.layoutParams as? FrameLayout.LayoutParams ?: return@forEach
            lp.gravity = side or Gravity.TOP
            child.layoutParams = lp
        }
        (resizeHint?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = side or Gravity.TOP
            resizeHint?.layoutParams = lp
        }
        // wC: the preview strip anchors to the same edge as the row.
        (livePreviewLabel?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = side or Gravity.TOP
            livePreviewLabel?.layoutParams = lp
        }
        root.removeView(target)
        root.addView(target)
        val done = doneButton
        val discard = discardButton
        if (done != null && discard != null) {
            if (done.id == View.NO_ID) done.id = View.generateViewId()
            if (discard.id == View.NO_ID) discard.id = View.generateViewId()
            if (mirrored) {
                target.accessibilityTraversalBefore = done.id
                done.accessibilityTraversalBefore = discard.id
                discard.accessibilityTraversalBefore = View.NO_ID
            } else {
                discard.accessibilityTraversalBefore = done.id
                done.accessibilityTraversalBefore = target.id
                target.accessibilityTraversalBefore = View.NO_ID
            }
        }
        buildPillChildren()
        // SEED-4: the reserve sits on the disc's edge, so it flips too.
        applyDiscReserve()
    }

    private fun installAccessibilityActions(target: View) {
        target.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val state = DictationEvents.state
                val ctx = host.context
                if (state == DictState.RECORDING && paused) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_resume, ctx.getString(R.string.bubble_resume_action)))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_done, ctx.getString(R.string.bubble_done)))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_discard, ctx.getString(R.string.bubble_discard_action)))
                } else if (state == DictState.RECORDING) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_pause, ctx.getString(R.string.bubble_pause_action)))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_done, ctx.getString(R.string.bubble_done)))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                        R.id.action_bubble_discard, ctx.getString(R.string.bubble_discard_action)))
                }
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                    R.id.action_bubble_move, ctx.getString(R.string.bubble_move_action)))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
                when (action) {
                    R.id.action_bubble_pause -> {
                        if (DictationEvents.state == DictState.RECORDING && !paused) onPause()
                        return true
                    }
                    R.id.action_bubble_resume -> {
                        if (DictationEvents.state == DictState.RECORDING && paused) onResume()
                        return true
                    }
                    R.id.action_bubble_done -> {
                        finishFromButton()
                        return true
                    }
                    R.id.action_bubble_discard -> {
                        discardFromButton()
                        return true
                    }
                    R.id.action_bubble_move -> {
                        moveToOtherEdge()
                        return true
                    }
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    /** TalkBack Move: sends the disc to the opposite edge at the same height. */
    private fun moveToOtherEdge() {
        val p = params ?: return
        val metrics = appContext.resources.displayMetrics
        val center = bubbleCenterX ?: return
        bubbleCenterX = metrics.widthPixels - center
        mirrored = bubbleCenterX!! < metrics.widthPixels / 2
        saveAnchor(automatic, bubbleCenterX!! to p.y)
        applyMirrorOrder()
        constrainPlacement()
    }

    // -- DictationListener ----------------------------------------------------

    override fun onStateChanged(state: DictState) {
        if (state == DictState.IDLE) hideActiveUntilIdle = false
        if (state == DictState.PREPARING || state == DictState.RECORDING) endSent = false
        if (earlyStart && (state == DictState.PREPARING || state == DictState.RECORDING)) {
            earlyStartSeenActive = true
        }
        if (state == DictState.IDLE && earlyStart && earlyStartSeenActive) {
            earlyStart = false
            holdFired = false
            longPressConsumed = true
            main.removeCallbacks(earlyHold)
            main.removeCallbacks(revealLive)
        }
        if (state != DictState.RECORDING) {
            paused = false
            setQuiet(false)
            // wC: no take, no preview strip — hide it on every exit
            // from RECORDING, whatever the next state is.
            hideLivePreview()
        } else {
            // A new take replaces any outcome chip.
            insertedChipText = null
            insertedCursorUnconfirmed = false
            main.removeCallbacks(insertedChipCheck)
            shortDiscardExpiresAtMs = 0L
            main.removeCallbacks(shortDiscardChipCheck)
            // Round 15: the copied and failure chips are outcome chips
            // too — a new take replaces them as well.
            copiedChipExpiresAtMs = 0L
            copiedChipReason = null
            main.removeCallbacks(copiedChipCheck)
            failureChipExpiresAtMs = 0L
            failureChipMessage = null
            failureChipActionLabel = null
            main.removeCallbacks(failureChipCheck)
            // D6/D5: reaching RECORDING proves this start worked and
            // the mic permission was granted at session start.
            lastBubbleStartReachedRecording = true
            micGrantedAtSessionStart = true
        }
        // COPY-5: resolve a discard this bubble sent. DISCARDING is seen
        // for every discard the service processes (a discard sent during
        // PREPARING is committed through RECORDING first, so it passes
        // through DISCARDING too); a plain cancel shares the state, which
        // is why only a locally sent discard is tracked. At IDLE, a kept
        // discard has already posted its Undo deadline (the service
        // retains the audio before it emits IDLE), so no deadline means
        // nothing was kept — the take was too short — and the no-Undo
        // chip is owed. Without the DISCARDING sighting the pending flag
        // is left alone, so an unrelated IDLE cannot mint the chip.
        if (state == DictState.DISCARDING && localDiscardPending) {
            localDiscardSawDiscarding = true
        }
        if (state == DictState.IDLE && localDiscardPending && localDiscardSawDiscarding) {
            localDiscardPending = false
            localDiscardSawDiscarding = false
            if (BubbleChipPolicy.shortDiscardChipApplies(
                    localDiscardPending = true,
                    discardUndoOffered = DictationEvents.discardUndoExpiresAtMs >
                        SystemClock.uptimeMillis(),
                    insertedTextPresent = insertedChipText != null,
                )
            ) {
                shortDiscardExpiresAtMs = SystemClock.uptimeMillis() +
                    UndoTiming.recommendedWindowMs(appContext)
                main.removeCallbacks(shortDiscardChipCheck)
                main.postDelayed(
                    shortDiscardChipCheck, UndoTiming.recommendedWindowMs(appContext),
                )
            } else {
                shortDiscardExpiresAtMs = 0L
                main.removeCallbacks(shortDiscardChipCheck)
            }
        }
        if (BubbleReviewCardPolicy.shouldCollapseForState(state, expanded != null)) {
            collapse()
        }
        syncVisual(state)
    }

    /**
     * Live preview (Round 4, wC): the only place the bubble draws
     * preview words. Display only — it writes no field the delivery
     * paths read (expandedText, insertedChipText, the chip state), it
     * never calls micButton.setLevel (the M6 disc stays driven by live
     * mic RMS through [onLevel] alone), and it starts no animation:
     * the strip's text and visibility simply change. Shown only while
     * RECORDING with a non-empty preview; any other snapshot (including
     * the empty clear DictationEvents sends when a take leaves
     * RECORDING) hides it. The strip adds its height below the disc via
     * [modeHeightPx] so placement accounts for it.
     */
    override fun onLivePreview(preview: LivePreview) {
        val label = livePreviewLabel ?: return
        if (collapsed == null) return
        val show = LivePreviewPolicy.shouldShow(
            preview, DictationEvents.state == DictState.RECORDING,
        )
        livePreviewShown = show
        label.text = if (show) LivePreviewPolicy.bubbleText(preview.text) else ""
        label.visibility = if (show) View.VISIBLE else View.GONE
        collapsed?.requestLayout()
        constrainPlacement()
    }

    /** wC: hides the preview strip without touching anything else. */
    private fun hideLivePreview() {
        if (!livePreviewShown && livePreviewLabel == null) return
        livePreviewShown = false
        livePreviewLabel?.text = ""
        livePreviewLabel?.visibility = View.GONE
    }

    override fun onLevel(level01: Float) {
        if (collapsed == null) return
        micButton?.setLevel(level01)
    }

    override fun onPaused(paused: Boolean) = setPaused(paused)
    override fun onQuiet(quiet: Boolean) = setQuiet(quiet)

    override fun onResult(text: String, durationMs: Long) {
        if (automatic) return
        expand(text)
    }

    override fun onAutoResult(text: String, durationMs: Long, inserted: Boolean) {
        handleAutoResult(text, inserted, cursorUnconfirmed = false)
    }

    override fun onAutoResultCursorUnconfirmed(text: String, durationMs: Long) {
        onCursorUnconfirmedAutoResult(text, durationMs)
    }

    /**
     * COPY-7: the entry point for a delivery that was verified as
     * inserted but whose cursor position was not confirmed
     * (AutoInputResult.INSERTED_CURSOR_UNCONFIRMED). Its chip reads
     * "Inserted. Check the cursor." and, per the policy, the disc does
     * not draw the DELIVERED check for it. Wired by the root: the service
     * emits DictationEvents.emitAutoResultCursorUnconfirmed for that
     * result, which lands in the override above.
     */
    fun onCursorUnconfirmedAutoResult(text: String, durationMs: Long) {
        handleAutoResult(text, inserted = true, cursorUnconfirmed = true)
    }

    private fun handleAutoResult(text: String, inserted: Boolean, cursorUnconfirmed: Boolean) {
        noteFirstTakeCompleted()
        if (inserted) {
            insertedChipText = text
            insertedCursorUnconfirmed = cursorUnconfirmed
            insertedExtensionsUsed = 0
            // B9: the inserted chips' base dwells come from
            // ChipDwellPolicy (the value is the recommended window —
            // unchanged; the policy now owns the number).
            insertedExpiresAtMs = ChipDwellPolicy.expiresAtMs(
                if (cursorUnconfirmed) ChipDwellPolicy.Kind.INSERTED_CURSOR_UNCONFIRMED
                else ChipDwellPolicy.Kind.INSERTED,
                SystemClock.uptimeMillis(),
                UndoTiming.recommendedWindowMs(appContext),
            )
            main.removeCallbacks(insertedChipCheck)
            main.postDelayed(
                insertedChipCheck,
                ChipDwellPolicy.checkDelayMs(SystemClock.uptimeMillis(), insertedExpiresAtMs),
            )
            syncVisual(DictationEvents.state)
        } else if (expanded != null) {
            // Never a fake "Inserted": an unverified insertion keeps the existing
            // automatic path (the service toasts that the words were copied and are
            // in the app for Review); automatic results never expand a panel.
            collapse()
        }
    }

    override fun onDiscardUndoChanged(expiresAtUptimeMs: Long) {
        main.removeCallbacks(discardChipCheck)
        if (expiresAtUptimeMs > 0) {
            val delay = (expiresAtUptimeMs - SystemClock.uptimeMillis()).coerceAtLeast(0)
            main.postDelayed(discardChipCheck, delay)
        }
        syncVisual(DictationEvents.state)
    }

    /**
     * C6 (Round 15): the copied-outcome chip. The facts land in fields;
     * the chip itself is produced by desiredMode/applyMode like every
     * outcome chip. (In the automatic flow the review card is not up,
     * so no collapse interplay; delivery.copied is only reachable with
     * the accessibility service present.)
     */
    override fun onAutoResultCopied(text: String, durationMs: Long, reason: CopiedReason?) {
        noteFirstTakeCompleted()
        copiedChipReason = reason
        copiedChipExpiresAtMs = SystemClock.uptimeMillis() +
            CopiedOutcomeChipPolicy.PASTE_WINDOW_SECONDS * 1_000L
        main.removeCallbacks(copiedChipCheck)
        main.postDelayed(copiedChipCheck, 1_000L)
        syncVisual(DictationEvents.state)
    }

    override fun onError(message: String) {
        // D6 (Round 15): a bubble-initiated start that never reached
        // RECORDING and failed for a service-side reason gets the
        // truthful chip at the point of failure instead of a bare
        // toast — the same verdict the Settings page renders. Every
        // other error keeps today's toast path untouched.
        val typing = AutomaticTypingPresentation.present(
            AutomaticTypingPresentation.Input(
                prefEnabled = prefs.autoInputEnabled,
                serviceEnabled = AutoInputBridge.isServiceEnabled(appContext),
                overlayGranted = Settings.canDrawOverlays(appContext),
                bubbleEnabled = prefs.bubbleEnabled,
                serviceConnected = AutoInputBridge.connected,
            ),
        )
        val failure = BubbleFailurePresentation.forCaptureFailure(
            typing, captureStarted = lastBubbleStartReachedRecording,
        )
        if (failure.showChip) {
            failureChipMessage = failure.message
            failureChipActionLabel = failure.actionLabel
            failureChipOpensAppSettings = false
            failureExtensionsUsed = 0
            failureChipExpiresAtMs = SystemClock.uptimeMillis() +
                UndoTiming.recommendedWindowMs(appContext)
            main.removeCallbacks(failureChipCheck)
            main.postDelayed(
                failureChipCheck,
                ChipDwellPolicy.checkDelayMs(SystemClock.uptimeMillis(), failureChipExpiresAtMs),
            )
            syncVisual(DictationEvents.state)
            return
        }
        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        // D3-05: an error never collapses the review card — a late error
        // (e.g. the history save after a successful delivery) must not
        // destroy the card holding the delivered text. The card is
        // dismissed by its own actions or by a new take (onStateChanged).
        if (BubbleReviewCardPolicy.shouldCollapseForError(expanded != null)) collapse()
    }

    fun updatePlacement(keyboardTop: Int?) {
        this.keyboardTop = keyboardTop
        refreshSize()
    }

    fun refreshSize() {
        if (collapsed != null) applyDiscSize() else constrainPlacement()
        syncVisual(DictationEvents.state)
    }

    /**
     * SEED-4: the chip's total width. The disc now sits inside the chip at
     * its anchor edge (reserved by [applyDiscReserve]), so the width is
     * the pre-SEED-4 content width plus the disc and a small gap — the
     * label and Undo keep the room they had. The kept-discard chip
     * (COPY-5) gets a wider content area: its label is two lines at the
     * row text size, and must not clip inside the 48 dp chip height.
     */
    private fun chipWidthPx(): Int {
        val contentDp = when (currentChip()) {
            BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO -> 264
            BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO -> 120
            // C6: the copied chip carries its window line too.
            BubbleChipPolicy.Chip.COPIED -> 264
            // D6: the failure chip carries the truth plus its action.
            BubbleChipPolicy.Chip.FAILURE -> 264
            else -> 208
        }
        return dp(contentDp) + discPx() + dp(4)
    }

    private fun modeWidthPx(): Int = when (mode) {
        BubbleMode.ROW, BubbleMode.WORKING -> rowWidthPx()
        BubbleMode.CHIP -> chipWidthPx()
        BubbleMode.OFFER -> dp(240)
        BubbleMode.IDLE -> touchTarget?.layoutParams?.width?.takeIf { it > 0 } ?: discPx()
    }

    private fun modeHeightPx(): Int = when (mode) {
        // SEED-4: with the disc visible beside it, a chip is as tall as
        // the disc when the disc is the taller of the two.
        BubbleMode.CHIP -> maxOf(dp(48), discPx())
        BubbleMode.OFFER -> dp(48)
        BubbleMode.IDLE -> touchTarget?.layoutParams?.height?.takeIf { it > 0 } ?: discPx()
        // wC: in ROW the preview strip hangs below the disc, so the
        // window is taller by the strip plus its gap while it is shown.
        BubbleMode.ROW -> discPx() +
            if (livePreviewShown) dp(LIVE_PREVIEW_STRIP_HEIGHT_DP + 4) else 0
        BubbleMode.WORKING -> discPx()
    }

    private fun discCenterInWindow(contentWidth: Int): Int {
        // Pure anchor geometry (the disc is centred in its container, which sits
        // flush at the anchor edge in every mode); measured frames lag a layout
        // pass behind mode changes and must never move the anchor.
        val targetWidth = touchTarget?.layoutParams?.width?.takeIf { it > 0 } ?: discPx()
        return if (mirrored) targetWidth / 2 else contentWidth - targetWidth / 2
    }

    private fun constrainPlacement() {
        val view = collapsed ?: return
        val p = params ?: return
        val metrics = appContext.resources.displayMetrics
        // Deterministic mode sizes, never stale measured sizes: a not-yet-relaid-out
        // width used to clamp the window and permanently shift the disc anchor.
        val contentWidth = modeWidthPx()
        val contentHeight = modeHeightPx()
        val centerOffset = discCenterInWindow(contentWidth)
        val center = bubbleCenterX ?: (p.x + centerOffset)
        p.x = (center - centerOffset).coerceIn(
            dp(12), (metrics.widthPixels - contentWidth - dp(12)).coerceAtLeast(dp(12)),
        )
        bubbleCenterX = p.x + centerOffset
        val bottom = keyboardTop ?: metrics.heightPixels
        p.y = BubbleSizePolicy.topForContent(p.y, contentHeight, bottom, dp(72), dp(12))
        // BUG-4: updateViewLayout on a window the system has removed
        // throws; degrade off through hide() instead of crashing.
        try {
            windowManager.updateViewLayout(view, p)
        } catch (_: RuntimeException) {
            onWindowFailure()
        }
    }

    // -- Visual state -----------------------------------------------------------

    /** W5: the chip the facts currently on hand earn, or none. */
    private fun currentChip(): BubbleChipPolicy.Chip? {
        val now = SystemClock.uptimeMillis()
        return BubbleChipPolicy.chipFor(
            insertedTextPresent = insertedChipText != null,
            cursorUnconfirmed = insertedCursorUnconfirmed,
            discardUndoOffered = DictationEvents.discardUndoExpiresAtMs > now,
            shortDiscard = shortDiscardExpiresAtMs > now,
            // C6: the copied chip applies only while its window lives.
            copiedOutcomePresent = CopiedOutcomeChipPolicy.chipApplies(
                copied = copiedChipExpiresAtMs > now,
                inserted = false,
            ),
            // D6: the failure chip lives on its own dwell.
            failurePresent = failureChipExpiresAtMs > now && failureChipMessage != null,
        )
    }

    private fun desiredMode(effectiveState: DictState): BubbleMode = when (effectiveState) {
        DictState.RECORDING, DictState.DISCARDING -> BubbleMode.ROW
        DictState.TRANSCRIBING -> BubbleMode.WORKING
        DictState.PREPARING -> BubbleMode.IDLE
        DictState.IDLE -> when {
            insertedChipText != null -> BubbleMode.CHIP
            DictationEvents.discardUndoExpiresAtMs > SystemClock.uptimeMillis() -> BubbleMode.CHIP
            // COPY-5: the no-Undo discarded chip is an outcome chip too;
            // it waits behind a kept discard's Undo, never ahead of it.
            shortDiscardExpiresAtMs > SystemClock.uptimeMillis() -> BubbleMode.CHIP
            // C6: the copied chip waits behind the insertion/discard
            // chips, ahead of the dictionary offer.
            copiedChipExpiresAtMs > SystemClock.uptimeMillis() -> BubbleMode.CHIP
            // D6: the failure chip is the weakest claim on the row.
            failureChipExpiresAtMs > SystemClock.uptimeMillis() &&
                failureChipMessage != null -> BubbleMode.CHIP
            // The dictionary offer waits until the outcome chips are done:
            // Undo is time-critical, an offer is not.
            pendingOffer != null -> BubbleMode.OFFER
            else -> BubbleMode.IDLE
        }
    }

    private fun syncVisual(state: DictState) {
        val disc = micButton ?: return
        val effectiveState = if (hideActiveUntilIdle) DictState.IDLE else state
        val recording = effectiveState == DictState.RECORDING
        val now = SystemClock.uptimeMillis()
        val revealPending = earlyStart && now < liveRevealAtMs
        // The M6 state-to-visual map lives in M6MotionPolicy: listening is
        // the live level glyph, transcribing thinks, and DELIVERED (the
        // drawn check) is reachable only while the verified-insertion chip
        // is up — never for an unverified send. During the early-start
        // reveal window the disc stays idle, as before.
        disc.mode = if (revealPending) LiveDiscMode.IDLE else M6MotionPolicy.visualFor(
            effectiveState, paused,
            // SEED-4/COPY-7: DELIVERED only for a fully verified insert —
            // BubbleChipPolicy.isVerifiedInserted is false for the
            // cursor-unconfirmed chip, so its check is never drawn.
            verifiedInserted = effectiveState == DictState.IDLE &&
                BubbleChipPolicy.isVerifiedInserted(currentChip()),
        )
        touchTarget?.contentDescription = when {
            recording && paused -> appContext.getString(R.string.bubble_resume_action)
            recording -> appContext.getString(R.string.bubble_listening_disc)
            else -> appContext.getString(when (effectiveState) {
                DictState.IDLE -> R.string.bubble_start
                DictState.RECORDING -> R.string.bubble_listening_disc
                DictState.PREPARING -> R.string.bubble_cancel_preparation
                DictState.TRANSCRIBING -> R.string.bubble_processing
                DictState.DISCARDING -> R.string.bubble_discarding
            })
        }
        val settling = effectiveState == DictState.TRANSCRIBING || effectiveState == DictState.DISCARDING
        touchTarget?.isEnabled = !settling
        doneButton?.isEnabled = recording
        discardButton?.isEnabled = recording
        if (revealPending) main.postDelayed(revealLive, (liveRevealAtMs - now).coerceAtLeast(0L))
        applyMode(desiredMode(effectiveState))
        applyAppearance(effectiveState)
        // D-M1 (Round 15): rest begins only at the true rest pose —
        // IDLE mode and state, no outcome chip, no pending offer — and
        // any other pose is activity that ends the rest (restoring the
        // quiet dock if it had collapsed).
        val atRest = mode == BubbleMode.IDLE && effectiveState == DictState.IDLE &&
            currentChip() == null && pendingOffer == null
        if (atRest) {
            if (restSinceMs == 0L && !collapsedQuiet) {
                restSinceMs = now
                main.removeCallbacks(idleCollapseCheck)
                main.postDelayed(idleCollapseCheck, IdleCollapsePolicy.COLLAPSE_AFTER_MS)
            }
        } else if (restSinceMs != 0L || collapsedQuiet) {
            noteBubbleActivity()
        }
        refreshCoachMark(effectiveState)
    }

    private fun applyAppearance(state: DictState) {
        val appearanceState = when {
            state == DictState.TRANSCRIBING -> BubbleAppearanceState.WORKING
            state == DictState.RECORDING && paused -> BubbleAppearanceState.PAUSED
            state == DictState.RECORDING || state == DictState.DISCARDING -> BubbleAppearanceState.LISTENING
            else -> BubbleAppearanceState.IDLE
        }
        val fills = BubbleAppearancePolicy.resolve(controls.appearance, appearanceState)
        listOf(pill, doneButton, discardButton, workingPill, workingContent).forEach { view ->
            (view?.background as? BubbleAppearanceDrawable)?.fills = fills
        }
        val foreground = if (fills.solidBackings) BubbleAppearanceDrawable.INK else android.graphics.Color.WHITE
        doneButton?.setTextColor(foreground)
        doneButton?.iconTint = ColorStateList.valueOf(foreground)
        micButton?.disc?.floatingFills = fills
        // wD: the customization page's disc colour, paired glyph colour
        // and transparency factor, re-read from the prefs on every
        // appearance pass — so a change on the page (which re-enters
        // here through refreshSize) applies to the live bubble at once,
        // and an import through SettingsTransfer lands the same way.
        micButton?.disc?.floatingDiscColor = controls.discColor
        micButton?.disc?.floatingGlyphColor =
            BubbleCustomizationPolicy.glyphColorFor(controls.discColor)
        micButton?.disc?.floatingAlphaFactor = controls.discAlphaFactor
        // SEED-4: in WORKING and CHIP the disc now also sits over a shell
        // (the working pill's, the chip's), exactly as in ROW, so it must
        // not draw a second shell circle of its own in those modes.
        micButton?.disc?.floatingShellBehind = mode == BubbleMode.ROW ||
            mode == BubbleMode.WORKING || mode == BubbleMode.CHIP
    }

    private var touchActive = false
    private var pendingModeSync = false

    private fun applyMode(newMode: BubbleMode) {
        if (touchActive && newMode != mode) {
            // Never resize or swap a target under a held finger.
            pendingModeSync = true
            return
        }
        pendingModeSync = false
        mode = newMode
        chipKind = if (newMode == BubbleMode.CHIP) currentChip() else null
        if (newMode == BubbleMode.CHIP) {
            // COPY-5/COPY-7: the chip says which outcome it is, including
            // how long Undo lasts and the unconfirmed cursor. The plain
            // verified-insert label still comes from resources; the new
            // wordings are BubbleChipPolicy's pinned constants.
            chipLabel?.text = when (chipKind) {
                BubbleChipPolicy.Chip.INSERTED_CURSOR_UNCONFIRMED ->
                    BubbleChipPolicy.INSERTED_CURSOR_UNCONFIRMED_LABEL
                BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO ->
                    BubbleChipPolicy.DISCARDED_WITH_UNDO_LABEL
                BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO ->
                    BubbleChipPolicy.DISCARDED_WITHOUT_UNDO_LABEL
                // C6 (Round 15): the label is the policy's wording plus
                // the live paste-window line (seconds left of the copy's
                // own 60 s clear deadline, refreshed by the 1 s tick).
                BubbleChipPolicy.Chip.COPIED -> {
                    val secondsLeft = (
                        (copiedChipExpiresAtMs - SystemClock.uptimeMillis()) / 1_000L
                        ).toInt().coerceAtLeast(0)
                    CopiedOutcomeChipPolicy.label(copiedChipReason) + "\n" +
                        CopiedOutcomeChipPolicy.pasteWindowText(secondsLeft)
                }
                // D6 (Round 15): the failure chip carries the truthful
                // message; its action is the chip tap (openFlow path).
                BubbleChipPolicy.Chip.FAILURE -> failureChipMessage.orEmpty()
                BubbleChipPolicy.Chip.INSERTED ->
                    appContext.getString(R.string.bubble_inserted_label)
                // A chip whose facts expired between mode choice and
                // render keeps the old generic discarded label; the mode
                // itself is re-synced on the next state pass.
                else -> appContext.getString(R.string.bubble_discarded_label)
            }
            // COPY-5: the nothing-kept discard offers no Undo at all.
            undoButton?.visibility =
                if (BubbleChipPolicy.showsUndo(chipKind)) View.VISIBLE else View.GONE
            chip?.layoutParams = chip?.layoutParams?.apply { width = chipWidthPx() }
            applyDiscReserve()
        }
        if (newMode == BubbleMode.OFFER) {
            offerLabel?.text = appContext.getString(
                R.string.dictionary_offer_label, pendingOffer?.term.orEmpty(),
            )
        }
        pill?.visibility = if (newMode == BubbleMode.ROW) View.VISIBLE else View.GONE
        workingPill?.visibility = if (newMode == BubbleMode.WORKING) View.VISIBLE else View.GONE
        chip?.visibility = if (newMode == BubbleMode.CHIP) View.VISIBLE else View.GONE
        offerChip?.visibility = if (newMode == BubbleMode.OFFER) View.VISIBLE else View.GONE
        // SEED-4: the disc stays visible in WORKING and CHIP too, so the
        // existing THINKING orbit and the verified-only DELIVERED check
        // (their mapping and gating in syncVisual/M6MotionPolicy are
        // unchanged) can render on the bubble. It stays topmost:
        // applyMirrorOrder re-adds the touch target last.
        val surface = when (newMode) {
            BubbleMode.IDLE -> BubbleChipPolicy.Surface.IDLE
            BubbleMode.ROW -> BubbleChipPolicy.Surface.ROW
            BubbleMode.WORKING -> BubbleChipPolicy.Surface.WORKING
            BubbleMode.CHIP -> BubbleChipPolicy.Surface.CHIP
            BubbleMode.OFFER -> BubbleChipPolicy.Surface.OFFER
        }
        val targetVisibility =
            if (BubbleChipPolicy.discVisible(surface)) View.VISIBLE else View.GONE
        touchTarget?.visibility = targetVisibility
        // P0-1 §1.2 Gap 1: the disc's own visibility must follow its parent's.
        // Drawable visibility tracks the LiveDiscView, not the touch target,
        // so without this the frame loop keeps posting and invalidating a
        // disc that is not on screen while it is hidden (the OFFER mode
        // now; WORKING/CHIP show the disc on purpose under SEED-4, and
        // their THINKING/DELIVERED states are the loop's reason to run).
        // LiveDiscView.setVisibility forwards this to the drawable, whose
        // setVisible(false) stops the loop (and true restarts it).
        micButton?.visibility = targetVisibility
        collapsed?.requestLayout()
        constrainPlacement()
    }

    /**
     * SEED-4: reserves the disc's space inside the working pill and the
     * outcome chip, on the disc's own edge. The disc sits flush at the
     * anchor edge and stays topmost, so without a reserve it would cover
     * the working label or the chip's Undo button on that side. Mirrors
     * the action row, whose pill children reserve the same space with a
     * spacer (buildPillChildren). Called wherever the mirror side or the
     * disc size changes.
     */
    private fun applyDiscReserve() {
        val reserve = discPx() + dp(4)
        workingContent?.let { content ->
            val lp = content.layoutParams as? LinearLayout.LayoutParams ?: return@let
            if (mirrored) {
                lp.marginStart = reserve
                lp.marginEnd = dp(12)
            } else {
                lp.marginStart = dp(12)
                lp.marginEnd = reserve
            }
            content.layoutParams = lp
        }
        chip?.let { row ->
            if (mirrored) row.setPadding(discPx(), 0, dp(4), 0)
            else row.setPadding(dp(4), 0, discPx(), 0)
        }
    }

    private fun applyDiscSize() {
        val px = discPx()
        micButton?.layoutParams = micButton?.layoutParams?.apply {
            width = px
            height = px
        }
        updateTouchTarget(resizeMode)
        pill?.layoutParams = pill?.layoutParams?.apply {
            width = rowWidthPx()
            height = px
        }
        workingPill?.layoutParams = workingPill?.layoutParams?.apply {
            width = rowWidthPx()
            height = px
        }
        buildPillChildren()
        // SEED-4: the chip's width and both reserves track the disc size.
        if (mode == BubbleMode.CHIP) {
            chip?.layoutParams = chip?.layoutParams?.apply { width = chipWidthPx() }
        }
        applyDiscReserve()
        (resizeHint?.layoutParams as? FrameLayout.LayoutParams)?.topMargin = px + dp(4)
        // wC: the preview strip tracks the disc size like the resize hint.
        (livePreviewLabel?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = px + dp(4)
            lp.width = rowWidthPx()
            livePreviewLabel?.layoutParams = lp
        }
        collapsed?.requestLayout()
        constrainPlacement()
    }

    private fun setBubbleSize(sizeDp: Int, persist: Boolean = true) {
        val size = BubbleSizePolicy.clamp(sizeDp)
        if (persist) controls.bubbleSizeDp = size
        previewSizeDp = if (persist) null else size
        applyDiscSize()
    }

    // -- Touch: drag vs tap vs hold ----------------------------------------------

    private var downRawX = 0f
    private var downRawY = 0f
    private var offsetX = 0
    private var offsetY = 0
    private var dragging = false
    private var holdFired = false
    private var longPressConsumed = false
    private var pauseFired = false
    private var stateAtDown = DictState.IDLE
    private var pausedAtDown = false
    private var resizing = false
    private var downAtMs = 0L
    private var earlyStart = false
    private var earlyStartSeenActive = false
    private var liveRevealAtMs = 0L
    private var hideActiveUntilIdle = false
    private val revealLive = Runnable { syncVisual(DictationEvents.state) }
    private val earlyHold = Runnable {
        if (!earlyStart || dragging) return@Runnable
        holdFired = true
        touchTarget?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        syncVisual(DictationEvents.state)
    }
    private val livePause = Runnable {
        if (dragging || !touchActive) return@Runnable
        if (!BubbleGesturePolicy.shouldPauseOnLiveHold(
                controls.longPressAction, stateAtDown, pausedAtDown,
                earlyStartPress = earlyStart, dragged = false,
            )) return@Runnable
        if (DictationEvents.state != DictState.RECORDING || paused) return@Runnable
        pauseFired = true
        longPressConsumed = true
        touchTarget?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onPause()
    }
    private val holdRunnable = Runnable {
        if (dragging) return@Runnable
        longPressConsumed = true
        when (controls.longPressAction) {
            BubbleGestureAction.HOLD_TO_TALK -> when (BubbleGesturePolicy.onHold(
                recordingAtDown = stateAtDown == DictState.RECORDING && DictationEvents.state == DictState.RECORDING,
                idleAtDown = stateAtDown == DictState.IDLE && DictationEvents.state == DictState.IDLE,
                dragged = false,
            )) {
                BubbleGesturePolicy.Decision.START -> { holdFired = commandStart() }
                BubbleGesturePolicy.Decision.PAUSE -> { pauseFired = true; onPause() }
                else -> Unit
            }
            BubbleGestureAction.RESIZE -> if (DictationEvents.state == DictState.IDLE) enterResizeMode()
            BubbleGestureAction.PAUSE_RESUME -> {
                if (DictationEvents.state == DictState.RECORDING) {
                    when (BubbleGesturePolicy.onPauseResumeToggle(paused)) {
                        BubbleGesturePolicy.Decision.PAUSE -> { pauseFired = true; onPause() }
                        BubbleGesturePolicy.Decision.RESUME -> onResume()
                        else -> Unit
                    }
                }
            }
            BubbleGestureAction.DISCARD -> {
                if (DictationEvents.state == DictState.RECORDING || DictationEvents.state == DictState.PREPARING) {
                    discardFromButton()
                }
            }
            BubbleGestureAction.OPEN_FLOW -> openFlow()
            BubbleGestureAction.OPEN_SETTINGS -> openSettings()
            BubbleGestureAction.NONE -> Unit
        }
    }

    private fun onBubbleTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchActive = true
                didPinch = false
                val now = SystemClock.uptimeMillis()
                downAtMs = now
                downRawX = event.rawX
                downRawY = event.rawY
                val p = params
                offsetX = if (p != null) (event.rawX - p.x).toInt() else 0
                offsetY = if (p != null) (event.rawY - p.y).toInt() else 0
                dragging = false
                holdFired = false
                longPressConsumed = false
                pauseFired = false
                stateAtDown = DictationEvents.state
                pausedAtDown = paused
                // B2/B5 (Round 15): a grab during a settle flight takes
                // over from the flight — the animator writes params.x
                // directly, so the grab math below seeds from the
                // presentation position — and the velocity history seeds
                // from the flight's last velocity.
                val wasSettling = settleAnimator != null
                if (wasSettling) settleGrabbed = true
                settleAnimator?.cancel()
                settleAnimator = null
                velocityTracker.clear()
                if (wasSettling) {
                    velocityTracker.add(
                        now - 50L,
                        event.rawX - settleVelocityPxPerSec * 0.05f,
                        event.rawY,
                    )
                }
                velocityTracker.add(now, event.rawX, event.rawY)
                startPressed()
                noteBubbleActivity()
                if (stateAtDown == DictState.IDLE) hideActiveUntilIdle = false
                earlyStart = false
                earlyStartSeenActive = false
                val longPressAction = controls.longPressAction
                val suppressed = tapSequence.isSuppressed(now)
                val mayOpen = stateAtDown == DictState.IDLE &&
                    longPressAction == BubbleGestureAction.HOLD_TO_TALK && !resizeMode && !suppressed
                val canStart = mayOpen && appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED && (!automatic || AutoInputBridge.eligible) &&
                    !ModelImportJob.isRunning &&
                    ModelCatalog.spec(prefs.modelId)?.let {
                        modelImportRepository.isAvailable(it)
                    } == true
                if (BubbleGesturePolicy.opensMicOnTouchDown(stateAtDown, longPressAction, resizeMode,
                        suppressed, canStart)) {
                    earlyStart = commandStart()
                    if (earlyStart) {
                        liveRevealAtMs = now + BubbleGesturePolicy.LIVE_REVEAL_MS
                        main.postDelayed(revealLive, BubbleGesturePolicy.LIVE_REVEAL_MS)
                        main.postDelayed(earlyHold, BubbleGesturePolicy.HOLD_DECIDE_MS)
                    } else {
                        longPressConsumed = true
                    }
                } else if (!resizeMode) {
                    val liveHold = BubbleGesturePolicy.shouldPauseOnLiveHold(
                        longPressAction, stateAtDown, pausedAtDown,
                        earlyStartPress = false, dragged = false,
                    )
                    if (liveHold) {
                        main.postDelayed(livePause, BubbleGesturePolicy.LIVE_HOLD_PAUSE_MS)
                    } else {
                        main.postDelayed(holdRunnable, BubbleGesturePolicy.HOLD_MS)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (BubbleGesturePolicy.ownsPinch(resizeMode, event.pointerCount)) {
                    didPinch = true
                    resizing = true
                    main.removeCallbacks(resizeModeTimeout)
                    pinchStartSizeDp = controls.bubbleSizeDp
                    pinchDistancePx = pointerDistance(event)
                    main.removeCallbacks(holdRunnable)
                    main.removeCallbacks(livePause)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (resizing && event.pointerCount >= 2) {
                    val deltaDp = ((pointerDistance(event) - pinchDistancePx) /
                        appContext.resources.displayMetrics.density).toInt()
                    setBubbleSize(BubbleSizePolicy.fromPinch(pinchStartSizeDp, deltaDp), persist = false)
                    return true
                }
                val dist = hypot((event.rawX - downRawX).toDouble(), (event.rawY - downRawY).toDouble())
                if (!didPinch && !resizeMode && !dragging && dist > touchSlop) {
                    dragging = true
                    main.removeCallbacks(holdRunnable)
                    main.removeCallbacks(livePause)
                    if (earlyStart && !holdFired) {
                        main.removeCallbacks(earlyHold)
                        main.removeCallbacks(revealLive)
                        earlyStart = false
                        hideActiveUntilIdle = true
                        commandCancel()
                        syncVisual(DictationEvents.state)
                    }
                }
                if (dragging) {
                    velocityTracker.add(SystemClock.uptimeMillis(), event.rawX, event.rawY)
                    params?.let { p ->
                        val metrics = appContext.resources.displayMetrics
                        // B4 (Round 15): the drag follows the finger with
                        // rubber-band resistance past the bounds instead
                        // of stopping dead at a hard clamp. Placement is
                        // NOT re-constrained mid-drag; it re-constrains
                        // on release (the B3 settle / constrainPlacement).
                        p.x = BubbleGesturePolicy.rubberBanded(
                            event.rawX - offsetX, 0f,
                            (metrics.widthPixels - (collapsed?.width ?: 0)).coerceAtLeast(0).toFloat(),
                            metrics.widthPixels.toFloat(),
                        ).toInt()
                        p.y = BubbleGesturePolicy.rubberBanded(
                            event.rawY - offsetY, 0f,
                            (metrics.heightPixels - (collapsed?.height ?: 0)).coerceAtLeast(0).toFloat(),
                            metrics.heightPixels.toFloat(),
                        ).toInt()
                        bubbleCenterX = p.x + discCenterInWindow(
                            collapsed?.measuredWidth?.takeIf { it > 0 } ?: modeWidthPx(),
                        )
                        try {
                            collapsed?.let { windowManager.updateViewLayout(it, p) }
                        } catch (_: RuntimeException) {
                            onWindowFailure()
                        }
                        saveAnchor(automatic, (bubbleCenterX ?: p.x) to p.y)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (resizing) finishPinch(commit = true)
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(holdRunnable)
                main.removeCallbacks(livePause)
                main.removeCallbacks(earlyHold)
                if (resizing) finishPinch(commit = true)
                touchActive = false
                if (earlyStart) {
                    val heldMs = if (holdFired) BubbleGesturePolicy.HOLD_DECIDE_MS
                        else SystemClock.uptimeMillis() - downAtMs
                    when (BubbleGesturePolicy.onEarlyRelease(heldMs, dragging)) {
                        BubbleGesturePolicy.Decision.STOP -> commandStop()
                        BubbleGesturePolicy.Decision.CANCEL -> {
                            hideActiveUntilIdle = true
                            commandCancel()
                        }
                        else -> Unit
                    }
                    earlyStart = false
                    main.removeCallbacks(revealLive)
                } else if (pauseFired) {
                    // The hold already paused; release keeps the pause.
                } else if (holdFired) {
                    val state = DictationEvents.state
                    if (state == DictState.RECORDING || state == DictState.PREPARING) commandStop()
                } else if (stateAtDown == DictState.RECORDING && !longPressConsumed) {
                    when (BubbleGesturePolicy.onLiveDiscRelease(
                        pauseFired = false, dragged = dragging, pausedAtDown = pausedAtDown,
                    )) {
                        BubbleGesturePolicy.Decision.STOP -> {
                            val now = SystemClock.uptimeMillis()
                            if (!tapSequence.isSuppressed(now)) {
                                tapSequence.noteFinishOrDiscard(now)
                                commandStop()
                            }
                        }
                        BubbleGesturePolicy.Decision.RESUME -> onResume()
                        else -> Unit
                    }
                } else when {
                    BubbleGesturePolicy.exitsResizeModeOnRelease(resizeMode, dragging, didPinch, longPressConsumed) -> exitResizeMode()
                    !dragging && !didPinch && !longPressConsumed && !resizeMode -> view.performClick()
                }
                val wasDraggingUp = dragging
                dragging = false
                holdFired = false
                longPressConsumed = false
                pauseFired = false
                endPressed()
                // B3 (Round 15): a dragged release settles by spring;
                // anything else keeps today's release path untouched.
                if (wasDraggingUp) settleToEdge() else afterTouchRelease()
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(holdRunnable)
                main.removeCallbacks(livePause)
                main.removeCallbacks(earlyHold)
                main.removeCallbacks(revealLive)
                if (resizing) finishPinch(commit = false)
                if (resizeMode) exitResizeMode()
                touchActive = false
                if (earlyStart) {
                    earlyStart = false
                    hideActiveUntilIdle = true
                    commandCancel()
                } else if (!pauseFired && holdFired) {
                    commandCancel()
                }
                val wasDraggingCancel = dragging
                dragging = false
                holdFired = false
                longPressConsumed = false
                pauseFired = false
                endPressed()
                if (wasDraggingCancel) settleToEdge() else afterTouchRelease()
            }
        }
        return true
    }

    // -- Round 15 motion & dock helpers (B3/B5/B11, D-M1, D3) --------------

    /**
     * B3: a dragged release settles to an edge — chosen from the
     * PROJECTED resting point (the momentum projection of the B2
     * release velocity), carried by the critically damped spring in
     * BubbleGesturePolicy; only the final frame commits through the
     * existing mirror logic.
     */
    private fun settleToEdge() {
        val view = collapsed
        val p = params
        val center = bubbleCenterX
        if (view == null || p == null || center == null) {
            afterTouchRelease()
            return
        }
        val metrics = appContext.resources.displayMetrics
        val velocity = velocityTracker.velocity(SystemClock.uptimeMillis())
        val projected = BubbleGesturePolicy.projectedPosition(center.toFloat(), velocity.xPxPerSec)
        val edge = BubbleGesturePolicy.nearestEdge(projected, metrics.widthPixels)
        val targetCenter = BubbleGesturePolicy.edgeAnchorCenterX(
            edge, metrics.widthPixels, discPx().toFloat(), dp(12).toFloat(),
        )
        var state = BubbleGesturePolicy.SpringState(center.toFloat(), velocity.xPxPerSec)
        settleVelocityPxPerSec = velocity.xPxPerSec
        settleGrabbed = false
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600L
            interpolator = android.view.animation.LinearInterpolator()
            var lastMs = SystemClock.uptimeMillis()
            addUpdateListener {
                val nowMs = SystemClock.uptimeMillis()
                val dt = ((nowMs - lastMs) / 1000f).coerceIn(0.001f, 0.05f)
                lastMs = nowMs
                state = BubbleGesturePolicy.springStep(state, targetCenter, dt)
                settleVelocityPxPerSec = state.v
                bubbleCenterX = state.x.toInt()
                p.x = state.x.toInt() - discCenterInWindow(modeWidthPx())
                try {
                    windowManager.updateViewLayout(view, p)
                } catch (_: RuntimeException) {
                    cancel()
                    return@addUpdateListener
                }
                if (BubbleGesturePolicy.springSettled(state, targetCenter)) {
                    cancel()
                    finishSettle(edge)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (settleAnimator === animation) settleAnimator = null
                    // Timeout path: the 600 ms cap hit before the spring
                    // settled — commit the resting frame, unless a grab
                    // took over (B5: a grab never snaps).
                    if (!settleGrabbed &&
                        !BubbleGesturePolicy.springSettled(state, targetCenter)
                    ) {
                        bubbleCenterX = targetCenter.toInt()
                        p.x = targetCenter.toInt() - discCenterInWindow(modeWidthPx())
                        try {
                            windowManager.updateViewLayout(view, p)
                        } catch (_: RuntimeException) {
                        }
                        finishSettle(edge)
                    }
                    settleGrabbed = false
                }
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    if (settleAnimator === animation) settleAnimator = null
                }
            })
        }
        settleAnimator = animator
        animator.start()
    }

    private fun finishSettle(edge: BubbleGesturePolicy.Edge) {
        settleAnimator = null
        mirrored = edge == BubbleGesturePolicy.Edge.LEFT
        applyMirrorOrder()
        val windowX = params?.x
        if (windowX != null) bubbleCenterX = windowX + discCenterInWindow(modeWidthPx())
        params?.let { p -> saveAnchor(automatic, (bubbleCenterX ?: p.x) to p.y) }
        syncVisual(DictationEvents.state)
    }

    /** B11: the pressed scale-in on ACTION_DOWN (disc only, 100 ms). */
    private fun startPressed() {
        if (!BubbleGesturePolicy.pressedAppliesOnTouchDown(resizeMode)) return
        val button = micButton ?: return
        pressedAnimator?.cancel()
        val reduced = LiveMotion.reduced(appContext)
        pressedAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 100L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val elapsed = (anim.animatedFraction * 100f).toLong()
                if (reduced) {
                    button.alpha = M6MotionPolicy.PRESSED_REDUCED_ALPHA
                } else {
                    val s = M6MotionPolicy.pressedScale(elapsed)
                    button.scaleX = s
                    button.scaleY = s
                }
            }
            start()
        }
    }

    private fun endPressed() {
        pressedAnimator?.cancel()
        pressedAnimator = null
        micButton?.let { it.scaleX = 1f; it.scaleY = 1f; it.alpha = 1f }
    }

    private val idleCollapseCheck = Runnable {
        if (collapsedQuiet) return@Runnable
        if (IdleCollapsePolicy.shouldCollapse(
                enabled = controls.quietWhenIdle,
                offeredRest = restSinceMs > 0L,
                continuousRestMs = if (restSinceMs > 0L) {
                    SystemClock.uptimeMillis() - restSinceMs
                } else {
                    0L
                },
                alreadyCollapsed = collapsedQuiet,
            )
        ) {
            animateQuietDock(entering = true)
        }
    }

    /** Any touch, state change, or chip ends the rest; a quiet dock restores. */
    private fun noteBubbleActivity() {
        restSinceMs = 0L
        main.removeCallbacks(idleCollapseCheck)
        if (collapsedQuiet) animateQuietDock(entering = false)
    }

    private fun animateQuietDock(entering: Boolean) {
        val view = collapsed ?: return
        idleCollapseAnimator?.cancel()
        val reduced = LiveMotion.reduced(appContext)
        val durationMs = if (entering) IdleCollapsePolicy.COLLAPSE_DURATION_MS
            else IdleCollapsePolicy.RESTORE_DURATION_MS
        idleCollapseAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                if (entering) {
                    val progress = IdleCollapsePolicy.progressWithReducedMotion(
                        IdleCollapsePolicy.collapseProgress(
                            (anim.animatedFraction * durationMs).toLong(),
                        ),
                        reduced,
                    )
                    view.scaleX = IdleCollapsePolicy.scaleAt(progress)
                    view.scaleY = IdleCollapsePolicy.scaleAt(progress)
                    view.alpha = IdleCollapsePolicy.alphaAt(progress)
                } else {
                    val progress = anim.animatedFraction
                    view.scaleX = IdleCollapsePolicy.restoreScaleAt(progress)
                    view.scaleY = IdleCollapsePolicy.restoreScaleAt(progress)
                    view.alpha = IdleCollapsePolicy.restoreAlphaAt(progress)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (entering) {
                        collapsedQuiet = true
                        view.scaleX = IdleCollapsePolicy.QUIET_SCALE
                        view.scaleY = IdleCollapsePolicy.QUIET_SCALE
                        view.alpha = IdleCollapsePolicy.QUIET_ALPHA
                    } else {
                        collapsedQuiet = false
                        view.scaleX = 1f
                        view.scaleY = 1f
                        view.alpha = 1f
                    }
                }
            })
            start()
        }
    }

    // D3 (Round 15): the once-only first-run coach mark. Rendered as a
    // standalone label beside the disc at the IDLE rest pose only —
    // deliberately NOT part of the outcome-chip rotation.
    private var coachMarkView: TextView? = null

    private fun coachMarkState(): CoachMarkPolicy.State {
        val modelReady = ModelCatalog.spec(prefs.modelId)?.let {
            modelImportRepository.isAvailable(it)
        } == true
        val micGranted = appContext.checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        return CoachMarkPolicy.State(
            setupComplete = modelReady && micGranted,
            shown = prefs.bubbleCoachMarkShown,
            dismissed = prefs.bubbleCoachMarkDismissed,
        )
    }

    private fun refreshCoachMark(effectiveState: DictState) {
        val host = collapsed as? FrameLayout ?: return
        if (effectiveState != DictState.IDLE || mode != BubbleMode.IDLE) {
            hideCoachMark()
            return
        }
        val state = coachMarkState()
        if (!CoachMarkPolicy.shouldShow(state)) {
            hideCoachMark()
            return
        }
        if (coachMarkView != null) return
        val label = TextView(appContext).apply {
            text = CoachMarkPolicy.MESSAGE
            setTextAppearance(R.style.Wren_Row)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = appContext.getDrawable(R.drawable.bubble_pill)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                (if (mirrored) Gravity.START else Gravity.END) or Gravity.BOTTOM,
            )
            setOnClickListener {
                val next = CoachMarkPolicy.onDismissed(
                    coachMarkState(), CoachMarkPolicy.Dismissal.EXPLICIT_CLOSE,
                )
                prefs.bubbleCoachMarkDismissed = next.dismissed
                hideCoachMark()
            }
        }
        host.addView(label)
        coachMarkView = label
        prefs.bubbleCoachMarkShown = CoachMarkPolicy.onShown(state).shown
    }

    private fun hideCoachMark() {
        coachMarkView?.let { (collapsed as? FrameLayout)?.removeView(it) }
        coachMarkView = null
    }

    /** D3: the first completed take retires the coach mark for good. */
    private fun noteFirstTakeCompleted() {
        val state = coachMarkState()
        if (state.shown && !state.dismissed) {
            prefs.bubbleCoachMarkDismissed =
                CoachMarkPolicy.onFirstTakeCompleted(state).dismissed
            hideCoachMark()
        }
    }

    /** Applies anything that was held back while the finger was down. */
    private fun afterTouchRelease() {
        val metrics = appContext.resources.displayMetrics
        val center = bubbleCenterX
        if (center != null) {
            val shouldMirror = center < metrics.widthPixels / 2
            if (shouldMirror != mirrored) {
                // Mirroring keeps the row where it is and puts the disc flush at
                // the new thumb edge (dragging the disc to an edge lands it there).
                val windowX = params?.x
                mirrored = shouldMirror
                applyMirrorOrder()
                if (windowX != null) bubbleCenterX = windowX + discCenterInWindow(modeWidthPx())
            }
        }
        syncVisual(DictationEvents.state)
    }

    private fun pointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    private fun finishPinch(commit: Boolean) {
        if (!resizing) return
        if (commit) controls.bubbleSizeDp = previewSizeDp ?: pinchStartSizeDp
        previewSizeDp = null
        resizing = false
        setBubbleSize(controls.bubbleSizeDp)
        exitResizeMode()
        constrainPlacement()
    }

    private fun acceptTap() {
        if (resizeMode) {
            exitResizeMode()
            return
        }
        performTapDecision(tapSequence.onTap(SystemClock.uptimeMillis(), DictationEvents.state, paused))
    }

    private fun performTapDecision(decision: BubbleGesturePolicy.Decision) {
        when (decision) {
            BubbleGesturePolicy.Decision.START -> commandStart()
            BubbleGesturePolicy.Decision.STOP -> commandStop()
            BubbleGesturePolicy.Decision.CANCEL -> commandCancel()
            BubbleGesturePolicy.Decision.DISCARD -> discardFromButton()
            BubbleGesturePolicy.Decision.RESIZE -> enterResizeMode()
            BubbleGesturePolicy.Decision.PAUSE -> if (DictationEvents.state == DictState.RECORDING) onPause()
            BubbleGesturePolicy.Decision.RESUME -> if (DictationEvents.state == DictState.RECORDING) onResume()
            BubbleGesturePolicy.Decision.PAUSE_RESUME -> if (DictationEvents.state == DictState.RECORDING) {
                if (paused) onResume() else onPause()
            }
            BubbleGesturePolicy.Decision.OPEN_FLOW -> openFlow()
            BubbleGesturePolicy.Decision.OPEN_SETTINGS -> openSettings()
            else -> Unit
        }
    }

    private fun finishFromButton() {
        val state = DictationEvents.state
        if (state != DictState.RECORDING && state != DictState.PREPARING) return
        tapSequence.noteFinishOrDiscard(SystemClock.uptimeMillis())
        commandStop()
    }

    private fun discardFromButton() {
        val state = DictationEvents.state
        if (state != DictState.RECORDING && state != DictState.PREPARING) return
        tapSequence.noteFinishOrDiscard(SystemClock.uptimeMillis())
        commandDiscard()
    }

    private fun onUndoClicked() {
        when (chipKind) {
            // COPY-7: a cursor-unconfirmed insertion undoes the same way;
            // only its label and the DELIVERED check differ.
            BubbleChipPolicy.Chip.INSERTED, BubbleChipPolicy.Chip.INSERTED_CURSOR_UNCONFIRMED -> {
                val text = insertedChipText
                insertedChipText = null
                insertedCursorUnconfirmed = false
                main.removeCallbacks(insertedChipCheck)
                when (AutoInputBridge.undoInsertion()) {
                    UndoInsertOutcome.REMOVED -> {
                        Toast.makeText(appContext, R.string.bubble_undo_insert_removed, Toast.LENGTH_SHORT).show()
                        syncVisual(DictationEvents.state)
                    }
                    UndoInsertOutcome.KEEP_REVIEW, UndoInsertOutcome.UNAVAILABLE -> {
                        Toast.makeText(appContext, R.string.bubble_undo_insert_unsafe, Toast.LENGTH_LONG).show()
                        if (!text.isNullOrEmpty()) expand(text) else syncVisual(DictationEvents.state)
                    }
                }
            }
            BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO -> {
                try {
                    appContext.startService(DictationService.restoreDiscardIntent(appContext))
                } catch (e: Exception) {
                    Toast.makeText(appContext, "Could not restore the recording. Reopen Pellin and try again.", Toast.LENGTH_LONG).show()
                }
            }
            // COPY-5: the nothing-kept chip has no Undo button; a stale
            // click here has nothing to restore.
            BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO, null -> Unit
            // C6/D6 (Round 15): the copied and failure chips have no
            // Undo either — their tap action lives on the chip row
            // itself (see the chip row's click listener).
            BubbleChipPolicy.Chip.COPIED, BubbleChipPolicy.Chip.FAILURE -> Unit
        }
    }

    private fun openFlow() {
        launchUserRequestedScreen(Intent(appContext, MainActivity::class.java))
    }

    private fun openSettings() {
        launchUserRequestedScreen(Intent(appContext, SettingsActivity::class.java))
    }

    /** WS12b (R-8): the review card's "Bubble controls" action — the same
     * user-requested-screen path as [openSettings], which keeps targeting
     * top-level Settings. */
    private fun openBubbleControls() {
        launchUserRequestedScreen(Intent(appContext, BubbleControlsActivity::class.java))
    }

    private fun launchUserRequestedScreen(intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            appContext.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(appContext, "Could not open ${Brand.NAME}. Try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enterResizeMode() {
        resizeMode = true
        updateTouchTarget(resizeMode = true)
        resizeHint?.visibility = View.VISIBLE
        constrainPlacement()
        main.removeCallbacks(resizeModeTimeout)
        main.postDelayed(resizeModeTimeout, RESIZE_MODE_MS)
    }

    private fun exitResizeMode() {
        val was = resizeMode
        resizeMode = false
        resizing = false
        if (was) updateTouchTarget(resizeMode = false)
        resizeHint?.visibility = View.GONE
        main.removeCallbacks(resizeModeTimeout)
        constrainPlacement()
    }

    private fun updateTouchTarget(resizeMode: Boolean) {
        val target = touchTarget ?: return
        val layout = target.layoutParams ?: return
        val visible = previewSizeDp ?: controls.bubbleSizeDp
        val newTargetPx = if (resizeMode) {
            dp(BubbleSizePolicy.resizeCaptureTargetDp(visible))
        } else {
            discPx()
        }
        val verticalOffsetPx = (layout.height - newTargetPx) / 2
        params?.let { it.y += verticalOffsetPx }
        layout.width = newTargetPx
        layout.height = newTargetPx
        target.layoutParams = layout
        collapsed?.requestLayout()
    }

    // -- Review card (manual mode and unverified insertions) ----------------------

    @SuppressLint("InflateParams")
    private fun expand(text: String) {
        // BUG-3: every expand() refreshes the field the listeners read,
        // including the already-open path below that only updates the
        // visible TextView.
        expandedText = text
        val p = params ?: return
        if (resizeMode) exitResizeMode()
        main.removeCallbacks(insertedChipCheck)
        removeView(collapsed)
        collapsed = null
        clearCollapsedRefs()
        if (expanded != null) {
            expanded?.findViewById<TextView>(R.id.bubble_text)?.text = text
            return
        }
        collapsedAnchor = p.x to p.y
        val metrics = appContext.resources.displayMetrics
        p.x = p.x.coerceIn(0, (metrics.widthPixels - dp(280)).coerceAtLeast(0))
        p.y = p.y.coerceIn(0, (metrics.heightPixels - dp(240)).coerceAtLeast(0))
        val view = bubbleInflater().inflate(R.layout.bubble_expanded, null)
        view.findViewById<TextView>(R.id.bubble_text).text = text
        view.findViewById<Button>(R.id.btn_bubble_insert).text = appContext.getString(R.string.insert, Brand.NAME)
        view.findViewById<Button>(R.id.btn_bubble_insert).setOnClickListener {
            // BUG-3: read the field, not this expand() call's parameter —
            // a later result may have replaced the card's text since the
            // listeners were created.
            val reviewIntent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("review_text", expandedText ?: text)
            }
            appContext.startActivity(reviewIntent)
            collapse()
        }
        view.findViewById<Button>(R.id.btn_bubble_copy).setOnClickListener {
            // BUG-3: same field read as Insert, for the same reason.
            if (TextOutput.copy(appContext, expandedText ?: text)) {
                Toast.makeText(appContext, "Copied. Paste into your app within a minute \u2014 the copy then clears.", Toast.LENGTH_SHORT).show()
                collapse()
            } else {
                Toast.makeText(appContext, "Could not copy the text. Open ${Brand.NAME} to review it.", Toast.LENGTH_LONG).show()
            }
        }
        view.findViewById<Button>(R.id.btn_bubble_close).setOnClickListener {
            collapse()
        }
        view.findViewById<Button>(R.id.btn_bubble_controls).setOnClickListener {
            openBubbleControls()
            collapse()
        }
        // BUG-4: a revoked overlay permission makes addView throw here;
        // degrade off through hide() instead of crashing on a result.
        try {
            windowManager.addView(view, p)
        } catch (_: RuntimeException) {
            onWindowFailure()
            return
        }
        expanded = view
        view.addOnLayoutChangeListener { child, _, _, _, _, _, _, _, _ ->
            val metricsNow = appContext.resources.displayMetrics
            val bottom = keyboardTop ?: metricsNow.heightPixels
            p.x = p.x.coerceIn(dp(12), (metricsNow.widthPixels - child.width - dp(12)).coerceAtLeast(dp(12)))
            p.y = p.y.coerceIn(dp(72), (bottom - child.height - dp(12)).coerceAtLeast(dp(72)))
            // BUG-4: same guard as the addView above.
            try {
                windowManager.updateViewLayout(child, p)
            } catch (_: RuntimeException) {
                onWindowFailure()
            }
        }
    }

    @SuppressLint("InflateParams")
    private fun collapse() {
        val p = params ?: return
        removeView(expanded)
        expanded = null
        // BUG-3: the card is gone; its text goes with it.
        expandedText = null
        if (collapsed != null) {
            syncVisual(DictationEvents.state)
            return
        }
        collapsedAnchor?.let { (x, y) -> p.x = x; p.y = y }
        collapsedAnchor = null
        val view = bubbleInflater().inflate(R.layout.bubble_collapsed, null) as FrameLayout
        configureCollapsed(view)
        attachGestureHandlers()
        // BUG-4: a revoked overlay permission makes addView throw here;
        // degrade off through hide() instead of crashing on collapse.
        try {
            windowManager.addView(view, p)
        } catch (_: RuntimeException) {
            onWindowFailure()
            return
        }
        collapsed = view
        view.addOnLayoutChangeListener { _, _, _, _, _, oldLeft, oldTop, oldRight, oldBottom ->
            if ((oldRight - oldLeft) != view.width || (oldBottom - oldTop) != view.height) constrainPlacement()
        }
        constrainPlacement()
        syncVisual(DictationEvents.state)
    }

    /**
     * BUG-4: the window calls in expand()/collapse()/constrainPlacement()
     * can throw when the overlay permission is revoked mid-session (the
     * system has already removed the windows). Like show(), they must not
     * let that reach the caller on the main thread: the bubble degrades
     * off through hide()'s cleanup instead of crashing the process. The
     * guard keeps cleanup raised by hide() itself (exitResizeMode calls
     * constrainPlacement) from re-entering.
     */
    private fun onWindowFailure() {
        if (windowFailureHandling) return
        windowFailureHandling = true
        try {
            hide()
        } finally {
            windowFailureHandling = false
        }
    }

    private fun removeView(view: View?) {
        if (view == null) return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    // -- Service commands -----------------------------------------------------------

    private fun commandStart(): Boolean {
        val micGrantedNow = appContext.checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        // D5/D8 (Round 15): the permission was granted when this session
        // started and is gone now — name it as a revocation (through
        // the D5 taxonomy) on the failure chip, not as a generic start
        // failure, and do not attempt the start.
        val revoked = MicStartFailure.permissionRevokedDiagnosis(
            grantedAtSessionStart = micGrantedAtSessionStart,
            grantedNow = micGrantedNow,
        )
        if (revoked != null) {
            failureChipMessage = revoked.message
            failureChipActionLabel =
                if (revoked.recoveryAction == MicStartFailure.RecoveryAction.OPEN_APP_SETTINGS) {
                    "Open app settings"
                } else {
                    null
                }
            failureChipOpensAppSettings =
                revoked.recoveryAction == MicStartFailure.RecoveryAction.OPEN_APP_SETTINGS
            failureExtensionsUsed = 0
            failureChipExpiresAtMs = SystemClock.uptimeMillis() +
                UndoTiming.recommendedWindowMs(appContext)
            main.removeCallbacks(failureChipCheck)
            main.postDelayed(
                failureChipCheck,
                ChipDwellPolicy.checkDelayMs(SystemClock.uptimeMillis(), failureChipExpiresAtMs),
            )
            syncVisual(DictationEvents.state)
            return false
        }
        if (!micGrantedNow) {
            Toast.makeText(appContext,
                "Open ${Brand.NAME} and tap Allow microphone, then try again.",
                Toast.LENGTH_LONG).show()
            return false
        }
        val targetId = if (automatic) AutoInputBridge.captureTarget() else null
        if (automatic && targetId == null) {
            // P0-WHATSAPP-FOCUS-ASSIST (2.3.21): strict capture found
            // no focused field. Before answering with the toast, let
            // the service try to focus the eligible unfocused
            // candidate (a freshly opened chat's composer) and re-run
            // the strict gate — the toast now arrives only when the
            // assist resolves without a target. Recording has not
            // started yet, so this returns false; a successful assist
            // starts it from the callback, and the state listeners
            // render it exactly like a normal start.
            startViaFocusAssist()
            return false
        }
        return startRecording(targetId)
    }

    private fun startRecording(targetId: Long?): Boolean {
        // D6: until this start proves itself by reaching RECORDING,
        // a failure is a capture-start failure.
        lastBubbleStartReachedRecording = false
        return try {
            appContext.startForegroundService(DictationService.startIntent(appContext, targetId))
            true
        } catch (e: Exception) {
            targetId?.let { AutoInputBridge.clearTarget(it) }
            Toast.makeText(appContext, "Could not start recording. Reopen Pellin and try again.", Toast.LENGTH_LONG).show()
            false
        }
    }

    // P0-WHATSAPP-FOCUS-ASSIST: at most one assist resolves at a time;
    // a second tap while one is in flight is already being answered.
    private var focusAssistPending = false

    private fun startViaFocusAssist() {
        if (focusAssistPending) return
        focusAssistPending = true
        AutoInputBridge.captureTargetWithFocusAssist { assistedId ->
            focusAssistPending = false
            if (assistedId != null) {
                startRecording(assistedId)
            } else {
                Toast.makeText(appContext, "Tap into a text field first, then dictate.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun commandStop() {
        if (endSent) return
        endSent = true
        try {
            appContext.startService(DictationService.stopIntent(appContext))
        } catch (e: Exception) {
            // BUG-5: the command never reached the service, so the
            // one-shot guard has nothing to protect — re-arm it, or all
            // three commands stay dead for the rest of the take.
            endSent = false
            Toast.makeText(appContext, "Could not finish. Reopen Pellin and try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun commandCancel() {
        if (endSent) return
        endSent = true
        try {
            appContext.startService(DictationService.cancelIntent(appContext))
        } catch (e: Exception) {
            // BUG-5: same re-arm as commandStop.
            endSent = false
            Toast.makeText(appContext, "Could not cancel. Reopen Pellin and try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun commandDiscard() {
        if (endSent) return
        endSent = true
        try {
            appContext.startService(DictationService.discardIntent(appContext))
            // COPY-5: this bubble sent the discard; onStateChanged uses
            // the flag at IDLE to tell a kept discard from a too-short
            // one that kept nothing.
            localDiscardPending = true
            localDiscardSawDiscarding = false
        } catch (e: Exception) {
            // BUG-5: same re-arm as commandStop; and no discard was sent,
            // so no discarded chip is owed either.
            endSent = false
            localDiscardPending = false
            Toast.makeText(appContext, "Could not discard. Reopen Pellin and try again.", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        // B12 (Round 15): HOLD_MS lives in BubbleGesturePolicy now
        // (400 ms, value-identical) with the rest of the gesture constants.
        private const val RESIZE_MODE_MS = 5_000L
        // B9 (Round 15): the old FOCUS_EXTEND_MS / OFFER_WINDOW_MS
        // constants moved to ChipDwellPolicy (READER_EXTEND_MS 2 s,
        // the offer's 30 s base) — values identical.
        // Row geometry beyond the disc: 8 inset + 48 discard + 8 gap + 72 Done + 8 gap.
        private const val ROW_EXTRA_DP = 144
        // wC: height of the live-preview strip under the disc.
        private const val LIVE_PREVIEW_STRIP_HEIGHT_DP = 28
        private const val MIN_DISC_DP = 48
        private const val MAX_DISC_DP = 72
    }
}
