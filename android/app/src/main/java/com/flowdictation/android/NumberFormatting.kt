package com.flowdictation.android

import java.time.DateTimeException
import java.time.LocalDate
import java.util.Locale

/** Complete-span English number parser used by FormattingEngine. */
internal object NumberFormatter {
    private data class Word(val value: String, val start: Int, val end: Int)
    private data class Parsed(val value: Long, val next: Int)
    private data class Rendered(val value: String, val next: Int)

    private val small = mapOf(
        // R13W2 (continuation): British "nought" is zero ("nought point
        // five" was "nought 0.5"). The idiom "for nought" is guarded below.
        "zero" to 0L, "nought" to 0L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L,
        "five" to 5L, "six" to 6L, "seven" to 7L, "eight" to 8L, "nine" to 9L,
        "ten" to 10L, "eleven" to 11L, "twelve" to 12L, "thirteen" to 13L,
        "fourteen" to 14L, "fifteen" to 15L, "sixteen" to 16L, "seventeen" to 17L,
        "eighteen" to 18L, "nineteen" to 19L,
    )
    private val tens = mapOf(
        "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L,
        "sixty" to 60L, "seventy" to 70L, "eighty" to 80L, "ninety" to 90L,
    )
    private val scales = mapOf("thousand" to 1_000L, "million" to 1_000_000L, "billion" to 1_000_000_000L)
    private val digitWords = small.filterValues { it < 10 }
    private val ordinalValues = buildMap {
        val units = mapOf(
            "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5,
            "sixth" to 6, "seventh" to 7, "eighth" to 8, "ninth" to 9,
        )
        putAll(units)
        putAll(mapOf(
            "tenth" to 10, "eleventh" to 11, "twelfth" to 12, "thirteenth" to 13,
            "fourteenth" to 14, "fifteenth" to 15, "sixteenth" to 16, "seventeenth" to 17,
            "eighteenth" to 18, "nineteenth" to 19,
        ))
        val ordinalTens = mapOf(
            "twenty" to ("twentieth" to 20), "thirty" to ("thirtieth" to 30),
            "forty" to ("fortieth" to 40), "fifty" to ("fiftieth" to 50),
            "sixty" to ("sixtieth" to 60), "seventy" to ("seventieth" to 70),
            "eighty" to ("eightieth" to 80), "ninety" to ("ninetieth" to 90),
        )
        for ((cardinal, ordinal) in ordinalTens) {
            put(ordinal.first, ordinal.second)
            for ((unit, value) in units) {
                put("$cardinal $unit", ordinal.second + value)
                put("$cardinal-$unit", ordinal.second + value)
            }
        }
        put("hundredth", 100)
    }
    private val monthNumbers = listOf(
        "january", "february", "march", "april", "may", "june",
        "july", "august", "september", "october", "november", "december",
    ).withIndex().associate { it.value to it.index + 1 }

