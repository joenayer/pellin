use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use pellin_core::dictionary::{
    CompiledDictionary, DictionaryEntry, DictionaryStore, EntrySource, EntryStatus, LiveDictionary,
};

static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(1);

fn active_entry(id: &str, spoken: &[&str], written: &str) -> DictionaryEntry {
    DictionaryEntry {
        id: id.to_string(),
        spoken: spoken.iter().map(|s| (*s).to_string()).collect(),
        written: written.to_string(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: EntryStatus::Active,
        source: EntrySource::Manual,
    }
}

#[test]
fn replaces_spoken_variants_with_exact_written_casing() {
    let entries = vec![active_entry(
        "e1",
        &["eleven labs", "elevan labs"],
        "ElevenLabs",
    )];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    assert_eq!(
        compiled.apply("We tested eleven labs and elevan labs today."),
        "We tested ElevenLabs and ElevenLabs today."
    );
}

#[test]
fn leftmost_longest_prefers_full_phrase_over_prefix() {
    let entries = vec![
        active_entry("e1", &["wispr"], "Wispr"),
        active_entry("e2", &["wispr flow"], "Wispr Flow"),
    ];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    assert_eq!(
        compiled.apply("Switch from wispr flow to Pellin."),
        "Switch from Wispr Flow to Pellin."
    );
}

#[test]
fn leftmost_longest_falls_back_to_shorter_valid_rule_at_same_start() {
    let entries = vec![
        active_entry("e1", &["foo bar"], "FOO BAR"),
        active_entry("e2", &["foo"], "FOO"),
    ];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    assert_eq!(compiled.apply("foo barbaz"), "FOO barbaz");

    let mut exact_phrase = active_entry("e3", &["PM 85"], "PM-85");
    exact_phrase.case_sensitive = true;
    let fallback_prefix = active_entry("e4", &["pm"], "PM");
    let compiled2 = CompiledDictionary::compile(&[exact_phrase, fallback_prefix]).unwrap();
    assert_eq!(compiled2.apply("pm 85 and PM 85"), "PM 85 and PM-85");
}

#[test]
fn whole_word_boundary_blocks_substring_mangling_but_allows_punctuation_and_possessive() {
    let entries = vec![
        active_entry("e1", &["td"], "TD"),
        active_entry("e2", &["skillman"], "Skillman"),
        active_entry("e3", &["joel"], "Joel"),
    ];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    assert_eq!(
        compiled.apply("Check std today and unskillman, then call joel's td desk."),
        "Check std today and unskillman, then call Joel's TD desk."
    );
}

#[test]
fn whole_word_boundary_protects_snake_case_and_unicode_letters() {
    let entries = vec![
        active_entry("e1", &["td"], "TD"),
        active_entry("e2", &["veeqo"], "Veeqo"),
        active_entry("e3", &["caf"], "CAF"),
    ];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    assert_eq!(
        compiled.apply("my_td_var and get_veeqo_id at café vs td and caf"),
        "my_td_var and get_veeqo_id at café vs TD and CAF"
    );
}

#[test]
fn whole_word_false_allows_substring_replacement() {
    let mut entry = active_entry("e1", &["foo"], "BAR");
    entry.whole_word = false;
    let compiled = CompiledDictionary::compile(&[entry]).unwrap();
    assert_eq!(compiled.apply("myfoobar"), "myBARbar");
}

#[test]
fn case_sensitive_entry_only_matches_exact_case() {
    let mut entry = active_entry("e1", &["PM85"], "PM-85");
    entry.case_sensitive = true;
    let compiled = CompiledDictionary::compile(&[entry]).unwrap();
    assert_eq!(compiled.apply("check pm85 vs PM85"), "check pm85 vs PM-85");
}

#[test]
fn staged_entries_never_activate_until_explicitly_approved() {
    let mut store = DictionaryStore::new();
    let id = store.stage_candidate(
        vec!["clavio".to_string()],
        "Klaviyo".to_string(),
        EntrySource::Suggested,
    );
    assert!(!id.is_empty());

    let live = LiveDictionary::try_new(&store).unwrap();
    assert_eq!(live.apply("send it via clavio"), "send it via clavio");
    assert_eq!(live.rule_count(), 0);

    assert!(store.approve(&id));
    assert!(
        !store.approve(&id),
        "approve must return false when already Active"
    );
    assert!(
        !store.reject(&id),
        "reject must not remove an already Active entry"
    );
    live.try_reload(&store).unwrap();
    assert_eq!(live.apply("send it via clavio"), "send it via Klaviyo");
    assert_eq!(live.rule_count(), 1);

    assert!(store.set_enabled(&id, false));
    live.try_reload(&store).unwrap();
    assert_eq!(live.apply("send it via clavio"), "send it via clavio");
}

#[test]
fn reject_removes_staged_entry() {
    let mut store = DictionaryStore::new();
    let id = store.stage_candidate(
        vec!["zendesk".to_string()],
        "Zendesk".to_string(),
        EntrySource::Suggested,
    );
    assert!(store.reject(&id));
    assert!(store.entries().is_empty());
}

#[test]
fn lock_free_live_dictionary_reloads_across_shared_arc() {
    let mut store = DictionaryStore::new();
    let live = Arc::new(LiveDictionary::try_new(&store).unwrap());
    let reader = Arc::clone(&live);

    assert_eq!(reader.apply("check veeqo"), "check veeqo");
    store.add_entry(active_entry("v1", &["veeqo"], "Veeqo"));
    live.try_reload(&store).unwrap();
    assert_eq!(reader.apply("check veeqo"), "check Veeqo");
}

#[test]
fn atomic_json_save_and_load_roundtrip_leaves_no_temp_file() {
    let seq = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("pellin-dict-test-{}-{seq}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("dictionary.json");

    let mut store = DictionaryStore::new();
    store.add_entry(active_entry("a1", &["huge pop", "hugepop"], "HugePop"));
    let _ = store.stage_candidate(
        vec!["chaya".to_string()],
        "Chaya".to_string(),
        EntrySource::Suggested,
    );

    store.save_atomic_json(&path).unwrap();
    let loaded = DictionaryStore::load_json(&path).unwrap();
    assert_eq!(loaded, store);

    let leftover_tmp = std::fs::read_dir(&dir)
        .unwrap()
        .filter_map(Result::ok)
        .any(|e| e.file_name().to_string_lossy().contains(".tmp"));
    assert!(!leftover_tmp, "atomic save must not leave temp files");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn import_and_export_corrections_txt_handles_both_shapes_comments_and_hash_terms() {
    let txt = "\
# Live dictionary
Joel Mayer
wispr flow -> Wispr Flow
  # indented comment
c sharp -> C#
F# # trailing comment
Veeqo
wispr flow -> Wispr Flow
";
    let mut store = DictionaryStore::new();
    let imported = store.import_corrections_txt(txt, EntryStatus::Active);
    assert_eq!(imported, 5);

    let live = LiveDictionary::try_new(&store).unwrap();
    let (out, count) =
        live.apply_with_stats("joel mayer wrote c sharp and f# with wispr flow on veeqo.");
    assert_eq!(out, "Joel Mayer wrote C# and F# with Wispr Flow on Veeqo.");
    assert_eq!(count, 5);

    let exported = store.export_corrections_txt();
    assert!(exported.contains("Joel Mayer\n"));
    assert!(exported.contains("wispr flow -> Wispr Flow\n"));
    assert!(exported.contains("c sharp -> C#\n"));
    assert!(exported.contains("F#\n"));
    assert!(exported.contains("Veeqo\n"));
}

#[test]
fn duplicate_spoken_keys_keep_first_and_empty_written_is_ignored() {
    let txt = "foo -> Foo\nFOO -> Bar\n";
    let mut store = DictionaryStore::new();
    let imported = store.import_corrections_txt(txt, EntryStatus::Active);
    assert_eq!(imported, 1);

    // Manually add conflicting spoken + empty written entries to verify compile & export guards.
    store.add_entry(active_entry("dup", &["foo"], "Shadowed"));
    store.add_entry(active_entry("empty_w", &["vanish"], "   "));
    store.add_entry(active_entry("empty_s", &["   "], "Never"));

    let compiled = CompiledDictionary::compile(store.entries()).unwrap();
    assert_eq!(compiled.rule_count(), 1);
    assert_eq!(compiled.apply("foo vanish"), "Foo vanish");

    let exported = store.export_corrections_txt();
    assert_eq!(exported, "foo -> Foo\n");
}

#[test]
fn verbatim_identity_when_no_rules_match() {
    let entries = vec![active_entry("e1", &["veeqo"], "Veeqo")];
    let compiled = CompiledDictionary::compile(&entries).unwrap();
    let input = "We don't care about token speed, we care about task speed.";
    let (out, count) = compiled.apply_with_stats(input);
    assert_eq!(out, input);
    assert_eq!(count, 0);
}

#[test]
fn bare_lowercase_import_never_downgrades_existing_capitalization() {
    let txt = "claude\ngemini\ngithub\nShopify\nCPG\n";
    let mut store = DictionaryStore::new();
    let imported = store.import_corrections_txt(txt, EntryStatus::Active);
    assert_eq!(imported, 5);

    let live = LiveDictionary::try_new(&store).unwrap();
    let (out, count) = live.apply_with_stats("Check Claude, Gemini, GitHub, shopify, and cpg.");
    assert_eq!(out, "Check Claude, Gemini, GitHub, Shopify, and CPG.");
    assert_eq!(count, 2);
}

#[test]
fn load_json_rejects_directory_oversized_and_unix_symlink() {
    let dir = std::env::temp_dir().join(format!(
        "pellin_dict_guard_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&dir).unwrap();

    let dict_path = dir.join("dictionary.json");
    let mut store = DictionaryStore::new();
    store.add_entry(active_entry("e1", &["veeqo"], "Veeqo"));
    store.save_atomic_json(&dict_path).unwrap();

    let dir_err = DictionaryStore::load_json(&dir).expect_err("directory must be rejected");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);

    let big_path = dir.join("oversized.json");
    let oversized = vec![b' '; 4 * 1024 * 1024 + 16];
    std::fs::write(&big_path, &oversized).unwrap();
    let big_err = DictionaryStore::load_json(&big_path).expect_err("oversized file must fail");
    assert_eq!(big_err.kind(), std::io::ErrorKind::InvalidData);

    let bad_json_path = dir.join("malformed.json");
    std::fs::write(&bad_json_path, b"{not valid json").unwrap();
    let bad_err = DictionaryStore::load_json(&bad_json_path).expect_err("malformed JSON must fail");
    assert_eq!(bad_err.kind(), std::io::ErrorKind::InvalidData);

    #[cfg(unix)]
    {
        let link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &link).expect("create symlink");
        let link_err = DictionaryStore::load_json(&link).expect_err("symlink must be rejected");
        assert_eq!(link_err.kind(), std::io::ErrorKind::InvalidInput);

        let dangling = dir.join("dangling-dict-link.json");
        std::os::unix::fs::symlink(dir.join("missing.json"), &dangling)
            .expect("create dangling symlink");
        let dangling_err =
            DictionaryStore::load_json(&dangling).expect_err("dangling symlink must be rejected");
        assert_eq!(dangling_err.kind(), std::io::ErrorKind::InvalidInput);
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn load_json_enforces_exact_max_dictionary_bytes_boundary() {
    let dir = std::env::temp_dir().join(format!(
        "pellin_dict_exact_cap_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&dir).unwrap();

    let cap = pellin_core::dictionary::MAX_DICTIONARY_BYTES as usize;
    let mut store = DictionaryStore::new();
    store.add_entry(active_entry("e1", &["veeqo"], "Veeqo"));
    let base_json = serde_json::to_vec(&store).unwrap();
    assert!(base_json.len() < cap);

    // Exact MAX_DICTIONARY_BYTES: trailing JSON whitespace padding must succeed.
    let mut exact = base_json.clone();
    exact.resize(cap, b' ');
    let exact_path = dir.join("exact_max.json");
    std::fs::write(&exact_path, &exact).unwrap();
    let loaded = DictionaryStore::load_json(&exact_path)
        .expect("dictionary file of exact MAX_DICTIONARY_BYTES must load");
    assert_eq!(loaded, store);

    // MAX_DICTIONARY_BYTES + 1: must be rejected with InvalidData.
    let mut over_by_one = exact;
    over_by_one.push(b' ');
    let over_path = dir.join("over_by_one.json");
    std::fs::write(&over_path, &over_by_one).unwrap();
    let err = DictionaryStore::load_json(&over_path)
        .expect_err("dictionary file at MAX_DICTIONARY_BYTES + 1 must fail");
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidData);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn suggest_candidates_from_edit_extracts_bounded_replacements_and_filters_noise() {
    use pellin_core::dictionary::{suggest_candidates_from_edit, EditSuggestion};

    // Single-word, multi-word -> single-word, and trailing # preservation.
    let suggestions = suggest_candidates_from_edit(
        "send claud to eleven labs for c sharp today",
        "send Claude to ElevenLabs for C# today",
    );
    assert_eq!(
        suggestions,
        vec![
            EditSuggestion {
                spoken: "claud".to_string(),
                written: "Claude".to_string(),
            },
            EditSuggestion {
                spoken: "eleven labs".to_string(),
                written: "ElevenLabs".to_string(),
            },
            EditSuggestion {
                spoken: "c sharp".to_string(),
                written: "C#".to_string(),
            },
        ]
    );

    // Single-word -> multi-word expansion.
    let expanded = suggest_candidates_from_edit("open wisprflow now", "open Wispr Flow now");
    assert_eq!(
        expanded,
        vec![EditSuggestion {
            spoken: "wisprflow".to_string(),
            written: "Wispr Flow".to_string(),
        }]
    );

    // Punctuation-only, pure insertion, pure deletion, numeric, 1-char spoken, whole-sentence rewrite, oversized -> empty.
    assert!(suggest_candidates_from_edit("hello world", "hello, world!").is_empty());
    assert!(suggest_candidates_from_edit("open pellin", "please open pellin now").is_empty());
    assert!(suggest_candidates_from_edit("please open pellin now", "open pellin").is_empty());
    assert!(suggest_candidates_from_edit("I want five dollars", "I want 5 dollars").is_empty());
    assert!(suggest_candidates_from_edit("order 12 items", "order twelve items").is_empty());
    assert!(suggest_candidates_from_edit("order ١٢ items", "order twelve items").is_empty());
    assert!(suggest_candidates_from_edit("a test", "I test").is_empty());
    assert!(suggest_candidates_from_edit("i went home", "she stayed out").is_empty());
    assert_eq!(
        suggest_candidates_from_edit("eleven labs", "ElevenLabs"),
        vec![EditSuggestion {
            spoken: "eleven labs".to_string(),
            written: "ElevenLabs".to_string(),
        }]
    );
    assert!(suggest_candidates_from_edit(
        "the quick brown fox jumps over the lazy dog",
        "completely unrelated new paragraph with many changed words"
    )
    .is_empty());
    let huge = "word ".repeat(2000);
    assert!(suggest_candidates_from_edit(&huge, &format!("{huge}extra")).is_empty());

    // Deduplicates repeated spoken keys within the same edit.
    let dedup =
        suggest_candidates_from_edit("tell claud and Claud again", "tell Claude and Claude again");
    assert_eq!(dedup.len(), 1);
    assert_eq!(dedup[0].spoken, "claud");
    assert_eq!(dedup[0].written, "Claude");
}

#[test]
fn stage_suggestions_from_edit_enforces_staged_sovereignty_and_deduplicates() {
    let mut store = DictionaryStore::new();
    store.add_entry(active_entry("e1", &["veeqo"], "Veeqo"));

    let ids = store.stage_suggestions_from_edit(
        "check veeqo and claud on eleven labs",
        "check Veeqo and Claude on ElevenLabs",
    );
    // "veeqo" already exists as Active -> skipped; only "claud" and "eleven labs" staged.
    assert_eq!(ids.len(), 2);

    let live = LiveDictionary::try_new(&store).expect("compile");
    assert_eq!(live.rule_count(), 1);
    assert_eq!(
        live.apply("veeqo claud eleven labs"),
        "Veeqo claud eleven labs"
    );

    let staged: Vec<_> = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Staged)
        .collect();
    assert_eq!(staged.len(), 2);
    assert!(staged.iter().all(|e| e.source == EntrySource::Suggested));
    assert!(staged
        .iter()
        .all(|e| e.enabled && e.whole_word && !e.case_sensitive));

    // Re-running the same edit stages zero duplicates.
    let repeat = store
        .stage_suggestions_from_edit("check CLAUD on Eleven Labs", "check Claude on ElevenLabs");
    assert!(repeat.is_empty());
}

#[test]
fn preview_suggestions_from_edit_filters_existing_entries_without_mutating() {
    use pellin_core::dictionary::EditSuggestion;

    let mut store = DictionaryStore::new();
    store.import_corrections_txt("veeqo -> Veeqo\n", EntryStatus::Active);

    let before_len = store.entries().len();
    let preview = store.preview_suggestions_from_edit(
        "open veeqo and claud on eleven labs",
        "open Veeqo and Claude on ElevenLabs",
    );
    assert_eq!(store.entries().len(), before_len, "preview must not mutate");
    assert_eq!(
        preview,
        vec![
            EditSuggestion {
                spoken: "claud".to_string(),
                written: "Claude".to_string(),
            },
            EditSuggestion {
                spoken: "eleven labs".to_string(),
                written: "ElevenLabs".to_string(),
            },
        ]
    );

    let staged_ids = store.stage_suggestions_from_edit(
        "open veeqo and claud on eleven labs",
        "open Veeqo and Claude on ElevenLabs",
    );
    assert_eq!(staged_ids.len(), 2);

    // After staging, preview returns empty for the same edit (case-insensitive dedup).
    let after = store.preview_suggestions_from_edit(
        "open VEEQO and CLAUD on Eleven Labs",
        "open Veeqo and Claude on ElevenLabs",
    );
    assert!(after.is_empty(), "expected empty preview, got {after:?}");
}

#[test]
fn search_entries_filters_by_query_status_enabled_and_limit() {
    let mut store = DictionaryStore::new();
    store.import_corrections_txt("veeqo -> Veeqo\nclaud -> Claude\n", EntryStatus::Active);
    store.stage_candidate(
        vec!["eleven labs".to_string()],
        "ElevenLabs".to_string(),
        EntrySource::Suggested,
    );
    let claude_id = store
        .entries()
        .iter()
        .find(|e| e.written == "Claude")
        .expect("Claude entry")
        .id
        .clone();
    assert!(store.set_enabled(&claude_id, false));

    // Case-insensitive query across spoken/written/id
    let by_spoken = store.search_entries("ELEVEN", None, None, None);
    assert_eq!(by_spoken.len(), 1);
    assert_eq!(by_spoken[0].written, "ElevenLabs");

    let by_id = store.search_entries(&claude_id.to_uppercase(), None, None, None);
    assert_eq!(by_id.len(), 1);
    assert_eq!(by_id[0].written, "Claude");

    // Status + enabled filters
    let active_enabled = store.search_entries("", Some(EntryStatus::Active), Some(true), None);
    assert_eq!(active_enabled.len(), 1);
    assert_eq!(active_enabled[0].written, "Veeqo");

    let active_disabled = store.search_entries("", Some(EntryStatus::Active), Some(false), None);
    assert_eq!(active_disabled.len(), 1);
    assert_eq!(active_disabled[0].written, "Claude");

    let staged = store.search_entries("", Some(EntryStatus::Staged), None, None);
    assert_eq!(staged.len(), 1);
    assert_eq!(staged[0].written, "ElevenLabs");

    // Limit including Some(0)
    assert_eq!(store.search_entries("", None, None, Some(2)).len(), 2);
    assert!(store.search_entries("", None, None, Some(0)).is_empty());
}

#[test]
fn update_entry_edits_in_place_preserving_status_and_validates_inputs() {
    let mut store = DictionaryStore::new();
    store.import_corrections_txt("veeqo -> Veeqo\n", EntryStatus::Active);
    let active_id = store.entries()[0].id.clone();
    let staged_id = store.stage_candidate(
        vec!["claud".to_string()],
        "Claude".to_string(),
        EntrySource::Suggested,
    );

    // Update active entry: dedups spoken case-insensitively and preserves status/source/enabled
    let updated_active = store
        .update_entry(
            &active_id,
            vec!["  veeko ".to_string(), "VEEKO".to_string()],
            " Veeqo Pro ".to_string(),
            false,
            false,
        )
        .expect("update active entry");
    assert_eq!(updated_active.id, active_id);
    assert_eq!(updated_active.spoken, vec!["veeko".to_string()]);
    assert_eq!(updated_active.written, "Veeqo Pro");
    assert!(!updated_active.case_sensitive);
    assert!(!updated_active.whole_word);
    assert_eq!(updated_active.status, EntryStatus::Active);
    assert!(updated_active.enabled);

    // Case-sensitive update preserves distinct casing variants
    let updated_cs = store
        .update_entry(
            &active_id,
            vec!["veeko".to_string(), "VEEKO".to_string()],
            "Veeqo Pro".to_string(),
            true,
            true,
        )
        .expect("update case-sensitive");
    assert_eq!(
        updated_cs.spoken,
        vec!["veeko".to_string(), "VEEKO".to_string()]
    );
    assert!(updated_cs.case_sensitive);
    assert!(updated_cs.whole_word);

    // Update staged entry: ADR-003 staged sovereignty preserved
    let updated_staged = store
        .update_entry(
            &staged_id,
            vec!["clawd".to_string()],
            "Claude AI".to_string(),
            false,
            true,
        )
        .expect("update staged entry");
    assert_eq!(updated_staged.status, EntryStatus::Staged);
    assert_eq!(updated_staged.source, EntrySource::Suggested);
    assert_eq!(updated_staged.written, "Claude AI");

    // Validation & NotFound guards
    let err_missing = store
        .update_entry(
            "nonexistent",
            vec!["a".to_string()],
            "B".to_string(),
            false,
            true,
        )
        .expect_err("unknown id must fail");
    assert_eq!(err_missing.kind(), std::io::ErrorKind::NotFound);

    for (spoken, written) in [
        (vec![], "Valid"),
        (vec!["   ".to_string()], "Valid"),
        (vec!["bad\nchar".to_string()], "Valid"),
        (vec!["ok".to_string()], "   "),
        (vec!["ok".to_string()], "Bad\tChar"),
    ] {
        let err = store
            .update_entry(&active_id, spoken, written.to_string(), false, true)
            .expect_err("invalid input must fail");
        assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);
    }
}

#[test]
fn batch_approve_and_reject_all_staged_preserve_active_entries_and_order() {
    let mut store = DictionaryStore::new();
    assert!(store.approve_all_staged().is_empty());
    assert!(store.reject_all_staged().is_empty());

    store.import_corrections_txt("veeqo -> Veeqo\n", EntryStatus::Active);
    let active_id = store.entries()[0].id.clone();

    let s1 = store.stage_candidate(
        vec!["claud".to_string()],
        "Claude".to_string(),
        EntrySource::Suggested,
    );
    let s2 = store.stage_candidate(
        vec!["kube ctl".to_string()],
        "kubectl".to_string(),
        EntrySource::Manual,
    );

    let approved = store.approve_all_staged();
    assert_eq!(approved, vec![s1.clone(), s2.clone()]);
    assert_eq!(
        store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Active)
            .count(),
        3
    );
    assert_eq!(
        store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Staged)
            .count(),
        0
    );
    assert!(store.approve_all_staged().is_empty());

    let r1 = store.stage_candidate(
        vec!["prome theus".to_string()],
        "Prometheus".to_string(),
        EntrySource::Suggested,
    );
    let r2 = store.stage_candidate(
        vec!["gra fana".to_string()],
        "Grafana".to_string(),
        EntrySource::Suggested,
    );

    let rejected = store.reject_all_staged();
    assert_eq!(rejected, vec![r1, r2]);
    assert_eq!(
        store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Staged)
            .count(),
        0
    );
    assert_eq!(
        store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Active)
            .count(),
        3
    );
    assert!(store.entries().iter().any(|e| e.id == active_id));
    assert!(store.reject_all_staged().is_empty());
}

#[test]
fn set_all_active_enabled_respects_staged_sovereignty_preserves_order_and_is_idempotent() {
    let mut store = DictionaryStore::new();
    // Empty store is a no-op
    assert!(store.set_all_active_enabled(false).is_empty());
    assert!(store.set_all_active_enabled(true).is_empty());

    let a1 = store.stage_candidate(
        vec!["kuber netes".to_string()],
        "Kubernetes".to_string(),
        EntrySource::Manual,
    );
    let a2 = store.stage_candidate(
        vec!["post gres".to_string()],
        "PostgreSQL".to_string(),
        EntrySource::Manual,
    );
    let a3 = store.stage_candidate(
        vec!["type script".to_string()],
        "TypeScript".to_string(),
        EntrySource::Manual,
    );
    let staged_id = store.stage_candidate(
        vec!["kube ctl".to_string()],
        "kubectl".to_string(),
        EntrySource::Suggested,
    );
    assert!(store.approve(&a1));
    assert!(store.approve(&a2));
    assert!(store.approve(&a3));
    assert!(store.set_enabled(&a2, false));

    // Disable all active -> only a1 and a3 changed in entry order; staged entry stays untouched
    let disabled = store.set_all_active_enabled(false);
    assert_eq!(disabled, vec![a1.clone(), a3.clone()]);
    assert!(store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .all(|e| !e.enabled));
    let staged = store
        .entries()
        .iter()
        .find(|e| e.id == staged_id)
        .expect("staged entry present");
    assert_eq!(staged.status, EntryStatus::Staged);
    assert!(staged.enabled);

    // Repeated disable is an idempotent no-op
    assert!(store.set_all_active_enabled(false).is_empty());

    // Enable all active -> a1, a2, a3 enabled in order; staged entry still Staged
    let enabled = store.set_all_active_enabled(true);
    assert_eq!(enabled, vec![a1, a2, a3]);
    assert!(store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .all(|e| e.enabled));
    let staged_after = store
        .entries()
        .iter()
        .find(|e| e.id == staged_id)
        .expect("staged entry still present");
    assert_eq!(staged_after.status, EntryStatus::Staged);

    // Repeated enable is an idempotent no-op
    assert!(store.set_all_active_enabled(true).is_empty());
}

#[test]
fn clear_entries_filters_by_status_and_enabled_preserves_order_and_is_idempotent() {
    let mut store = DictionaryStore::new();
    // Empty store is a no-op
    assert!(store.clear_entries(None, None).is_empty());
    assert!(store
        .clear_entries(Some(EntryStatus::Active), Some(false))
        .is_empty());

    let a1 = store.stage_candidate(
        vec!["kuber netes".to_string()],
        "Kubernetes".to_string(),
        EntrySource::Manual,
    );
    let a2 = store.stage_candidate(
        vec!["post gres".to_string()],
        "PostgreSQL".to_string(),
        EntrySource::Manual,
    );
    let s1 = store.stage_candidate(
        vec!["kube ctl".to_string()],
        "kubectl".to_string(),
        EntrySource::Suggested,
    );
    assert!(store.approve(&a1));
    assert!(store.approve(&a2));
    assert!(store.set_enabled(&a2, false));

    // Clear only disabled active entries -> only a2 removed; a1 (active enabled) and s1 (staged) remain in order
    let removed_disabled = store.clear_entries(Some(EntryStatus::Active), Some(false));
    assert_eq!(removed_disabled, vec![a2]);
    let remaining_ids: Vec<&str> = store.entries().iter().map(|e| e.id.as_str()).collect();
    assert_eq!(remaining_ids, vec![a1.as_str(), s1.as_str()]);

    // Repeated filter clear is an idempotent no-op
    assert!(store
        .clear_entries(Some(EntryStatus::Active), Some(false))
        .is_empty());

    // Clear only staged entries -> s1 removed; a1 remains
    let removed_staged = store.clear_entries(Some(EntryStatus::Staged), None);
    assert_eq!(removed_staged, vec![s1]);
    assert_eq!(store.entries().len(), 1);
    assert_eq!(store.entries()[0].id, a1);

    // Clear all remaining -> a1 removed; store is empty
    let removed_all = store.clear_entries(None, None);
    assert_eq!(removed_all, vec![a1]);
    assert!(store.entries().is_empty());
    assert!(store.clear_entries(None, None).is_empty());
}

#[test]
fn dictionary_store_stats_counts_statuses_sources_and_deduplicated_active_rules() {
    let mut store = DictionaryStore::new();
    let empty = store.stats();
    assert_eq!(empty.total_entries, 0);
    assert_eq!(empty.active_entries, 0);
    assert_eq!(empty.active_enabled_entries, 0);
    assert_eq!(empty.active_disabled_entries, 0);
    assert_eq!(empty.staged_entries, 0);
    assert_eq!(empty.manual_entries, 0);
    assert_eq!(empty.imported_entries, 0);
    assert_eq!(empty.suggested_entries, 0);
    assert_eq!(empty.active_rules, 0);

    // 1. Active enabled manual entry with 2 distinct spoken forms
    let a1 = store.stage_candidate(
        vec!["kuber netties".to_string(), "k8s".to_string()],
        "Kubernetes".to_string(),
        EntrySource::Manual,
    );
    assert!(store.approve(&a1));

    // 2. Active enabled imported entry with 1 shadowed duplicate spoken form + 1 unique spoken form
    let a2 = store.stage_candidate(
        vec!["K8S".to_string(), "post gres".to_string()],
        "PostgreSQL".to_string(),
        EntrySource::Imported,
    );
    assert!(store.approve(&a2));

    // 3. Active disabled manual entry -> does NOT contribute to active_rules
    let a3 = store.stage_candidate(
        vec!["graph ql".to_string()],
        "GraphQL".to_string(),
        EntrySource::Manual,
    );
    assert!(store.approve(&a3));
    assert!(store.set_enabled(&a3, false));

    // 4. Staged suggested entry -> does NOT contribute to active_rules (ADR-003)
    let _s1 = store.stage_candidate(
        vec!["kube ctl".to_string()],
        "kubectl".to_string(),
        EntrySource::Suggested,
    );

    let stats = store.stats();
    let compiled = CompiledDictionary::compile(store.entries()).expect("compile");
    assert_eq!(stats.total_entries, 4);
    assert_eq!(stats.active_entries, 3);
    assert_eq!(stats.active_enabled_entries, 2);
    assert_eq!(stats.active_disabled_entries, 1);
    assert_eq!(stats.staged_entries, 1);
    assert_eq!(stats.manual_entries, 2);
    assert_eq!(stats.imported_entries, 1);
    assert_eq!(stats.suggested_entries, 1);
    // "kuber netties", "k8s", "post gres" = 3 unique active rules ("K8S" shadowed)
    assert_eq!(stats.active_rules, 3);
    assert_eq!(stats.active_rules, compiled.rule_count());
}
