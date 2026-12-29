package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldClassifierTest {
    private val textClass = 0x1
    private val multiLine = 0x20000
    private val imeMultiLine = 0x40000

    private fun facts(
        inputType: Int = textClass,
        multiLine: Boolean = false,
        password: Boolean = false,
        className: String? = "android.widget.EditText",
        hint: String? = null,
        packageName: String = "com.example.app",
        sensitive: Boolean = false,
    ) = FieldFacts(packageName, inputType, multiLine, password, className, hint, sensitive)

    @Test fun multiLineTextFieldIsProseWithSafeBreaks() {
        val result = FieldClassifier.classify(facts(inputType = textClass or multiLine))
        assertEquals(FieldKind.PROSE, result.kind)
        assertTrue(result.safeMultiline)
        assertFalse(result.literal)
    }

    @Test fun nodeMultiLineFlagCountsAsEvidence() {
        val result = FieldClassifier.classify(facts(inputType = textClass, multiLine = true))
        assertEquals(FieldClassification(FieldKind.PROSE, true), result)
        assertEquals(FieldClassification(FieldKind.PROSE, true), FieldClassifier.classify(facts(inputType = textClass or imeMultiLine)))
    }

    @Test fun plainTextFieldWithoutMultiLineIsSingleLine() {
        val result = FieldClassifier.classify(facts(inputType = textClass))
        assertEquals(FieldKind.SINGLE_LINE, result.kind)
        assertFalse(result.safeMultiline)
        assertTrue(result.literal)
    }

    @Test fun passwordVariationsAreBlockedEvenWhenMultiLine() {
        listOf(0x80, 0x90, 0xe0).forEach { variation ->
            val result = FieldClassifier.classify(facts(inputType = textClass or variation or multiLine))
            assertEquals("variation $variation", FieldKind.PASSWORD, result.kind)
            assertTrue(result.blocked)
        }
        assertEquals(FieldKind.PASSWORD, FieldClassifier.classify(facts(inputType = 0x2 or 0x10)).kind)
        assertEquals(FieldKind.PASSWORD, FieldClassifier.classify(facts(inputType = textClass or multiLine, password = true)).kind)
    }

    @Test fun sensitiveAndOwnPackagesAreExcluded() {
        assertEquals(FieldKind.EXCLUDED, FieldClassifier.classify(facts(sensitive = true)).kind)
        assertEquals(FieldKind.EXCLUDED, FieldClassifier.classify(facts(packageName = "com.flowdictation.android")).kind)
        assertEquals(FieldKind.EXCLUDED, FieldClassifier.classify(facts(packageName = "com.flowdictation.android.preview")).kind)
        assertEquals(FieldKind.EXCLUDED, FieldClassifier.classify(facts(packageName = "com.android.settings")).kind)
    }

    @Test fun uriEmailNumberAndPhoneFieldsAreLiteral() {
        listOf(textClass or 0x10, textClass or 0x20, textClass or 0xd0, 0x2, 0x3, 0x4).forEach { type ->
            val result = FieldClassifier.classify(facts(inputType = type or multiLine))
            assertEquals("input type $type", FieldKind.SINGLE_LINE, result.kind)
            assertFalse(result.safeMultiline)
        }
    }

    @Test fun searchHintsClassesAndFilterVariationAreSearch() {
        assertEquals(FieldKind.SEARCH, FieldClassifier.classify(facts(inputType = textClass or multiLine, hint = "Search mail")).kind)
        assertEquals(FieldKind.SEARCH, FieldClassifier.classify(facts(hint = "Search")).kind)
        assertEquals(FieldKind.SEARCH, FieldClassifier.classify(facts(className = "androidx.appcompat.widget.SearchView\$SearchAutoComplete")).kind)
        assertEquals(FieldKind.SEARCH, FieldClassifier.classify(facts(inputType = textClass or 0xb0)).kind)
    }

    @Test fun subjectAndRecipientHintsOverrideMultiLineEvidence() {
        listOf("Subject", "To", "Cc", "Bcc", "Recipients", "Title").forEach { hint ->
            val result = FieldClassifier.classify(facts(inputType = textClass or multiLine, hint = hint))
            assertEquals(hint, FieldKind.SINGLE_LINE, result.kind)
        }
        assertEquals(FieldKind.PROSE, FieldClassifier.classify(facts(inputType = textClass or multiLine, hint = "Compose email")).kind)
        assertEquals(FieldKind.PROSE, FieldClassifier.classify(facts(inputType = textClass or multiLine, hint = "Type a message")).kind)
    }

    @Test fun terminalsAndCodeEditorsAreLiteralByPackageOrClass() {
        assertEquals(FieldKind.TERMINAL, FieldClassifier.classify(facts(inputType = textClass or multiLine, packageName = "com.termux")).kind)
        assertEquals(FieldKind.CODE, FieldClassifier.classify(facts(inputType = textClass or multiLine, packageName = "com.foxdebug.acode")).kind)
        assertEquals(FieldKind.TERMINAL, FieldClassifier.classify(facts(inputType = textClass or multiLine, className = "com.example.TerminalView")).kind)
        assertEquals(FieldKind.CODE, FieldClassifier.classify(facts(inputType = textClass or multiLine, className = "io.github.rosemoe.sora.widget.CodeEditor")).kind)
    }

    @Test fun passwordInputTypeHelperMatchesThePolicyMask() {
        assertTrue(FieldClassifier.passwordInputType(textClass or 0x80))
        assertFalse(FieldClassifier.passwordInputType(textClass or multiLine))
        assertTrue(FieldClassifier.multiLineInputType(textClass or multiLine))
        assertFalse(FieldClassifier.multiLineInputType(0x2 or multiLine))
    }

    @Test fun numericInputClassesAreNumberFields() {
        assertTrue(FieldClassifier.isNumericInputType(0x2))            // number (amounts, card numbers)
        assertTrue(FieldClassifier.isNumericInputType(0x2 or 0x10))    // number password (PIN): still the number class
        assertTrue(FieldClassifier.isNumericInputType(0x2 or 0x2000))  // number with the decimal flag
        assertTrue(FieldClassifier.isNumericInputType(0x3))            // phone
        assertTrue(FieldClassifier.isNumericInputType(0x4))            // datetime
        assertFalse(FieldClassifier.isNumericInputType(textClass))
        assertFalse(FieldClassifier.isNumericInputType(textClass or 0x80)) // text password is not a number field
        assertFalse(FieldClassifier.isNumericInputType(0))             // no input type declared
    }
}