    private val numericLexemes = (small.keys + tens.keys + scales.keys + setOf("a", "hundred", "and", "point", "minus", "negative")).sortedByDescending { it.length }
    private val lexemePattern = numericLexemes.joinToString("|") { Regex.escape(it) }
    private val numberPhrase = "(?:$lexemePattern)(?:[- ]+(?:$lexemePattern))*"
    private val ordinalPattern = ordinalValues.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
    private val monthPattern = monthNumbers.keys.joinToString("|") { it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) } }
    private val wordRegex = Regex("[A-Za-z]+")
    private val numberWords = small.keys + tens.keys + scales.keys + setOf("a", "hundred", "and", "point", "minus", "negative")

    private val guards = listOf(
        "a couple", "a dozen times", "one of a kind", "one-on-one", "one-off", "one another",
        "for nought",
        "one there",
        "once upon a time", "first-name", "third-party", "second nature", "half the team",
        "a quarter of the group", "half-hearted", "no one", "someone", "one of the best",
        "on the one hand", "the one", "half three", "her quarter", "First National Bank",
        "Two Rivers", "One Direction", "OneDrive", "Formula One", "The Two Towers", "one and only",
    )
    private val numberTrigger = Regex(
        "(?i)\\b(?:${(small.keys + tens.keys + scales.keys + setOf("hundred", "half", "quarter", "quarters", "third", "thirds", "dozen") + ordinalValues.keys).joinToString("|") { Regex.escape(it) }})\\b",
    )
    private val guardPattern = Regex(
        "(?<![\\p{L}\\p{N}_])(?:${guards.sortedByDescending { it.length }.joinToString("|") { flexiblePhrasePattern(it) }})(?![\\p{L}\\p{N}_])",
        RegexOption.IGNORE_CASE,
    )
    private val oneOfPhrasePattern = Regex(
        "(?i)(?<![\\p{L}\\p{N}_])one\\s+of\\b(?=\\s+[\\p{L}\\p{N}_])",
    )
    private val oneDayPattern = Regex("(?i)\\bone\\s+day\\b(?=\\s+(?:I|we|you|they|he|she|it)\\s+(?:will|might|may|can|could|would)\\b)")
    private val writtenWordPattern = Regex("(?i)\\b(?:keep|leave|spell out)\\b[^.\\n]*\\bword\\s+(?:zero|one|two|three|four|five|six|seven|eight|nine|ten)\\b")
    private val titleNumberPattern = Regex("\\b(?:One|Two|Three|Four|Five|Six|Seven|Eight|Nine|First|Second|Third)(?:\\s+[A-Z][A-Za-z]+)+\\b")
    private val unsupportedClockPattern = run {
        val hour = "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve"
        val minute = "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty"
        Regex("(?i)\\b(?:(?:a\\s+)?(?:quarter|half)\\s+(?:past|to)\\s+(?:$hour)(?:\\s+(?:a\\.?m\\.?|p\\.?m\\.?|in\\s+the\\s+(?:morning|afternoon|evening)))?|(?:$hour)\\s+(?:oh\\s+)?(?:$minute)\\s+in\\s+the\\s+(?:morning|afternoon|evening))\\b")
    }
    private val spokenAddressPattern = Regex("(?i)(?:^|(?<=[.!?;:\\n])\\s*)(?:email address|web address)\\s*:?\\s+[A-Za-z0-9_-]+(?:\\s+(?:at|dot|dash|underscore|slash)\\s+[A-Za-z0-9_-]+)+(?:\\.)?")
    private val ambiguousNumberPattern = Regex("(?i)(?<!account )(?<!phone )(?<!reference )(?<!serial )\\bnumber\\s+(?:one|two|three|four|five|six|seven|eight|nine|ten)\\b")
    private val writtenNumberPattern = Regex("(?i)\\b(?:write|spell|say|keep)\\s+number\\s+$numberPhrase\\s+(?:as words?|in words?|here)\\b")
    private val datePattern = Regex("(?i)\\b($monthPattern)\\s+($ordinalPattern)(?:\\s+(\\d{4}|(?:nineteen|twenty|two thousand)(?:[- ]+(?:${small.keys.joinToString("|")}|${tens.keys.joinToString("|")}|hundred|thousand|and)){0,4}))?\\b")
    // R13: a month plus a CARDINAL day ("january one", "december twenty five").
    // The day is 1..31 as words; a following year, "at", or a sentence boundary
    // is required, so "march one by one" and "may one day" never convert.
    private val cardinalDayPattern = "(?:twenty|thirty)(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen"
    private val cardinalDatePattern = Regex("(?i)\\b($monthPattern)\\s+($cardinalDayPattern)(?:\\s+(\\d{4}|(?:nineteen|twenty|two thousand)(?:[- ]+(?:${small.keys.joinToString("|")}|${tens.keys.joinToString("|")}|hundred|thousand|and)){0,4}))?(?=\\s+at\\b|$|[,.;!?])")

    // R13W2 (continuation): day-first dates ("the fifth of january",
    // "fifth of january twenty twenty six" — the year tail was corrupted
    // to "20, 2006") and the British "january the fifth" shape, both left
    // unconverted or mangled by the month-first-only date stage.
    private val yearWordsPattern = "(?:\\d{4}|(?:nineteen|twenty|two thousand)(?:[- ]+(?:${small.keys.joinToString("|")}|${tens.keys.joinToString("|")}|hundred|thousand|and)){0,4})"
    private val dayFirstDatePattern = Regex("(?i)\\b($ordinalPattern)\\s+of\\s+($monthPattern)(?:\\s+($yearWordsPattern))?\\b")
    private val monthTheDayPattern = Regex("(?i)\\b($monthPattern)\\s+the\\s+($ordinalPattern)(?:\\s+($yearWordsPattern))?\\b")
    private val rejectedDayFirstPattern = Regex("(?i)\\b(?:$ordinalPattern)\\s+of\\s+(?:$monthPattern)(?:\\s+(?:$numberPhrase|\\d{4}))?\\b")
    private val rejectedMonthThePattern = Regex("(?i)\\b(?:$monthPattern)\\s+the\\s+(?:$ordinalPattern)(?:\\s+(?:$numberPhrase|\\d{4}))?\\b")

    private val rejectedDatePattern = Regex("(?i)\\b($monthPattern)\\s+(?:$numberPhrase|$ordinalPattern)(?:\\s+(?:$numberPhrase|\\d{4}))?\\b")
    private val currencyPattern = Regex("(?i)\\b(?!and\\b)($numberPhrase)\\s+(?:(US|U\\.S\\.|United States|Canadian|British)\\s+)?(dollars?|euros?|pounds?)(?:\\s+(?:and\\s+)?($numberPhrase)\\s+(?:cents?|pence))?\\b")
    // R13: a price spoken with a bare cents tail: "twelve dollars ninety nine"
    // (no "and", no "cents" word). The tail must parse to 0..99 and must not
    // swallow a following currency amount; claimed after currencyPattern, so
    // amounts already rewritten there are placeholders and cannot re-match.
    private val barePricePattern = Regex("(?i)\\b($numberPhrase)\\s+(dollars?|euros?|pounds?)\\s+($numberPhrase)(?=\\s*(?:$|[,.;!?]))(?!\\s+(?:cents?|pence|dollars?|euros?|pounds?)\\b)")
    // R13: a standalone cents/pence amount: "it costs five cents", "fifty pence".
    private val standaloneCentsPattern = Regex("(?i)\\b($numberPhrase)\\s+(cents?|pence)\\b")
    // R13W2: "five dollars and fifty" (no "cents" word) was "$5 and 50";
    // the tail rules mirror barePrice (0..99, sentence boundary only).
    private val dollarsAndTailPattern = Regex("(?i)\\b($numberPhrase)\\s+(dollars?|euros?|pounds?)\\s+and\\s+($numberPhrase)(?=\\s*(?:$|[,.;!?]))(?!\\s+(?:cents?|pence|dollars?|euros?|pounds?)\\b)")
    // R13W2: currency-first prices: "a dollar fifty", "dollar ninety nine",
    // "pound fifty" were left as words / split ("a dollar 50").
    private val currencyFirstPattern = Regex("(?i)\\b(?:a\\s+)?(dollars?|pounds?|euros?)\\s+($numberPhrase)(?=\\s*(?:$|[,.;!?]))")
    // R13W2 (continuation): prices spoken as a bare dollars-cents pair
    // ("it costs five ninety nine", "on sale for nine ninety nine",
    // "pay five oh five") were left entirely as words — no currency word
    // is ever spoken. A price cue or a whole-utterance pair is required;
    // the cents end must be 10..99 or an oh-digit, and a bare pair may
    // not start with nineteen/twenty (that shape is a spoken year).
    // The cents end is an oh-digit or a tens-led phrase — a bare unit
    // digit is not a cents tail, and forcing the tens lead stops the
    // greedy dollars phrase from swallowing the cents into itself.
    private val priceCentsPattern = "(?:oh\\s+(?:one|two|three|four|five|six|seven|eight|nine)|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?)"
    private val pricePairCuePattern = Regex("(?i)\\b((?:costs?|priced at|price is|for|pay|paid|total is|total was|only|just|charge|charged)\\s+)($numberPhrase)\\s+($priceCentsPattern)(?=\\s*(?:$|[,.;!?]))")
    private val pricePairWholePattern = Regex("(?i)^\\s*($numberPhrase)\\s+($priceCentsPattern)\\s*[.!?]?\\s*$")
    // R13W2 (continuation): "half a dollar" was left as words (the
    // fraction stage has no currency units). Dollars/euros only — "half
    // a pound" is as often a weight.
    private val halfDollarPattern = Regex("(?i)\\bhalf a (dollar|euro)\\b")
    // R13W2: fractions of a scale ("half a million dollars" was corrupted
    // to "half $1,000,000"; "a quarter million" was left as words).
    private val halfScalePattern = Regex("(?i)\\bhalf a (thousand|million|billion)(?:\\s+(dollars?|euros?|pounds?))?\\b")
    private val quarterScalePattern = Regex("(?i)\\b(?:a |one )?quarter (thousand|million|billion)(?:\\s+(dollars?|euros?|pounds?))?\\b")
    private val threeQuarterScalePattern = Regex("(?i)\\bthree quarters? (?:of a )?(thousand|million|billion)(?:\\s+(dollars?|euros?|pounds?))?\\b")
    private val scaleTrigger = Regex("(?i)\\b(?:thousand|million|billion)\\b")
    private val weightCuePattern = Regex("(?i)(?:weigh|weighed|weighs|scale reads?)\\s*$")
    private val hourPattern = small.filterValues { it in 1..12 }.keys.joinToString("|")
    private val minutePattern = "oh[- ](?:one|two|three|four|five|six|seven|eight|nine)|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|thirty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|forty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|fifty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?"
    private val meridiemTimePattern = Regex("(?i)\\b($hourPattern)(?:\\s+($minutePattern))?\\s+(a\\.m\\.|p\\.m\\.|am|pm)(?=$|[\\s,.;!?])")
    // R13: both ends of a range share one trailing meridiem: "nine to five pm".
    private val meridiemRangePattern = Regex("(?i)\\b($hourPattern)\\s+(to|through)\\s+($hourPattern)\\s+(a\\.m\\.|p\\.m\\.|am|pm)(?=$|[\\s,.;!?])")
    private val cuedTimePattern = Regex("(?i)\\b((?:at|by|for)\\s+)($hourPattern)\\s+($minutePattern)\\b")
    private val oClockPattern = Regex("(?i)\\b($hourPattern)\\s+o['\u2019]clock\\b")
    // R13: hour+minutes named by the event they belong to: "the nine forty five train".
    private val timeNounPattern = Regex("(?i)\\b($hourPattern)\\s+($minutePattern)\\s+(train|flight|bus|call|meeting|show|appointment)\\b")
    // R13: military times: "oh five hundred hours" anywhere; "at eighteen hundred hours".
    private val militaryHourPattern = "(?:(?:zero|oh)\\s+(?:one|two|three|four|five|six|seven|eight|nine)|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty(?:[- ](?:one|two|three))?|one|two|three|four|five|six|seven|eight|nine)"
    // R13W2 (continuation): the zero-spelled form joins the oh form
    // ("zero five hundred hours" was left as words, as was the cued
    // "at zero six hundred hours" — the cued hour pattern had no
    // zero-digit shape).
    private val ohHundredHoursPattern = Regex("(?i)\\b(?:oh|zero)\\s+(one|two|three|four|five|six|seven|eight|nine)\\s+hundred\\s+hours\\b")
    private val cuedHundredHoursPattern = Regex("(?i)\\b((?:at|by|for)\\s+)($militaryHourPattern)\\s+hundred\\s+hours\\b")
    // R13W2 (continuation): the digit word may carry a spoken "double"
    // ("code double oh seven" was "code double oh 7").
    private val digitSeqPattern = "(?:double\\s+)?(?:zero|oh|one|two|three|four|five|six|seven|eight|nine)(?:[- ]+(?:double\\s+)?(?:zero|oh|one|two|three|four|five|six|seven|eight|nine))+"
    // R13W2 (continuation): card / order numbers and bare "extension"
    // join the named-identifier cues (all left as words before).
    private val identifierPattern = Regex("(?i)\\b(phone number|account number|reference number|serial number|card number|order number|extension|postal code|zip code)(\\s+is)?\\s+($digitSeqPattern)\\b")
    // R13: digit-by-digit identifiers cued by room / suite / code / pin / highway / route.
    // R13W2 (continuation): flight / gate join the cue list ("flight five
    // oh five" was "flight 5 oh 5").
    private val identifierCuePattern = Regex("(?i)\\b((?:room|suite|code|pin|highway|route|flight|gate)(?:\\s+number)?)\\s+($digitSeqPattern)\\b")
    // R13W2 (continuation): a bare "double oh seven" (no cue word) is a
    // spoken digit string, never three separate numbers.
    private val bareDoubleOhPattern = Regex("(?i)\\bdouble\\s+(oh|zero)\\s+(one|two|three|four|five|six|seven|eight|nine)\\b")
    // R13W2 (continuation): letter-suffixed identifiers ("room ten b" was
    // "room 10 b"; the written form is 10B). Cues: room / apartment / seat.
    private val letterSuffixPattern = Regex("(?i)\\b(room|apartment|seat)\\s+($numberPhrase)\\s+([a-z])\\b(?!\\s+side\\b)")
    private val temperaturePattern = Regex("(?i)\\b($numberPhrase)\\s+degrees\\s+(Celsius|Fahrenheit)\\b")
    // R13W2 (continuation): "five degrees below zero celsius" was left as
    // "5 degrees below 0 celsius" — the unit never attached and the sign
    // was lost. The below-zero form is a negative temperature.
    private val belowZeroTempPattern = Regex("(?i)\\b($numberPhrase)\\s+degrees\\s+below\\s+zero\\s+(Celsius|Fahrenheit)\\b")
    private const val fractionUnitPattern = "cup|cups|hour|hours|mile|miles|inch|inches|foot|feet|teaspoon|teaspoons|tablespoon|tablespoons|minute|minutes"
    private val halfUnitPattern = Regex("(?i)\\bhalf\\s+(?:a|an)\\s+($fractionUnitPattern)\\b")
    private val quarterUnitPattern = Regex("(?i)\\ba quarter\\s+($fractionUnitPattern)\\b")
    private val oneHalfUnitPattern = Regex("(?i)\\b(?:one )?half\\s+($fractionUnitPattern)\\b")
    private val quartersOfAPattern = Regex("(?i)\\b(three) quarters of a (cup|bottle|mile|hour)\\b")
    private val quartersOfAnPattern = Regex("(?i)\\bthree quarters(?: of an)? (inch|hour|ounce)\\b")
    private val quartersUnitPattern = Regex("(?i)\\bthree quarters (cup|hour|mile|inch|foot|teaspoon)\\b")
    // R13: "one third of a cup" (was corrupted to "1 3rd of a cup" by the
    // ordinal stage) and the other "of a" fraction shapes.
    private val thirdOfPattern = Regex("(?i)\\bone third of (the|a) (bottle|cup|container|teaspoon|tablespoon|hour|mile|inch)\\b")
    private val thirdsOfPattern = Regex("(?i)\\btwo thirds of a (teaspoon|cup|bottle)\\b")
    private val thirdsUnitPattern = Regex("(?i)\\btwo thirds\\s+($fractionUnitPattern)\\b")
    private val quarterOfAPattern = Regex("(?i)\\b(?:a|one) quarter of a\\s+($fractionUnitPattern)\\b")
    private val bareQuarterUnitPattern = Regex("(?i)\\bquarter\\s+($fractionUnitPattern)\\b")
    private val oneHalfAPattern = Regex("(?i)\\bone half a (case|cup|bottle|mile|hour)\\b")
    private val mixedHalfPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and a half (yards?|liters?|metres?|meters?|miles?|hours?|cups?|minutes?|days?|weeks?|tablespoons?|teaspoons?|inches?|feet|foot)\\b")
    // R13: the remaining mixed-fraction shapes: "two and a quarter cups",
    // "two and three quarters hours", "two hours and a half", "an hour and a half".
    private val mixedQuarterPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and a quarter\\s+($fractionUnitPattern)\\b")
    private val mixedThreeQuartersPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and three quarters?\\s+($fractionUnitPattern)\\b")
    private val unitAndHalfPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten)\\s+($fractionUnitPattern) and a half\\b")
    private val hourAndHalfPattern = Regex("(?i)\\b(?:a|an) hour and a half\\b")
    // R13W2: fraction denominators beyond third/quarter. Wave 1 covered
    // thirds; fifths/sixths/eighths/tenths/twelfths/sixteenths were left as
    // words or corrupted by the ordinal stage ("one eighth of a cup" ->
    // "1 8th of a cup", "a third of a cup" -> "a 3rd of a cup").
    private val fracDenomSingular = "third|quarter|fifth|sixth|seventh|eighth|ninth|tenth|twelfth|sixteenth"
    private val fracDenomPlural = "thirds|quarters|fifths|sixths|sevenths|eighths|ninths|tenths|twelfths|sixteenths"
    private val fracNumerator = "two|three|four|five|six|seven|eight|nine|ten|eleven"
    private val fracOfUnit = "bottles?|cups?|containers?|teaspoons?|tablespoons?|hours?|miles?|inches|inch|seconds?|ounces?|pounds?|liters?|litres?"
    private val fracOfSingularPattern = Regex("(?i)\\b(one|a)\\s+($fracDenomSingular)\\s+of\\s+(a|an|the)\\s+($fracOfUnit)\\b")
    private val fracOfPluralPattern = Regex("(?i)\\b($fracNumerator)\\s+($fracDenomPlural)\\s+of\\s+(a|an|the)\\s+($fracOfUnit)\\b")
    private val fracUnitPluralPattern = Regex("(?i)\\b($fracNumerator)\\s+($fracDenomPlural)\\s+($fractionUnitPattern|seconds?|ounces?|yards?|liters?|litres?)\\b")
    private val fracUnitSingularPattern = Regex("(?i)\\bone\\s+($fracDenomSingular)\\s+($fractionUnitPattern|seconds?|ounces?|yards?|liters?|litres?)\\b")
    private val fracBarePattern = Regex("(?i)\\b($fracNumerator)\\s+($fracDenomPlural)\\b(?=\\s*(?:$|[,.;!?]))")
    private val mixedFifthsPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and (a|one|two|three|four) (fifth|fifths)\\s+($fractionUnitPattern|seconds?|ounces?|yards?|liters?|litres?|days?|weeks?)\\b")
    // R13W2 (continuation): spoken "X over Y" fractions ("one over two"
    // was left as words). The denominator may not run into a scale word
    // ("one over two hundred" is a comparison, not a fraction).
    private val overFractionPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven)\\s+over\\s+(two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|sixteen)\\b(?!\\s+(?:hundred|thousand|million)\\b)")
    private val overDenominators = mapOf("two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "sixteen" to 16)
    private val halfOfPattern = Regex("(?i)\\bhalf of (a|an|the) (bottles?|cups?|containers?|hours?|miles?|inches|inch|teaspoons?|tablespoons?|cakes?|pizzas?|loaves|loaf|pies?)\\b")
    private val aHalfOfPattern = Regex("(?i)\\b(?:a|one) half of (a|an|the) (bottles?|cups?|containers?|hours?|miles?|inches|inch|teaspoons?|tablespoons?|cakes?|pizzas?|loaves|loaf|pies?)\\b")
    private val fractionDenominators = mapOf(
        "third" to 3, "thirds" to 3, "quarter" to 4, "quarters" to 4,
        "fifth" to 5, "fifths" to 5, "sixth" to 6, "sixths" to 6,
        "seventh" to 7, "sevenths" to 7, "eighth" to 8, "eighths" to 8,
        "ninth" to 9, "ninths" to 9, "tenth" to 10, "tenths" to 10,
        "twelfth" to 12, "twelfths" to 12, "sixteenth" to 16, "sixteenths" to 16,
    )
    // R13W2 (continuation): dozen-and-a-half shapes were mangled ("one
    // and a half dozen eggs" -> "one and 6 eggs"; "a dozen and a half
    // eggs" -> "12 and a half eggs"). Both mean (n + 1/2) dozen = 12n + 6.
    private val dozenAndHalfPattern = Regex("(?i)\\b(a|one|two|three|four|five|six|seven|eight|nine|ten)\\s+dozen\\s+and\\s+a\\s+half\\b")
    private val andHalfDozenPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten)\\s+and\\s+a\\s+half\\s+dozen\\b")
    private val dozenPattern = Regex("(?i)\\b(a|one|two|three|four|five|six|seven|eight|nine|ten)\\s+dozen\\b(?!\\s+times\\b)")
    private val halfDozenPattern = Regex("(?i)\\bhalf a dozen\\b")
    private val aHalfDozenPattern = Regex("(?i)\\ba half dozen\\b")
    // R13W2: the article-less form ("half dozen eggs") was left as words.
    private val bareHalfDozenPattern = Regex("(?i)\\bhalf dozen\\b(?!\\s+times\\b)")
    private val percentRangePattern = Regex("(?i)\\b($numberPhrase)\\s+(to|through)\\s+($numberPhrase)\\s+percent\\b")
    private val percentPattern = Regex("(?i)(?<![\\p{L}\\p{N}_])($numberPhrase)\\s+percent\\b")
    // R13W2: the two-word British spelling "per cent" was never claimed.
    private val perCentPattern = Regex("(?i)(?<![\\p{L}\\p{N}_])($numberPhrase)\\s+per\\s+cent\\b")
    private val perCentRangePattern = Regex("(?i)\\b($numberPhrase)\\s+(to|through)\\s+($numberPhrase)\\s+per\\s+cent\\b")
    private val perCentBetweenPattern = Regex("(?i)\\b(between\\s+)($numberPhrase)\\s+and\\s+($numberPhrase)\\s+per\\s+cent\\b")
    // R13W2: mixed and fractional percents ("two and a half percent",
    // "half a percent") were left as words.
    private val mixedPercentPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and a (half|quarter) percent\\b")
    private val mixedThreeQuartersPercentPattern = Regex("(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten) and three quarters? percent\\b")
    private val fracPercentPattern = Regex("(?i)\\b(half a|a half|half|a quarter|one quarter|quarter|three quarters?) percent\\b")
    // R13: "between five and ten percent" — the percent belongs to both ends.
    private val percentBetweenPattern = Regex("(?i)\\b(between\\s+)($numberPhrase)\\s+and\\s+($numberPhrase)\\s+percent\\b")
    private val betweenPattern = Regex("(?i)\\b(between\\s+)($numberPhrase)\\s+and\\s+($numberPhrase)(?:\\s+(dollars|euros|pounds))?\\b")
    private val valueRangePattern = Regex("(?i)(?<![\\p{L}\\p{N}_])($numberPhrase)\\s+(to|through)\\s+($numberPhrase)(\\s+percent)?(?![\\p{L}\\p{N}_])")
    private val scorePattern = Regex("(?i)\\b((?:score|score was|won)\\s+)($numberPhrase)\\s+(to|through)\\s+($numberPhrase)\\b")
    private val versionPattern = Regex("(?i)\\b(version\\s+)($numberPhrase)\\b")
    // R13: year phrases also come in the oh form ("twenty oh five"), which
    // the number-phrase lexemes cannot spell.
    private val yearPhrase = "(?:(?:nineteen|twenty)\\s+oh\\s+(?:one|two|three|four|five|six|seven|eight|nine)|$numberPhrase)"
    private val explicitYearPattern = Regex("(?i)\\b(year(?:\\s+is)?\\s+)($yearPhrase)\\b")
    private val broadYearPattern = Regex("(?i)\\b(in|from|on)\\s+($yearPhrase)\\b")
    private val classYearPattern = Regex("(?i)\\b(class of)\\s+($yearPhrase)\\b")
    private val sentenceBoundaryPattern = Regex("^\\s*(?:[.,!?]|$)")
    private val ordinalMatchPattern = Regex("(?i)\\b($ordinalPattern)\\b")
    private val listPrefixPattern = Regex("(?m)(?:^|\\n)[ \\t]*(?:[-\u2022]|\\d+\\.)[ \\t]*$")
    // R13W2 (continuation): street / road / floor / grade join the
    // structural nouns — a compound ordinal before them was split apart
    // ("forty second street" -> "40 second street": cardinal head,
    // ordinal tail left as a word).
    private val ordinalFollowingPattern = Regex("(?i)^(?:\\s+[A-Za-z]+){0,2}\\s+(?:place|time|position|shipment|truck|attempt|row|item|proof|page|week|order|line|street|road|floor|grade)s?\\b")
    private val ofFollowingPattern = Regex("(?i)^\\s+of\\b")
    private val byPriorPattern = Regex("(?i)\\bby(?:\\s+the)?\\s*$")
    private val priorWordPattern = Regex("([A-Za-z]+)\\s*$")
    private val followingWordPattern = Regex("^\\s+([A-Za-z][A-Za-z'-]*)")
    private val ordinalDeterminers = setOf("the", "my", "our", "your", "his", "her", "their", "a", "an", "this", "that")
    private val ordinalFollowingBlock = setOf(
        "i", "me", "you", "he", "him", "she", "it", "we", "us", "they", "them", "who", "whom", "whose", "which", "what", "one",
        "am", "is", "are", "was", "were", "be", "been", "being", "have", "has", "had", "do", "does", "did", "can", "could", "may", "might", "must", "shall", "should", "will", "would",
        "and", "or", "but", "so", "then", "because", "although", "though", "if", "unless", "until", "when", "while", "as", "to", "for", "from", "of", "in", "on", "at", "by", "with", "into", "than",
        "buy", "call", "check", "compare", "draft", "open", "pack", "review", "send", "write", "think", "thought", "say", "said", "go", "wait",
    ) + small.keys + tens.keys + ordinalValues.keys.flatMap { it.split(' ', '-') }
    private val whitespacePattern = Regex("\\s+")
    // R13W2 (continuation): spoken idiom numerals the cardinal parser
    // cannot read ("three sixty view", "did a one eighty", "a fifty
    // fifty chance" were all left as words). Written forms: 360, 180,
    // 50/50 ("go fifty fifty" is the same 50/50).
    private val threeSixtyPattern = Regex("(?i)\\bthree sixty\\b(?!\\s+(?:one|two|three|four|five|six|seven|eight|nine)\\b)")
    private val oneEightyPattern = Regex("(?i)\\bone eighty\\b(?!\\s+(?:one|two|three|four|five|six|seven|eight|nine)\\b)")
    private val fiftyFiftyPattern = Regex("(?i)\\bfifty fifty\\b")
    private val generalNumberPattern = Regex("(?i)(?<![\\p{L}\\p{N}_-])($numberPhrase)(?![\\p{L}\\p{N}_-])")
    // A dimension span ("five by seven") claims atomically, in every
    // mode: the span converts whole or not at all, never one side
    // alone ("five by 7" was the half-conversion the desktop
    // formatter shipped). Both sides must render as plain integers;
    // "one by one" is the sequential idiom, not a size, and the
    // atomic claim never takes it (FULL still converts its sides
    // separately, exactly as before this claim existed).
    private val dimensionPattern = Regex("(?i)\\b($numberPhrase)\\s+by\\s+($numberPhrase)\\b")
    // RESTRICTED: the units that anchor a lone number word as a
    // measurement ("two hours late" -> "2 hours late"). Currency
    // units are absent on purpose: the currency stage owns them.
    private val measurementUnits = setOf(
        "hour", "hours", "minute", "minutes", "second", "seconds",
        "day", "days", "week", "weeks", "month", "months", "year", "years",
        "mile", "miles", "yard", "yards", "inch", "inches", "foot", "feet",
        "cup", "cups", "teaspoon", "teaspoons", "tablespoon", "tablespoons",
        "ounce", "ounces", "gram", "grams", "kilogram", "kilograms",
        "liter", "liters", "litre", "litres", "meter", "meters", "metre", "metres",
    )
    private val complexNumberPattern = Regex("(?i)\\b(?:hundred|thousand|million|billion|point|negative|minus)\\b")
    private val splitAndPattern = Regex("(?i)^(.+?)\\s+and\\s+(.+)$")
    private val dateTrigger = Regex("(?i)\\b(?:$monthPattern)\\b")
    private val identifierTrigger = Regex("(?i)\\b(?:phone number|account number|reference number|serial number|card number|order number|extension|postal code|zip code|room|suite|code|pin|highway|route|flight|gate|apartment|seat|double\\s+oh)\\b")
    // R13: the gate also opens for the new time shapes (an event noun after
    // the minutes, a hundred-hours time), the new cents shapes, and
    // "class of" years — the stages stay just as specific as before.
    private val timeTrigger = Regex("(?i)\\b(?:am|pm|o['\u2019]clock|at|by|for)\\b|\\b[ap]\\.m\\.|\\b(?:train|flight|bus|call|meeting|show|appointment)\\b|\\bhundred\\s+hours\\b")
    private val rangeTrigger = Regex("(?i)\\b(?:between|to|through|score|won)\\b")
    private val currencyTrigger = Regex("(?i)\\b(?:dollars?|euros?|pounds?|cents?|pence)\\b")
    private val temperatureTrigger = Regex("(?i)\\bdegrees\\b")
    // R13W2 (continuation): the gate must admit every denominator the
    // fraction stage now handles — wave-2's first pass added fifth/eighth/
    // tenth patterns but left this gate at the wave-1 word list, so those
    // patterns were unreachable and the ordinal stage corrupted the input
    // instead ("one eighth of a cup" -> "1 8th of a cup"). "X over Y"
    // fractions open the gate too.
    private val fractionTrigger = Regex("(?i)\\b(?:half|quarter|quarters|third|thirds|fifth|fifths|sixth|sixths|seventh|sevenths|eighth|eighths|ninth|ninths|tenth|tenths|twelfth|twelfths|sixteenth|sixteenths)\\b|\\b(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven)\\s+over\\b")
    private val dozenTrigger = Regex("(?i)\\bdozen\\b")
    private val percentTrigger = Regex("(?i)\\b(?:percent|per\\s+cent)\\b")
    private val versionYearTrigger = Regex("(?i)\\b(?:version|year|in|from|on)\\b|\\bclass\\s+of\\b")

    fun format(
        text: String,
        protectedTerms: Collection<String>,
        mode: NumberConversion = NumberConversion.FULL,
    ): String {
        // OFF is the whole contract: the speaker's number words land
        // exactly as spoken, so no stage runs at all.
        if (mode == NumberConversion.OFF) return text
        if (text.isEmpty() || !numberTrigger.containsMatchIn(text)) return text
        val protected = FormattingProtection.protect(text, protectedTerms, protectStyling = false)
        if (!numberTrigger.containsMatchIn(protected.text)) return protected.restore()
        protectGuards(protected)
        protectTitleNumbers(protected)
        protectUnsupportedClocks(protected)
        protectSpokenAddresses(protected)
        if (dateTrigger.containsMatchIn(protected.text)) applyDates(protected)
        if (identifierTrigger.containsMatchIn(protected.text)) applyIdentifiers(protected)
        protectAmbiguousNumberPhrases(protected)
        if (timeTrigger.containsMatchIn(protected.text)) applyTimes(protected)
        if (rangeTrigger.containsMatchIn(protected.text)) applyRangesAndScores(protected)
        if (percentTrigger.containsMatchIn(protected.text)) applyPercentRanges(protected)
        if (scaleTrigger.containsMatchIn(protected.text)) applyFractionScales(protected)
        // R13W2 (continuation): spoken price pairs carry no currency word
        // for currencyTrigger to see, so their cue / whole-utterance shapes
        // open the currency stage directly (its claims stay just as narrow).
        if (currencyTrigger.containsMatchIn(protected.text) || pricePairCuePattern.containsMatchIn(protected.text) ||
            pricePairWholePattern.containsMatchIn(protected.text)) applyCurrencies(protected)
        if (temperatureTrigger.containsMatchIn(protected.text)) applyTemperatures(protected)
        if (fractionTrigger.containsMatchIn(protected.text)) applyFractions(protected)
        if (dozenTrigger.containsMatchIn(protected.text)) applyDozens(protected)
        if (versionYearTrigger.containsMatchIn(protected.text)) applyVersionsAndYears(protected)
        // RESTRICTED (the app default): the standalone ordinal stage
        // is off — "the first layer" stays the speaker's words. The
        // ordinals inside dates are claimed by the date stage above
        // and are unaffected.
        if (mode == NumberConversion.FULL && ordinalMatchPattern.containsMatchIn(protected.text)) applyOrdinals(protected)
        applyGeneralNumbers(protected, restricted = mode == NumberConversion.RESTRICTED)
        return protected.restore()
    }

    private fun protectGuards(mask: FormattingProtection) {
        mask.protect(guardPattern)
        mask.protect(oneOfPhrasePattern)
        mask.protect(oneDayPattern)
        mask.protect(writtenWordPattern)
    }

    private fun flexiblePhrasePattern(value: String): String = value.trim().split(Regex("\\s+"))
        .joinToString("\\s+") { Regex.escape(it) }

    private fun protectTitleNumbers(mask: FormattingProtection) {
        mask.protect(titleNumberPattern)
    }

    private fun protectUnsupportedClocks(mask: FormattingProtection) {
        mask.protect(unsupportedClockPattern)
    }

    private fun protectSpokenAddresses(mask: FormattingProtection) {
        mask.protect(spokenAddressPattern)
    }

    private fun protectAmbiguousNumberPhrases(mask: FormattingProtection) {
        mask.protect(ambiguousNumberPattern)
        mask.protect(writtenNumberPattern)
    }

    private fun applyDates(mask: FormattingProtection) {
        // R13W2 (continuation): day-first claims run FIRST — otherwise
        // the cardinal-day claim below eats a day-first date's year tail
        // as a bogus month-first date ("fifth of january twenty twenty
        // six" -> "5th of january 20, 2006").
        claimMatches(mask, dayFirstDatePattern) { match ->
            val day = ordinalValues[match.groupValues[1].lowercase(Locale.ROOT).replace(whitespacePattern, " ")] ?: return@claimMatches null
            val month = monthNumbers[match.groupValues[2].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val yearText = match.groupValues[3]
            val year = when {
                yearText.isBlank() -> null
                yearText.all(Char::isDigit) -> yearText.toIntOrNull()
                else -> parseYear(yearText)
            }
            if (!validDate(month, day, year)) return@claimMatches null
            match.groupValues[2] + " " + day + if (year == null) "" else ", $year"
        }
        claimMatches(mask, monthTheDayPattern) { match ->
            val month = monthNumbers[match.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val day = ordinalValues[match.groupValues[2].lowercase(Locale.ROOT).replace(whitespacePattern, " ")] ?: return@claimMatches null
            val yearText = match.groupValues[3]
            val year = when {
                yearText.isBlank() -> null
                yearText.all(Char::isDigit) -> yearText.toIntOrNull()
                else -> parseYear(yearText)
            }
            if (!validDate(month, day, year)) return@claimMatches null
            match.groupValues[1] + " " + day + if (year == null) "" else ", $year"
        }
        claimMatches(mask, datePattern) { match ->
            val month = monthNumbers[match.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val day = ordinalValues[match.groupValues[2].lowercase(Locale.ROOT).replace(whitespacePattern, " ")] ?: return@claimMatches null
            val yearText = match.groupValues[3]
            val year = when {
                yearText.isBlank() -> null
                yearText.all(Char::isDigit) -> yearText.toIntOrNull()
                else -> parseYear(yearText)
            }
            if (!validDate(month, day, year)) return@claimMatches null
            match.groupValues[1] + " " + day + if (year == null) "" else ", $year"
        }
        // R13: cardinal-day dates. An invalid day returns null here and is
        // then claimed whole by the rejected-date protection below.
        claimMatches(mask, cardinalDatePattern) { match ->
            val month = monthNumbers[match.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val day = parseWhole(match.groupValues[2])?.toInt() ?: return@claimMatches null
            val yearText = match.groupValues[3]
            val year = when {
                yearText.isBlank() -> null
                yearText.all(Char::isDigit) -> yearText.toIntOrNull()
                else -> parseYear(yearText)
            }
            if (!validDate(month, day, year)) return@claimMatches null
            match.groupValues[1] + " " + day + if (year == null) "" else ", $year"
        }
        // A month plus an invalid or unsupported day is one rejected candidate; later stages may not edit its suffix.
        mask.protect(rejectedDatePattern)
        mask.protect(rejectedDayFirstPattern)
        mask.protect(rejectedMonthThePattern)
    }

    /** R13W2: fractions of thousand/million/billion, claimed before the
     * currency and general stages can take the scale word alone. */
    private fun applyFractionScales(mask: FormattingProtection) {
        fun scaleValue(word: String): Long = when (word.lowercase(Locale.ROOT)) {
            "thousand" -> 1_000L; "million" -> 1_000_000L; else -> 1_000_000_000L
        }
        fun symbol(word: String): String = when {
            word.startsWith("dollar", true) -> "$"
            word.startsWith("euro", true) -> "\u20AC"
            else -> "\u00A3"
        }
        fun render(numerator: Long, scaleWord: String, currencyWord: String): String {
            val value = formatInteger(scaleValue(scaleWord) * numerator / 4)
            return if (currencyWord.isBlank()) value else symbol(currencyWord) + value
        }
        claimMatches(mask, halfScalePattern) { m -> render(2, m.groupValues[1], m.groupValues[2]) }
        claimMatches(mask, threeQuarterScalePattern) { m -> render(3, m.groupValues[1], m.groupValues[2]) }
        claimMatches(mask, quarterScalePattern) { m -> render(1, m.groupValues[1], m.groupValues[2]) }
    }

    private fun applyCurrencies(mask: FormattingProtection) {
        // R13W2: "five dollars and fifty" runs first — after the main claim
        // the currency word is a placeholder and the tail is stranded.
        claimMatches(mask, dollarsAndTailPattern) { match ->
            val amount = parseNumberText(match.groupValues[1]) ?: return@claimMatches null
            val cents = parseNumberText(match.groupValues[3])?.toIntOrNull() ?: return@claimMatches null
            if (cents !in 0..99) return@claimMatches null
            val symbol = when {
                match.groupValues[2].startsWith("dollar", true) -> "$"
                match.groupValues[2].startsWith("euro", true) -> "\u20AC"
                else -> "\u00A3"
            }
            "$symbol$amount.${cents.toString().padStart(2, '0')}"
        }
        // R13: the bare cents tail runs FIRST — after the main claim below,
        // the currency word itself is a placeholder and can no longer be
        // matched. A null parse leaves the text for the main claim.
        claimMatches(mask, barePricePattern) { match ->
            val amount = parseNumberText(match.groupValues[1]) ?: return@claimMatches null
            val cents = parseNumberText(match.groupValues[3])?.toIntOrNull() ?: return@claimMatches null
            if (cents !in 0..99) return@claimMatches null
            val symbol = when {
                match.groupValues[2].startsWith("dollar", true) -> "$"
                match.groupValues[2].startsWith("euro", true) -> "\u20AC"
                else -> "\u00A3"
            }
            "$symbol$amount.${cents.toString().padStart(2, '0')}"
        }
        claimMatches(mask, currencyPattern) { match ->
            // R13W2: an article-led amount ("a ten dollar bill") does not
            // parse whole ("a ten" is not a cardinal); retry without the
            // article and keep it as a prefix. "a hundred / a thousand"
            // parse whole first, so they never reach the retry.
            var articlePrefix = ""
            var amount = parseNumberText(match.groupValues[1])
            if (amount == null) {
                val (article, rest) = stripArticle(match.groupValues[1])
                if (article.isNotEmpty()) {
                    amount = parseNumberText(rest)
                    if (amount != null) articlePrefix = article
                }
            }
            amount ?: return@claimMatches null
            val qualifier = match.groupValues[2].lowercase(Locale.ROOT).replace(".", "")
            val currency = match.groupValues[3].lowercase(Locale.ROOT)
            if (currency.startsWith("pound") && qualifier != "british") {
                val prefix = mask.text.substring(0, match.range.first).takeLast(24)
                if (weightCuePattern.containsMatchIn(prefix)) return@claimMatches null
            }
            val symbol = when {
                currency.startsWith("dollar") && qualifier in setOf("us", "united states") -> "US$"
                currency.startsWith("dollar") && qualifier == "canadian" -> "CA$"
                currency.startsWith("dollar") -> "$"
                currency.startsWith("euro") -> "€"
                currency.startsWith("pound") -> "£"
                else -> return@claimMatches null
            }
            val centsText = match.groupValues[4]
            if (centsText.isBlank()) "$articlePrefix$symbol$amount" else {
                val cents = parseNumberText(centsText)?.toIntOrNull() ?: return@claimMatches null
                if (cents !in 0..99) return@claimMatches null
                "$articlePrefix$symbol$amount.${cents.toString().padStart(2, '0')}"
            }
        }
        // R13W2: currency-first prices ("a dollar fifty" -> $1.50).
        claimMatches(mask, currencyFirstPattern) { match ->
            val tail = parseNumberText(match.groupValues[2])?.toIntOrNull() ?: return@claimMatches null
            if (tail !in 1..99) return@claimMatches null
            val symbol = when {
                match.groupValues[1].startsWith("dollar", true) -> "$"
                match.groupValues[1].startsWith("euro", true) -> "\u20AC"
                else -> "\u00A3"
            }
            "$symbol" + "1.${tail.toString().padStart(2, '0')}"
        }
        // R13W2 (continuation): "half a dollar" -> $0.50, before the main
        // claim can take the currency word alone.
        claimMatches(mask, halfDollarPattern) { match ->
            if (match.groupValues[1].startsWith("dollar", true)) "$0.50" else "\u20AC0.50"
        }
        // R13W2 (continuation): bare spoken price pairs, cued or whole.
        fun priceCentsValue(centsText: String): Int? {
            val centsWords = wordRegex.findAll(centsText.lowercase(Locale.ROOT)).map { it.value }.toList()
            return if (centsWords.size == 2 && centsWords[0] == "oh") {
                digitWords[centsWords[1]]?.toInt()
            } else {
                parseWhole(centsText)?.toInt()?.takeIf { it in 10..99 }
            }
        }
        fun pricePair(dollarsText: String, centsText: String): String? {
            val dollars = parseWhole(dollarsText) ?: return null
            if (dollars !in 1..999) return null
            val cents = priceCentsValue(centsText) ?: return null
            return "$${dollars}.${cents.toString().padStart(2, '0')}"
        }
        claimMatches(mask, pricePairCuePattern) { match ->
            // The cue word is part of the match and is re-emitted verbatim.
            pricePair(match.groupValues[2], match.groupValues[3])?.let { match.groupValues[1] + it }
        }
        claimMatches(mask, pricePairWholePattern) { match ->
            val firstWord = wordRegex.find(match.groupValues[1])?.value?.lowercase(Locale.ROOT)
            if (firstWord in setOf("nineteen", "twenty")) return@claimMatches null
            // A whole-utterance pair whose tail could be clock minutes
            // (an oh-digit, or 10..59) is time-shaped: the R3 D5 pin
            // keeps an uncued time phrase as words, never money ("four
            // forty five" stays words). Only a 60..99 tail — impossible
            // as minutes — converts uncued.
            val cents = priceCentsValue(match.groupValues[2]) ?: return@claimMatches null
            if (cents !in 60..99) return@claimMatches null
            pricePair(match.groupValues[1], match.groupValues[2])
        }
        // R13: standalone cents / pence ("it costs five cents" -> $0.05).
        claimMatches(mask, standaloneCentsPattern) { match ->
            // R13W2: article-led amounts ("a fifty pence piece") get the
            // same strip-and-keep-prefix retry as the main currency claim,
            // and a singular "cent" amount converts like the plural (the
            // wave-1 singular guard stranded "the fifty cent coin" as
            // "the 50 cent coin" — half a price).
            var articlePrefix = ""
            var value = parseNumberText(match.groupValues[1])?.toIntOrNull()
            if (value == null) {
                val (article, rest) = stripArticle(match.groupValues[1])
                if (article.isNotEmpty()) {
                    value = parseNumberText(rest)?.toIntOrNull()
                    if (value != null) articlePrefix = article
                }
            }
            value ?: return@claimMatches null
            if (value !in 0..99) return@claimMatches null
            val word = match.groupValues[2].lowercase(Locale.ROOT)
            // A capitalised number word mid-sentence is a name ("Fifty Cent"
            // performs here, "Fifty Cents" the band) — never a price.
            if (match.groupValues[1].firstOrNull()?.isUpperCase() == true) {
                val before = mask.text.substring(0, match.range.first).trimEnd()
                if (before.isNotEmpty() && before.last() !in ".!?\n") return@claimMatches null
            }
            val symbol = if (word == "pence") "\u00A3" else "$"
            "$articlePrefix$symbol${value / 100}.${(value % 100).toString().padStart(2, '0')}"
        }
    }

    private fun applyTimes(mask: FormattingProtection) {
        // R13: shared-meridiem range first, so its first hour is not claimed
        // as a plain number and its second not as a lone meridiem time.
        claimMatches(mask, meridiemRangePattern) { m ->
            val first = small[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val second = small[m.groupValues[3].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val meridiem = m.groupValues[4].lowercase(Locale.ROOT).replace(".", "")
            "$first:00 $meridiem ${m.groupValues[2]} $second:00 $meridiem"
        }
        claimMatches(mask, meridiemTimePattern) { m ->
            val h = small[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val mins = parseMinute(m.groupValues[2]) ?: return@claimMatches null
            "$h:${mins.toString().padStart(2, '0')} ${m.groupValues[3].lowercase(Locale.ROOT).replace(".", "")}"
        }
        // R13: military hundred-hours.
        claimMatches(mask, ohHundredHoursPattern) { m ->
            val digit = digitWords[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            "0${digit}00 hours"
        }
        claimMatches(mask, cuedHundredHoursPattern) { m ->
            // R13W2 (continuation): a "zero six" / "oh six" hour is two
            // words and parseWhole cannot read it; it is 06 hundred.
            val hourWords = wordRegex.findAll(m.groupValues[2].lowercase(Locale.ROOT)).map { it.value }.toList()
            val zeroHour = if (hourWords.size == 2 && hourWords[0] in setOf("zero", "oh")) digitWords[hourWords[1]] else null
            val hour = zeroHour ?: parseWhole(m.groupValues[2]) ?: return@claimMatches null
            if (hour !in 0..23) return@claimMatches null
            "${m.groupValues[1]}${(hour * 100).toString().padStart(4, '0')} hours"
        }
        // R13: hour+minutes named by their event ("the nine forty five train").
        claimMatches(mask, timeNounPattern) { m ->
            val h = small[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val mins = parseMinute(m.groupValues[2]) ?: return@claimMatches null
            "$h:${mins.toString().padStart(2, '0')} ${m.groupValues[3]}"
        }
        claimMatches(mask, cuedTimePattern) { m ->
            val h = small[m.groupValues[2].lowercase(Locale.ROOT)] ?: return@claimMatches null
            val mins = parseMinute(m.groupValues[3]) ?: return@claimMatches null
            "${m.groupValues[1]}$h:${mins.toString().padStart(2, '0')}"
        }
        claimMatches(mask, oClockPattern) { m -> "${small[m.groupValues[1].lowercase(Locale.ROOT)]}:00" }
    }

    private fun parseMinute(value: String): Int? {
        if (value.isBlank()) return 0
        val words = wordRegex.findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
        val parsed = if (words.firstOrNull() == "oh" && words.size == 2) digitWords[words[1]] else parseWhole(value)
        return parsed?.toInt()?.takeIf { it in 0..59 }
    }

    /** R13W2 (continuation): digit words to a digit string, honouring a
     * spoken "double" before any digit ("double oh seven" -> "007"). */
    private fun digitSequence(text: String): String? {
        val words = wordRegex.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
        val out = StringBuilder()
        var i = 0
        while (i < words.size) {
            val doubled = words[i] == "double"
            if (doubled) i++
            val word = words.getOrNull(i) ?: return null
            val digit = digitWords[word] ?: if (word == "oh") 0L else return null
            out.append(digit)
            if (doubled) out.append(digit)
            i++
        }
        return out.toString().takeIf { it.isNotEmpty() }
    }

    private fun applyIdentifiers(mask: FormattingProtection) {
        // R13W2 (continuation): letter-suffixed identifiers first — the
        // cue claims below would take the number and strand the letter.
        claimMatches(mask, letterSuffixPattern) { m ->
            val value = parseWhole(m.groupValues[2]) ?: return@claimMatches null
            if (value !in 1..999) return@claimMatches null
            m.groupValues[1] + " " + value + m.groupValues[3].uppercase(Locale.ROOT)
        }
        claimMatches(mask, identifierPattern) { m ->
            val digits = digitSequence(m.groupValues[3]) ?: return@claimMatches null
            m.groupValues[1] + m.groupValues[2] + " " + digits
        }
        // R13: room / suite / code / pin / highway / route digit sequences.
        claimMatches(mask, identifierCuePattern) { m ->
            val digits = digitSequence(m.groupValues[2]) ?: return@claimMatches null
            m.groupValues[1] + " " + digits
        }
        // R13W2 (continuation): bare "double oh seven" -> "007".
        claimMatches(mask, bareDoubleOhPattern) { m ->
            val digit = digitWords[m.groupValues[2].lowercase(Locale.ROOT)] ?: return@claimMatches null
            "00$digit"
        }
    }

    private fun applyTemperatures(mask: FormattingProtection) {
        claimMatches(mask, belowZeroTempPattern) { m ->
            val value = parseNumberText(m.groupValues[1]) ?: return@claimMatches null
            if (value.startsWith("-")) return@claimMatches null
            "-" + value + if (m.groupValues[2].equals("Celsius", true)) "°C" else "°F"
        }
        claimMatches(mask, temperaturePattern) { m ->
            val value = parseNumberText(m.groupValues[1]) ?: return@claimMatches null
            value + if (m.groupValues[2].equals("Celsius", true)) "°C" else "°F"
        }
    }

    private fun applyFractions(mask: FormattingProtection) {
        // R13: mixed-number patterns run FIRST. The simple fraction patterns
        // below match the tail of a mixed phrase ("half cups" inside "two
        // and a half cups") and used to claim it, leaving "Two and a 1/2
        // cups"; claiming the whole mixed span first prevents that.
        val patterns = listOf(
            mixedHalfPattern to { m: MatchResult -> "${small.getValue(m.groupValues[1].lowercase(Locale.ROOT))}.5 ${pluralUnit(m.groupValues[2])}" },
            mixedQuarterPattern to { m: MatchResult -> "${small.getValue(m.groupValues[1].lowercase(Locale.ROOT))}.25 ${pluralUnit(m.groupValues[2])}" },
            mixedThreeQuartersPattern to { m: MatchResult -> "${small.getValue(m.groupValues[1].lowercase(Locale.ROOT))}.75 ${pluralUnit(m.groupValues[2])}" },
            unitAndHalfPattern to { m: MatchResult -> "${small.getValue(m.groupValues[1].lowercase(Locale.ROOT))}.5 ${pluralUnit(m.groupValues[2])}" },
            hourAndHalfPattern to { _: MatchResult -> "1.5 hours" },
            // R13W2: mixed fifths ("two and a fifth hours" was corrupted to
            // "two and a 5th hours" by the ordinal stage).
            mixedFifthsPattern to { m: MatchResult ->
                val kWord = m.groupValues[2].lowercase(Locale.ROOT)
                val k = if (kWord == "a" || kWord == "one") 1 else small[kWord]?.toInt()
                val singularOk = (k == 1) == (m.groupValues[3].equals("fifth", true))
                if (k == null || !singularOk) null else {
                    val whole = small.getValue(m.groupValues[1].lowercase(Locale.ROOT)).toInt()
                    "$whole.${k * 2} ${m.groupValues[4]}"
                }
            },
            overFractionPattern to { m: MatchResult ->
                val n = small[m.groupValues[1].lowercase(Locale.ROOT)]
                val d = overDenominators[m.groupValues[2].lowercase(Locale.ROOT)]
                if (n == null || d == null) null else "$n/$d"
            },
            // R13W2: the general fraction-of / fraction-unit / bare forms.
            fracOfSingularPattern to { m: MatchResult ->
                val d = fractionDenominators[m.groupValues[2].lowercase(Locale.ROOT)]
                if (d == null) null else "1/$d of ${m.groupValues[3]} ${m.groupValues[4]}"
            },
            fracOfPluralPattern to { m: MatchResult ->
                val n = small[m.groupValues[1].lowercase(Locale.ROOT)]
                val d = fractionDenominators[m.groupValues[2].lowercase(Locale.ROOT)]
                if (n == null || d == null) null else "$n/$d of ${m.groupValues[3]} ${m.groupValues[4]}"
            },
            fracUnitPluralPattern to { m: MatchResult ->
                val n = small[m.groupValues[1].lowercase(Locale.ROOT)]
                val d = fractionDenominators[m.groupValues[2].lowercase(Locale.ROOT)]
                if (n == null || d == null) null else "$n/$d ${m.groupValues[3]}"
            },
            fracUnitSingularPattern to { m: MatchResult ->
                val d = fractionDenominators[m.groupValues[1].lowercase(Locale.ROOT)]
                if (d == null) null else "1/$d ${m.groupValues[2]}"
            },
            fracBarePattern to { m: MatchResult ->
                val n = small[m.groupValues[1].lowercase(Locale.ROOT)]
                val d = fractionDenominators[m.groupValues[2].lowercase(Locale.ROOT)]
                if (n == null || d == null) null else "$n/$d"
            },
            // R13W2 (continuation): aHalfOf must run BEFORE halfOf — halfOf
            // matches the "half of ..." tail of "one half of a cup" and
            // stranded the head, producing "1 1/2 of a cup".
            aHalfOfPattern to { m: MatchResult -> "1/2 of ${m.groupValues[1]} ${m.groupValues[2]}" },
            halfOfPattern to { m: MatchResult -> "1/2 of ${m.groupValues[1]} ${m.groupValues[2]}" },
            halfUnitPattern to { m: MatchResult -> "1/2 ${singular(m.groupValues[1])}" },
            quarterUnitPattern to { m: MatchResult -> "1/4 ${m.groupValues[1]}" },
            oneHalfUnitPattern to { m: MatchResult -> "1/2 ${m.groupValues[1]}" },
            quartersOfAPattern to { m: MatchResult -> "3/4 of a ${m.groupValues[2]}" },
            quartersOfAnPattern to { m: MatchResult -> "3/4${if (m.value.contains("of an", true)) " of an" else ""} ${m.groupValues[1]}" },
            quartersUnitPattern to { m: MatchResult -> "3/4 ${m.groupValues[1]}" },
            thirdOfPattern to { m: MatchResult -> "1/3 of ${m.groupValues[1]} ${m.groupValues[2]}" },
            thirdsOfPattern to { m: MatchResult -> "2/3 of a ${m.groupValues[1]}" },
            thirdsUnitPattern to { m: MatchResult -> "2/3 ${m.groupValues[1]}" },
            quarterOfAPattern to { m: MatchResult -> "1/4 of a ${m.groupValues[1]}" },
            oneHalfAPattern to { m: MatchResult -> "1/2 a ${m.groupValues[1]}" },
            bareQuarterUnitPattern to { m: MatchResult -> "1/4 ${m.groupValues[1]}" },
        )
        patterns.forEach { (regex, transform) -> claimMatches(mask, regex) { transform(it) } }
    }

    private fun applyDozens(mask: FormattingProtection) {
        // R13W2 (continuation): the and-a-half dozen shapes first — the
        // half-dozen claims below would take their tails.
        claimMatches(mask, andHalfDozenPattern) { m ->
            val n = small[m.groupValues[1].lowercase(Locale.ROOT)]?.toInt() ?: return@claimMatches null
            (n * 12 + 6).toString()
        }
        claimMatches(mask, dozenAndHalfPattern) { m ->
            val n = if (m.groupValues[1].equals("a", true)) 1 else small[m.groupValues[1].lowercase(Locale.ROOT)]?.toInt() ?: return@claimMatches null
            (n * 12 + 6).toString()
        }
        // R13: "half a dozen" must be claimed before dozenPattern matches
        // the "a dozen" inside it (which produced "half 12 eggs").
        claimMatches(mask, halfDozenPattern) { "6" }
        claimMatches(mask, aHalfDozenPattern) { "6" }
        claimMatches(mask, bareHalfDozenPattern) { "6" }
        claimMatches(mask, dozenPattern) { m ->
            val n = if (m.groupValues[1].equals("a", true)) 1 else small[m.groupValues[1].lowercase(Locale.ROOT)]?.toInt() ?: return@claimMatches null
            (n * 12).toString()
        }
    }

    private fun applyPercentRanges(mask: FormattingProtection) {
        // R13W2: "per cent" forms first (the percent claims below cannot
        // see the two-word spelling at all).
        claimMatches(mask, perCentBetweenPattern) { m ->
            val left = parseNumberText(m.groupValues[2]) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "${m.groupValues[1]}$left% and $right%"
        }
        claimMatches(mask, perCentRangePattern) { m ->
            val (article, phrase) = stripArticle(m.groupValues[1])
            val left = parseNumberText(phrase) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "$article$left% ${m.groupValues[2]} $right%"
        }
        claimMatches(mask, perCentPattern) { m ->
            val (article, phrase) = stripArticle(m.groupValues[1])
            val value = parseNumberText(phrase) ?: return@claimMatches null
            "$article$value%"
        }
        // R13W2: mixed / fractional percents, claimed before percentPattern
        // can take the whole-number head and strand the fraction.
        claimMatches(mask, mixedPercentPattern) { m ->
            val whole = small[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            "$whole.${if (m.groupValues[2].equals("half", true)) "5" else "25"}%"
        }
        claimMatches(mask, mixedThreeQuartersPercentPattern) { m ->
            val whole = small[m.groupValues[1].lowercase(Locale.ROOT)] ?: return@claimMatches null
            "$whole.75%"
        }
        claimMatches(mask, fracPercentPattern) { m ->
            when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "half a", "a half", "half" -> "0.5%"
                "a quarter", "one quarter", "quarter" -> "0.25%"
                else -> "0.75%"
            }
        }
        claimMatches(mask, percentRangePattern) { m ->
            // R13: a leading article belongs to the phrase, not the number
            // ("a five to ten percent range" kept "five" as words).
            var phrase = m.groupValues[1]
            val article = if (phrase.startsWith("a ", true) && !phrase.startsWith("a hundred", true)) {
                phrase = phrase.substring(2)
                m.groupValues[1].substring(0, 2)
            } else ""
            val left = parseNumberText(phrase) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "$article$left% ${m.groupValues[2]} $right%"
        }
        claimMatches(mask, percentPattern) { m ->
            var phrase = m.groupValues[1]
            val article = if (phrase.startsWith("a ", true) && !phrase.startsWith("a hundred", true)) {
                phrase = phrase.substring(2)
                m.groupValues[1].substring(0, 2)
            } else ""
            val value = parseNumberText(phrase) ?: return@claimMatches null
            "$article$value%"
        }
    }

    /** R13: strip a leading "a " article off a range end (kept as a prefix). */
    private fun stripArticle(phrase: String): Pair<String, String> =
        if (phrase.startsWith("a ", true) && !phrase.startsWith("a hundred", true)) {
            phrase.substring(0, 2) to phrase.substring(2)
        } else "" to phrase

    private fun applyRangesAndScores(mask: FormattingProtection) {
        // R13W2 (continuation): the "per cent" range shapes are claimed
        // HERE, before the plain between / value-range claims below take
        // the numbers and strand the "per cent" tail (the percent stage
        // runs after this one and would only see placeholders).
        claimMatches(mask, perCentBetweenPattern) { m ->
            val left = parseNumberText(m.groupValues[2]) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "${m.groupValues[1]}$left% and $right%"
        }
        claimMatches(mask, perCentRangePattern) { m ->
            val (article, phrase) = stripArticle(m.groupValues[1])
            val left = parseNumberText(phrase) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "$article$left% ${m.groupValues[2]} $right%"
        }
        // R13: percent-between before the plain between claim below.
        claimMatches(mask, percentBetweenPattern) { m ->
            val left = parseNumberText(m.groupValues[2]) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            "${m.groupValues[1]}$left% and $right%"
        }
        claimMatches(mask, betweenPattern) { m ->
            val left = parseNumberText(m.groupValues[2]) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            val symbol = when (m.groupValues[4].lowercase(Locale.ROOT)) { "dollars" -> "$"; "euros" -> "\u20AC"; "pounds" -> "\u00A3"; else -> "" }
            "${m.groupValues[1]}$symbol$left and $symbol$right"
        }
        claimMatches(mask, valueRangePattern) { m ->
            val (article, phrase) = stripArticle(m.groupValues[1])
            val left = parseNumberText(phrase) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[3]) ?: return@claimMatches null
            if (m.groupValues[4].isBlank()) "$article$left ${m.groupValues[2]} $right" else "$article$left% ${m.groupValues[2]} $right%"
        }
        claimMatches(mask, scorePattern) { m ->
            val (article, phrase) = stripArticle(m.groupValues[2])
            val left = parseNumberText(phrase) ?: return@claimMatches null
            val right = parseNumberText(m.groupValues[4]) ?: return@claimMatches null
            "${m.groupValues[1]}$article$left ${m.groupValues[3]} $right"
        }
    }

    private fun applyVersionsAndYears(mask: FormattingProtection) {
        claimMatches(mask, versionPattern) { m ->
            val value = parseNumberText(m.groupValues[2]) ?: return@claimMatches null
            m.groupValues[1] + value
        }
        claimMatches(mask, explicitYearPattern) { m ->
            val year = parseYear(m.groupValues[2]) ?: return@claimMatches null
            m.groupValues[1] + year
        }
        // R13: "class of twenty twenty six" is a year, not a head count.
        claimMatches(mask, classYearPattern) { m ->
            val year = parseYear(m.groupValues[2]) ?: return@claimMatches null
            m.groupValues[1] + " " + year
        }
        claimMatches(mask, broadYearPattern) { m ->
            val words = wordRegex.findAll(m.groupValues[2].lowercase(Locale.ROOT)).map { it.value }.toList()
            val splitCentury = words.size >= 2 && words[0] in setOf("nineteen", "twenty") &&
                (parseWhole(words.drop(1).joinToString(" ")) ?: -1L) >= 10L
            // R13: "in twenty oh five" — the oh-form of a split-century year.
            val ohYear = words.size == 3 && words[0] in setOf("nineteen", "twenty") &&
                words[1] == "oh" && digitWords.containsKey(words[2])
            val boundaryYear = words.take(2) == listOf("two", "thousand") &&
                sentenceBoundaryPattern.containsMatchIn(mask.text.substring(m.range.last + 1))
            if (!splitCentury && !boundaryYear && !ohYear) return@claimMatches null
            val year = parseYear(m.groupValues[2]) ?: return@claimMatches null
            "${m.groupValues[1]} $year"
        }
    }

    private fun applyOrdinals(mask: FormattingProtection) {
        claimMatches(mask, ordinalMatchPattern) { m ->
            val tail = mask.text.substring(m.range.last + 1)
            val prior = mask.text.substring(0, m.range.first)
            if (listPrefixPattern.containsMatchIn(prior)) return@claimMatches null
            val priorWord = priorWordPattern.find(prior)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            val followingWord = followingWordPattern.find(tail)?.groupValues?.get(1)
            val determinedNoun = priorWord in ordinalDeterminers && followingWord != null && followingWord.first().isLowerCase() &&
                followingWord.lowercase(Locale.ROOT) !in ordinalFollowingBlock
            val structural = determinedNoun || ordinalFollowingPattern.containsMatchIn(tail) ||
                ofFollowingPattern.containsMatchIn(tail) ||
                (byPriorPattern.containsMatchIn(prior) && sentenceBoundaryPattern.containsMatchIn(tail))
            if (!structural) return@claimMatches null
            val value = ordinalValues[m.groupValues[1].lowercase(Locale.ROOT).replace(whitespacePattern, " ")] ?: return@claimMatches null
            "$value${ordinalSuffix(value)}"
        }
    }

    private fun applyGeneralNumbers(mask: FormattingProtection, restricted: Boolean) {
        // R13W2 (continuation): idiom numerals first — the general claim
        // below would take their first word alone ("fifty" -> 50).
        claimMatches(mask, threeSixtyPattern) { "360" }
        claimMatches(mask, oneEightyPattern) { "180" }
        claimMatches(mask, fiftyFiftyPattern) { "50/50" }
        claimMatches(mask, dimensionPattern) { match ->
            val left = parseNumberText(match.groupValues[1]) ?: return@claimMatches null
            val right = parseNumberText(match.groupValues[2]) ?: return@claimMatches null
            if (!left.all { it.isDigit() || it == ',' } || !right.all { it.isDigit() || it == ',' }) return@claimMatches null
            if (left == "1" && right == "1") return@claimMatches null
            "$left by $right"
        }
        claimMatches(mask, generalNumberPattern) { match ->
            var phrase = match.groupValues[1]
            var prefix = ""
            if (phrase.startsWith("and ", true)) {
                prefix = phrase.substring(0, 4)
                phrase = phrase.substring(4)
            }
            var rendered = parseNumberText(phrase)
            if (rendered == null && !complexNumberPattern.containsMatchIn(phrase)) {
                val split = splitAndPattern.matchEntire(phrase)
                if (split != null) {
                    val left = parseNumberText(split.groupValues[1])
                    val right = parseNumberText(split.groupValues[2])
                    if (left != null && right != null) rendered = "$left and $right"
                }
            }
            // R13W2 (continuation): an article-led cardinal ("a six foot
            // fence" was left as words — "a six" is not a cardinal, the
            // same gap the currency claim already retries around). "a
            // hundred / a thousand" parse whole above and never reach here.
            if (rendered == null) {
                val (article, rest) = stripArticle(phrase)
                if (article.isNotEmpty()) rendered = parseNumberText(rest)?.let { article + it }
            }
            // RESTRICTED: a span the context cannot anchor stays the
            // speaker's words — the fidelity rule the desktop
            // formatter was convicted for breaking.
            if (rendered != null && restricted && !restrictedSpanAdmissible(mask, match, phrase)) rendered = null
            rendered?.let { prefix + it }
        }
    }

    /**
     * RESTRICTED admissibility for the context-free general claim. A
     * span converts only when it anchors itself: a multi-word
     * quantity ("twenty four", "one hundred and five"), or a lone
     * number word immediately followed by a measurement unit
     * ("two hours late"). A lone "one" never converts — it is as
     * often a pronoun or an idiom as a count. A capitalised
     * multi-word span followed by a capitalised word reads as a
     * name ("Twenty One Pilots") and stays words.
     */
    private fun restrictedSpanAdmissible(mask: FormattingProtection, match: MatchResult, phrase: String): Boolean {
        val words = wordRegex.findAll(phrase.lowercase(Locale.ROOT)).map { it.value }.toList()
        val quantityWords = words.filter { it != "and" }
        val following = followingWordPattern.find(mask.text.substring(match.range.last + 1))?.groupValues?.get(1)
        if (quantityWords.size >= 2) {
            val firstWord = wordRegex.find(phrase)?.value
            val nameLike = firstWord?.firstOrNull()?.isUpperCase() == true &&
                following?.firstOrNull()?.isUpperCase() == true
            return !nameLike
        }
        if (words.singleOrNull() == "one") return false
        return following?.lowercase(Locale.ROOT) in measurementUnits
    }

    private fun parseRendered(words: List<Word>, start: Int): Rendered? {
        var i = start
        val negative = words.getOrNull(i)?.value in setOf("negative", "minus")
        if (negative) i++
        val parsed = parseCardinal(words.map { it.value }, i) ?: return null
        var rendered = formatInteger(parsed.value)
        var next = parsed.next
        // R13: chained point groups ("two point three point two two" ->
        // 2.3.22) — version numbers and section numbers are spoken this way.
        while (words.getOrNull(next)?.value == "point") {
            val digits = StringBuilder()
            var cursor = next + 1
            while (digitWords.containsKey(words.getOrNull(cursor)?.value)) {
                digits.append(digitWords.getValue(words[cursor].value)); cursor++
            }
            if (digits.isEmpty()) return null
            rendered += "." + digits
            next = cursor
        }
        if (words.getOrNull(next)?.value in setOf("million", "billion")) {
            rendered += " " + words[next].value
            next++
        }
        if (negative) rendered = "-$rendered"
        if (words.getOrNull(next)?.value == "percent") { rendered += "%"; next++ }
        return Rendered(rendered, next)
    }

    private fun parseCardinal(words: List<String>, start: Int): Parsed? {
        var i = start
        var total = 0L
        var lastScale = Long.MAX_VALUE
        var any = false
        while (i < words.size) {
            val group = parseUnderThousand(words, i) ?: break
            var value = group.value
            i = group.next
            val scale = scales[words.getOrNull(i)]
            if (scale != null) {
                if (scale >= lastScale || value == 0L) return null
                total = Math.addExact(total, Math.multiplyExact(value, scale))
                lastScale = scale
                i++
                any = true
                if (words.getOrNull(i) == "and" && isCardinalStart(words.getOrNull(i + 1))) i++
                continue
            }
            total = Math.addExact(total, value)
            any = true
            break
        }
        return if (any) Parsed(total, i) else null
    }

    private fun parseUnderThousand(words: List<String>, start: Int): Parsed? {
        var i = start
        val first = words.getOrNull(i) ?: return null
        if ((first == "a" || small[first] in 1L..9L) && words.getOrNull(i + 1) == "hundred") {
            var value = (if (first == "a") 1L else small.getValue(first)) * 100L
            i += 2
            if (words.getOrNull(i) == "and") {
                if (!isUnderHundredStart(words.getOrNull(i + 1))) return null
                i++
            }
            val remainder = parseUnderHundred(words, i)
            if (remainder != null) { value += remainder.value; i = remainder.next }
            return Parsed(value, i)
        }
        if (first == "a" && scales.containsKey(words.getOrNull(i + 1))) return Parsed(1, i + 1)
        return parseUnderHundred(words, i)
    }

    private fun parseUnderHundred(words: List<String>, start: Int): Parsed? {
        val word = words.getOrNull(start) ?: return null
        small[word]?.let { return Parsed(it, start + 1) }
        val ten = tens[word] ?: return null
        val unit = small[words.getOrNull(start + 1)]
        return if (unit != null && unit in 1..9) Parsed(ten + unit, start + 2) else Parsed(ten, start + 1)
    }

    private fun parseWhole(value: String): Long? {
        val words = wordRegex.findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
        val parsed = parseCardinal(words, 0) ?: return null
        return parsed.value.takeIf { parsed.next == words.size }
    }

    private fun parseNumberText(value: String): String? {
        val words = wordRegex.findAll(value.lowercase(Locale.ROOT)).map { Word(it.value, 0, 0) }.toList()
        if (words.firstOrNull()?.value == "point") {
            val digits = words.drop(1).map { digitWords[it.value] ?: return null }
            if (digits.isEmpty()) return null
            return "0." + digits.joinToString("")
        }
        val parsed = parseRendered(words, 0) ?: return null
        return parsed.value.takeIf { parsed.next == words.size }
    }

    private fun parseYear(value: String): Int? {
        val words = wordRegex.findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
        // R13: "twenty oh five" / "nineteen oh five" — a spoken oh-year.
        if (words.size == 3 && words[0] in setOf("nineteen", "twenty") && words[1] == "oh") {
            val digit = digitWords[words[2]] ?: return null
            return (if (words[0] == "nineteen") 1900 else 2000) + digit.toInt()
        }
        if (words.size >= 2 && words[0] in setOf("nineteen", "twenty")) {
            val century = if (words[0] == "nineteen") 1900 else 2000
            val suffix = parseCardinal(words, 1)
            if (suffix != null && suffix.next == words.size && suffix.value in 0..99) return century + suffix.value.toInt()
        }
        val full = parseCardinal(words, 0)
        return full?.value?.toInt()?.takeIf { full.next == words.size && it in 1000..2999 }
    }

    private fun validDate(month: Int, day: Int, year: Int?): Boolean = try {
        LocalDate.of(year ?: if (month == 2 && day == 29) 2024 else 2025, month, day); true
    } catch (_: DateTimeException) { false }

    private fun malformedContinuation(words: List<Word>, next: Int): Boolean {
        val following = words.getOrNull(next)?.value ?: return false
        if (following in setOf("hundred", "thousand", "million", "billion", "point")) return true
        return following == "and" && isCardinalStart(words.getOrNull(next + 1)?.value)
    }

    private fun indefiniteOne(words: List<Word>, start: Int, rendered: String, previous: String, following: String): Boolean {
        if (rendered != "1" || words[start].value != "one") return false
        if (previous in setOf("no", "the", "on", "formula") || following in setOf("there", "of", "another", "and", "direction", "hand")) return true
        return false
    }

    private fun contiguous(text: String, words: List<Word>, start: Int, end: Int): Boolean {
        if (end < start) return false
        return (start until end).all { index -> text.substring(words[index].end, words[index + 1].start).all { it == ' ' || it == '-' } }
    }

    private fun isCardinalStart(value: String?): Boolean = value != null && (value in small || value in tens || value == "a")
    private fun isUnderHundredStart(value: String?): Boolean = value != null && (value in small || value in tens)
    private fun formatInteger(value: Long): String {
        val raw = value.toString()
        val sign = if (raw.startsWith('-')) "-" else ""
        val digits = if (sign.isEmpty()) raw else raw.substring(1)
        if (digits.length <= 3) return raw
        val first = digits.length % 3
        val out = StringBuilder(sign)
        var index = if (first == 0) 3 else first
        out.append(digits, 0, index)
        while (index < digits.length) {
            out.append(',').append(digits, index, index + 3)
            index += 3
        }
        return out.toString()
    }
    private fun singular(value: String): String = when (value.lowercase(Locale.ROOT)) { "hours" -> "hour"; "cups" -> "cup"; "miles" -> "mile"; "inches" -> "inch"; "feet" -> "foot"; "teaspoons" -> "teaspoon"; else -> value }
    /** R13: the plural form a mixed number takes ("one hour and a half" -> "1.5 hours"). */
    private fun pluralUnit(value: String): String = when (value.lowercase(Locale.ROOT)) {
        "hour" -> "hours"; "cup" -> "cups"; "mile" -> "miles"; "inch" -> "inches"; "foot" -> "feet"
        "teaspoon" -> "teaspoons"; "tablespoon" -> "tablespoons"; "minute" -> "minutes"
        "day" -> "days"; "week" -> "weeks"; "yard" -> "yards"; "liter" -> "liters"
        "metre" -> "metres"; "meter" -> "meters"
        else -> value
    }
    private fun ordinalSuffix(value: Int): String = if (value % 100 in 11..13) "th" else when (value % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }

    private inline fun claimMatches(mask: FormattingProtection, regex: Regex, crossinline transform: (MatchResult) -> String?) {
        mask.text = regex.replace(mask.text) { match -> transform(match)?.let(mask::claim) ?: match.value }
    }
}
