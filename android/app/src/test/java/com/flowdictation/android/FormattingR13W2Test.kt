package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Round 13 wave-2 mobile-dictation items. Every method pins one improvement
 * whose base behaviour was probed and found wrong or missing (probe outputs
 * quoted as "base:" in round13/candidates-m-dict2.md). Guards inside each
 * method pin the neighbouring behaviour that must NOT change.
 */
class FormattingR13W2Test {
    private fun engine(raw: String, context: String = "notes"): String =
        FormattingEngine.format(
            FormattingEngine.Request(raw, context, FormattingEngine.Field(safeMultiline = true)),
        ).text

    private fun numbers(raw: String): String = NumberFormatter.format(raw, emptyList())

    // 1. base: "half dozen eggs" -> "half dozen eggs" (left as words; the
    // wave-1 half forms both require an article).
    @Test fun halfDozenWithoutArticleConverts() {
        assertEquals("6 eggs", numbers("half dozen eggs"))
        assertEquals("buy 6 roses", numbers("buy half dozen roses"))
        // Guards: wave-1 forms unchanged; the "dozen times" idiom stays words.
        assertEquals("6 eggs", numbers("half a dozen eggs"))
        assertEquals("buy 12 eggs", numbers("buy a dozen eggs"))
        assertEquals("half dozen times", numbers("half dozen times"))
    }

    // 2. base: "five dollars and fifty" -> "$5 and 50" (the "and" tail
    // without a "cents" word was stranded by the main currency claim).
    @Test fun dollarsAndTailConverts() {
        assertEquals("$5.50", numbers("five dollars and fifty"))
        assertEquals("$12.99", numbers("twelve dollars and ninety nine"))
        // Guards: the explicit-cents form and two separate amounts unchanged.
        assertEquals("$5.50", numbers("five dollars and fifty cents"))
        assertEquals("$20 and $30", numbers("twenty dollars and thirty dollars"))
        assertEquals("$5.05", numbers("five dollars and five cents"))
    }

    // 3. base: "a dollar fifty" -> "a dollar 50"; "dollar ninety nine" ->
    // "dollar 99"; "dollar five" -> "dollar 5" (currency-first prices were
    // split, the ones digit landing as a bare number).
    @Test fun currencyFirstPricesConvert() {
        assertEquals("$1.50", numbers("a dollar fifty"))
        assertEquals("$1.99", numbers("dollar ninety nine"))
        assertEquals("$1.05", numbers("dollar five"))
        assertEquals("£1.50", numbers("pound fifty"))
        // Guards: a lone currency word and a normal price unchanged.
        assertEquals("a dollar", numbers("a dollar"))
        assertEquals("$5", numbers("five dollars"))
    }

    // 4. base: "half a million dollars" -> "half $1,000,000" (corrupted);
    // "a quarter million dollars" / "three quarter million" left as words.
    @Test fun fractionsOfAScaleConvert() {
        assertEquals("$500,000", numbers("half a million dollars"))
        assertEquals("500,000,000", numbers("half a billion"))
        assertEquals("$250,000", numbers("a quarter million dollars"))
        assertEquals("250,000", numbers("quarter million"))
        assertEquals("750,000", numbers("three quarter million"))
        assertEquals("$750,000", numbers("three quarters of a million dollars"))
        // Guards: decimal scales and plain scales unchanged.
        assertEquals("$1.5 million", numbers("one point five million dollars"))
        assertEquals("500,000", numbers("five hundred thousand"))
    }

    // 5. base: "a ten dollar bill" -> "a ten dollar bill" (words; "a ten"
    // is not a cardinal, so the amount never parsed).
    @Test fun articleLedCurrencyAmountsConvert() {
        assertEquals("a $10 bill", numbers("a ten dollar bill"))
        assertEquals("a $5 bill", numbers("a five dollar bill"))
        // Guards: whole-parsing article amounts keep the wave-1 rendering.
        assertEquals("$100", numbers("a hundred dollars"))
        assertEquals("$5 bill", numbers("five dollar bill"))
    }

