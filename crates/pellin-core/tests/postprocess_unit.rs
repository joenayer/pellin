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

#[test]
fn trace_postprocess_with_snippets_reports_stages_policy_and_matches_production() {
    use pellin_core::postprocess::{
        postprocess_transcript_with_snippets, trace_postprocess_with_snippets, PostprocessTrace,
    };
    use pellin_core::snippets::{LiveSnippets, SnippetStore};
    use pellin_core::target_app::{TargetAppClass, TargetAppContext};

    let live_dict = dictionary_with_pellin();
    let mut snip_store = SnippetStore::new();
    snip_store
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add repo snippet");
    snip_store
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add sign off");
    let live_snippets = LiveSnippets::try_new(&snip_store).expect("compile snippets");
    let custom_verbatim = vec!["notepad.exe".to_string()];

    // 1. Standard app with cleanup_opt_in = true runs all 3 stages
    let standard = TargetAppContext::desktop(Some("slack.exe"), Some("Slack"));
    let trace: PostprocessTrace = trace_postprocess_with_snippets(
        "um check pell in repo please sign off",
        &live_dict,
        &live_snippets,
        true,
        &standard,
        &custom_verbatim,
    );
    let prod = postprocess_transcript_with_snippets(
        "um check pell in repo please sign off",
        &live_dict,
        &live_snippets,
        PostprocessOptions::for_target_app_with_verbatim_apps(true, &standard, &custom_verbatim),
    );
    assert_eq!(trace.raw, "um check pell in repo please sign off");
    assert_eq!(trace.after_cleanup, "Check pell in repo please sign off.");
    assert_eq!(trace.after_dictionary, "Check Pellin repo please sign off.");
    assert_eq!(
        trace.text,
        "Check https://github.com/joenayer/pellin please Best,\nJoel."
    );
    assert_eq!(trace.text, prod.text);
    assert!(trace.cleanup_applied);
    assert!(trace.cleanup_changed);
    assert!(trace.dictionary_changed);
    assert_eq!(trace.snippets_expanded, 2);
    assert_eq!(trace.active_rules, live_dict.rule_count());
    assert_eq!(trace.active_snippets, 2);
    assert_eq!(trace.policy.app_class, TargetAppClass::Standard);
    assert!(!trace.policy.verbatim_locked);
    assert!(trace.policy.effective_cleanup);

    // 2. Custom verbatim app blocks cleanup while dictionary + snippets still run
    let custom = TargetAppContext::desktop(Some("Notepad.exe"), None);
    let custom_trace = trace_postprocess_with_snippets(
        "um check pell in repo",
        &live_dict,
        &live_snippets,
        true,
        &custom,
        &custom_verbatim,
    );
    assert!(!custom_trace.cleanup_applied);
    assert!(!custom_trace.cleanup_changed);
    assert!(custom_trace.dictionary_changed);
    assert_eq!(custom_trace.after_cleanup, "um check pell in repo");
    assert_eq!(custom_trace.after_dictionary, "um check Pellin repo");
    assert_eq!(
        custom_trace.text,
        "um check https://github.com/joenayer/pellin"
    );
    assert_eq!(custom_trace.snippets_expanded, 1);
    assert!(custom_trace.policy.verbatim_locked);
    assert!(!custom_trace.policy.is_builtin_ai_app);
    assert_eq!(
        custom_trace.policy.matched_custom_verbatim_app.as_deref(),
        Some("notepad")
    );

    // 3. Built-in AI app unconditionally blocks cleanup
    let ai = TargetAppContext::desktop(Some("Claude.exe"), Some("Claude"));
    let ai_trace = trace_postprocess_with_snippets(
        "um hello world",
        &live_dict,
        &live_snippets,
        true,
        &ai,
        &custom_verbatim,
    );
    assert!(!ai_trace.cleanup_applied);
    assert!(!ai_trace.cleanup_changed);
    assert!(!ai_trace.dictionary_changed);
    assert_eq!(ai_trace.snippets_expanded, 0);
    assert_eq!(ai_trace.text, "um hello world");
    assert!(ai_trace.policy.is_builtin_ai_app);
    assert!(ai_trace.policy.verbatim_locked);
    assert_eq!(ai_trace.policy.app_class, TargetAppClass::AiAssistant);
}
