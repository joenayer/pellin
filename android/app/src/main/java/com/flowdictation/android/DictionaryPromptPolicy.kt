package com.flowdictation.android

import java.util.Locale

/**
 * The anti-nag bookkeeping for the bubble's "add to dictionary" offers,
 * persisted through [Prefs]. Three independent restraints, all deliberate:
 *
 * - Once per word, ever: a word that has been offered is never offered
 *   again, whatever the user did with the offer (added it, dismissed it,
 *   or let it fade). The dictionary itself is the memory for added words;
 *   this set is the memory for everything else.
 * - A dismissal is remembered — that word stays unoffered — and starts a
 *   cooldown: after any dismissal, no offers at all for a day. Being told
 *   "not now" about one word means "stop asking", not "ask about another".
 * - Offers are rare by construction: a correction of delivered text, or a
 *   word the user has typed (not dictated) at least
 *   [DictionaryPromptPolicy.TYPED_WORD_THRESHOLD] times without it being a
 *   common word or already in the dictionary.
 */
data class DictionaryPromptState(
    val offeredWords: Set<String> = emptySet(),
    val dismissedAtMs: Map<String, Long> = emptyMap(),
    val typedWordCounts: Map<String, Int> = emptyMap(),
)

/** Pure trigger and restraint logic for the dictionary offers. */
object DictionaryPromptPolicy {
    /** Sightings of a typed word before it earns an offer. */
    const val TYPED_WORD_THRESHOLD = 3

    /** Silence after any dismissal, across all words. */
    const val DISMISS_COOLDOWN_MS = 24L * 60 * 60 * 1000

    /** Cap on tracked typed words; the most-seen survive pruning. */
    const val MAX_TRACKED_WORDS = 200

    private val wordToken = Regex("[\\p{L}\\p{M}]+(?:['’\\-][\\p{L}\\p{M}]+)*")

    /** The state key for a word: offers are about the word, not its casing. */
    fun key(word: String): String = word.trim().lowercase(Locale.ROOT)

    /** May [word] be offered at [nowMs], given everything that came before? */
    fun canOffer(word: String, state: DictionaryPromptState, nowMs: Long): Boolean {
        val k = key(word)
        if (k.length < 3) return false
        if (k in state.offeredWords) return false
        if (k in state.dismissedAtMs) return false
        val lastDismiss = state.dismissedAtMs.values.maxOrNull() ?: return true
        return nowMs - lastDismiss >= DISMISS_COOLDOWN_MS
    }

    /** Claims the word as offered; called when the offer is made. */
    fun markOffered(state: DictionaryPromptState, word: String): DictionaryPromptState =
        state.copy(offeredWords = state.offeredWords + key(word))

    /** A dismissal: the word is claimed, remembered, and starts the cooldown. */
    fun markDismissed(
        state: DictionaryPromptState,
        word: String,
        nowMs: Long,
    ): DictionaryPromptState = state.copy(
        offeredWords = state.offeredWords + key(word),
        dismissedAtMs = state.dismissedAtMs + (key(word) to nowMs),
    )

    /**
     * Words that appear more often in [after] than in [before] — what was
     * typed between the two snapshots of one field — as per-word counts.
     * Single words only; delivered text is in both snapshots, so dictated
     * words never count themselves.
     */
    fun typedWordDelta(before: String, after: String): Map<String, Int> {
        fun counts(text: String): Map<String, Int> =
            wordToken.findAll(text).groupingBy { key(it.value) }.eachCount()
        val beforeCounts = counts(before)
        val out = mutableMapOf<String, Int>()
        for ((word, count) in counts(after)) {
            val delta = count - (beforeCounts[word] ?: 0)
            if (delta > 0 && word.length >= 3) out[word] = delta
        }
        return out
    }

    /** Folds one typing delta into the tracked counts, cap enforced. */
    fun recordTyped(
        state: DictionaryPromptState,
        delta: Map<String, Int>,
    ): DictionaryPromptState {
        if (delta.isEmpty()) return state
        val merged = state.typedWordCounts.toMutableMap()
        for ((word, count) in delta) merged[word] = (merged[word] ?: 0) + count
        val pruned = if (merged.size > MAX_TRACKED_WORDS) {
            merged.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(MAX_TRACKED_WORDS)
                .associate { it.key to it.value }
        } else merged
        return state.copy(typedWordCounts = pruned)
    }

    /**
     * The typed word that has earned an offer, if any: seen at least
     * [TYPED_WORD_THRESHOLD] times and not a known word ([isKnownWord]
     * covers the common-word list and the dictionary). The most-seen
     * candidate wins; ties break alphabetically so the choice is stable.
     */
    fun typedCandidate(
        state: DictionaryPromptState,
        isKnownWord: (String) -> Boolean,
    ): String? = state.typedWordCounts.entries
        .filter { it.value >= TYPED_WORD_THRESHOLD && !isKnownWord(it.key) }
        // R13: most-seen first, ties broken alphabetically FIRST — the
        // documented stable choice, and the same tie-break [recordTyped]
        // prunes by. maxWithOrNull over (count, key) picked the
        // alphabetically LAST word on a tie instead.
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .firstOrNull()
        ?.key

    /**
     * The correction worth offering: the first edit-derived suggestion the
     * dictionary does not already record (same test [VocabularyLearning]
     * applies to its dialog: term and heard form together are new).
     */
    fun correctionCandidate(
        suggestions: List<VocabularySuggestion>,
        dictionary: List<VocabularyEntry>,
    ): VocabularySuggestion? = suggestions.firstOrNull { suggestion ->
        dictionary.none { entry ->
            entry.term.equals(suggestion.term, true) &&
                entry.aliases.any { it.equals(suggestion.heard, true) }
        }
    }
}
