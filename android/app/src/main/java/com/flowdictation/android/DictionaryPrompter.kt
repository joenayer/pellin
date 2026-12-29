package com.flowdictation.android

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * A dictionary offer waiting at the bubble. Process-local, main-thread,
 * in the [AutoInputBridge] mould: the accessibility side posts, the
 * bubble side listens and renders, and accept/dismiss clear it here so
 * both sides always agree on whether an offer is up.
 */
object DictionaryOfferBridge {
    private val listeners = linkedSetOf<() -> Unit>()

    @Volatile
    var pending: VocabularySuggestion? = null
        private set

    fun addListener(listener: () -> Unit) { checkMain(); listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { checkMain(); listeners.remove(listener) }

    internal fun post(suggestion: VocabularySuggestion) {
        checkMain()
        if (pending == suggestion) return
        pending = suggestion
        listeners.toList().forEach { it() }
    }

    fun clear() {
        checkMain()
        if (pending == null) return
        pending = null
        listeners.toList().forEach { it() }
    }

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Dictionary offers must run on the main thread" }
    }
}

/**
 * Watches the one window where the app already sees the user's own hand
 * on delivered text — after a verified insertion, while the insertion is
 * held for Undo — and turns what happens there into at most one bubble
 * dictionary offer (see [DictionaryPromptPolicy] for the restraints):
 *
 * - The first non-echo change is read as a correction of the dictation:
 *   [EditLearning] diffs delivered vs current text, and a corrected word
 *   the dictionary does not know yet is offered with its heard form.
 * - Every change feeds the typed-word counts: words the user types (the
 *   delivered words are present in both snapshots and cancel out) seen
 *   again and again earn an offer of their own.
 *
 * Nothing outside that window is observed, and nothing is persisted but
 * single-word counts and the anti-nag state. The whole path is behind
 * the same "learn from edits" consent as the in-app suggestion dialog.
 */
internal object DictionaryPrompter {
    private val main = Handler(Looper.getMainLooper())
    private var activeRecord: InsertionRecord? = null
    private var lastText: String = ""
    private var correctionChecked = false

    // Evaluation (word-list load, LCS diff) runs on one background thread
    // at a time; a correction that lands mid-evaluation is not dropped.
    private val evalLock = Any()
    private var evalRunning = false
    private var evalAgain = false
    private var pendingCorrection: Pair<String, String>? = null

    /** Called by the accessibility service for each non-echo change to the field holding [record]. */
    fun onDeliveredFieldEdited(context: Context, record: InsertionRecord, currentText: String) {
        val prefs = Prefs(context)
        if (!prefs.learnFromEdits) return
        if (record !== activeRecord) {
            activeRecord = record
            lastText = record.fullTextAfterInsert
            correctionChecked = false
        }
        val before = lastText
        lastText = currentText
        val delta = DictionaryPromptPolicy.typedWordDelta(before, currentText)
        if (delta.isNotEmpty()) {
            val state = prefs.dictionaryPromptState()
            val updated = DictionaryPromptPolicy.recordTyped(state, delta)
            if (updated != state) prefs.saveDictionaryPromptState(updated)
        }
        val correction: Pair<String, String>? = if (!correctionChecked) {
            correctionChecked = true
            record.fullTextAfterInsert to currentText
        } else null
        evaluate(context.applicationContext, correction)
    }

    private fun evaluate(appContext: Context, correction: Pair<String, String>?) {
        synchronized(evalLock) {
            if (evalRunning) {
                if (correction != null) pendingCorrection = correction
                evalAgain = true
                return
            }
            evalRunning = true
        }
        Thread {
            var next = correction
            var again: Boolean
            do {
                runCatching { evaluateOnce(appContext, next) }
                synchronized(evalLock) {
                    again = evalAgain
                    evalAgain = false
                    next = pendingCorrection
                    pendingCorrection = null
                    if (!again) evalRunning = false
                }
            } while (again)
        }.start()
    }

    private fun evaluateOnce(appContext: Context, correction: Pair<String, String>?) {
        val prefs = Prefs(appContext)
        if (!prefs.learnFromEdits) return
        // One offer at a time; a live offer's word is already claimed.
        if (DictionaryOfferBridge.pending != null) return
        val state = prefs.dictionaryPromptState()
        val now = System.currentTimeMillis()
        val dictionary = VocabularyStore(appContext).load()
        val common = VocabularyLearning.commonWords(appContext)
        var offer: VocabularySuggestion? = null
        if (correction != null) {
            // A correction outranks a typed word: it carries the heard form,
            // which is what makes the dictionary entry actually useful.
            val candidate = DictionaryPromptPolicy.correctionCandidate(
                EditLearning.candidates(correction.first, correction.second, common), dictionary)
            if (candidate != null && DictionaryPromptPolicy.canOffer(candidate.term, state, now)) {
                offer = candidate
            }
        }
        if (offer == null) {
            val word = DictionaryPromptPolicy.typedCandidate(state) { candidate ->
                candidate in common || dictionary.any { entry ->
                    entry.term.equals(candidate, true) ||
                        entry.aliases.any { it.equals(candidate, true) }
                }
            }
            if (word != null && DictionaryPromptPolicy.canOffer(word, state, now)) {
                offer = VocabularySuggestion(term = word, heard = word)
            }
        }
        val chosen = offer ?: return
        // Claimed when the offer is made, whatever the user does with it.
        prefs.saveDictionaryPromptState(DictionaryPromptPolicy.markOffered(state, chosen.term))
        main.post { DictionaryOfferBridge.post(chosen) }
    }
}