    // 6. base: "a fifty pence piece" -> words; "the fifty cent coin" ->
    // "the 50 cent coin" (half a price: the wave-1 singular-cent guard
    // stranded every singular amount above one).
    @Test fun articleLedAndSingularCentsConvert() {
        assertEquals("a £0.50 piece", numbers("a fifty pence piece"))
        assertEquals("the $0.50 coin", numbers("the fifty cent coin"))
        // Guards: plural standalone cents unchanged.
        assertEquals("it costs $0.05", numbers("it costs five cents"))
        assertEquals("£0.10 piece", numbers("ten pence piece"))
    }

    // 7. base: "fifty per cent" -> "50 per cent" (number converted, the
    // British two-word spelling never claimed); ranges likewise stranded.
    @Test fun perCentSpellingConverts() {
        assertEquals("50%", numbers("fifty per cent"))
        assertEquals("5% of users", numbers("five per cent of users"))
        assertEquals("5% to 10%", numbers("five to ten per cent"))
        assertEquals("between 5% and 10%", numbers("between five and ten per cent"))
        // Guard: the one-word spelling unchanged.
        assertEquals("50%", numbers("fifty percent"))
        assertEquals("between 5% and 10%", numbers("between five and ten percent"))
    }

    // 8. base: "two and a half percent" / "half a percent" / "quarter
    // percent cut" all left entirely as words (the percent claim's phrase
    // could not parse the fraction, so nothing converted).
    @Test fun mixedAndFractionalPercentsConvert() {
        assertEquals("2.5%", numbers("two and a half percent"))
        assertEquals("5.25%", numbers("five and a quarter percent"))
        assertEquals("2.75%", numbers("two and three quarters percent"))
        assertEquals("0.5%", numbers("half a percent"))
        assertEquals("0.5% increase", numbers("a half percent increase"))
        assertEquals("0.25% cut", numbers("quarter percent cut"))
        assertEquals("0.75%", numbers("three quarters percent"))
        // Guard: plain percents unchanged.
        assertEquals("105%", numbers("one hundred and five percent"))
    }

    // 9. base: "half of a cup" / "half of the bottle" left as words (the
    // fraction stage had "of a" forms for thirds/quarters only).
    @Test fun halfOfFractionsConvert() {
        assertEquals("1/2 of a cup", numbers("half of a cup"))
        assertEquals("1/2 of the bottle", numbers("half of the bottle"))
        assertEquals("1/2 of a cake", numbers("half of a cake"))
        // Guard: the plain half-unit form unchanged.
        assertEquals("1/2 cup", numbers("half a cup"))
    }

    // 10. RSI: base: "one half of a cup" -> "1 half of a cup"; the first
    // wave-2 pass made it "1 1/2 of a cup" — the halfOf claim matched the
    // tail of the a-half-of phrase and stranded its head. Reordering the
    // claims (aHalfOf before halfOf) fixes the corruption.
    @Test fun aHalfOfIsNotSplitByTheHalfOfClaim() {
        assertEquals("1/2 of a cup", numbers("one half of a cup"))
        assertEquals("1/2 of the cake", numbers("a half of the cake"))
        assertEquals("1/2 of the bottle", numbers("one half of the bottle"))
    }

    // 11. base: "one eighth of a cup" -> "1 8th of a cup" (ordinal-stage
    // corruption); "two fifths of a cup" / "three tenths of a second" /
    // "seven eighths" left as words; "a third of a cup" -> "a 3rd of a
    // cup". The fraction patterns existed but the stage gate admitted
    // only half/quarter/third, so they never ran.
    @Test fun denominatorFractionsConvert() {
        assertEquals("1/8 of a cup", numbers("one eighth of a cup"))
        assertEquals("3/8 of an inch", numbers("three eighths of an inch"))
        assertEquals("5/8 of an inch", numbers("five eighths of an inch"))
        assertEquals("1/5 of a cup", numbers("one fifth of a cup"))
        assertEquals("2/5 of a cup", numbers("two fifths of a cup"))
        assertEquals("2/5 cups", numbers("two fifths cups"))
        assertEquals("1/10 of a second", numbers("one tenth of a second"))
        assertEquals("3/10 of a second", numbers("three tenths of a second"))
        assertEquals("1/6 of an hour", numbers("one sixth of an hour"))
        assertEquals("1/16 of an inch", numbers("one sixteenth of an inch"))
        assertEquals("1/7 of a cup", numbers("one seventh of a cup"))
        assertEquals("2/9 of a cup", numbers("two ninths of a cup"))
        assertEquals("7/8", numbers("seven eighths"))
        assertEquals("1/3 of a cup", numbers("a third of a cup"))
        assertEquals("1/4 of an hour", numbers("a quarter of an hour"))
        // Guards: wave-1 fraction forms unchanged.
        assertEquals("1/3 of a cup", numbers("one third of a cup"))
        assertEquals("1/4 cup of sugar", numbers("quarter cup of sugar"))
    }

