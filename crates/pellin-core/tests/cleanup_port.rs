//! Ported tests for `pellin_core::cleanup`.
//!
//! Transcribed from the Python suite of the 2.3.28 tree:
//! `tests/test_cleanup.py`, `tests/test_cleanup_preservation.py`,
//! `tests/test_r13_bugs_cleanup{,2,3}.py` and the clean() column of
//! `tests/spoken_edits_cases.py`. Test names map to the Python names;
//! parametrized Python cases appear as table rows.

use pellin_core::cleanup::{apply_self_correction, apply_spoken_edits, clean, CleanupSettings};

fn st(cleanup_fillers: bool, cleanup_punctuate: bool, press_enter_phrase: bool) -> CleanupSettings {
    CleanupSettings {
        cleanup_fillers,
        cleanup_punctuate,
        press_enter_phrase,
    }
}

/// Python `Settings()` — all defaults.
fn d(text: &str) -> String {
    clean(text, &CleanupSettings::default())
}

/// Python `Settings(cleanup_punctuate=False)`.
fn np(text: &str) -> String {
    clean(text, &st(true, false, false))
}

fn run_table(cases: &[(&str, &str)], f: impl Fn(&str) -> String) {
    for (given, expected) in cases {
        assert_eq!(&f(given), expected, "case {given:?}");
    }
}

// ---- tests/test_cleanup.py: CLEAN_CASES -------------------------------------

#[test]
fn test_clean_table() {
    // (input, fillers, punctuate, press_enter, expected)
    let cases: &[(&str, bool, bool, bool, &str)] = &[
        ("  hello world  ", true, true, false, "Hello world."),
        ("   ", true, true, false, ""),
        ("um hello uh world", true, true, false, "Hello world."),
        ("UM hello Umm HMM world", true, true, false, "Hello world."),
        ("Um, hello", true, true, false, "Hello."),
        ("human um summer", true, true, false, "Human summer."),
        ("the other", true, true, false, "The other."),
        ("um hello", false, false, false, "um hello"),
        ("the the cat", true, true, false, "The cat."),
        ("yes yes yes", true, true, false, "Yes."),
        ("The the cat", true, false, false, "The cat"),
        ("hello .", true, false, false, "hello."),
        ("hello , world", true, false, false, "hello, world"),
        ("wow !", true, false, false, "wow!"),
        ("hello world", true, false, false, "hello world"),
        ("hello world!", true, true, false, "Hello world!"),
        ("are you there?", true, true, false, "Are you there?"),
        ("hello. goodbye", true, true, false, "Hello. Goodbye."),
        ("send this press enter", true, true, true, "Send this.\n"),
        ("send this PRESS ENTER", true, true, true, "Send this.\n"),
        ("send this press enter", true, false, true, "send this\n"),
        (
            "send this press enter",
            true,
            true,
            false,
            "Send this press enter.",
        ),
        ("press enter", true, false, true, "\n"),
        ("um uh er ah", true, true, false, ""),
        ("note : hi", true, false, false, "note: hi"),
        ("wait ; go", true, false, false, "wait; go"),
    ];
    for (given, fillers, punctuate, press, expected) in cases {
        let out = clean(given, &st(*fillers, *punctuate, *press));
        assert_eq!(&out, expected, "case {given:?}");
    }
}

#[test]
fn test_clean_self_correction_table() {
    run_table(
        &[
            (
                "I need milk, eggs, and wait, scratch that. I need oat milk, free-range eggs, and sourdough bread.",
                "I need oat milk, free-range eggs, and sourdough bread.",
            ),
            ("Bring the red folder, no, the blue folder.", "Bring the blue folder."),
            ("Meet Sarah, I mean, Sara at noon.", "Meet Sara at noon."),
            (
                "I need milk, scratch that, eggs, scratch that, cheese.",
                "I need milk, scratch that, eggs, scratch that, cheese.",
            ),
            ("Please scratch that itch on my back.", "Please scratch that itch on my back."),
            (
                "We discussed the plan scratch that idea yesterday.",
                "We discussed the plan scratch that idea yesterday.",
            ),
            (
                "I had second thoughts scratch that thought entirely.",
                "I had second thoughts scratch that thought entirely.",
            ),
            (
                "Remove the fee scratch that from the invoice notes.",
                "Remove the fee scratch that from the invoice notes.",
            ),
        ],
        np,
    );
}

