package com.flowdictation.android

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * R2-BUG-02: case conversion in the text pipeline must not follow the
 * device locale. On a Turkish-locale phone, no-arg uppercase()/lowercase()
 * maps i -> İ and I -> ı, corrupting ordinary English dictation.
 */
class LocaleRootSweepR2Test {

    private var previous: Locale? = null

    @Before fun useTurkishLocale() {
        previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr"))
    }

    @After fun restoreLocale() {
        previous?.let { Locale.setDefault(it) }
    }

    @Test fun promptCleanupCapitalizesEnglishIUnderTurkishLocale() {
        assertEquals(
            "I went home. I left",
            PromptCleanup.clean("i went home. i left", capitalizeSentences = true),
        )
    }

    @Test fun meaningWordsPreservedStaysTrueUnderTurkishLocale() {
        assertTrue(FormattingEngine.meaningWordsPreserved("I did not go", "I did not go"))
    }
}
