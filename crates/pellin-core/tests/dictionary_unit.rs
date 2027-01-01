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