    // 12. base: "two and a fifth hours" -> "two and a 5th hours" (ordinal
    // corruption of the fraction tail); "one and three fifths cups" left
    // as words.
    @Test fun mixedFifthsConvert() {
        assertEquals("2.2 hours", numbers("two and a fifth hours"))
        assertEquals("1.6 cups", numbers("one and three fifths cups"))
        assertEquals("3.4 hours", numbers("three and two fifths hours"))
        // Guard: mixed halves unchanged.
        assertEquals("2.5 hours", numbers("two and a half hours"))
    }

    // 13. base: "one over two" -> "1 over 2" (the spoken math fraction
    // was split into two bare cardinals).
    @Test fun overFractionsConvert() {
        assertEquals("1/2", numbers("one over two"))
        assertEquals("3/4", numbers("three over four"))
        assertEquals("5/8", numbers("five over eight"))
        // Guards: "over" as a comparison / ordinary word is not a fraction.
        assertEquals("1 over 200 people", numbers("one over two hundred people"))
        assertEquals("the meeting is over 2 hours", numbers("the meeting is over two hours"))
    }

    // 14. base: "the fifth of january" -> "the 5th of january" (never
    // rendered as a date); "fifth of january twenty twenty six" ->
    // "5th of january 20, 2006" (year corrupted); "january the fifth"
    // left as words.
    @Test fun dayFirstAndMonthTheDatesConvert() {
        assertEquals("the january 5", numbers("the fifth of january"))
        assertEquals("january 5, 2026", numbers("fifth of january twenty twenty six"))
        assertEquals("the may 1", numbers("the first of may"))
        assertEquals("january 5", numbers("january the fifth"))
        assertEquals("born on the december 25", numbers("born on the twenty fifth of december"))
        assertEquals("meet on the march 3", numbers("meet on the third of march"))
        assertEquals("the november 9", numbers("the ninth of november"))
        // Guards: month-first dates unchanged; invalid day-first dates
        // stay whole words, exactly like invalid month-first dates.
        assertEquals("january 5", numbers("january fifth"))
        assertEquals("the thirtieth of february", numbers("the thirtieth of february"))
        assertEquals("the thirty second of january", numbers("the thirty second of january"))
    }

    // 15. base: "extension one two three" / "card number five five five
    // five" / "order number one two three four" / "flight five oh five"
    // all left as words or split ("flight 5 oh 5") — the cue lists
    // stopped at the wave-1 set.
    @Test fun moreIdentifierCuesConvert() {
        assertEquals("extension 123", numbers("extension one two three"))
        assertEquals("card number 5555", numbers("card number five five five five"))
        assertEquals("order number 1234", numbers("order number one two three four"))
        assertEquals("flight 505", numbers("flight five oh five"))
        assertEquals("gate 505", numbers("gate five oh five"))
        // Guards: wave-1 identifier paths unchanged.
        assertEquals("phone number 5550123", numbers("phone number five five five oh one two three"))
        assertEquals("room 23", numbers("room twenty three"))
    }

    // 16. base: "code double oh seven" -> "code double oh 7"; bare
    // "double oh seven" -> "double oh 7" (the spoken double was never
    // read as a repeated digit).
    @Test fun doubleOhDigitSequencesConvert() {
        assertEquals("code 007", numbers("code double oh seven"))
        assertEquals("007", numbers("double oh seven"))
        // Guard: a single digit after a cue still renders as a cardinal.
        assertEquals("code 7", numbers("code seven"))
    }

