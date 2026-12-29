package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test

/**
 * Batch D — I-085 (cursor-context insertion), at the [FormattingPipeline]
 * seam the plan names. The case table is the conservative subset proven by
 * the shared golden corpus (design/2.3/formatting/golden-cases.json,
 * caret-* cases): mid-sentence joins decapitalise only ordinary sentence
 * starters (proper names and pronouns keep their case), sentence starts
 * capitalise, and joins add exactly one separator space on a letter
 * boundary and none next to punctuation or existing whitespace. Anything
 * the corpus does not prove keeps today's behaviour, pinned here.
 */
class CursorContextBatchDTest {

    private fun run(raw: String, before: String?, after: String?): String {
        val destination = Destination(
            "com.example.app",
            FieldClassification(FieldKind.PROSE, true),
            WritingStyle.NOTES,
            textBefore = before,
            textAfter = after,
        )
        return FormattingPipeline.run(raw, emptyList(), PipelineSettings(), destination).text
    }

    // -- The four plan cases ----------------------------------------------------

    @Test fun midSentenceInsertionGetsOneLeadingSpaceAndNoCapital() {
        // Before ends in a comma: exactly one separator, starter decapitalised.
        assertEquals(" and the samples.", run("And the samples.", "Please send the invoice,", ""))
        // Before ends in a letter: one separator, no capital on the starter.
        assertEquals(" and send", run("And send", "Review", ""))
    }

    @Test fun afterSentenceEndTheInsertionCapitalisesWithOneSpace() {
        assertEquals(" Then call home.", run("Then call home.", "It is ready.", ""))
        // The space is already there: no second one is added.
        assertEquals("Then call home.", run("Then call home.", "It is ready. ", ""))
        // A newline boundary is a sentence start too, with no join space.
        assertEquals("And attach the invoice.", run("And attach the invoice.", "Send it.\n", ""))
    }

    @Test fun fieldStartCapitalises() {
        assertEquals("Hello there.", run("hello there.", "", ""))
    }

    @Test fun beforeExistingTextAddsASeparatorOnlyOnALetterBoundary() {
        assertEquals(" and send ", run("And send", "Review", "tomorrow."))
        // Existing text starting with punctuation takes no trailing space.
        assertEquals(" and send", run("And send", "Review", ","))
    }

    // -- The conservative bounds (corpus-proven protections) ---------------------

    @Test fun midSentenceProperNamesAndPronounsKeepTheirCase() {
        assertEquals(" Maria can help.", run("Maria can help.", "Ask", ""))
        assertEquals(" I can help.", run("I can help.", "Maybe", ""))
    }

    @Test fun abbreviationBeforeTheCaretIsNotASentenceStart() {
        // "Dr." ends with a stop but is mid-sentence: no capital, one space.
        val text = run("And the samples.", "Signed by Dr.", "")
        assertEquals(" and the samples.", text)
    }

    // -- No context available: today's formatting, exactly ------------------------

    @Test fun noContextFallsBackToTodaysFormattingExactly() {
        val raw = "hello there. this is fine"
        val withNullContext = run(raw, null, null)
        val noDestination = FormattingPipeline.run(raw, emptyList(), PipelineSettings(), null).text
        assertEquals(noDestination, withNullContext)
    }
}
