use pellin_core::dictionary::{
    DictionaryEntry, DictionaryStore, EntrySource, EntryStatus, LiveDictionary,
};
use pellin_core::postprocess::{postprocess_transcript, PostprocessOptions};

fn dictionary_with_pellin() -> LiveDictionary {
    let mut store = DictionaryStore::new();
    let id = store.stage_candidate(
        vec!["pell in".to_string()],
        "Pellin".to_string(),
        EntrySource::Manual,
    );
    assert!(store.approve(&id));
    LiveDictionary::try_new(&store).expect("compile dictionary")
}

#[test]
fn verbatim_default_preserves_fillers_and_applies_live_dictionary() {
    let live = dictionary_with_pellin();
    let out = postprocess_transcript(
        "um ship pell in in three minutes",
        &live,
        PostprocessOptions::default(),
    );
    assert!(!out.cleanup_applied);
    assert_eq!(out.text, "um ship Pellin in three minutes");
}

#[test]
fn cleanup_opt_in_cleans_non_ai_app_and_preserves_dictionary_precedence() {
    let live = dictionary_with_pellin();
    let out = postprocess_transcript(
        "um ship ship pell in today",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: false,
        },
    );
    assert!(out.cleanup_applied);
    assert_eq!(out.text, "Ship Pellin today.");
}

#[test]
fn ai_app_always_blocks_cleanup_even_when_opted_in() {
    let live = dictionary_with_pellin();
    let out = postprocess_transcript(
        "um ship ship pell in today",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: true,
        },
    );
    assert!(!out.cleanup_applied);
    assert_eq!(out.text, "um ship ship Pellin today");
}

#[test]
fn all_filler_transcript_with_cleanup_returns_empty_string() {
    let live = dictionary_with_pellin();
    let out = postprocess_transcript(
        "um uh er",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: false,
        },
    );
    assert!(out.cleanup_applied);
    assert!(out.text.trim().is_empty());
}

#[test]
fn whitespace_only_input_stays_blank_in_verbatim_and_cleanup_modes() {
    let live = dictionary_with_pellin();
    let verbatim = postprocess_transcript("   \t\n  ", &live, PostprocessOptions::default());
    assert!(!verbatim.cleanup_applied);
    assert!(verbatim.text.trim().is_empty());

    let cleaned = postprocess_transcript(
        "   \t\n  ",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: false,
        },
    );
    assert!(cleaned.cleanup_applied);
    assert!(cleaned.text.trim().is_empty());
}

#[test]
fn cleanup_sentence_capitalization_precedes_case_sensitive_dictionary_lookup() {
    let mut store = DictionaryStore::new();
    store.add_entry(DictionaryEntry {
        id: "cs-pellin".to_string(),
        spoken: vec!["pellin".to_string()],
        written: "PellinOS".to_string(),
        case_sensitive: true,
        whole_word: true,
        enabled: true,
        status: EntryStatus::Active,
        source: EntrySource::Manual,
    });
    store.add_entry(DictionaryEntry {
        id: "ci-ferrite".to_string(),
        spoken: vec!["ferrite".to_string()],
        written: "FerriteERP".to_string(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: EntryStatus::Active,
        source: EntrySource::Manual,
    });
    let live = LiveDictionary::try_new(&store).expect("compile dictionary");

    // Verbatim mode leaves "pellin" lowercase so the case-sensitive rule matches.
    let verbatim = postprocess_transcript("pellin rocks", &live, PostprocessOptions::default());
    assert_eq!(verbatim.text, "PellinOS rocks");

    // Cleanup runs first, capitalizing sentence-start "pellin" -> "Pellin", so the
    // lowercase case-sensitive rule no longer matches, while case-insensitive "ferrite" still matches.
    let cleaned_cs = postprocess_transcript(
        "pellin rocks",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: false,
        },
    );
    assert_eq!(cleaned_cs.text, "Pellin rocks.");

    let cleaned_ci = postprocess_transcript(
        "ferrite rocks",
        &live,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: false,
        },
    );
    assert_eq!(cleaned_ci.text, "FerriteERP rocks.");
}

#[test]
fn postprocess_with_snippets_expands_in_verbatim_and_ai_apps_after_dictionary() {
    use pellin_core::postprocess::postprocess_transcript_with_snippets;
    use pellin_core::snippets::{LiveSnippets, SnippetStore};

    let live_dict = dictionary_with_pellin();
    let mut snip_store = SnippetStore::new();
    snip_store
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add repo snippet");
    snip_store
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add sign off");
    let live_snippets = LiveSnippets::try_new(&snip_store).expect("compile snippets");

    // Dictionary turns "pell in" -> "Pellin", then snippet expands "Pellin repo" -> URL
    // Even inside an AI app (cleanup blocked!), explicit user snippets still expand!
    let out = postprocess_transcript_with_snippets(
        "um check pell in repo please sign off",
        &live_dict,
        &live_snippets,
        PostprocessOptions {
            cleanup_opt_in: true,
            target_is_ai_app: true,
        },
    );
    assert!(!out.cleanup_applied);
    assert_eq!(out.snippets_expanded, 2);
    assert_eq!(
        out.text,
        "um check https://github.com/joenayer/pellin please Best,\nJoel"
    );
}
