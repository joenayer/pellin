//! Ported tests for `pellin_core::formatting`.
//!
//! The two fixture suites are the Python contract verbatim:
//! `design/2.3/formatting/parity-cases.json` (543 cases) and
//! `golden-cases.json` (416 cases) from the 2.3.28 tree, driven the
//! same way `tests/test_formatting.py` drives them (case-level keys
//! move into settings; tripwire cases check `meaning_word_tripwire`).
//! The handwritten tests transcribe the rest of
//! `tests/test_formatting.py`, `tests/test_r13_bugs_formatting.py`
//! and the `fmt()` cases of `tests/test_r13_bugs_cleanup2.py`.

use pellin_core::formatting::{
    format_transcript, meaning_word_tripwire, Field, FormatSettings, VocabItem, VocabularyInput,
};
use serde_json::Value;

fn truthy(value: Option<&Value>) -> bool {
    match value {
        None => false,
        Some(Value::Null) => false,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64().map(|f| f != 0.0).unwrap_or(false),
        Some(Value::String(s)) => !s.is_empty(),
        Some(_) => true,
    }
}

fn field_from_json(value: Option<&Value>) -> Option<Field> {
    let value = value?;
    if value.is_null() {
        return None;
    }
    let kind = value
        .get("kind")
        .and_then(|k| k.as_str())
        .unwrap_or("unknown")
        .to_string();
    Some(Field {
        kind,
        safe_multiline: truthy(value.get("safe_multiline")),
        target_unchanged: value.get("target_unchanged") != Some(&Value::Bool(false)),
    })
}

fn vocabulary_from_json(value: Option<&Value>) -> Option<VocabularyInput> {
    let value = value?;
    match value {
        Value::Array(items) => {
            let mut terms = Vec::new();
            for item in items {
                match item {
                    Value::String(s) => terms.push(VocabItem::Term(s.clone())),
                    Value::Object(map) => {
                        let get = |key: &str| {
                            map.get(key).and_then(|v| v.as_str()).map(|s| s.to_string())
                        };
                        terms.push(VocabItem::Entry {
                            spoken: get("spoken"),
                            written: get("written"),
                            from: get("from"),
                            to: get("to"),
                        });
                    }
                    other => terms.push(VocabItem::Term(other.to_string())),
                }
            }
            Some(VocabularyInput::Terms(terms))
        }
        Value::Object(map) => Some(VocabularyInput::Mapping(
            map.iter()
                .map(|(k, v)| {
                    (
                        k.clone(),
                        v.as_str()
                            .map(|s| s.to_string())
                            .unwrap_or_else(|| v.to_string()),
                    )
                })
                .collect(),
        )),
        _ => None,
    }
}

fn settings_from_json(case: &Value) -> FormatSettings {
    let settings = case.get("settings");
    let get = |key: &str| settings.and_then(|s| s.get(key));
    let mut out = FormatSettings {
        formatting: truthy(get("formatting")),
        commands: truthy(get("commands")),
        legacy_cleanup: truthy(get("legacy_cleanup")),
        polish: truthy(get("polish")),
        grammar: truthy(get("grammar")),
        spelling: truthy(get("spelling")),
        flow: truthy(get("flow")),
        model_available: truthy(get("model_available")),
        whole_message: truthy(get("whole_message")),
        vocabulary: vocabulary_from_json(get("vocabulary")),
        ..FormatSettings::default()
    };
    // The golden harness moves these case-level keys into settings.
    if let Some(candidate) = case.get("polish_candidate") {
        out.polish_candidate = candidate.as_str().map(|s| s.to_string());
    }
    if let Some(elapsed) = case.get("polish_elapsed_ms") {
        out.polish_elapsed_ms = elapsed.as_f64();
    }
    if let Some(names) = case.get("protected_names") {
        if let Some(list) = names.as_array() {
            out.protected_names = list
                .iter()
                .filter_map(|n| n.as_str().map(|s| s.to_string()))
                .collect();
        }
    }
    if let Some(before) = case.get("text_before") {
        out.text_before = before.as_str().map(|s| s.to_string());
    }
    if let Some(after) = case.get("text_after") {
        out.text_after = after.as_str().map(|s| s.to_string());
    }
    if let Some(extra) = case.get("vocabulary_replacements") {
        if let Some(map) = extra.as_object() {
            out.vocabulary_replacements = Some(
                map.iter()
                    .map(|(k, v)| {
                        (
                            k.clone(),
                            v.as_str()
                                .map(|s| s.to_string())
                                .unwrap_or_else(|| v.to_string()),
                        )
                    })
                    .collect(),
            );
        }
    }
    out
}