#[test]
fn test_clean_p4_passage_from_wispr_ab() {
    let raw = "So basically, I need uh milk, eggs, and wait, scratch that. I need oat milk, free-range eggs, and sourdough bread. And can you remind me to like call the dentist tomorrow morning?";
    let result = d(raw);
    assert!(!result.contains("scratch that"), "result: {result}");
    assert!(
        result.contains("I need oat milk, free-range eggs, and sourdough bread."),
        "result: {result}"
    );
    assert!(!result.contains("milk, eggs, and"), "result: {result}");
}

#[test]
fn test_self_correction_restated_verb_not_duplicated() {
    assert_eq!(
        apply_self_correction("buy milk, no, buy bread"),
        "buy bread"
    );
    assert_eq!(
        apply_self_correction("meet john, i mean, meet james"),
        "meet james"
    );
    assert_eq!(np("i said yes, no, i said no"), "i said no");
    assert_eq!(np("buy milk, no, buy bread"), "buy bread");
}

#[test]
fn test_clean_spoken_edits_shared_table() {
    // The clean_expected column of tests/spoken_edits_cases.py.
    run_table(
        &[
            (
                "First sentence. Second sentence. Delete last sentence",
                "First sentence. Second sentence. Delete last sentence",
            ),
            (
                "Hello world. Delete last sentence",
                "Hello world. Delete last sentence",
            ),
            (
                "Drop this. Delete last sentence. Keep this",
                "Drop this. Delete last sentence. Keep this",
            ),
            (
                "Hello brave world. Delete last word",
                "Hello brave world. Delete last word",
            ),
            ("Delete last word", ""),
            ("Delete last sentence", ""),
            ("Delete last word. Delete last word", ""),
            (
                "Alpha line\nBeta line\nDelete last line",
                "Alpha line Beta line Delete last line",
            ),
            ("Delete last line", "Delete last line"),
            (
                "First part. Second part. Delete last sentence. Delete last word",
                "First part. Second part. Delete last sentence. Delete last word",
            ),
            (
                "First sentence. Delete last word of the document",
                "First sentence. Delete last word of the document",
            ),
            (
                "Delete last word from the list",
                "Delete last word from the list",
            ),
            (
                "Write delete last word at the top",
                "Write delete last word at the top",
            ),
            (
                "The draft is ready. Delete last sentence",
                "The draft is ready. Delete last sentence",
            ),
            (
                "First point stands. Delete last word processors are covered next",
                "First point stands. Delete last word processors are covered next",
            ),
        ],
        np,
    );
}

#[test]
fn test_f3_09_self_correction_pp_both_sides() {
    run_table(
        &[
            (
                "bring the red folder to the office, no, the blue folder to the library",
                "Bring the blue folder to the library.",
            ),
            (
                "put the milk in the fridge, no, the cheese in the pantry",
                "Put the cheese in the pantry.",
            ),
            (
                "bring the red folder, no, the blue folder",
                "Bring the blue folder.",
            ),
            (
                "send the letter to the office, no, to the warehouse",
                "Send the letter to the warehouse.",
            ),
            (
                "put the keys on the table, no, on the counter",
                "Put the keys on the counter.",
            ),
        ],
        d,
    );
}

#[test]
fn test_f3_10_punctuate_abbreviations_and_decimals() {
    run_table(
        &[
            (
                "use fresh fruit, e.g. apples and pears",
                "Use fresh fruit, e.g. apples and pears.",
            ),
            (
                "bring the tools, i.e. the hammer and nails",
                "Bring the tools, i.e. the hammer and nails.",
            ),
            (
                "apples, oranges, etc. are in the box",
                "Apples, oranges, etc. are in the box.",
            ),
            ("the u.s. market rose today", "The u.s. market rose today."),
            ("version 3.5 is out", "Version 3.5 is out."),
            (
                "the price is 3.50 dollars today",
                "The price is 3.50 dollars today.",
            ),
            ("meet dr. smith at noon", "Meet dr. Smith at noon."),
            ("hello. goodbye", "Hello. Goodbye."),
        ],
        d,
    );
}

