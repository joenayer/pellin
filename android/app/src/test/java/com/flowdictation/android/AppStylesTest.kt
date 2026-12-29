package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStylesTest {
    private val prose = FieldClassification(FieldKind.PROSE, true)
    private val singleLine = FieldClassification(FieldKind.SINGLE_LINE, false)

    @Test fun defaultTableMatchesTheSpecification() {
        val expected = mapOf(
            "com.whatsapp" to WritingStyle.MESSAGE,
            "org.thoughtcrime.securesms" to WritingStyle.MESSAGE,
            "com.google.android.apps.messaging" to WritingStyle.MESSAGE,
            "com.samsung.android.messaging" to WritingStyle.MESSAGE,
            "org.telegram.messenger" to WritingStyle.MESSAGE,
            "com.Slack" to WritingStyle.MESSAGE,
            "com.microsoft.teams" to WritingStyle.MESSAGE,
            "com.google.android.gm" to WritingStyle.EMAIL,
            "com.microsoft.office.outlook" to WritingStyle.EMAIL,
            "com.openai.chatgpt" to WritingStyle.PROMPT,
            "com.anthropic.claude" to WritingStyle.PROMPT,
            "com.google.android.apps.bard" to WritingStyle.PROMPT,
            "com.google.android.keep" to WritingStyle.NOTES,
            "com.google.android.apps.docs.editors.docs" to WritingStyle.NOTES,
            "com.termux" to WritingStyle.LEAVE,
        )
        expected.forEach { (packageName, style) ->
            assertEquals(packageName, style, AppStyles.automaticStyle(packageName))
            assertEquals(packageName, style, AppStyles.resolve(packageName, prose, null))
        }
        assertEquals(expected.keys.size, AppStyles.DEFAULTS.map { it.packageName }.intersect(expected.keys).size)
        assertEquals("no duplicate packages", AppStyles.DEFAULTS.size, AppStyles.DEFAULTS.map { it.packageName }.toSet().size)
    }

    @Test fun unknownAppsAreGentle() {
        assertEquals(WritingStyle.GENTLE, AppStyles.automaticStyle("com.example.unknown"))
        assertEquals(WritingStyle.GENTLE, AppStyles.resolve("com.example.unknown", prose, null))
        assertEquals("com.example.unknown", AppStyles.fallbackName("com.example.unknown"))
        assertEquals("WhatsApp", AppStyles.fallbackName("com.whatsapp"))
        assertEquals("Chrome", AppStyles.fallbackName("com.android.chrome"))
    }

    @Test fun overridesWinOverTheTableButNeverOverLiteralFields() {
        assertEquals(WritingStyle.NOTES, AppStyles.resolve("com.whatsapp", prose, WritingStyle.NOTES))
        assertEquals(WritingStyle.LEAVE, AppStyles.resolve("com.whatsapp", singleLine, WritingStyle.NOTES))
        assertEquals(WritingStyle.LEAVE, AppStyles.resolve("com.whatsapp", FieldClassification(FieldKind.SEARCH, false), null))
        assertEquals(WritingStyle.LEAVE, AppStyles.resolve("com.whatsapp", FieldClassification(FieldKind.PASSWORD, false), WritingStyle.MESSAGE))
        assertEquals(WritingStyle.MESSAGE, AppStyles.resolve("com.example.unknown", prose, WritingStyle.MESSAGE))
    }

    @Test fun browsersUseExactHostsOrGentle() {
        assertEquals(WritingStyle.EMAIL, AppStyles.resolve("com.android.chrome", prose, null, "mail.google.com"))
        assertEquals(WritingStyle.PROMPT, AppStyles.resolve("org.mozilla.firefox", prose, null, "claude.ai"))
        assertEquals(WritingStyle.MESSAGE, AppStyles.resolve("com.android.chrome", prose, null, "acme.slack.com"))
        assertEquals(WritingStyle.GENTLE, AppStyles.resolve("com.android.chrome", prose, null, "slack.com"))
        assertEquals(WritingStyle.GENTLE, AppStyles.resolve("com.android.chrome", prose, null, "notmail.google.com"))
        assertEquals(WritingStyle.GENTLE, AppStyles.resolve("com.android.chrome", prose, null, "example.com"))
        assertEquals(WritingStyle.GENTLE, AppStyles.resolve("com.android.chrome", prose, null, null))
        assertEquals(WritingStyle.LEAVE, AppStyles.resolve("com.android.chrome", prose, WritingStyle.LEAVE, "mail.google.com"))
        assertEquals(listOf(WritingStyle.GENTLE, WritingStyle.LEAVE), AppStyles.choicesFor("com.android.chrome"))
        assertEquals(WritingStyle.values().toList(), AppStyles.choicesFor("com.whatsapp"))
    }

    @Test fun addressBarTextReducesToAPlainHostOrNothing() {
        assertEquals("mail.google.com", AppStyles.hostOf("mail.google.com"))
        assertEquals("mail.google.com", AppStyles.hostOf("https://mail.google.com/mail/u/0/#inbox?compose=new"))
        assertEquals("claude.ai", AppStyles.hostOf("Claude.AI/chat/abc"))
        assertEquals("example.com", AppStyles.hostOf("user@example.com:8443/path"))
        assertNull(AppStyles.hostOf("Search or type URL"))
        assertNull(AppStyles.hostOf(""))
        assertNull(AppStyles.hostOf(null))
        assertNull(AppStyles.hostOf("localhost"))
        assertNull(AppStyles.hostOf("chrome://flags"))
        assertTrue(AppStyles.isBrowser("com.android.chrome"))
    }

    @Test fun examplesAreWhatTheEngineProducesForTheirStatedRawInput() {
        // I-061: one example per style, each pinned to the engine's actual
        // output for the style's stated raw input, and all six distinct —
        // the Example card exists to show the difference between styles.
        val field = FormattingEngine.Field("prose", true, true)
        WritingStyle.values().forEach { style ->
            val settings = FormattingEngine.Settings(wholeMessage = style == WritingStyle.MESSAGE)
            assertEquals(style.name, AppStyles.example(style), FormattingEngine.format(FormattingEngine.Request(
                AppStyles.exampleRaw(style), style.id, field, settings)).text)
        }
        assertEquals(WritingStyle.values().size, WritingStyle.values().map { AppStyles.example(it) }.toSet().size)
        assertEquals("See you soon", AppStyles.example(WritingStyle.MESSAGE))
        assertEquals("Hi Anna,\n\nSee you soon.", AppStyles.example(WritingStyle.EMAIL))
        assertEquals("- First draft\n- Second draft", AppStyles.example(WritingStyle.PROMPT))
        assertEquals("\u2022 First draft\n\u2022 Second draft", AppStyles.example(WritingStyle.NOTES))
        assertEquals("See you soon.", AppStyles.example(WritingStyle.GENTLE))
        assertEquals("see you soon", AppStyles.example(WritingStyle.LEAVE))
    }

    @Test fun styleIdsRoundTrip() {
        WritingStyle.values().forEach { assertEquals(it, WritingStyle.fromId(it.id)) }
        assertNull(WritingStyle.fromId("polished"))
        assertNull(WritingStyle.fromId(null))
    }
}
