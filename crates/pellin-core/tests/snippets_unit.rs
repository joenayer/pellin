use std::fs;
use std::io;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use pellin_core::snippets::{
    LiveSnippets, SnippetError, SnippetStore, MAX_SNIPPETS_BYTES, MAX_SNIPPET_EXPANSION_BYTES,
    MAX_SNIPPET_TRIGGER_BYTES,
};

fn unique_temp_dir(label: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("system clock")
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "pellin-snippets-{label}-{}-{nanos}",
        std::process::id()
    ));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn expands_spoken_triggers_case_insensitively_with_word_boundaries() {
    let mut store = SnippetStore::new();
    store
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add calendly");
    store
        .add_snippet("cal", "CAL_SHORT")
        .expect("add short trigger");

    let live = LiveSnippets::try_new(&store).expect("compile snippets");
    assert_eq!(live.pattern_count(), 2);

    // Case-insensitive match + trailing punctuation preserved
    let (out, count) = live.apply_with_stats("Book time via My Calendly.");
    assert_eq!(count, 1);
    assert_eq!(out, "Book time via https://cal.com/joel.");

    // Word boundary prevents partial-word or snake_case mangling
    let (no_match, count_none) = live.apply_with_stats("check the calendar and my_cal today");
    assert_eq!(count_none, 0);
    assert_eq!(no_match, "check the calendar and my_cal today");

    // Standalone short trigger matches on boundaries
    let (short_out, short_count) = live.apply_with_stats("open cal, please");
    assert_eq!(short_count, 1);
    assert_eq!(short_out, "open CAL_SHORT, please");
}

#[test]
fn leftmost_longest_prefers_longer_trigger_and_never_recurses() {
    let mut store = SnippetStore::new();
    store
        .add_snippet("my email", "hello@paperlove.cards")
        .expect("add email");
    store
        .add_snippet("my email signature", "Best,\nJoel\nmy email")
        .expect("add signature");

    let live = LiveSnippets::try_new(&store).expect("compile");
    let (out, count) = live.apply_with_stats("Thanks — my email signature");
    // Longest trigger wins, and "my email" inside the expansion is NOT re-expanded
    assert_eq!(count, 1);
    assert_eq!(out, "Thanks — Best,\nJoel\nmy email");
}

#[test]
fn crud_validation_deduplication_and_hot_reload() {
    let mut store = SnippetStore::new();

    assert_eq!(
        store.add_snippet("   ", "text"),
        Err(SnippetError::EmptyTrigger)
    );
    assert_eq!(
        store.add_snippet("hello", ""),
        Err(SnippetError::EmptyExpansion)
    );
    let big_trigger = "a".repeat(MAX_SNIPPET_TRIGGER_BYTES + 1);
    assert_eq!(
        store.add_snippet(&big_trigger, "ok"),
        Err(SnippetError::TriggerTooLong)
    );
    let big_expansion = "x".repeat(MAX_SNIPPET_EXPANSION_BYTES + 1);
    assert_eq!(
        store.add_snippet("big", &big_expansion),
        Err(SnippetError::ExpansionTooLong)
    );

    let first = store
        .add_snippet("  sign off  ", "Best,\nJoel")
        .expect("add first");
    assert_eq!(first.trigger, "sign off");
    assert!(first.enabled);

    // Duplicate trigger (case-insensitive) rejected
    assert_eq!(
        store.add_snippet("SIGN OFF", "Cheers"),
        Err(SnippetError::DuplicateTrigger)
    );

    let second = store
        .add_snippet("support email", "hello@paperlove.cards")
        .expect("add second");

    // Updating second to collide with first is rejected
    assert_eq!(
        store.update_snippet(&second.id, "Sign Off", "other"),
        Err(SnippetError::DuplicateTrigger)
    );

    // Updating first in place succeeds
    let updated = store
        .update_snippet(&first.id, "sign off", "Warmly,\nJoel")
        .expect("update first");
    assert_eq!(updated.expansion, "Warmly,\nJoel");

    // LiveSnippets hot-reload reflects disable and re-enable
    let live = LiveSnippets::try_new(&store).expect("compile");
    assert_eq!(live.apply("sign off"), "Warmly,\nJoel");

    assert!(store.set_enabled(&first.id, false));
    live.reload(&store).expect("reload disabled");
    assert_eq!(live.apply("sign off"), "sign off");
    assert_eq!(live.apply("support email"), "hello@paperlove.cards");

    assert!(store.remove_snippet(&second.id));
    assert!(!store.remove_snippet("missing-id"));
    live.reload(&store).expect("reload removed");
    assert_eq!(live.pattern_count(), 0);
}