#[test]
fn test_f3_11_duplicate_number_words_kept() {
    run_table(
        &[
            (
                "my phone number is five five five one two three four",
                "My phone number is five five five one two three four.",
            ),
            (
                "the zip code is one one two zero five",
                "The zip code is one one two zero five.",
            ),
            (
                "zero zero seven is the code",
                "Zero zero seven is the code.",
            ),
            (
                "the lease starts february first twenty twenty six",
                "The lease starts february first twenty twenty six.",
            ),
            (
                "in twenty twenty we stayed home",
                "In twenty twenty we stayed home.",
            ),
            ("the vote was fifty fifty", "The vote was fifty fifty."),
            ("we split it fifty fifty", "We split it fifty fifty."),
            ("the the cat", "The cat."),
            ("yes yes yes", "Yes."),
        ],
        d,
    );
}

// ---- tests/test_cleanup_preservation.py --------------------------------------

const SCRATCH_PROSE_MUST_SURVIVE: &[&str] = &[
    "Send the file to John scratch that email",
    "Remind me to call the dentist tomorrow scratch that message",
    "I really need to scratch that itch on my back",
    "Please scratch that itch on my back.",
    "We discussed the plan scratch that idea yesterday.",
    "I had second thoughts scratch that thought entirely.",
    "Remove the fee scratch that from the invoice notes.",
    "You can scratch that call from the calendar",
    "I need milk, scratch that, eggs, scratch that, cheese.",
    "hello world scratch that",
    "buy milk scratch that.",
];

#[test]
fn test_scratch_that_prose_survives() {
    for raw in SCRATCH_PROSE_MUST_SURVIVE {
        assert_eq!(&apply_self_correction(raw), raw, "apply case {raw:?}");
        assert_eq!(&np(raw), raw, "clean case {raw:?}");
    }
}

#[test]
fn test_scratch_that_genuine_correction_fires() {
    let cases: &[(&str, &str)] = &[
        ("buy milk scratch that buy bread", "buy bread"),
        ("call John scratch that call Mary", "call Mary"),
        ("send the report scratch that send the summary", "send the summary"),
        (
            "I need milk, eggs, and wait, scratch that. I need oat milk, free-range eggs, and sourdough bread.",
            "I need oat milk, free-range eggs, and sourdough bread.",
        ),
        (
            "So basically, I need uh milk, eggs, and wait, scratch that. I need oat milk, free-range eggs, and sourdough bread.",
            "I need oat milk, free-range eggs, and sourdough bread.",
        ),
        ("I need milk scratch that I want bread", "I want bread"),
        (
            "The meeting is Tuesday scratch that the meeting is Wednesday",
            "the meeting is Wednesday",
        ),
    ];
    for (given, expected) in cases {
        assert_eq!(&apply_self_correction(given), expected, "case {given:?}");
    }
    assert_eq!(np("buy milk scratch that buy bread"), "buy bread");
}

const SPOKEN_PROSE_MUST_SURVIVE: &[&str] = &[
    "The draft is ready. Delete last sentence",
    "First point stands. Delete last word processors are covered next",
    "First sentence. Second sentence. Delete last sentence",
    "Hello world. Delete last sentence",
    "Drop this. Delete last sentence. Keep this",
    "Hello brave world. Delete last word",
    "First part. Second part. Delete last sentence. Delete last word",
    "First sentence. Delete last word of the document",
    "Delete last word from the list",
    "Write delete last word at the top",
    "Please delete last word",
];