    // 17. base: "room ten b" -> "room 10 b"; "apartment four b" ->
    // "apartment 4 b"; "seat fourteen a" left as words (the letter
    // suffix was stranded, spaced, lower-case).
    @Test fun letterSuffixedIdentifiersConvert() {
        assertEquals("room 10B", numbers("room ten b"))
        assertEquals("apartment 4B", numbers("apartment four b"))
        assertEquals("seat 14A", numbers("seat fourteen a"))
        // Guards: plain digit-sequence and cardinal rooms unchanged.
        assertEquals("room 101", numbers("room one zero one"))
        assertEquals("room 23", numbers("room twenty three"))
    }

    // 18. base: "five degrees below zero celsius" -> "5 degrees below 0
    // celsius" (unit never attached, negative sign lost).
    @Test fun belowZeroTemperaturesConvert() {
        assertEquals("-5°C", numbers("five degrees below zero celsius"))
        assertEquals("-10°F", numbers("ten degrees below zero fahrenheit"))
        // Guards: ordinary and minus temperatures unchanged.
        assertEquals("32°F", numbers("thirty two degrees fahrenheit"))
        assertEquals("-5°C", numbers("minus five degrees celsius"))
        assertEquals("below 0 degrees", numbers("below zero degrees"))
    }

    // 19. base: "a six foot fence" / "a three bedroom house" left as
    // words — the general claim had no article retry (the currency claim
    // already had one), so an article-led cardinal never parsed.
    @Test fun articleLedCardinalsConvert() {
        assertEquals("a 6 foot fence", numbers("a six foot fence"))
        assertEquals("a 3 bedroom house", numbers("a three bedroom house"))
        // Guards: whole-parsing article amounts and earlier stages unchanged.
        assertEquals("100 people", numbers("a hundred people"))
        assertEquals("buy 12 eggs", numbers("buy a dozen eggs"))
        assertEquals("a 5% increase", numbers("a five percent increase"))
        assertEquals("a $5 bill", numbers("a five dollar bill"))
    }

    // 20. base: "one and a half dozen eggs" -> "one and 6 eggs" (the
    // half-dozen inside it was claimed alone); "a dozen and a half eggs"
    // -> "12 and a half eggs".
    @Test fun dozenAndAHalfConverts() {
        assertEquals("18 eggs", numbers("one and a half dozen eggs"))
        assertEquals("18 eggs", numbers("a dozen and a half eggs"))
        assertEquals("30 eggs", numbers("two dozen and a half eggs"))
        // Guards: plain and half dozens and the times idiom unchanged.
        assertEquals("24 eggs", numbers("two dozen eggs"))
        assertEquals("6 eggs", numbers("half a dozen eggs"))
        assertEquals("a dozen times", numbers("a dozen times"))
    }

    // 21. base: "nought point five" -> "nought 0.5" (the British zero
    // was not a number word, so only the decimal tail converted).
    @Test fun noughtIsZero() {
        assertEquals("0.5", numbers("nought point five"))
        assertEquals("0.5%", numbers("nought point five percent"))
        assertEquals("scored 0", numbers("scored nought"))
        // Guards: the idiom stays words; "zero" forms unchanged.
        assertEquals("all for nought", numbers("all for nought"))
        assertEquals("0.5", numbers("zero point five"))
    }

    // 22. base: "forty second street" -> "40 second street" (compound
    // ordinal split: cardinal head, ordinal tail left as a word);
    // "fifth grade" left as words.
    @Test fun ordinalsBeforeStreetNounsConvert() {
        assertEquals("42nd street", numbers("forty second street"))
        assertEquals("21st street", numbers("twenty first street"))
        assertEquals("5th grade", numbers("fifth grade"))
        // Guards: determiner ordinals unchanged; the proper-name avenue
        // and the idiom stay words (avenue deliberately not added).
        assertEquals("the 2nd floor", numbers("the second floor"))
        assertEquals("the 42nd street station", numbers("the forty second street station"))
        assertEquals("fifth avenue", numbers("fifth avenue"))
        assertEquals("second nature", numbers("second nature"))
    }

