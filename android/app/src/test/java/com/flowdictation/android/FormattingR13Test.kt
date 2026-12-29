package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Round 13 mobile-dictation items. Every method pins one improvement whose
 * base behaviour was probed and found wrong or missing (probe outputs are
 * recorded in round13/candidates-m-dict.md). Guards inside each method pin
 * the neighbouring behaviour that must NOT change.
 */
class FormattingR13Test {
    private fun engine(raw: String, context: String = "notes"): String =
        FormattingEngine.format(
            FormattingEngine.Request(raw, context, FormattingEngine.Field(safeMultiline = true)),
        ).text

    private fun numbers(raw: String): String = NumberFormatter.format(raw, emptyList())

    // 1. "half a dozen eggs" was "half 12 eggs": the plain dozen rule
    // claimed the "a dozen" inside the half phrase.
    @Test fun halfDozenIsClaimedBeforePlainDozen() {
        assertEquals("6 eggs", numbers("half a dozen eggs"))
        assertEquals("buy 6 roses", numbers("buy half a dozen roses"))
        assertEquals("6 eggs", numbers("a half dozen eggs"))
        assertEquals("buy 24 eggs", numbers("buy two dozen eggs"))
        assertEquals("buy 12 eggs", numbers("buy a dozen eggs"))
        assertEquals("thanks a dozen times over", numbers("thanks a dozen times over"))
    }

    // 2. "two and a half hours" was "Two and a 1/2 hours": the simple
    // fraction rule claimed the tail. The whole mixed span is claimed first.
    @Test fun mixedHalfClaimsTheWholeSpan() {
        assertEquals("2.5 hours", numbers("two and a half hours"))
        assertEquals("2.5 cups", numbers("two and a half cups"))
        assertEquals("2.5 miles", numbers("two and a half miles"))
        assertEquals("1.5 hours", numbers("one and a half hours"))
        assertEquals("3.5 minutes", numbers("three and a half minutes"))
        assertEquals("2.5 yards", numbers("two and a half yards"))
        assertEquals("1.5 liters", numbers("one and a half liters"))
    }

    // 3. "two and a quarter cups" was "Two and 1/4 cups".
    @Test fun mixedQuarterClaimsTheWholeSpan() {
        assertEquals("2.25 cups", numbers("two and a quarter cups"))
        assertEquals("1.25 hours", numbers("one and a quarter hours"))
    }

    // 4. "two and three quarters hours" was "2 and 3 quarter hours".
    @Test fun mixedThreeQuartersClaimsTheWholeSpan() {
        assertEquals("2.75 hours", numbers("two and three quarters hours"))
        assertEquals("1.75 hours", numbers("one and three quarter hours"))
    }

    // 5. "two hours and a half" was "2 hours and a half".
    @Test fun unitAndAHalfConverts() {
        assertEquals("2.5 hours", numbers("two hours and a half"))
        assertEquals("1.5 hours", numbers("one hour and a half"))
        assertEquals("1.5 hours", numbers("an hour and a half"))
    }

    // 6. "one third of a cup" was corrupted to "1 3rd of a cup" by the
    // ordinal stage; "two thirds cup" was "2 thirds cup".
    @Test fun thirdFractionsAreNotOrdinals() {
        assertEquals("1/3 of a cup", numbers("one third of a cup"))
        assertEquals("use 1/3 of the bottle", numbers("use one third of the bottle"))
        assertEquals("2/3 cup", numbers("two thirds cup"))
        assertEquals("add 2/3 of a teaspoon", numbers("add two thirds of a teaspoon"))
    }

    // 7. "one quarter of a cup" was "1 quarter of a cup"; a bare
    // "quarter cup" was left as words.
    @Test fun quarterOfAAndBareQuarterConvert() {
        assertEquals("1/4 of a cup", numbers("one quarter of a cup"))
        assertEquals("1/4 cup of sugar", numbers("quarter cup of sugar"))
        assertEquals("add 1/4 cup of milk", numbers("add a quarter cup of milk"))
        assertEquals("a quarter of the group arrived", numbers("a quarter of the group arrived"))
        assertEquals("she gave it her quarter", numbers("she gave it her quarter"))
    }

    // 8. "a five to four decision" was "a five to 4 decision": the leading
    // article was parsed as part of the number and the range claim failed.
    @Test fun articleRangesConvertBothEnds() {
        assertEquals("a 5 to 4 decision", numbers("a five to four decision"))
        assertEquals("a 3 to 1 ratio", numbers("a three to one ratio"))
        assertEquals("a 5 to 10 range", numbers("a five to ten range"))
        assertEquals("the vote was 5 to 4", numbers("the vote was five to four"))
        assertEquals("a 5% to 10% range", numbers("a five percent to ten percent range"))
    }

    // 9. "between five and ten percent" kept the word percent and split ends.
    @Test fun percentBetweenMarksBothEnds() {
        assertEquals("between 5% and 10%", numbers("between five and ten percent"))
        assertEquals("between 5% and 10% of users", numbers("between five and ten percent of users"))
        assertEquals("between 5 and 10", numbers("between five and ten"))
    }

