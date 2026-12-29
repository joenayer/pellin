package com.flowdictation.android

import java.util.Locale

/**
 * Bubble categories: groups of apps the floating bubble can be kept out of
 * as a class, next to the per-app list (see [BubbleExclusions]). Joel's
 * ask, Oct 20, 2026: "instead of only app exclusions, do category
 * exclusions — a category like Finance is by default excluded; things you
 * don't want to talk into, but rather type numbers."
 *
 * Android exposes no store category for other apps, so a category is
 * Pellin's own on-device data: a curated list of well-known packages, plus
 * a keyword fallback over the package name and the app's label for anything
 * unlisted. Nothing here leaves the phone and no package manager is needed,
 * so the resolution is unit-testable.
 *
 * The second axis is the FIELD, not the app: a numeric field (inputType
 * class number / phone / datetime — see [FieldClassifier.isNumericInputType])
 * suppresses the bubble in any app while the "Number fields" toggle is on.
 * Password and data-sensitive fields are a harder block that already lives
 * in the accessibility gate itself and is not modelled here.
 *
 * Precedence, highest first: per-app override (off or always-on) >
 * number-field axis > app category > default (bubble allowed). An explicit
 * per-app "always on" therefore beats both category axes: it is the most
 * specific thing the user ever said about that app.
 */
object BubbleCategories {
    /** One category: its curated packages and its keyword fallback. */
    data class Category(
        val id: String,
        val label: String,
        val packages: Set<String>,
        val keywords: List<String>,
        val excludedByDefault: Boolean,
        /**
         * G17 (Round 15, Stream G): the category's effect in plain
         * words, shown under its Settings row — what the default
         * actually does, not just the category's name.
         */
        val consequence: String = "",
    )

    const val FINANCE_ID = "finance"
    const val SECURITY_ID = "security"

    val FINANCE = Category(
        id = FINANCE_ID,
        label = "Finance & banking",
        packages = setOf(
            // Banks.
            "com.chase.sig.android", "com.infonow.bofa", "com.wf.wellsfargomobile",
            "com.citi.citimobile", "com.konylabs.capitalone", "com.usbank.mobilebanking",
            "com.discoverfinancial.mobile", "com.fifththird.mobile",
            "com.ally.MobileBanking", "com.schwab.mobile",
            "com.sofi.mobile", "com.chime.android",
            // Brokerage and investing.
            "com.ameritrade.android", "com.fidelity.android", "com.etrade.mobilepro.activity",
            "com.robinhood.android", "com.vanguard", "com.etoro.app",
            "com.interactivebrokers.ibkr", "com.acorns.android",
            "com.stash.stashinvest", "com.m1finance.android",
            // Payments, wallets, crypto.
            "com.paypal.android.p2pmobile", "com.venmo", "com.squareup.cash",
            "com.google.android.apps.walletnfcrel", "com.coinbase.android", "com.binance.dev",
            "com.ledger.live", "io.metamask",
            "com.wallet.crypto.trustapp", "com.zellepay.zelle",
            // Credit and money management.
            "com.experian.experianone", "com.creditkarma.mobile",
            "com.mint", "com.rocketmoney.app", "com.ynab.ynab",
        ),
        keywords = listOf(
            "bank", "wallet", "invest", "trading", "crypto", "finance", "broker",
            "exchange", "creditunion", "savings", "stocks", "forex", "money", "payment",
        ),
        excludedByDefault = true,
        consequence = "While on, the bubble never appears in finance and banking apps.",
    )

    val SECURITY = Category(
        id = SECURITY_ID,
        label = "Password managers & authenticators",
        packages = setOf(
            "com.onepassword.android", "com.agilebits.onepassword", "com.lastpass.lpandroid",
            "com.x8bit.bitwarden", "com.dashlane",
            "com.google.android.apps.authenticator2", "com.authy.authy",
            "com.azure.authenticator", "com.duosecurity.duomobile",
            "com.okta.android.auth", "keepass2android.keepass2android",
            "com.enpass.app", "io.proton.pass.android",
        ),
        keywords = listOf("password", "authenticator", "vault", "passwort", "keepass"),
        excludedByDefault = false,
        consequence = "While on, the bubble never appears in password managers and authenticator apps.",
    )

    /** Every category, in Settings display order. */
    val ALL: List<Category> = listOf(FINANCE, SECURITY)

    /** Categories whose bubble suppression is on before the user changes anything. */
    val DEFAULT_EXCLUDED_IDS: Set<String> =
        ALL.filter { it.excludedByDefault }.map { it.id }.toSet()

    fun byId(id: String): Category? = ALL.firstOrNull { it.id == id }

    /**
     * The category [packageName] belongs to: an exact curated-package hit
     * first, then the keyword fallback over the package name and (when the
     * caller could read it) the app's store label. Null when nothing fits.
     */
    fun categoryOf(packageName: String?, label: String? = null): Category? {
        if (packageName.isNullOrBlank()) return null
        for (category in ALL) if (packageName in category.packages) return category
        val pkg = packageName.lowercase(Locale.ROOT)
        val name = label?.lowercase(Locale.ROOT).orEmpty()
        for (category in ALL) {
            if (category.keywords.any { it in pkg || it in name }) return category
        }
        return null
    }
}

/** What the user last said about one app, if anything. */
enum class BubbleAppOverride { NONE, EXCLUDED, ALLOWED }

/** Why the bubble gate landed where it did; drives the diagnostics wording. */
enum class BubbleSuppression {
    NONE, APP_EXCLUDED, APP_ALLOWED, NUMBER_FIELD, CATEGORY,
}

/** The resolved bubble decision for one focused field. */
data class BubbleGateDecision(
    val allowed: Boolean,
    val reason: BubbleSuppression,
    val category: BubbleCategories.Category?,
)

/**
 * The pure precedence resolution behind the bubble gate. The accessibility
 * service gathers the inputs (per-app override from [Prefs], the field's
 * inputType, the category match) and this decides; hard safety blocks
 * (password, data-sensitive) are checked separately by the gate and always
 * win over an "allowed" result here.
 */
object BubbleCategoryPolicy {
    fun decide(
        override: BubbleAppOverride,
        category: BubbleCategories.Category?,
        excludedCategoryIds: Set<String>,
        numberField: Boolean,
        numberFieldsOff: Boolean,
    ): BubbleGateDecision = when {
        override == BubbleAppOverride.EXCLUDED ->
            BubbleGateDecision(allowed = false, BubbleSuppression.APP_EXCLUDED, category)
        override == BubbleAppOverride.ALLOWED ->
            BubbleGateDecision(allowed = true, BubbleSuppression.APP_ALLOWED, category)
        numberField && numberFieldsOff ->
            BubbleGateDecision(allowed = false, BubbleSuppression.NUMBER_FIELD, category)
        category != null && category.id in excludedCategoryIds ->
            BubbleGateDecision(allowed = false, BubbleSuppression.CATEGORY, category)
        else ->
            BubbleGateDecision(allowed = true, BubbleSuppression.NONE, category)
    }
}
