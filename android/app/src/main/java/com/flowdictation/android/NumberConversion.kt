package com.flowdictation.android

/**
 * The Settings choice for how strongly [NumberFormatter] rewrites
 * spoken number words as digits ("Number conversion" in Settings,
 * stored as "number_conversion" in [Prefs]).
 *
 * The desktop formatter was convicted of context-blind conversion —
 * "not one long one" -> "not 1 long 1", "T three" -> "T 3",
 * "five by seven" -> "five by 7" (one side converted, the other not).
 * This enum is the same three-way choice the desktop fix ships, with
 * the same stored ids:
 *
 * - [RESTRICTED] — the default. Only spans that anchor themselves
 *   convert: multi-word quantities ("twenty four" -> 24), money,
 *   percents, times, dates, measurements ("two hours late" ->
 *   "2 hours late") and dimension spans claimed whole
 *   ("five by seven" -> "5 by 7"). A lone number word in plain prose
 *   stays a word, a lone "one" always stays a word, number words
 *   inside names stay words, and a span converts wholly or not at all.
 * - [FULL] — the pre-fix behaviour, kept as a choice: every number
 *   phrase the parser can read becomes digits, in any context.
 * - [OFF] — number words are never rewritten; what the person said
 *   is what lands.
 */
enum class NumberConversion(val id: String) {
    FULL("full"),
    RESTRICTED("restricted"),
    OFF("off");

    companion object {
        /**
         * Unknown or absent stored values fall back to [RESTRICTED]:
         * the fix's default. A value this build cannot read must not
         * silently widen conversion back to the convicted behaviour.
         */
        fun fromId(id: String?): NumberConversion =
            entries.firstOrNull { it.id == id } ?: RESTRICTED
    }
}