    // 10. "nine to five pm" was "9 to 5:00 pm": only the second hour took
    // the shared meridiem.
    @Test fun sharedMeridiemRangeMarksBothHours() {
        assertEquals("9:00 pm to 5:00 pm", numbers("nine to five pm"))
        assertEquals("open 9:00 pm through 5:00 pm", numbers("open nine through five pm"))
        assertEquals("9:00 am to 5:00 pm", numbers("nine am to five pm"))
    }

    // 11. Cardinal-day dates were left as words ("january one"); invalid
    // days must stay words whole, never partially converted.
    @Test fun cardinalDayDatesConvertAndInvalidDaysStay() {
        assertEquals("january 1", numbers("january one"))
        assertEquals("december 25", numbers("december twenty five"))
        assertEquals("march 1, 2026", numbers("march one two thousand twenty six"))
        assertEquals("january 1 at 3:00 pm", numbers("january one at three pm"))
        assertEquals("february 29, 2024", numbers("february twenty nine twenty twenty four"))
        assertEquals("january thirty two", numbers("january thirty two"))
        assertEquals("february thirty", numbers("february thirty"))
        assertEquals("february twenty nine twenty twenty five", numbers("february twenty nine twenty twenty five"))
        assertEquals("january 5", numbers("january fifth"))
    }

    // 12. "in twenty oh five" was "in 20 oh 5".
    @Test fun ohYearsConvert() {
        assertEquals("in 2005", numbers("in twenty oh five"))
        assertEquals("in 1905", numbers("in nineteen oh five"))
        assertEquals("the year 2005", numbers("the year twenty oh five"))
    }

    // 13. "class of twenty twenty six" was left as words / a head count.
    @Test fun classOfYearConverts() {
        assertEquals("class of 2026", numbers("class of twenty twenty six"))
        assertEquals("class of 1999", numbers("class of nineteen ninety nine"))
    }

    // 14. Chained point decimals ("version two point three point two two")
    // were left entirely as words.
    @Test fun chainedPointDecimalsConvert() {
        assertEquals("Version 2.3.22", engine("version two point three point two two"))
        assertEquals("section 5.2.1", numbers("section five point two point one"))
        assertEquals("5.2.1", numbers("five point two point one"))
        assertEquals("2.5", numbers("two point five"))
        assertEquals("1.5 million", numbers("one point five million"))
    }

    // 15. Standalone cents/pence were left as counts ("it costs 5 cents").
    @Test fun standaloneCentsAndPenceConvert() {
        assertEquals("it costs $0.05", numbers("it costs five cents"))
        assertEquals("$0.50", numbers("fifty cents"))
        assertEquals("$0.01", numbers("one cent"))
        assertEquals("\u00A30.50", numbers("fifty pence"))
        assertEquals("we saw 50 Cents perform", numbers("we saw Fifty Cents perform"))
        assertEquals("$5 and 20 cents", numbers("$5 and 20 cents"))
    }

    // 16. "twelve dollars ninety nine cents" was "$12 99 cents"; a bare
    // cents tail ("twelve dollars fifty") was "$12 50".
    @Test fun spokenPricesWithCentsTailsConvert() {
        assertEquals("the book costs $12.99", numbers("the book costs twelve dollars ninety nine cents"))
        assertEquals("$12.99", numbers("twelve dollars ninety nine"))
        assertEquals("it costs $12.50", numbers("it costs twelve dollars fifty"))
        assertEquals("\u20AC12.99", numbers("twelve euros ninety nine cents"))
        assertEquals("i paid $20 and $30", numbers("i paid twenty dollars and thirty dollars"))
    }

    // 17. "the nine forty five train" was left entirely as words.
    @Test fun timeBeforeAnEventNounConverts() {
        assertEquals("The 9:45 train", engine("the nine forty five train"))
        assertEquals("The 10:30 meeting", engine("the ten thirty meeting"))
    }

    // 18. Military hundred-hours were left as words (or "oh 500 hours").
    @Test fun militaryHundredHoursConvert() {
        assertEquals("meet at 1800 hours", numbers("meet at eighteen hundred hours"))
        assertEquals("0500 hours", numbers("oh five hundred hours"))
    }

    // 19. Digit-by-digit identifiers after room/suite/code/pin/highway
    // were partially converted ("Room 1 oh 1").
    @Test fun digitSequencesAfterCueWordsConvert() {
        assertEquals("room 101", numbers("room one oh one"))
        assertEquals("room number 101", numbers("room number one oh one"))
        assertEquals("pin 4321", numbers("pin four three two one"))
        assertEquals("highway 101", numbers("highway one oh one"))
        assertEquals("suite 204", numbers("suite two oh four"))
        assertEquals("the code 101", numbers("the code one oh one"))
        assertEquals("room 23", numbers("room twenty three"))
        assertEquals("my phone number is 5551234", numbers("my phone number is five five five one two three four"))
    }

