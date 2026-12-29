package com.flowdictation.android

/**
 * The writing style a destination gets. [id] is the shared contract context name; [label] is
 * the Settings wording. Order is the order shown on the App style page.
 */
enum class WritingStyle(val id: String, val label: String) {
    MESSAGE("chat", "Message"),
    EMAIL("email", "Email"),
    PROMPT("ai_prompt", "Prompt"),
    NOTES("notes", "Notes"),
    GENTLE("unknown", "Gentle"),
    LEAVE("leave_alone", "Leave as spoken");

    companion object {
        fun fromId(id: String?): WritingStyle? = values().firstOrNull { it.id == id }
    }
}

/**
 * Local, verified app table from the shared specification, section 5. Package identifiers were
 * checked against the Play Store listings on 16 October 2026. Anything unknown is Gentle. Browsers
 * use the page host only when a browser exposes its address bar cheaply; otherwise Gentle.
 */
object AppStyles {
    data class KnownApp(val packageName: String, val name: String, val style: WritingStyle)

    val DEFAULTS: List<KnownApp> = listOf(
        KnownApp("com.whatsapp", "WhatsApp", WritingStyle.MESSAGE),
        KnownApp("com.whatsapp.w4b", "WhatsApp Business", WritingStyle.MESSAGE),
        KnownApp("org.thoughtcrime.securesms", "Signal", WritingStyle.MESSAGE),
        KnownApp("com.google.android.apps.messaging", "Messages", WritingStyle.MESSAGE),
        KnownApp("com.samsung.android.messaging", "Samsung Messages", WritingStyle.MESSAGE),
        KnownApp("org.telegram.messenger", "Telegram", WritingStyle.MESSAGE),
        KnownApp("com.Slack", "Slack", WritingStyle.MESSAGE),
        KnownApp("com.microsoft.teams", "Teams", WritingStyle.MESSAGE),
        KnownApp("com.google.android.gm", "Gmail", WritingStyle.EMAIL),
        KnownApp("com.microsoft.office.outlook", "Outlook", WritingStyle.EMAIL),
        KnownApp("com.openai.chatgpt", "ChatGPT", WritingStyle.PROMPT),
        KnownApp("com.anthropic.claude", "Claude", WritingStyle.PROMPT),
        KnownApp("com.google.android.apps.bard", "Gemini", WritingStyle.PROMPT),
        KnownApp("com.google.android.keep", "Keep", WritingStyle.NOTES),
        KnownApp("com.google.android.apps.docs.editors.docs", "Docs", WritingStyle.NOTES),
        KnownApp("com.termux", "Termux", WritingStyle.LEAVE),
        KnownApp("com.foxdebug.acode", "Acode", WritingStyle.LEAVE),
        KnownApp("com.foxdebug.acodefree", "Acode", WritingStyle.LEAVE),
        KnownApp("com.aide.ui", "AIDE", WritingStyle.LEAVE),
    )

    private val terminals = setOf("com.termux")
    private val codeEditors = setOf("com.foxdebug.acode", "com.foxdebug.acodefree", "com.aide.ui")

    /** Browser package to the view id of its address bar text. Read only when the package matches. */
    val BROWSER_URL_BARS: Map<String, String> = mapOf(
        "com.android.chrome" to "com.android.chrome:id/url_bar",
        "com.chrome.beta" to "com.chrome.beta:id/url_bar",
        "com.chrome.dev" to "com.chrome.dev:id/url_bar",
        "com.chrome.canary" to "com.chrome.canary:id/url_bar",
        "org.chromium.chrome" to "org.chromium.chrome:id/url_bar",
        "com.brave.browser" to "com.brave.browser:id/url_bar",
        "com.microsoft.emmx" to "com.microsoft.emmx:id/url_bar",
        "com.vivaldi.browser" to "com.vivaldi.browser:id/url_bar",
        "org.mozilla.firefox" to "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
        "org.mozilla.fenix" to "org.mozilla.fenix:id/mozac_browser_toolbar_url_view",
        "com.sec.android.app.sbrowser" to "com.sec.android.app.sbrowser:id/location_bar_edit_text",
    )

    private val browserNames = mapOf(
        "com.android.chrome" to "Chrome", "com.chrome.beta" to "Chrome Beta", "com.chrome.dev" to "Chrome Dev",
        "com.chrome.canary" to "Chrome Canary", "org.chromium.chrome" to "Chromium", "com.brave.browser" to "Brave",
        "com.microsoft.emmx" to "Edge", "com.vivaldi.browser" to "Vivaldi", "org.mozilla.firefox" to "Firefox",
        "org.mozilla.fenix" to "Firefox", "com.sec.android.app.sbrowser" to "Samsung Internet",
    )

    /** Exact normalized hosts from the specification. Subdomains need their own entries. */
    private val hosts: Map<String, WritingStyle> = mapOf(
        "web.whatsapp.com" to WritingStyle.MESSAGE,
        "messages.google.com" to WritingStyle.MESSAGE,
        "web.telegram.org" to WritingStyle.MESSAGE,
        "teams.microsoft.com" to WritingStyle.MESSAGE,
        "teams.cloud.microsoft" to WritingStyle.MESSAGE,
        "mail.google.com" to WritingStyle.EMAIL,
        "outlook.live.com" to WritingStyle.EMAIL,
        "outlook.office.com" to WritingStyle.EMAIL,
        "outlook.office365.com" to WritingStyle.EMAIL,
        "chatgpt.com" to WritingStyle.PROMPT,
        "claude.ai" to WritingStyle.PROMPT,
        "gemini.google.com" to WritingStyle.PROMPT,
        "keep.google.com" to WritingStyle.NOTES,
        "docs.google.com" to WritingStyle.NOTES,
    )
    private val hostSuffixes: Map<String, WritingStyle> = mapOf(".slack.com" to WritingStyle.MESSAGE)
    private val hostPattern = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")