fn run_fixture_file(path: &str, expected_count: usize) {
    let data: Value =
        serde_json::from_str(&std::fs::read_to_string(path).expect("fixture readable"))
            .expect("fixture parses");
    let cases = data["cases"].as_array().expect("cases array");
    assert_eq!(cases.len(), expected_count, "fixture case count in {path}");
    let mut failures: Vec<String> = Vec::new();
    for case in cases {
        let id = case["id"].as_str().unwrap_or("?");
        let raw = case["raw"].as_str().unwrap_or("");
        let context = case["context"].as_str().unwrap_or("unknown");
        let result = format_transcript(
            raw,
            context,
            field_from_json(case.get("field")),
            Some(settings_from_json(case)),
            None,
        );
        let expected_text = case["expected"]["text"].as_str().unwrap_or("<missing>");
        let expected_disposition = case["expected"]["disposition"]
            .as_str()
            .unwrap_or("<missing>");
        if result.text != expected_text || result.disposition != expected_disposition {
            failures.push(format!(
                "{id}: raw={raw:?}\n  got      text={:?} disposition={}\n  expected text={expected_text:?} disposition={expected_disposition}",
                result.text, result.disposition
            ));
        }
        if let Some(before) = case.get("tripwire_before") {
            let after = case["tripwire_after"].as_str().unwrap_or("");
            let preserved = case["tripwire_preserved"].as_bool().unwrap_or(false);
            let actual = meaning_word_tripwire(before.as_str().unwrap_or(""), after);
            if actual != preserved {
                failures.push(format!("{id}: tripwire got {actual}, expected {preserved}"));
            }
        }
    }
    assert!(
        failures.is_empty(),
        "{} fixture failures out of {} in {path}:\n{}",
        failures.len(),
        cases.len(),
        failures
            .iter()
            .take(25)
            .cloned()
            .collect::<Vec<_>>()
            .join("\n")
    );
}

#[test]
fn test_review_parity_contract() {
    run_fixture_file("tests/fixtures/parity-cases.json", 543);
}

#[test]
fn test_shared_formatting_contract() {
    run_fixture_file("tests/fixtures/golden-cases.json", 416);
}

// ---- Handwritten suites ------------------------------------------------------

fn prose() -> Option<Field> {
    Some(Field {
        kind: "prose".to_string(),
        safe_multiline: true,
        target_unchanged: true,
    })
}

fn fmt(raw: &str) -> String {
    format_transcript(
        raw,
        "notes",
        prose(),
        Some(FormatSettings {
            formatting: true,
            commands: true,
            ..FormatSettings::default()
        }),
        None,
    )
    .text
}

fn fmt2(raw: &str) -> String {
    format_transcript(
        raw,
        "notes",
        prose(),
        Some(FormatSettings {
            formatting: true,
            commands: true,
            legacy_cleanup: true,
            ..FormatSettings::default()
        }),
        None,
    )
    .text
}

fn fmt_ctx(raw: &str, context: &str, settings: FormatSettings) -> String {
    format_transcript(raw, context, prose(), Some(settings), None).text
}

#[test]
fn test_review_parity_fixture_retains_all_inputs() {
    let data: Value = serde_json::from_str(
        &std::fs::read_to_string("tests/fixtures/parity-cases.json").expect("readable"),
    )
    .expect("parses");
    let cases = data["cases"].as_array().expect("array");
    assert_eq!(cases.len(), 543);
    let ids: std::collections::HashSet<&str> = cases
        .iter()
        .map(|c| c["id"].as_str().unwrap_or(""))
        .collect();
    assert_eq!(ids.len(), 543);
}

#[test]
fn test_single_line_kind_overrides_conflicting_multiline_fact() {
    let result = format_transcript(
        "First.\nSecond.",
        "notes",
        Some(Field {
            kind: "single_line".to_string(),
            safe_multiline: true,
            target_unchanged: true,
        }),
        None,
        None,
    );
    assert_eq!(result.text, "First.\nSecond.");
    assert_eq!(result.disposition, "review_only");
}