    // 23. base: "zero five hundred hours" / "at zero six hundred hours"
    // left as words — the military patterns spelled the hour "oh" only.
    @Test fun zeroFormMilitaryTimesConvert() {
        assertEquals("0500 hours", numbers("zero five hundred hours"))
        assertEquals("at 0600 hours", numbers("at zero six hundred hours"))
        // Guards: oh forms and duration readings unchanged.
        assertEquals("0800 hours", numbers("oh eight hundred hours"))
        assertEquals("at 0500 hours", numbers("at oh five hundred hours"))
        assertEquals("meet at 1800 hours", numbers("meet at eighteen hundred hours"))
        assertEquals("500 hours of video", numbers("five hundred hours of video"))
    }

    // 24. base: "it costs five ninety nine" / "on sale for nine ninety
    // nine" / "five ninety nine" all left entirely as words (no currency
    // word is spoken in the dollars-cents pair shape).
    @Test fun bareSpokenPricePairsConvert() {
        assertEquals("it costs $5.99", numbers("it costs five ninety nine"))
        assertEquals("on sale for $9.99", numbers("on sale for nine ninety nine"))
        assertEquals("pay $5.05", numbers("pay five oh five"))
        assertEquals("total is $23.45", numbers("total is twenty three forty five"))
        assertEquals("it costs $19.99", numbers("it costs nineteen ninety nine"))
        assertEquals("$5.99", numbers("five ninety nine"))
        assertEquals("$12.99", numbers("twelve ninety nine"))
        // Guards: a bare year-shaped pair and a counting pair stay words;
        // explicit currency unchanged. A whole-utterance pair whose tail
        // could be clock minutes is time-shaped and stays words too —
        // the R3 D5 pin ("four forty five" is never money); only a
        // 60..99 tail, impossible as minutes, converts uncued.
        assertEquals("nineteen ninety nine", numbers("nineteen ninety nine"))
        assertEquals("five six", numbers("five six"))
        assertEquals("four forty five", numbers("four forty five"))
        assertEquals("five forty five", numbers("five forty five"))
        assertEquals("it costs $5", numbers("it costs five dollars"))
    }

    // 25. base: "half a dollar" left as words (the fraction stage has
    // no currency units and the currency claim needs a cardinal head).
    @Test fun halfADollarConverts() {
        assertEquals("$0.50", numbers("half a dollar"))
        assertEquals("€0.50", numbers("half a euro"))
        // Guard: half a dozen still goes to the dozen stage.
        assertEquals("6 eggs", numbers("half a dozen eggs"))
    }

    // 26. base: "three sixty view" / "did a one eighty" / "a fifty
    // fifty chance" all left as words — the cardinal parser cannot read
    // the idiom compounds.
    @Test fun idiomNumeralsConvert() {
        assertEquals("360 view", numbers("three sixty view"))
        assertEquals("did a 180", numbers("did a one eighty"))
        assertEquals("a 50/50 chance", numbers("a fifty fifty chance"))
        assertEquals("go 50/50", numbers("go fifty fifty"))
        // Guards: other repeated-number idioms and digit-string readings
        // ("three sixty five" = 365) stay words.
        assertEquals("twenty twenty vision", numbers("twenty twenty vision"))
        assertEquals("three sixty five days", numbers("three sixty five days"))
    }

    // 27. Idempotency: every new output above re-formats to itself.
    @Test fun wave2OutputsAreIdempotent() {
        val outputs = listOf(
            "6 eggs", "$5.50", "$1.50", "$500,000", "a $10 bill", "a £0.50 piece",
            "50%", "2.5%", "1/2 of a cup", "1/8 of a cup", "2.2 hours", "1/2",
            "january 5, 2026", "extension 123", "007", "room 10B", "-5°C",
            "a 6 foot fence", "18 eggs", "0.5", "42nd street", "0500 hours",
            "$5.99", "$0.50", "360 view", "a 50/50 chance",
        )
        for (output in outputs) assertEquals(output, numbers(output))
    }
}