    // 20. The second ordinal of a range stayed words before a plural noun
    // ("the 3rd through fifth rows").
    @Test fun ordinalRangesBeforePluralNounsConvert() {
        assertEquals("The 3rd through 5th rows", engine("the third through fifth rows"))
        assertEquals("The 2nd through 4th pages", engine("the second through fourth pages"))
    }

    // 21. The pronoun I was only capitalised at a line start.
    @Test fun pronounIIsCapitalEverywhere() {
        assertEquals("Sarah and I went home", engine("sarah and i went home"))
        assertEquals("My friend and I'm going", engine("my friend and i'm going"))
        assertEquals("Tell me if I've arrived", engine("tell me if i've arrived"))
        assertEquals("World war I ended", engine("world war i ended"))
        assertEquals("I am happy", engine("i am happy"))
    }

    // 22. A spoken email whose local part is joined by "dot" was rejected
    // whole and left as words.
    @Test fun emailLocalPartMayUseDots() {
        assertEquals(
            "Email address john.smith@gmail.com",
            engine("email address john dot smith at gmail dot com"),
        )
        assertEquals(
            "Email address john.smith@gmail.co.uk",
            engine("email address john dot smith at gmail dot co dot uk"),
        )
        assertEquals(
            "Email address joel-mayer@gmail.com",
            engine("email address joel dash mayer at gmail dot com"),
        )
        assertEquals(
            "Email address joel at sales at example dot com",
            engine("email address joel at sales at example dot com"),
        )
    }

    // 23a. A multi-word alias spoken with irregular spacing never matched.
    @Test fun vocabularyAliasMatchesIrregularSpacing() {
        val entry = VocabularyEntry(term = "Wrennote", aliases = listOf("wren note"))
        assertEquals("say Wrennote please", VocabularyReplacement.apply("say wren  note please", listOf(entry)))
        assertEquals("say Wrennote please", VocabularyReplacement.apply("say wren\tnote please", listOf(entry)))
        assertEquals("say Wrennote please", VocabularyReplacement.apply("say wren note please", listOf(entry)))
    }

    // 23b. Same gap in the engine's own vocabulary pass.
    @Test fun engineVocabularyAliasMatchesIrregularSpacing() {
        val request = FormattingEngine.Request(
            raw = "say wren  note please",
            context = "notes",
            field = FormattingEngine.Field(safeMultiline = true),
            vocabulary = listOf(FormattingEngine.Vocabulary("Wrennote", listOf("wren note"))),
        )
        assertEquals("Say Wrennote please", FormattingEngine.format(request).text)
    }

    // 24 (RSI). A blank alias matched everywhere and advanced the scan by
    // zero — an infinite loop in both vocabulary passes. It is now dropped;
    // on the base code this test never returns.
    @Test(timeout = 15_000) fun blankAliasCannotHangVocabulary() {
        val entry = VocabularyEntry(term = "Wrennote", aliases = listOf("", " "))
        assertEquals("hello world", VocabularyReplacement.apply("hello world", listOf(entry)))
        val request = FormattingEngine.Request(
            raw = "hello world",
            context = "notes",
            field = FormattingEngine.Field(safeMultiline = true),
            vocabulary = listOf(FormattingEngine.Vocabulary("Wrennote", listOf(""))),
        )
        assertEquals("Hello world", FormattingEngine.format(request).text)
    }

    // 25. Idempotency: formatting the new outputs again changes nothing.
    @Test fun newOutputsAreIdempotent() {
        val outputs = listOf(
            "2.5 hours", "2.25 cups", "between 5% and 10%", "9:00 pm to 5:00 pm",
            "january 1", "in 2005", "class of 2026", "5.2.1", "$0.05", "$12.99",
            "room 101", "1/3 of a cup", "6 eggs",
        )
        for (output in outputs) {
            assertEquals(output, numbers(output))
        }
        assertEquals("The 9:45 train", engine("The 9:45 train"))
        assertEquals("Sarah and I went home", engine("Sarah and I went home"))
    }

    // Regression bundle: neighbouring behaviour the new rules must keep.
    @Test fun neighbouringBehaviourIsUnchanged() {
        assertEquals("Use 1/2 cup of water", engine("use half a cup of water"))
        assertEquals("Wait 1/2 hour", engine("wait half an hour"))
        assertEquals("Meet at half three", engine("meet at half three"))
        assertEquals("We discussed a half", engine("we discussed a half"))
        assertEquals("Buy 12 eggs", engine("buy a dozen eggs"))
        assertEquals("Meet me at 3:30", engine("meet me at three thirty"))
        assertEquals("It is 98.6\u00B0F", engine("it is ninety eight point six degrees fahrenheit"))
        assertEquals("The meeting is on january 5, 2026", engine("the meeting is on january fifth twenty twenty six"))
    }
}
