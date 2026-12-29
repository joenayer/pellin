package com.flowdictation.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/** Recoverable failures leave the transcript with its caller; never retry insertion automatically. */
enum class AutoInputResult(val message: String) {
    INSERTED("Text inserted."),
    INSERTED_CURSOR_UNCONFIRMED("Text inserted. Check the cursor position in this app."),
    // C4 (Round 15): the old wording — "The app accepted typing, but…" —
    // claimed an acceptance (and a "typing") the branch cannot know.
    // This states only what is known: the words were sent, landing is
    // unconfirmed, and where the words are.
    INSERTION_UNCONFIRMED("Insertion could not be confirmed. Check the field; your transcript is available in ${Brand.NAME}."),
    // C5 (Round 15): the paste route's unconfirmed branch, where the
    // words are physically on the clipboard as the paste clip and their
    // presence in the field stays unknown — the message says so. (Where
    // patience instead PROVES absence, the service restores the user's
    // prior clip and returns plain INSERTION_UNCONFIRMED.)
    PASTE_UNCONFIRMED("The paste could not be confirmed. Check the field; if the words are not there, they are on your clipboard."),
    NOT_CONNECTED("Automatic typing is unavailable. Your text is available in ${Brand.NAME}."),
    NO_TARGET("No text field is active. Your text is available in ${Brand.NAME}."),
    TARGET_CHANGED("The text field changed while dictating. Your text is available in ${Brand.NAME}."),
    UNSUPPORTED("This app did not accept automatic typing. Your text is available in ${Brand.NAME}."),
    EMPTY_TRANSCRIPT("No speech recognized. Try again."),
}

/** A fresh destination snapshot, or a reason no safe delivery can be attempted. */
internal data class DeliveryTarget(val targetId: Long? = null, val failure: AutoInputResult? = null)

/** Result of a guarded insertion Undo. [KEEP_REVIEW] means the words stay in the field. */
enum class UndoInsertOutcome { REMOVED, KEEP_REVIEW, UNAVAILABLE }

/** Process-local main-thread bridge. No field text leaves the accessibility service. */
object AutoInputBridge {
    private var service: TypingAccessibilityService? = null
    private val listeners = linkedSetOf<() -> Unit>()
    var connected: Boolean = false
        private set
    var eligible: Boolean = false
        private set
    var keyboardTop: Int? = null
        private set

    fun addListener(listener: () -> Unit) { checkMain(); listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { checkMain(); listeners.remove(listener) }
    fun captureTarget(): Long? { checkMain(); return service?.captureTarget() }
    /**
     * P0-WHATSAPP-FOCUS-ASSIST (2.3.21): strict capture with the
     * focus rescue — when no field holds input focus but an eligible
     * unfocused candidate exists, the service focuses it and re-runs
     * the strict gate on a bounded schedule. The captured id (or null
     * for today's failure) arrives through [onResult]; see
     * FocusAssistPolicy for the rules and TypingAccessibilityService
     * for the seam.
     */
    internal fun captureTargetWithFocusAssist(onResult: (Long?) -> Unit) {
        checkMain()
        val svc = service
        if (svc == null) { onResult(null); return }
        svc.captureTargetWithFocusAssist(onResult)
    }
    internal fun prepareDelivery(recordingTargetId: Long): DeliveryTarget {
        checkMain()
        return service?.prepareDelivery(recordingTargetId)
            ?: DeliveryTarget(failure = AutoInputResult.NOT_CONNECTED)
    }
    fun insertTranscript(targetId: Long, text: String): AutoInputResult {
        checkMain()
        return service?.insertTranscript(targetId, text) ?: AutoInputResult.NOT_CONNECTED
    }
    fun clearTarget(targetId: Long? = null) { checkMain(); service?.clearTarget(targetId) }
    /** Field facts for a captured target, or null when the target is gone. Never for a password field's contents. */
    fun targetFacts(targetId: Long): FieldFacts? { checkMain(); return service?.targetFacts(targetId) }
    /** The page host for a captured browser target when the browser exposes it cheaply; otherwise null. */
    fun browserHost(targetId: Long): String? { checkMain(); return service?.browserHost(targetId) }

    /**
     * Classifies the captured field and resolves its writing style from the table and the
     * person's overrides. Records the package for the App styles page unless the field is blocked.
     */
    fun destination(context: Context, targetId: Long): Destination {
        checkMain()
        val prefs = Prefs(context)
        val facts = targetFacts(targetId)
            ?: return Destination("", FieldClassification(FieldKind.PROSE, false), WritingStyle.GENTLE,
                targetUnchanged = false)
        val field = FieldClassifier.classify(facts)
        if (field.blocked) return Destination(facts.packageName, field, WritingStyle.LEAVE)
        prefs.noteTargetPackage(facts.packageName)
        val host = if (!field.literal && AppStyles.isBrowser(facts.packageName)) browserHost(targetId) else null
        val style = AppStyles.resolve(facts.packageName, field, prefs.appStyleOverride(facts.packageName), host)
        return Destination(facts.packageName, field, style, facts.textBefore, facts.textAfter)
    }
    fun undoInsertion(): UndoInsertOutcome {
        checkMain()
        return service?.undoInsertion() ?: UndoInsertOutcome.UNAVAILABLE
    }
    fun clearInsertion() { checkMain(); service?.clearInsertion() }
    fun refresh() { checkMain(); service?.refresh() }

    fun isServiceEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
            it.resolveInfo.serviceInfo.packageName == context.packageName &&
                it.resolveInfo.serviceInfo.name == TypingAccessibilityService::class.java.name
        }
    }
    @Suppress("UNUSED_PARAMETER")
    fun settingsIntent(context: Context): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    internal fun attach(owner: TypingAccessibilityService) {
        checkMain(); service = owner; publish(owner, false, null)
    }
    internal fun publish(owner: TypingAccessibilityService, available: Boolean, imeTop: Int?) {
        if (service !== owner) return
        val changed = !connected || eligible != available || keyboardTop != imeTop
        connected = true; eligible = available; keyboardTop = imeTop
        if (changed) listeners.toList().forEach { it() }
    }
    internal fun detach(owner: TypingAccessibilityService) {
        if (service !== owner) return
        service = null; connected = false; eligible = false; keyboardTop = null
        listeners.toList().forEach { it() }
    }
    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()) { "Auto input must run on the main thread" } }
}