#[test]
fn test_chat_stop_preserves_contractions_quotes_and_lists() {
    let cases = [
        ("I'll be there.", "I'll be there"),
        ("I don't know.", "I don't know"),
        ("I don’t know.", "I don’t know"),
        ("Yes, thank you.", "Yes, thank you"),
        ("He said 'yes' today.", "He said 'yes' today."),
        ("- Thanks.", "- Thanks."),
    ];
    for (raw, expected) in cases {
        let out = format_transcript(
            raw,
            "chat",
            prose(),
            Some(FormatSettings {
                whole_message: true,
                ..FormatSettings::default()
            }),
            None,
        )
        .text;
        assert_eq!(out, expected, "case {raw:?}");
    }
}

#[test]
fn test_chat_keeps_initials_and_protected_vocabulary_punctuation() {
    let cases: [(&str, Vec<String>); 2] = [
        ("Thanks J.", vec![]),
        ("Use the Inc.", vec!["Inc.".to_string()]),
    ];
    for (raw, vocabulary) in cases {
        let out = format_transcript(
            raw,
            "chat",
            prose(),
            Some(FormatSettings {
                whole_message: true,
                vocabulary: Some(VocabularyInput::Terms(
                    vocabulary.into_iter().map(VocabItem::Term).collect(),
                )),
                ..FormatSettings::default()
            }),
            None,
        )
        .text;
        assert_eq!(out, raw, "case {raw:?}");
    }
}

#[test]
fn test_meaning_word_location_and_multiplicity() {
    let cases = [
        ("Never do this.", "Do this never.", false),
        ("No no changes.", "No changes.", false),
        (
            "I do not really like this.",
            "I really do not like this.",
            false,
        ),
        ("Don’t send this.", "Don't send this.", true),
        ("She have not sent it.", "She has not sent it.", true),
    ];
    for (before, after, preserved) in cases {
        assert_eq!(
            meaning_word_tripwire(before, after),
            preserved,
            "{before:?} -> {after:?}"
        );
    }
}

#[test]
fn test_malformed_number_is_not_partially_converted() {
    let out = fmt_ctx(
        "Pack one hundred and five hundred boxes.",
        "notes",
        FormatSettings {
            formatting: true,
            commands: false,
            ..FormatSettings::default()
        },
    );
    assert_eq!(out, "Pack one hundred and five hundred boxes.");
}

#[test]
fn test_vocabulary_replacement_is_single_pass_and_skips_quotes() {
    let out = format_transcript(
        "Use wren note, then say \"wren note\".",
        "notes",
        prose(),
        Some(FormatSettings {
            formatting: true,
            commands: false,
            ..FormatSettings::default()
        }),
        Some(VocabularyInput::Mapping(vec![
            ("wren note".to_string(), "Wrennote".to_string()),
            ("Wrennote".to_string(), "Changed".to_string()),
        ])),
    )
    .text;
    assert_eq!(out, "Use Wrennote, then say \"wren note\".");
}

#[test]
fn test_default_settings_run_formatting() {
    let out = format_transcript("pack twenty boxes", "notes", prose(), None, None).text;
    assert_eq!(out, "Pack 20 boxes");
}

#[test]
fn test_legacy_cleanup_is_opt_in_protected_and_meaning_safe() {
    let cases = [
        ("Um, do not send this.", "do not send this."),
        ("Keep \"um, exactly\" here.", "Keep \"um, exactly\" here."),
        ("No no changes.", "No no changes."),
        ("First line.\nUm, second line.", "First line.\nsecond line."),
    ];
    for (raw, expected) in cases {
        let out = fmt_ctx(
            raw,
            "notes",
            FormatSettings {
                formatting: false,
                commands: false,
                legacy_cleanup: true,
                ..FormatSettings::default()
            },
        );
        assert_eq!(out, expected, "case {raw:?}");
    }
}

#[test]
fn test_list_numbers_format_without_splitting_quoted_markers() {
    let out = fmt_ctx(
        "Plan: bullet point, say \"hi; next item, bye\"; next item, pack three boxes.",
        "notes",
        FormatSettings {
            formatting: true,
            commands: true,
            ..FormatSettings::default()
        },
    );
    assert_eq!(out, "Plan:\n• Say \"hi; next item, bye\"\n• Pack 3 boxes.");
}

#[test]
fn test_meaning_tripwire_tracks_numeric_anchors() {
    assert!(!meaning_word_tripwire(
        "Do not send 3 copies.",
        "Send 3 not copies."
    ));
}

