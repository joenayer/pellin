package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleCategoryPolicyTest {
    private val finance = BubbleCategories.FINANCE
    private val security = BubbleCategories.SECURITY

    private fun decide(
        override: BubbleAppOverride = BubbleAppOverride.NONE,
        category: BubbleCategories.Category? = null,
        excludedCategories: Set<String> = emptySet(),
        numberField: Boolean = false,
        numberFieldsOff: Boolean = true,
    ) = BubbleCategoryPolicy.decide(override, category, excludedCategories, numberField, numberFieldsOff)

    @Test fun defaultIsAllowed() {
        val decision = decide()
        assertTrue(decision.allowed)
        assertEquals(BubbleSuppression.NONE, decision.reason)
    }

    @Test fun appExclusionBeatsEverything() {
        val decision = decide(
            override = BubbleAppOverride.EXCLUDED, category = finance,
            excludedCategories = emptySet(), numberField = false, numberFieldsOff = false)
        assertFalse(decision.allowed)
        assertEquals(BubbleSuppression.APP_EXCLUDED, decision.reason)
    }

    @Test fun appAllowBeatsExcludedCategory() {
        val decision = decide(
            override = BubbleAppOverride.ALLOWED, category = finance,
            excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        assertTrue(decision.allowed)
        assertEquals(BubbleSuppression.APP_ALLOWED, decision.reason)
    }

    @Test fun appAllowBeatsNumberFieldSuppression() {
        val decision = decide(
            override = BubbleAppOverride.ALLOWED, category = finance,
            excludedCategories = setOf(BubbleCategories.FINANCE_ID),
            numberField = true, numberFieldsOff = true)
        assertTrue(decision.allowed)
        assertEquals(BubbleSuppression.APP_ALLOWED, decision.reason)
    }

    @Test fun numberFieldSuppressesInAnyAppWhileToggleOn() {
        val decision = decide(category = null, numberField = true, numberFieldsOff = true)
        assertFalse(decision.allowed)
        assertEquals(BubbleSuppression.NUMBER_FIELD, decision.reason)
    }

    @Test fun numberFieldAllowedWhenToggleOff() {
        val decision = decide(category = null, numberField = true, numberFieldsOff = false)
        assertTrue(decision.allowed)
    }

    @Test fun numberFieldBeatsAppCategory() {
        // Both category axes apply to one field: the field axis is the more
        // specific one and names the reason.
        val decision = decide(
            category = finance, excludedCategories = setOf(BubbleCategories.FINANCE_ID),
            numberField = true, numberFieldsOff = true)
        assertFalse(decision.allowed)
        assertEquals(BubbleSuppression.NUMBER_FIELD, decision.reason)
    }

    @Test fun excludedCategorySuppresses() {
        val decision = decide(
            category = finance, excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        assertFalse(decision.allowed)
        assertEquals(BubbleSuppression.CATEGORY, decision.reason)
        assertEquals(finance, decision.category)
    }

    @Test fun categoryNotExcludedAllows() {
        val decision = decide(category = security, excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        assertTrue(decision.allowed)
        assertEquals(BubbleSuppression.NONE, decision.reason)
    }

    @Test fun financeIsExcludedByDefaultAndSecurityIsNot() {
        assertEquals(setOf(BubbleCategories.FINANCE_ID), BubbleCategories.DEFAULT_EXCLUDED_IDS)
        assertTrue(finance.excludedByDefault)
        assertFalse(security.excludedByDefault)
    }

    @Test fun curatedPackagesResolveWithoutLabels() {
        assertEquals(finance, BubbleCategories.categoryOf("com.venmo"))
        assertEquals(finance, BubbleCategories.categoryOf("com.coinbase.android"))
        assertEquals(security, BubbleCategories.categoryOf("com.x8bit.bitwarden"))
        assertNull(BubbleCategories.categoryOf("com.whatsapp"))
        assertNull(BubbleCategories.categoryOf(null))
        assertNull(BubbleCategories.categoryOf(""))
    }

    @Test fun keywordFallbackMatchesPackageAndLabel() {
        assertEquals(finance, BubbleCategories.categoryOf("com.example.firstbank"))
        assertEquals(finance, BubbleCategories.categoryOf("com.example.app", "Harbor Bank"))
        assertEquals(finance, BubbleCategories.categoryOf("com.example.app", "Coin Purse Wallet"))
        assertEquals(security, BubbleCategories.categoryOf("com.example.app", "My Password Vault"))
        assertNull(BubbleCategories.categoryOf("com.example.app", "Notes"))
    }

    @Test fun curatedMatchWinsOverKeywordOfAnotherCategory() {
        // Bitwarden is curated under Security even though nothing stops a
        // label from mentioning money words.
        assertEquals(security, BubbleCategories.categoryOf("com.x8bit.bitwarden", "Bank-grade vault"))
    }
}