    fun isTerminal(packageName: String): Boolean = packageName in terminals
    fun isCodeEditor(packageName: String): Boolean = packageName in codeEditors
    fun isBrowser(packageName: String): Boolean = packageName in BROWSER_URL_BARS

    fun known(packageName: String): KnownApp? = DEFAULTS.firstOrNull { it.packageName == packageName }

    /** A display name without the package manager: the table, the browser list, else the package itself. */
    fun fallbackName(packageName: String): String =
        known(packageName)?.name ?: browserNames[packageName] ?: packageName

    /**
     * Extracts a host from what a browser shows in its address bar. Chrome shows a bare host or a
     * full URL; anything that is not a plain host is dropped. The text itself is never retained.
     */
    fun hostOf(addressBarText: String?): String? {
        var value = addressBarText?.trim()?.lowercase() ?: return null
        if (value.isEmpty() || value.any { it.isWhitespace() }) return null
        value = value.substringAfter("://", value)
        value = value.substringBefore('/').substringBefore('?').substringBefore('#')
        value = value.substringAfterLast('@')
        value = value.substringBefore(':')
        return value.takeIf { hostPattern.matches(it) }
    }

    fun styleForHost(host: String?): WritingStyle? {
        val value = host?.lowercase() ?: return null
        hosts[value]?.let { return it }
        return hostSuffixes.entries.firstOrNull { value.endsWith(it.key) && value.length > it.key.length }?.value
    }

    /**
     * The automatic-style wording for one row of the App styles LIST
     * (B3-10). The list has no page host, so for a browser — whose real
     * style is decided by the site (see [automaticStyle] with a host,
     * and the detail page's own note) — the row must not assert the
     * no-host fallback as if it were the rule: it names both outcomes.
     * Every other app keeps its [automaticStyle] label verbatim.
     */
    fun listAutomaticLabel(packageName: String): String =
        if (isBrowser(packageName)) "Site style or Gentle" else automaticStyle(packageName).label

    /** The style an app gets without an override: the table, then the host, then Gentle. */
    fun automaticStyle(packageName: String, host: String? = null): WritingStyle {
        known(packageName)?.let { return it.style }
        if (isBrowser(packageName)) return styleForHost(host) ?: WritingStyle.GENTLE
        return WritingStyle.GENTLE
    }

    /** Browser overrides can only be Gentle or Leave as spoken: a site style belongs to a host, not every tab. */
    fun choicesFor(packageName: String): List<WritingStyle> =
        if (isBrowser(packageName)) listOf(WritingStyle.GENTLE, WritingStyle.LEAVE) else WritingStyle.values().toList()

    /**
     * Order from the specification: hard field exclusions, safe insertion capability, override,
     * verified app and field role, Gentle. A literal field always resolves to Leave as spoken.
     */
    fun resolve(
        packageName: String,
        field: FieldClassification,
        override: WritingStyle?,
        host: String? = null,
    ): WritingStyle {
        if (field.literal) return WritingStyle.LEAVE
        if (override != null) return override
        return automaticStyle(packageName, host)
    }

    /**
     * The rows for the App styles list: apps dictated into, newest first, then the remaining
     * installed known apps by name. Only packages the phone can name appear; the app's own
     * package and its test package never do. [labels] maps a package to its installed label, or
     * null when the package manager cannot resolve it.
     */
    fun listRows(
        recent: List<String>,
        ownPackage: String,
        labels: (String) -> String?,
    ): List<Pair<String, String>> {
        val excluded = setOf(ownPackage, "$ownPackage.test", "com.flowdictation.android", "com.flowdictation.android.preview")
        fun resolve(packageName: String): Pair<String, String>? {
            if (packageName in excluded || packageName.endsWith(".test")) return null
            val label = labels(packageName)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return packageName to label
        }
        val recentRows = recent.distinct().mapNotNull(::resolve)
        val seen = recentRows.map { it.first }.toMutableSet()
        val knownRows = DEFAULTS.map { it.packageName }.filter { seen.add(it) }.mapNotNull(::resolve)
            .sortedBy { it.second.lowercase() }
        return recentRows + knownRows
    }

    /**
     * The raw words each style's example starts from (I-061). One shared
     * scene, phrased so each style's own formatting shows: the email
     * greeting break, the prompt/notes list markers, Gentle's spacing,
     * and Leave as spoken's untouched words.
     */
    fun exampleRaw(style: WritingStyle): String = when (style) {
        WritingStyle.MESSAGE -> "See you soon."
        WritingStyle.EMAIL -> "Hi Anna, see you soon."
        WritingStyle.PROMPT -> "Bullet point, first draft, next bullet, second draft"
        WritingStyle.NOTES -> "Bullet point, first draft, next bullet, second draft"
        WritingStyle.GENTLE -> "See you  soon."
        WritingStyle.LEAVE -> "see you soon"
    }

    /**
     * The example shown on the App style page: [FormattingEngine]'s actual
     * output for [exampleRaw], so the card can never promise formatting
     * the engine does not perform. Pinned by AppStylesTest.
     */
    fun example(style: WritingStyle): String = FormattingEngine.format(
        FormattingEngine.Request(
            raw = exampleRaw(style),
            context = style.id,
            field = FormattingEngine.Field("prose", true, true),
            settings = FormattingEngine.Settings(wholeMessage = style == WritingStyle.MESSAGE),
        ),
    ).text
}