#[test]
fn test_polish_requires_timing_and_model_but_uses_default_grammar_category() {
    let mut settings = FormatSettings {
        formatting: false,
        polish: true,
        model_available: true,
        polish_candidate: Some("She has the draft.".to_string()),
        ..FormatSettings::default()
    };
    assert_eq!(
        fmt_ctx("She have the draft.", "notes", settings.clone()),
        "She have the draft."
    );
    settings.polish_elapsed_ms = Some(1000.0);
    assert_eq!(
        fmt_ctx("She have the draft.", "notes", settings),
        "She has the draft."
    );
}

#[test]
fn test_default_model_and_whole_message_flags_are_conservative() {
    let polish = fmt_ctx(
        "She have the draft.",
        "notes",
        FormatSettings {
            formatting: false,
            polish: true,
            polish_candidate: Some("She has the draft.".to_string()),
            polish_elapsed_ms: Some(1000.0),
            ..FormatSettings::default()
        },
    );
    let chat = fmt_ctx(
        "Sounds good.",
        "chat",
        FormatSettings {
            formatting: true,
            ..FormatSettings::default()
        },
    );
    assert_eq!(polish, "She have the draft.");
    assert_eq!(chat, "Sounds good.");
}

#[test]
fn test_legacy_cleanup_preserves_meaningful_repetition() {
    for raw in [
        "very very good.",
        "that that works.",
        "had had enough.",
        "No no changes.",
    ] {
        let out = fmt_ctx(
            raw,
            "notes",
            FormatSettings {
                formatting: false,
                legacy_cleanup: true,
                ..FormatSettings::default()
            },
        );
        assert_eq!(out, raw, "case {raw:?}");
    }
}

#[test]
fn test_legacy_cleanup_collapses_reviewed_function_word_stutters() {
    let out = fmt_ctx(
        "I I think we we should go.",
        "notes",
        FormatSettings {
            formatting: false,
            legacy_cleanup: true,
            ..FormatSettings::default()
        },
    );
    assert_eq!(out, "I think we should go.");
}

#[test]
fn test_vocabulary_replacement_matches_heard_casing() {
    for (raw, expected) in [("FLOWER", "ROSE"), ("Flower", "Rose"), ("flower", "rose")] {
        let out = format_transcript(
            raw,
            "notes",
            prose(),
            Some(FormatSettings {
                formatting: false,
                ..FormatSettings::default()
            }),
            Some(VocabularyInput::Mapping(vec![(
                "flower".to_string(),
                "rose".to_string(),
            )])),
        )
        .text;
        assert_eq!(out, expected, "case {raw:?}");
    }
}

#[test]
fn test_vocabulary_keeps_intentionally_mixed_brand_casing() {
    let out = format_transcript(
        "PHONE",
        "notes",
        prose(),
        Some(FormatSettings {
            formatting: false,
            ..FormatSettings::default()
        }),
        Some(VocabularyInput::Mapping(vec![(
            "phone".to_string(),
            "iPhone".to_string(),
        )])),
    )
    .text;
    assert_eq!(out, "iPhone");
}

#[test]
fn test_unknown_context_declines_self_correction() {
    let out = fmt_ctx(
        "Meet at three, no, four.",
        "unknown",
        FormatSettings {
            formatting: true,
            commands: true,
            ..FormatSettings::default()
        },
    );
    assert_eq!(out, "Meet at 3, no, 4.");
}

#[test]
fn test_unsupported_clock_phrase_stays_whole() {
    for raw in [
        "Call at quarter past four in the afternoon.",
        "We leave at half past six in the evening.",
        "The shop closes at a quarter to nine pm.",
        "The courier came at seven oh five in the morning.",
        "Set the demo for twelve thirty in the afternoon.",
    ] {
        let out = fmt_ctx(
            raw,
            "notes",
            FormatSettings {
                formatting: true,
                commands: false,
                ..FormatSettings::default()
            },
        );
        assert_eq!(out, raw, "case {raw:?}");
    }
}