#[test]
fn atomic_save_and_hardened_load_enforce_security_guards() {
    let dir = unique_temp_dir("io");
    let path = dir.join("snippets.json");

    let mut store = SnippetStore::new();
    store
        .add_snippet("shipping address", "123 Main St\nBrooklyn, NY 11201")
        .expect("add address");
    store.save_atomic_json(&path).expect("save atomic json");

    let loaded = SnippetStore::load_json(&path).expect("load json");
    assert_eq!(loaded, store);

    // Reject directory
    let dir_err = SnippetStore::load_json(&dir).expect_err("directory must be rejected");
    assert_eq!(dir_err.kind(), io::ErrorKind::InvalidInput);

    // Reject oversized file
    let big_path = dir.join("oversized.json");
    let f = fs::File::create(&big_path).expect("create oversized");
    f.set_len(MAX_SNIPPETS_BYTES + 1).expect("set len");
    let size_err = SnippetStore::load_json(&big_path).expect_err("oversized must fail");
    assert_eq!(size_err.kind(), io::ErrorKind::InvalidData);

    // Reject symlink on Unix
    #[cfg(unix)]
    {
        use std::os::unix::fs::symlink;
        let link = dir.join("link.json");
        symlink(&path, &link).expect("create symlink");
        let load_err = SnippetStore::load_json(&link).expect_err("symlink load must fail");
        assert_eq!(load_err.kind(), io::ErrorKind::InvalidInput);
        let save_err = store
            .save_atomic_json(&link)
            .expect_err("symlink save must fail");
        assert_eq!(save_err.kind(), io::ErrorKind::InvalidInput);

        // Reject dangling symlink on both load and save
        let dangling = dir.join("dangling.json");
        symlink(dir.join("does-not-exist.json"), &dangling).expect("create dangling symlink");
        let dangling_load =
            SnippetStore::load_json(&dangling).expect_err("dangling symlink load must fail");
        assert_eq!(dangling_load.kind(), io::ErrorKind::InvalidInput);
        let dangling_save = store
            .save_atomic_json(&dangling)
            .expect_err("dangling symlink save must fail");
        assert_eq!(dangling_save.kind(), io::ErrorKind::InvalidInput);
    }

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn leftmost_longest_falls_back_on_rejected_boundary_and_does_not_skip_nested_trigger() {
    let mut store = SnippetStore::new();
    store
        .add_snippet("my email", "hello@paperlove.cards")
        .expect("add short");
    store
        .add_snippet("my email address", "FULL_ADDR")
        .expect("add long");
    store.add_snippet("a b", "AB").expect("add a b");
    store.add_snippet("b", "B_ONLY").expect("add b");

    let live = LiveSnippets::try_new(&store).expect("compile");

    // "my email address" fails right boundary on "addresses", so shorter "my email" must match.
    let (out1, count1) = live.apply_with_stats("send to my email addresses");
    assert_eq!(count1, 1);
    assert_eq!(out1, "send to hello@paperlove.cards addresses");

    // "a b" fails left boundary on "xa b", so advancing 1 char must still match "b".
    let (out2, count2) = live.apply_with_stats("xa b");
    assert_eq!(count2, 1);
    assert_eq!(out2, "xa B_ONLY");
}

#[test]
fn save_atomic_json_rejects_payload_exceeding_max_snippets_bytes() {
    let dir = unique_temp_dir("oversized-save");
    let path = dir.join("too-big.json");

    let mut store = SnippetStore::new();
    let max_body = "x".repeat(MAX_SNIPPET_EXPANSION_BYTES);
    // 265 * 16 KiB > 4 MiB (MAX_SNIPPETS_BYTES)
    for i in 0..265 {
        store
            .add_snippet(&format!("trigger-{i}"), &max_body)
            .expect("add entry");
    }

    let err = store
        .save_atomic_json(&path)
        .expect_err("oversized save must be rejected");
    assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    assert!(!path.exists(), "oversized file must not be written");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn load_json_rejects_invalid_hand_edited_entries() {
    let dir = unique_temp_dir("invalid-load");
    let oversized_trigger = "t".repeat(MAX_SNIPPET_TRIGGER_BYTES + 1);
    let oversized_expansion = "e".repeat(MAX_SNIPPET_EXPANSION_BYTES + 1);

    let cases: [(&str, String); 6] = [
        (
            "empty_trigger.json",
            r#"{"entries":[{"id":"s1","trigger":"   ","expansion":"ok","enabled":true}]}"#
                .to_string(),
        ),
        (
            "empty_expansion.json",
            r#"{"entries":[{"id":"s1","trigger":"hi","expansion":"","enabled":true}]}"#.to_string(),
        ),
        (
            "oversized_trigger.json",
            format!(
                r#"{{"entries":[{{"id":"s1","trigger":"{oversized_trigger}","expansion":"ok","enabled":true}}]}}"#
            ),
        ),
        (
            "oversized_expansion.json",
            format!(
                r#"{{"entries":[{{"id":"s1","trigger":"hi","expansion":"{oversized_expansion}","enabled":true}}]}}"#
            ),
        ),
        (
            "duplicate_trigger.json",
            r#"{"entries":[{"id":"s1","trigger":"Sign Off","expansion":"A","enabled":true},{"id":"s2","trigger":"sign off","expansion":"B","enabled":true}]}"#
                .to_string(),
        ),
        (
            "duplicate_id.json",
            r#"{"entries":[{"id":"dup","trigger":"one","expansion":"A","enabled":true},{"id":"dup","trigger":"two","expansion":"B","enabled":true}]}"#
                .to_string(),
        ),
    ];

    for (name, body) in cases {
        let p = dir.join(name);
        fs::write(&p, body).expect("write fixture");
        let err =
            SnippetStore::load_json(&p).expect_err(&format!("fixture {name} must fail validation"));
        assert_eq!(err.kind(), io::ErrorKind::InvalidData, "case {name}");
    }

    // Empty id is also rejected
    let empty_id_path = dir.join("empty_id.json");
    fs::write(
        &empty_id_path,
        r#"{"entries":[{"id":"   ","trigger":"hi","expansion":"ok","enabled":true}]}"#,
    )
    .expect("write empty_id fixture");
    let err = SnippetStore::load_json(&empty_id_path).expect_err("empty id must fail");
    assert_eq!(err.kind(), io::ErrorKind::InvalidData);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn import_and_export_snippets_txt_roundtrip_multiline_dedup_and_disabled() {
    let mut store = SnippetStore::new();
    let sample = concat!(
        "# Portable voice snippets\n",
        "\n",
        "my calendly -> https://cal.com/joel\n",
        "sign off -> Best,\\nJoel\\t(Pellin)\n",
        "backslash -> C:\\\\Users\\\\joel\n",
        "MY CALENDLY -> https://duplicate.example\n",
        "invalid line without arrow\n",
        "   -> empty trigger\n",
        "empty expansion ->   \n",
    );
    let added = store.import_snippets_txt(sample, true);
    assert_eq!(added, 3);
    assert_eq!(store.entries().len(), 3);
    assert_eq!(store.entries()[1].expansion, "Best,\nJoel\t(Pellin)");
    assert_eq!(store.entries()[2].expansion, r"C:\Users\joel");

    // Disabled import does not appear in export_snippets_txt
    let disabled_added = store.import_snippets_txt("secret note -> hidden\n", false);
    assert_eq!(disabled_added, 1);
    assert!(!store.entries()[3].enabled);

    let exported = store.export_snippets_txt();
    assert!(exported.contains("my calendly -> https://cal.com/joel\n"));
    assert!(exported.contains("sign off -> Best,\\nJoel\\t(Pellin)\n"));
    assert!(exported.contains("backslash -> C:\\\\Users\\\\joel\n"));
    assert!(!exported.contains("secret note"));

    // Round-trip exported text into a fresh store
    let mut reloaded = SnippetStore::new();
    assert_eq!(reloaded.import_snippets_txt(&exported, true), 3);
    assert_eq!(reloaded.entries()[1].expansion, "Best,\nJoel\t(Pellin)");
    assert_eq!(reloaded.entries()[2].expansion, r"C:\Users\joel");
}

#[test]
fn search_snippets_filters_by_query_unicode_enabled_and_limit() {
    let mut store = SnippetStore::new();
    assert!(store.search_snippets("cal", None, None).is_empty());

    let e1 = store
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = store
        .add_snippet("café order", "Oat latte with extra espresso")
        .expect("add e2");
    let e3 = store
        .add_snippet("secret note", "hidden vault expansion")
        .expect("add e3");
    assert!(store.set_enabled(&e3.id, false));

    // Empty / whitespace-only query returns all entries in insertion order
    assert_eq!(store.search_snippets("", None, None).len(), 3);
    assert_eq!(store.search_snippets("   \t ", None, None).len(), 3);

    // Trimmed case-insensitive match over trigger, expansion, and id (including Unicode)
    let by_trigger = store.search_snippets("  CALENDLY  ", None, None);
    assert_eq!(by_trigger.len(), 1);
    assert_eq!(by_trigger[0].id, e1.id);

    let by_unicode = store.search_snippets("CAFÉ", Some(true), None);
    assert_eq!(by_unicode.len(), 1);
    assert_eq!(by_unicode[0].id, e2.id);

    let by_expansion = store.search_snippets("ESPRESSO", Some(true), None);
    assert_eq!(by_expansion.len(), 1);
    assert_eq!(by_expansion[0].id, e2.id);

    let by_id = store.search_snippets(&e1.id.to_uppercase(), None, None);
    assert_eq!(by_id.len(), 1);
    assert_eq!(by_id[0].id, e1.id);

    // Enabled / disabled filter
    let enabled_only = store.search_snippets("", Some(true), None);
    assert_eq!(enabled_only.len(), 2);
    assert!(enabled_only.iter().all(|e| e.enabled));

    let disabled_only = store.search_snippets("vault", Some(false), None);
    assert_eq!(disabled_only.len(), 1);
    assert_eq!(disabled_only[0].id, e3.id);
    assert!(store.search_snippets("vault", Some(true), None).is_empty());

    // Limit handling (Some(0) => empty, Some(1) => first match)
    assert!(store.search_snippets("", None, Some(0)).is_empty());
    let limited = store.search_snippets("", Some(true), Some(1));
    assert_eq!(limited.len(), 1);
    assert_eq!(limited[0].id, e1.id);
}

#[test]
fn set_all_enabled_toggles_only_changed_entries_and_is_idempotent() {
    let mut store = SnippetStore::new();
    // Empty store is a no-op
    assert!(store.set_all_enabled(false).is_empty());
    assert!(store.set_all_enabled(true).is_empty());

    let e1 = store
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = store.add_snippet("sign off", "Best, Joel").expect("add e2");
    let e3 = store
        .add_snippet("support email", "help@example.com")
        .expect("add e3");
    assert!(store.set_enabled(&e2.id, false));

    // Disabling all only returns the two currently enabled entries in entry order
    let disabled = store.set_all_enabled(false);
    assert_eq!(disabled, vec![e1.id.clone(), e3.id.clone()]);
    assert!(store.entries().iter().all(|e| !e.enabled));

    // Second disable-all is a pure idempotent no-op
    assert!(store.set_all_enabled(false).is_empty());

    // Enabling all returns all three entries in entry order
    let enabled = store.set_all_enabled(true);
    assert_eq!(enabled, vec![e1.id.clone(), e2.id.clone(), e3.id.clone()]);
    assert!(store.entries().iter().all(|e| e.enabled));

    // Second enable-all is a pure idempotent no-op
    assert!(store.set_all_enabled(true).is_empty());
}

#[test]
fn clear_snippets_filters_by_enabled_preserves_order_and_is_idempotent() {
    let mut store = SnippetStore::new();
    // Empty store is a no-op across all filters
    assert!(store.clear_snippets(None).is_empty());
    assert!(store.clear_snippets(Some(true)).is_empty());
    assert!(store.clear_snippets(Some(false)).is_empty());

    let e1 = store
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = store.add_snippet("sign off", "Best, Joel").expect("add e2");
    let e3 = store
        .add_snippet("support email", "help@example.com")
        .expect("add e3");
    let e4 = store
        .add_snippet("office addr", "123 Main St")
        .expect("add e4");
    assert!(store.set_enabled(&e2.id, false));
    assert!(store.set_enabled(&e4.id, false));

    // Clear disabled only -> removes e2 and e4 in original entry order
    let cleared_disabled = store.clear_snippets(Some(false));
    assert_eq!(cleared_disabled, vec![e2.id.clone(), e4.id.clone()]);
    assert_eq!(store.entries().len(), 2);
    assert_eq!(store.entries()[0].id, e1.id);
    assert_eq!(store.entries()[1].id, e3.id);

    // Repeated clear disabled is a pure no-op
    assert!(store.clear_snippets(Some(false)).is_empty());

    // Clear enabled only -> removes e1 and e3 in original entry order
    let cleared_enabled = store.clear_snippets(Some(true));
    assert_eq!(cleared_enabled, vec![e1.id.clone(), e3.id.clone()]);
    assert!(store.entries().is_empty());

    // Re-seed mixed entries and clear all (None)
    let e5 = store.add_snippet("alpha", "A").expect("add e5");
    let e6 = store.add_snippet("beta", "B").expect("add e6");
    assert!(store.set_enabled(&e6.id, false));
    let cleared_all = store.clear_snippets(None);
    assert_eq!(cleared_all, vec![e5.id.clone(), e6.id.clone()]);
    assert!(store.entries().is_empty());
    assert!(store.clear_snippets(None).is_empty());
}

#[test]
fn snippet_store_stats_counts_enabled_multiline_bytes_and_compiled_patterns() {
    let mut store = SnippetStore::new();
    let empty = store.stats();
    assert_eq!(empty.total_snippets, 0);
    assert_eq!(empty.enabled_snippets, 0);
    assert_eq!(empty.disabled_snippets, 0);
    assert_eq!(empty.active_patterns, 0);
    assert_eq!(empty.multiline_snippets, 0);
    assert_eq!(empty.total_expansion_bytes, 0);
    assert_eq!(
        empty.active_patterns,
        store.compile().expect("compile empty").pattern_count()
    );

    let e1 = store
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = store
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add e2");
    let e3 = store
        .add_snippet("office addr", "123 Main St\nSuite 400")
        .expect("add e3");
    assert!(store.set_enabled(&e3.id, false));
    let _ = (&e1, &e2);

    // Total bytes: "https://cal.com/joel" (20) + "Best,\nJoel" (10) + "123 Main St\nSuite 400" (21) = 51
    let stats = store.stats();
    assert_eq!(stats.total_snippets, 3);
    assert_eq!(stats.enabled_snippets, 2);
    assert_eq!(stats.disabled_snippets, 1);
    assert_eq!(stats.active_patterns, 2);
    assert_eq!(stats.multiline_snippets, 2);
    assert_eq!(stats.total_expansion_bytes, 51);
    assert_eq!(
        stats.active_patterns,
        store.compile().expect("compile populated").pattern_count()
    );
}
