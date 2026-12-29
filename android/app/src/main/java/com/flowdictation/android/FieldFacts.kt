package com.flowdictation.android

/** What kind of destination a focused field is. Ids match the shared formatting contract. */
enum class FieldKind(val id: String) {
    PROSE("prose"),
    SINGLE_LINE("single_line"),
    SEARCH("search"),
    CODE("code"),
    TERMINAL("terminal"),
    PASSWORD("password"),
    EXCLUDED("excluded"),
}

/**
 * Facts read from the focused node immediately before delivery. The hint and class name are
 * transient classification evidence; the caret text is bounded and is never captured for a
 * password or excluded field. Nothing here is persisted or logged.
 */
data class FieldFacts(
    val packageName: String,
    val inputType: Int,
    val multiLine: Boolean,
    val password: Boolean,
    val className: String?,
    val hint: String?,
    val sensitive: Boolean = false,
    val textBefore: String? = null,
    val textAfter: String? = null,
) {
    companion object {
        /** Caret context is enough for joining spaces and casing; more would be field scraping. */
        const val CARET_TEXT_BOUND = 120
    }
}

/** The classified destination handed to the formatter. */
data class FieldClassification(val kind: FieldKind, val safeMultiline: Boolean) {
    val literal: Boolean get() = kind != FieldKind.PROSE
    val blocked: Boolean get() = kind == FieldKind.PASSWORD || kind == FieldKind.EXCLUDED
}

/** Pure field classification following the shared specification, sections 4 and 5 (Android). */
object FieldClassifier {
    private const val CLASS_MASK = 0x0000000f
    private const val VARIATION_MASK = 0x00000ff0
    private const val CLASS_TEXT = 0x1
    private const val CLASS_NUMBER = 0x2
    private const val CLASS_PHONE = 0x3
    private const val CLASS_DATETIME = 0x4
    private const val TEXT_FLAG_MULTI_LINE = 0x00020000
    private const val TEXT_FLAG_IME_MULTI_LINE = 0x00040000
    private const val TEXT_VARIATION_URI = 0x10
    private const val TEXT_VARIATION_EMAIL_ADDRESS = 0x20
    private const val TEXT_VARIATION_PASSWORD = 0x80
    private const val TEXT_VARIATION_VISIBLE_PASSWORD = 0x90
    private const val TEXT_VARIATION_WEB_EMAIL_ADDRESS = 0xd0
    private const val TEXT_VARIATION_WEB_PASSWORD = 0xe0
    private const val TEXT_VARIATION_FILTER = 0xb0
    private const val NUMBER_VARIATION_PASSWORD = 0x10

    private val searchHint = Regex("(?i)^\\s*(?:search|find|filter)\\b")
    private val singleLineHint = Regex("(?i)^\\s*(?:subject|to|cc|bcc|from|recipients?|title|name|phone|number|url|address|username|user name|email)\\s*:?\\s*$")
    private val searchClass = Regex("(?i)SearchView|SearchAutoComplete|SearchBox|SearchEditText")
    private val terminalClass = Regex("(?i)Terminal|Console")
    private val codeClass = Regex("(?i)CodeEditor|CodeView|EditorView|SourceView")

    /** Packages whose fields are never read or written, beyond the service's own guard. */
    private val excludedPackages = setOf(
        "com.flowdictation.android",
        "com.flowdictation.android.preview",
        "com.android.settings",
        "com.google.android.gms",
        "com.android.keychain",
    )

    fun passwordInputType(inputType: Int): Boolean {
        val klass = inputType and CLASS_MASK
        val variation = inputType and VARIATION_MASK
        return (klass == CLASS_TEXT && variation in setOf(
            TEXT_VARIATION_PASSWORD, TEXT_VARIATION_VISIBLE_PASSWORD, TEXT_VARIATION_WEB_PASSWORD,
        )) || (klass == CLASS_NUMBER && variation == NUMBER_VARIATION_PASSWORD)
    }

    fun multiLineInputType(inputType: Int): Boolean =
        (inputType and CLASS_MASK) == CLASS_TEXT &&
            (inputType and (TEXT_FLAG_MULTI_LINE or TEXT_FLAG_IME_MULTI_LINE)) != 0

    /**
     * A field the user types numbers into rather than dictating: the number,
     * phone and datetime input classes (amounts, card numbers, PIN pads, OTP
     * boxes). This is the field axis of the bubble's category exclusions
     * (see BubbleCategories): while the "Number fields" toggle is on, such a
     * field suppresses the bubble in any app. Class-driven only, like the
     * rest of this classifier; password variations of these classes are a
     * harder block, handled by the gate's own checks, not by this test.
     */
    fun isNumericInputType(inputType: Int): Boolean =
        when (inputType and CLASS_MASK) {
            CLASS_NUMBER, CLASS_PHONE, CLASS_DATETIME -> true
            else -> false
        }

    fun classify(facts: FieldFacts): FieldClassification {
        if (facts.password || passwordInputType(facts.inputType)) return FieldClassification(FieldKind.PASSWORD, false)
        if (facts.sensitive || facts.packageName in excludedPackages) return FieldClassification(FieldKind.EXCLUDED, false)
        val klass = facts.inputType and CLASS_MASK
        val variation = facts.inputType and VARIATION_MASK
        val className = facts.className.orEmpty()
        val hint = facts.hint.orEmpty()
        if (AppStyles.isTerminal(facts.packageName) || terminalClass.containsMatchIn(className)) {
            return FieldClassification(FieldKind.TERMINAL, false)
        }
        if (AppStyles.isCodeEditor(facts.packageName) || codeClass.containsMatchIn(className)) {
            return FieldClassification(FieldKind.CODE, false)
        }
        if (searchClass.containsMatchIn(className) || searchHint.containsMatchIn(hint) ||
            (klass == CLASS_TEXT && variation == TEXT_VARIATION_FILTER)) {
            return FieldClassification(FieldKind.SEARCH, false)
        }
        if (klass == CLASS_NUMBER || klass == CLASS_PHONE || klass == CLASS_DATETIME) {
            return FieldClassification(FieldKind.SINGLE_LINE, false)
        }
        if (klass == CLASS_TEXT && variation in setOf(
                TEXT_VARIATION_URI, TEXT_VARIATION_EMAIL_ADDRESS, TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            )) {
            return FieldClassification(FieldKind.SINGLE_LINE, false)
        }
        if (singleLineHint.matches(hint)) return FieldClassification(FieldKind.SINGLE_LINE, false)
        // A multi-line flag is evidence that the field accepts line breaks. The insertion path
        // sets text directly and never presses Enter, so that evidence is enough for safe breaks.
        val multiLine = facts.multiLine || multiLineInputType(facts.inputType)
        return if (multiLine) FieldClassification(FieldKind.PROSE, true)
        else FieldClassification(FieldKind.SINGLE_LINE, false)
    }
}