#[test]
fn test_plain_summaries_cover_spacing_polish_and_blocked_results() {
    let spacing = format_transcript(
        "hello   world",
        "unknown",
        prose(),
        Some(FormatSettings {
            formatting: true,
            commands: false,
            ..FormatSettings::default()
        }),
        None,
    );
    let polished = format_transcript(
        "She have the draft.",
        "notes",
        prose(),
        Some(FormatSettings {
            formatting: false,
            polish: true,
            model_available: true,
            polish_candidate: Some("She has the draft.".to_string()),
            polish_elapsed_ms: Some(1000.0),
            ..FormatSettings::default()
        }),
        None,
    );
    let blocked = format_transcript(
        "secret",
        "unknown",
        Some(Field {
            kind: "password".to_string(),
            safe_multiline: true,
            target_unchanged: true,
        }),
        Some(FormatSettings {
            formatting: true,
            ..FormatSettings::default()
        }),
        None,
    );
    assert_eq!(spacing.summary, "Spacing");
    assert_eq!(polished.summary, "Polished words");
    assert_eq!(blocked.summary, "");
}

#[test]
fn test_ordinals_use_structural_determiners_without_a_noun_list() {
    let cases = [
        ("Check the forty first pallet.", "Check the 41st pallet."),
        ("Review our second prototype.", "Review our 2nd prototype."),
        (
            "First I thought we should wait.",
            "First I thought we should wait.",
        ),
        ("First, check the pallet.", "First, check the pallet."),
        (
            "Meet at First National Bank.",
            "Meet at First National Bank.",
        ),
    ];
    for (raw, expected) in cases {
        let out = fmt_ctx(
            raw,
            "notes",
            FormatSettings {
                formatting: true,
                commands: false,
                ..FormatSettings::default()
            },
        );
        assert_eq!(out, expected, "case {raw:?}");
    }
}

#[test]
fn test_scratch_that_drops_the_superseded_clause() {
    let raw = "So basically, I need uh milk, eggs, and wait, scratch that. I need oat milk, free-range eggs, and sourdough bread. And can you remind me to like call the dentist tomorrow morning?";
    let out = fmt_ctx(
        raw,
        "notes",
        FormatSettings {
            formatting: true,
            commands: true,
            legacy_cleanup: true,
            ..FormatSettings::default()
        },
    );
    assert!(!out.contains("scratch that"), "out: {out}");
    assert!(
        out.contains("oat milk, free-range eggs, and sourdough bread"),
        "out: {out}"
    );
    assert!(!out.contains("milk, eggs, and"), "out: {out}");
}

#[test]
fn test_noun_phrase_self_correction() {
    assert_eq!(
        fmt("Bring the red folder, no, the blue folder."),
        "Bring the blue folder."
    );
}

#[test]
fn test_multiple_corrections_fall_through_untouched() {
    let raw = "I need milk, scratch that, eggs, scratch that, cheese.";
    assert_eq!(fmt(raw), raw);
}

#[test]
fn test_self_correction_restated_verb_not_duplicated_fmt() {
    assert_eq!(fmt("buy milk, no, buy bread"), "Buy bread");
    assert_eq!(fmt("meet john, i mean, meet james"), "Meet james");
}

#[test]
fn test_date_month_is_capitalised() {
    assert_eq!(fmt("on may fifth"), "On May 5");
}

#[test]
fn test_double_oh_seven_left_verbal() {
    assert_eq!(fmt("double oh seven"), "Double oh seven");
    assert_eq!(fmt("triple oh seven"), "Triple oh seven");
}

#[test]
fn test_generic_number_true_positive_still_converts() {
    assert_eq!(fmt("seven cats"), "7 cats");
}

#[test]
fn test_cued_time_refuses_currency_word() {
    assert_eq!(
        fmt("for four forty five dollars"),
        "For four forty five dollars"
    );
}