#[test]
fn test_spoken_edit_prose_survives() {
    for raw in SPOKEN_PROSE_MUST_SURVIVE {
        assert_eq!(
            &apply_spoken_edits(raw, false),
            raw,
            "apply(false) case {raw:?}"
        );
        assert_eq!(
            &apply_spoken_edits(raw, true),
            raw,
            "apply(true) case {raw:?}"
        );
        assert_eq!(&np(raw), raw, "clean case {raw:?}");
    }
}

#[test]
fn test_spoken_edit_standalone_command_fires() {
    let cases: &[(&str, bool, &str)] = &[
        ("Delete last word", false, ""),
        ("Delete last sentence", false, ""),
        ("delete last word", false, ""),
        ("Delete last word.", false, ""),
        ("Delete last word. Delete last word", false, ""),
        ("Delete last sentence. Delete last word", false, ""),
        ("Delete last line", true, ""),
        ("Delete last line", false, "Delete last line"),
    ];
    for (given, multiline, expected) in cases {
        assert_eq!(
            &apply_spoken_edits(given, *multiline),
            expected,
            "case {given:?} multiline={multiline}"
        );
    }
    assert_eq!(np("Delete last word"), "");
}

// ---- tests/test_r13_bugs_cleanup.py ------------------------------------------

#[test]
fn test_leading_number_does_not_capitalise_first_word() {
    assert_eq!(d("3 dogs came home"), "3 dogs came home.");
}

#[test]
fn test_leading_decimal_does_not_capitalise_first_word() {
    assert_eq!(d("3.5 dogs came home"), "3.5 dogs came home.");
}

#[test]
fn test_sentence_start_still_capitalised() {
    assert_eq!(d("dogs came home"), "Dogs came home.");
    assert_eq!(d("(dogs came home"), "(Dogs came home.");
}

#[test]
fn test_quoted_end_mark_gets_no_extra_period() {
    assert_eq!(d("she said \"hello.\""), "She said \"hello.\"");
    assert_eq!(d("she asked \"why?\""), "She asked \"why?\"");
}

#[test]
fn test_bare_quote_still_gets_end_mark() {
    assert_eq!(d("she said \"hello\""), "She said \"hello\".");
}

// ---- tests/test_r13_bugs_cleanup2.py (apply_self_correction parts) -----------

#[test]
fn test_stacked_no_i_mean_is_one_correction() {
    assert_eq!(
        apply_self_correction("meet at five, no, i mean, six"),
        "meet at six"
    );
}

#[test]
fn test_stacked_markers_noun_phrase() {
    assert_eq!(
        apply_self_correction("buy milk, no, i mean, bread"),
        "buy bread"
    );
}

#[test]
fn test_two_separate_corrections_still_untouched() {
    let text = "buy milk, no, bread, no, butter";
    assert_eq!(apply_self_correction(text), text);
}

#[test]
fn test_single_markers_unchanged() {
    assert_eq!(
        apply_self_correction("meet at five, no, six"),
        "meet at six"
    );
    assert_eq!(
        apply_self_correction("meet at five, i mean, six"),
        "meet at six"
    );
    assert_eq!(
        apply_self_correction("meet at five, no wait, six"),
        "meet at six"
    );
}

// ---- tests/test_r13_bugs_cleanup3.py ------------------------------------------

#[test]
fn test_trailing_comma_becomes_period() {
    assert_eq!(d("hello world,"), "Hello world.");
}

#[test]
fn test_trailing_semicolon_and_colon() {
    assert_eq!(d("hello world;"), "Hello world.");
    assert_eq!(d("hello world:"), "Hello world.");
}

#[test]
fn test_trailing_comma_inside_closing_quote() {
    assert_eq!(
        d("she said \u{201c}hello,\u{201d}"),
        "She said \u{201c}hello.\u{201d}"
    );
}

#[test]
fn test_end_marks_unchanged() {
    assert_eq!(d("hello world"), "Hello world.");
    assert_eq!(d("hello world!"), "Hello world!");
    assert_eq!(
        d("she said \u{201c}hello.\u{201d}"),
        "She said \u{201c}hello.\u{201d}"
    );
}