#[test]
fn test_d5_disambiguation_pins() {
    let cases = [
        ("four point forty five", "Four point forty five"),
        ("four point four five", "4.45"),
        ("forty five dollars", "$45"),
        ("four dollars and forty five cents", "$4.45"),
        ("four forty five", "Four forty five"),
        ("meet at three thirty", "Meet at 3:30"),
        ("three thirty", "Three thirty"),
        ("reminder for four forty five", "Reminder for 4:45"),
        ("Schedule the call for 4.45.", "Schedule the call for 4:45."),
        ("Add a reminder for 4.45.", "Add a reminder for 4:45."),
        ("Version 4.45 is out.", "Version 4.45 is out."),
        ("The rate is 4.45 percent.", "The rate is 4.45 percent."),
        (
            "Schedule the call for $4.45.",
            "Schedule the call for $4.45.",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_cents_without_and() {
    assert_eq!(fmt("four dollars forty five cents"), "$4.45");
    assert_eq!(fmt("four dollars and forty five cents"), "$4.45");
}

#[test]
fn test_spoken_edits_format_column() {
    // The format_expected column of tests/spoken_edits_cases.py.
    let cases = [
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
            "Alpha line\nBeta line\nDelete last line",
        ),
        ("Delete last line", ""),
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
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_delete_last_line_inert_when_not_safe_multiline() {
    let result = format_transcript(
        "Only line. Delete last line",
        "notes",
        Some(Field {
            kind: "prose".to_string(),
            safe_multiline: false,
            target_unchanged: true,
        }),
        Some(FormatSettings {
            formatting: true,
            commands: true,
            ..FormatSettings::default()
        }),
        None,
    );
    assert_eq!(result.text, "Only line. Delete last line");
}

#[test]
fn test_f3_01_oh_digit_strings_stay_verbal() {
    let cases = [
        ("meet at five oh five", "Meet at five oh five"),
        (
            "the train leaves at twelve oh five",
            "The train leaves at twelve oh five",
        ),
        (
            "set the alarm for six oh seven",
            "Set the alarm for six oh seven",
        ),
        ("room five oh five is ready", "Room five oh five is ready"),
        (
            "the boeing seven oh seven is a plane",
            "The boeing seven oh seven is a plane",
        ),
        ("the code is one oh one", "The code is one oh one"),
        (
            "call me at five oh five please",
            "Call me at five oh five please",
        ),
        ("meet at five oh five pm", "Meet at 5:05 pm"),
        (
            "dinner at seven oh five in the morning",
            "Dinner at seven oh five in the morning",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_02_pronoun_one_stays_verbal() {
    let cases = [
        ("this one is red", "This one is red"),
        ("that one is mine", "That one is mine"),
        ("the other one is broken", "The other one is broken"),
        ("which one do you want", "Which one do you want"),
        ("each one costs a dollar", "Each one costs a dollar"),
        ("a one on one meeting", "A one on one meeting"),
        ("a one on one chat", "A one on one chat"),
        ("use e.g. this one here", "Use e.g. this one here"),
        ("chapter one starts here", "Chapter 1 starts here"),
        ("take one step back", "Take 1 step back"),
        ("no one came to the door", "No one came to the door"),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_03_ordinal_fixed_compounds() {
    let cases = [
        ("type your first name here", "Type your first name here"),
        ("buy a second hand car", "Buy a second hand car"),
        (
            "the second hand on the clock is red",
            "The second hand on the clock is red",
        ),
        ("share it with a third party", "Share it with a third party"),
        (
            "the third world war never happened",
            "The third world war never happened",
        ),
        ("the first lady spoke today", "The first lady spoke today"),
        (
            "the first responders arrived fast",
            "The first responders arrived fast",
        ),
        ("a fifth wheel is useless", "A fifth wheel is useless"),
        ("my first car was red", "My 1st car was red"),
        ("her second child is tall", "Her 2nd child is tall"),
        ("this is the third time today", "This is the 3rd time today"),
        ("a second opinion helps", "A 2nd opinion helps"),
        ("check the forty first pallet", "Check the 41st pallet"),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_04_weight_pounds_not_sterling() {
    let cases = [
        (
            "add five pounds of potatoes to the list",
            "Add 5 pounds of potatoes to the list",
        ),
        ("buy twenty pounds of flour", "Buy 20 pounds of flour"),
        ("ten pounds of rice is heavy", "10 pounds of rice is heavy"),
        (
            "five pounds of pressure is enough",
            "5 pounds of pressure is enough",
        ),
        (
            "the baby is six point five pounds",
            "The baby is 6.5 pounds",
        ),
        ("the bag weighs five pounds", "The bag weighs 5 pounds"),
        ("it costs ten pounds", "It costs £10"),
        ("ten pounds sterling in cash", "£10 sterling in cash"),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_05_half_a_dozen() {
    let cases = [
        ("half a dozen eggs", "6 eggs"),
        ("half a dozen eggs please", "6 eggs please"),
        ("two dozen eggs please", "24 eggs please"),
        ("a dozen eggs please", "12 eggs please"),
        ("half dozen eggs please", "Half dozen eggs please"),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_06_fraction_phrases_not_hybrid() {
    let cases = [
        (
            "one half of the cake is left",
            "One half of the cake is left",
        ),
        (
            "two thirds of the cake is left",
            "Two thirds of the cake is left",
        ),
        (
            "three quarters of the pizza is gone",
            "Three quarters of the pizza is gone",
        ),
        (
            "one quarter of the pie is left",
            "One quarter of the pie is left",
        ),
        (
            "three fifths of the senate agreed",
            "Three fifths of the senate agreed",
        ),
        ("half a cup of milk", "1/2 cup of milk"),
        (
            "a quarter of the students passed",
            "A quarter of the students passed",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_07_two_thousand_years_no_comma() {
    let cases = [
        (
            "back in two thousand and eight markets fell",
            "Back in 2008 markets fell",
        ),
        (
            "in two thousand twenty four we launched the app",
            "In 2024 we launched the app",
        ),
        (
            "the year two thousand and eight ended badly",
            "The year 2008 ended badly",
        ),
        ("in twenty twenty we stayed home", "In 2020 we stayed home"),
        (
            "we shipped in two thousand five boxes",
            "We shipped in 2,005 boxes",
        ),
        (
            "we heard from two thousand five customers",
            "We heard from 2,005 customers",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_08_spoken_address_is_not_glued() {
    let cases = [
        (
            "email address is john at gmail dot com",
            "Email address is john@gmail.com",
        ),
        (
            "web address is example dot com",
            "Web address is example.com",
        ),
        (
            "email address john dot smith at gmail dot com",
            "Email address john.smith@gmail.com",
        ),
        (
            "web address example dot com slash pricing",
            "Web address example.com/pricing",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_09_self_correction_pp_both_sides_fmt() {
    let cases = [
        (
            "bring the red folder to the office, no, the blue folder to the library",
            "Bring the blue folder to the library",
        ),
        (
            "put the milk in the fridge, no, the cheese in the pantry",
            "Put the cheese in the pantry",
        ),
        (
            "bring the red folder, no, the blue folder",
            "Bring the blue folder",
        ),
        (
            "send the letter to the office, no, to the warehouse",
            "Send the letter to the warehouse",
        ),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

#[test]
fn test_f3_12_half_five_stays_verbal() {
    let cases = [
        ("half five", "Half five"),
        ("half past five", "Half past five"),
        ("quarter past five", "Quarter past five"),
        ("a quarter to nine", "A quarter to nine"),
    ];
    for (raw, expected) in cases {
        assert_eq!(fmt2(raw), expected, "case {raw:?}");
    }
}

// ---- tests/test_r13_bugs_formatting.py ---------------------------------------

#[test]
fn test_dictated_phone_number_after_call_is_not_times() {
    assert_eq!(
        fmt("call five five five one two three four"),
        "Call five five five one two three four"
    );
}

#[test]
fn test_dictated_emergency_number_is_not_a_time() {
    assert_eq!(fmt("call nine one one"), "Call nine one one");
}

#[test]
fn test_digit_run_after_time_cue_is_not_times() {
    assert_eq!(
        fmt("call me at five five five one two three four"),
        "Call me at five five five one two three four"
    );
}

#[test]
fn test_real_times_still_convert() {
    assert_eq!(
        fmt("the meeting is at five thirty pm"),
        "The meeting is at 5:30 pm"
    );
    assert_eq!(
        fmt("the train leaves at seven forty five"),
        "The train leaves at 7:45"
    );
    assert_eq!(fmt("call at five thirty"), "Call at 5:30");
    assert_eq!(fmt("the meeting is five thirty"), "The meeting is 5:30");
    assert_eq!(fmt("call me at six oh five pm"), "Call me at 6:05 pm");
}

// ---- tests/test_r13_bugs_cleanup2.py (fmt parts) ------------------------------

#[test]
fn test_stacked_markers_in_formatted_output() {
    let field = Some(Field {
        kind: "prose".to_string(),
        safe_multiline: true,
        target_unchanged: true,
    });
    assert_eq!(
        format_transcript(
            "meet at five, no, i mean, six",
            "notes",
            field.clone(),
            None,
            None
        )
        .text,
        "Meet at 6"
    );
    assert_eq!(
        format_transcript("buy milk, no, i mean, bread", "notes", field, None, None).text,
        "Buy bread"
    );
}
