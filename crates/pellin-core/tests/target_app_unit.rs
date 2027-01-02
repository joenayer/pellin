use pellin_core::dictionary::{DictionaryStore, EntrySource, LiveDictionary};
use pellin_core::postprocess::{postprocess_transcript, PostprocessOptions};
use pellin_core::target_app::{classify_target_app, is_ai_app, TargetAppClass, TargetAppContext};

#[test]
fn android_ai_packages_classify_as_ai_assistant_and_non_ai_as_standard() {
    for pkg in [
        "com.openai.chatgpt",
        "com.anthropic.claude",
        "com.google.android.apps.bard",
        "ai.perplexity.app.android",
        "com.deepseek.chat",
        "com.poe.android",
        "ai.x.grok",
        "com.microsoft.copilot",
        "  COM.ANTHROPIC.CLAUDE  ",
    ] {
        let ctx = TargetAppContext::android_package(pkg);
        assert_eq!(
            classify_target_app(&ctx),
            TargetAppClass::AiAssistant,
            "expected AI assistant for Android package {pkg}"
        );
        assert!(is_ai_app(&ctx));
    }

    for pkg in [
        "com.whatsapp",
        "com.google.android.gm",
        "com.slack",
        "org.telegram.messenger",
        "",
        "   ",
    ] {
        let ctx = TargetAppContext::android_package(pkg);
        assert_eq!(
            classify_target_app(&ctx),
            TargetAppClass::Standard,
            "expected Standard for Android package {pkg}"
        );
        assert!(!is_ai_app(&ctx));
    }
}

#[test]
fn desktop_exe_paths_and_wm_classes_classify_accurately() {
    for app_id in [
        r"C:\Users\joel\AppData\Local\Programs\Cursor\Cursor.exe",
        r"C:\Users\joel\AppData\Local\AnthropicClaude\Claude.exe",
        "/Applications/Claude.app",
        "/Applications/Cursor.app",
        "/usr/bin/chatgpt",
        "windsurf.desktop",
        "com.anthropic.claude.desktop",
        "com.anthropic.claudefordesktop",
        "LM-Studio.exe",
    ] {
        let ctx = TargetAppContext::desktop(Some(app_id), None);
        assert!(
            is_ai_app(&ctx),
            "expected AI assistant for desktop {app_id}"
        );
    }

    for app_id in [
        r"C:\Windows\System32\notepad.exe",
        "/usr/bin/firefox",
        "org.gnome.TextEditor",
        "slack.exe",
        "code.exe",
    ] {
        let ctx = TargetAppContext::desktop(Some(app_id), Some("Quarterly Report - Notepad"));
        assert!(!is_ai_app(&ctx), "expected Standard for desktop {app_id}");
    }
}

#[test]
fn browser_titles_detect_ai_tabs_without_substring_false_positives() {
    for title in [
        "ChatGPT - Google Chrome",
        "Claude - Mozilla Firefox",
        "Claude — Café Notes",
        "Google Gemini — Chromium",
        "Gemini - Google Chrome",
        "Gemini · Google Chrome",
        "Perplexity - Brave",
        "GitHub Copilot Chat - Visual Studio Code",
        "DeepSeek - Google Chrome",
        "Grok - X",
        "NotebookLM - Google Chrome",
        "main.rs - pellin - Cursor",
    ] {
        let ctx = TargetAppContext::desktop(Some("chrome.exe"), Some(title));
        assert!(is_ai_app(&ctx), "expected AI assistant for title {title}");
    }

    for title in [
        "Claudette's Bakery Menu - Google Chrome",
        "Claudé Café - Google Chrome",
        "CSS cursor property - MDN Web Docs - Firefox",
        "Poems by Edgar Allan Poe - Wikipedia",
        "Grokking Algorithms PDF - Chrome",
        "OpenAI announces new API pricing - TechCrunch",
        "Anthropic research paper - Blog",
        "Inbox (4) - Gmail - Google Chrome",
        "Slack | #engineering",
    ] {
        let ctx = TargetAppContext::desktop(Some("chrome.exe"), Some(title));
        assert!(
            !is_ai_app(&ctx),
            "expected Standard (no false positive) for title {title}"
        );
    }
}

#[test]
fn postprocess_options_for_target_app_blocks_cleanup_in_ai_apps_and_allows_in_standard() {
    let mut store = DictionaryStore::new();
    let id = store.stage_candidate(
        vec!["pell in".to_string()],
        "Pellin".to_string(),
        EntrySource::Manual,
    );
    assert!(store.approve(&id));
    let live = LiveDictionary::try_new(&store).expect("compile dictionary");

    let ai_ctx = TargetAppContext::android_package("com.anthropic.claude");
    let ai_opts = PostprocessOptions::for_target_app(true, &ai_ctx);
    assert!(ai_opts.target_is_ai_app);
    assert!(!ai_opts.cleanup_enabled());
    let ai_out = postprocess_transcript("um ship ship pell in", &live, ai_opts);
    assert_eq!(ai_out.text, "um ship ship Pellin");

    let std_ctx = TargetAppContext::android_package("com.whatsapp");
    let std_opts = PostprocessOptions::for_target_app(true, &std_ctx);
    assert!(!std_opts.target_is_ai_app);
    assert!(std_opts.cleanup_enabled());
    let std_out = postprocess_transcript("um ship ship pell in", &live, std_opts);
    assert_eq!(std_out.text, "Ship Pellin.");
}

#[test]
fn custom_verbatim_apps_lock_cleanup_while_preserving_builtin_ai_invariant() {
    use pellin_core::target_app::{
        is_verbatim_locked_app, normalize_app_id_token, normalize_verbatim_apps,
    };

    assert_eq!(
        normalize_app_id_token("C:\\Program Files\\WezTerm\\WezTerm.EXE"),
        Some("wezterm".to_string())
    );
    assert_eq!(
        normalize_app_id_token("  com.termux  "),
        Some("com.termux".to_string())
    );
    assert_eq!(normalize_app_id_token("   "), None);
    assert_eq!(normalize_app_id_token("bad\napp"), None);

    let normalized = normalize_verbatim_apps(&[
        "WezTerm.exe".to_string(),
        "wezterm".to_string(),
        "com.termux".to_string(),
        "  ".to_string(),
    ]);
    assert_eq!(
        normalized,
        vec!["wezterm".to_string(), "com.termux".to_string()]
    );

    let term = TargetAppContext::desktop(Some("/usr/bin/wezterm"), Some("bash"));
    assert!(!is_ai_app(&term));
    assert!(is_verbatim_locked_app(&term, &normalized));

    let opts = PostprocessOptions::for_target_app_with_verbatim_apps(true, &term, &normalized);
    assert!(opts.target_is_ai_app);
    assert!(!opts.cleanup_enabled());

    // Built-in AI apps stay locked even when custom list is empty
    let ai = TargetAppContext::android_package("com.anthropic.claude");
    assert!(is_verbatim_locked_app(&ai, &[]));

    // Non-matching standard app still allows cleanup when opted in
    let mail = TargetAppContext::desktop(Some("thunderbird.exe"), Some("Inbox"));
    assert!(!is_verbatim_locked_app(&mail, &normalized));
    assert!(
        PostprocessOptions::for_target_app_with_verbatim_apps(true, &mail, &normalized)
            .cleanup_enabled()
    );
}

#[test]
fn evaluate_target_app_policy_reports_builtin_ai_custom_verbatim_and_standard_apps() {
    let custom = vec!["notepad.exe".to_string(), "com.termux".to_string()];

    // 1. Built-in AI app (even with cleanup_opt_in=true) is unconditionally verbatim-locked
    let ai = TargetAppContext::desktop(Some("chrome.exe"), Some("Claude - Google Chrome"));
    let ai_eval = pellin_core::target_app::evaluate_target_app_policy(&ai, &custom, true);
    assert_eq!(
        ai_eval.app_class,
        pellin_core::target_app::TargetAppClass::AiAssistant
    );
    assert_eq!(ai_eval.app_class.as_str(), "ai_assistant");
    assert_eq!(ai_eval.normalized_app_id.as_deref(), Some("chrome"));
    assert!(ai_eval.is_builtin_ai_app);
    assert_eq!(ai_eval.matched_custom_verbatim_app, None);
    assert!(ai_eval.verbatim_locked);
    assert!(ai_eval.cleanup_opt_in);
    assert!(!ai_eval.effective_cleanup);

    // 2. Custom verbatim app is Standard class but verbatim-locked with matched token
    let note = TargetAppContext::desktop(Some("C:\\Windows\\Notepad.exe"), Some("Draft"));
    let note_eval = pellin_core::target_app::evaluate_target_app_policy(&note, &custom, true);
    assert_eq!(
        note_eval.app_class,
        pellin_core::target_app::TargetAppClass::Standard
    );
    assert_eq!(note_eval.app_class.as_str(), "standard");
    assert_eq!(note_eval.normalized_app_id.as_deref(), Some("notepad"));
    assert!(!note_eval.is_builtin_ai_app);
    assert_eq!(
        note_eval.matched_custom_verbatim_app.as_deref(),
        Some("notepad")
    );
    assert!(note_eval.verbatim_locked);
    assert!(!note_eval.effective_cleanup);

    // 3. Standard non-locked app respects cleanup_opt_in
    let mail = TargetAppContext::desktop(Some("thunderbird.exe"), Some("Inbox"));
    let mail_on = pellin_core::target_app::evaluate_target_app_policy(&mail, &custom, true);
    assert!(!mail_on.verbatim_locked);
    assert!(mail_on.effective_cleanup);

    let mail_off = pellin_core::target_app::evaluate_target_app_policy(&mail, &custom, false);
    assert!(!mail_off.verbatim_locked);
    assert!(!mail_off.effective_cleanup);
}

#[test]
fn verbatim_apps_inventory_lists_builtin_rules_and_normalizes_custom_apps() {
    let raw = vec![
        "C:\\Program Files\\Obsidian\\Obsidian.exe".to_string(),
        "obsidian".to_string(),
        "  ".to_string(),
        "com.termux".to_string(),
        "bad\x07app".to_string(),
    ];
    let inv = pellin_core::target_app::verbatim_apps_inventory(&raw);
    assert_eq!(inv.builtin_desktop_app_ids.len(), 21);
    assert_eq!(inv.builtin_android_packages.len(), 10);
    assert_eq!(inv.builtin_title_phrases.len(), 13);
    assert_eq!(inv.builtin_title_exact_segments.len(), 4);
    assert!(inv.builtin_desktop_app_ids.contains(&"claude"));
    assert!(inv.builtin_android_packages.contains(&"com.openai.chatgpt"));
    assert!(inv.builtin_title_phrases.contains(&"google gemini"));
    assert!(inv.builtin_title_exact_segments.contains(&"gemini"));
    assert_eq!(inv.custom_verbatim_apps, vec!["obsidian", "com.termux"]);
    assert_eq!(inv.total_builtin_rules, 48);
    assert_eq!(inv.total_custom_apps, 2);
    assert_eq!(
        inv.max_custom_apps,
        pellin_core::target_app::MAX_VERBATIM_APPS
    );

    // >256 custom entries are bounded to MAX_VERBATIM_APPS (256)
    let over_cap: Vec<String> = (0..300).map(|i| format!("app-{i}.exe")).collect();
    let bounded = pellin_core::target_app::verbatim_apps_inventory(&over_cap);
    assert_eq!(bounded.custom_verbatim_apps.len(), 256);
    assert_eq!(bounded.total_custom_apps, 256);
    assert_eq!(bounded.max_custom_apps, 256);
    assert_eq!(bounded.custom_verbatim_apps[0], "app-0");
    assert_eq!(bounded.custom_verbatim_apps[255], "app-255");
}

#[test]
fn verbatim_apps_export_and_import_txt_round_trips_and_enforces_cap() {
    assert_eq!(pellin_core::target_app::export_verbatim_apps_txt(&[]), "");

    let existing = vec!["Obsidian.exe".to_string()];
    let raw_txt = "\u{feff}# Custom verbatim apps\n\n  C:\\Tools\\Obsidian.exe  \ncom.termux\nCOM.TERMUX\nbad\x07app\nnotion.app\n";
    let (merged, report) = pellin_core::target_app::import_verbatim_apps_txt(&existing, raw_txt);
    assert_eq!(merged, vec!["obsidian", "com.termux", "notion"]);
    assert_eq!(report.added, 2);
    assert_eq!(report.skipped_duplicates, 2);
    assert_eq!(report.skipped_invalid, 1);
    assert_eq!(report.skipped_over_cap, 0);
    assert_eq!(report.total_custom_apps, 3);
    assert_eq!(
        report.max_custom_apps,
        pellin_core::target_app::MAX_VERBATIM_APPS
    );

    let exported = pellin_core::target_app::export_verbatim_apps_txt(&merged);
    assert_eq!(exported, "obsidian\ncom.termux\nnotion\n");

    // Round-trip into empty list is lossless
    let (round_tripped, rt_report) =
        pellin_core::target_app::import_verbatim_apps_txt(&[], &exported);
    assert_eq!(round_tripped, merged);
    assert_eq!(rt_report.added, 3);
    assert_eq!(rt_report.skipped_duplicates, 0);

    // Cap enforcement (>256 unique entries)
    let mut big_lines = String::new();
    for i in 0..270 {
        big_lines.push_str(&format!("app-{i}.exe\n"));
    }
    let (capped, cap_report) = pellin_core::target_app::import_verbatim_apps_txt(&[], &big_lines);
    assert_eq!(capped.len(), 256);
    assert_eq!(cap_report.added, 256);
    assert_eq!(cap_report.skipped_over_cap, 14);
    assert_eq!(cap_report.total_custom_apps, 256);
    assert_eq!(cap_report.max_custom_apps, 256);
}

#[test]
fn workspace_diagnostics_reports_readiness_and_store_counts() {
    use pellin_core::decode::{Engine, EngineAvailability};
    use pellin_core::diagnostics::{
        build_workspace_diagnostics, TakeDiagnosticsSummary, WorkspaceDiagnosticsInput,
    };
    use pellin_core::dictionary::DictionaryStats;
    use pellin_core::snippets::SnippetStats;

    let inv = pellin_core::target_app::verbatim_apps_inventory(&["Obsidian.exe".to_string()]);
    let dict = DictionaryStats {
        total_entries: 3,
        active_entries: 2,
        staged_entries: 1,
        active_enabled_entries: 2,
        active_disabled_entries: 0,
        active_rules: 2,
        manual_entries: 2,
        imported_entries: 0,
        suggested_entries: 1,
    };
    let snips = SnippetStats {
        total_snippets: 2,
        enabled_snippets: 1,
        disabled_snippets: 1,
        active_patterns: 1,
        multiline_snippets: 0,
        total_expansion_bytes: 12,
    };
    let takes = TakeDiagnosticsSummary {
        total_takes: 4,
        orphaned_takes: 1,
        failed_takes: 1,
        total_take_bytes: 8192,
    };

    let missing_engines = vec![
        EngineAvailability {
            engine: Engine::ParakeetV2,
            dir: std::path::PathBuf::new(),
            installed: false,
            missing_files: vec!["encoder-model.int8.onnx"],
        },
        EngineAvailability {
            engine: Engine::CohereTranscribe2Nano,
            dir: std::path::PathBuf::new(),
            installed: false,
            missing_files: vec!["encoder-model.int8.onnx"],
        },
    ];
    let not_ready = build_workspace_diagnostics(&WorkspaceDiagnosticsInput {
        selected_engine: Engine::ParakeetV2,
        engines: &missing_engines,
        cleanup_opt_in: false,
        verbatim_first: true,
        attached_numbers_only: true,
        verbatim_apps: &inv,
        dictionary: &dict,
        snippets: &snips,
        takes,
    });
    assert!(!not_ready.ready_to_dictate);
    assert_eq!(not_ready.selected_engine, "parakeet-v2");
    assert!(!not_ready.selected_engine_installed);
    assert_eq!(not_ready.installed_engines, 0);
    assert_eq!(not_ready.total_engines, 2);
    assert_eq!(not_ready.builtin_verbatim_rules, 48);
    assert_eq!(not_ready.custom_verbatim_apps, 1);
    assert_eq!(not_ready.total_word_entries, 3);
    assert_eq!(not_ready.active_word_rules, 2);
    assert_eq!(not_ready.staged_word_suggestions, 1);
    assert_eq!(not_ready.total_snippets, 2);
    assert_eq!(not_ready.active_snippet_patterns, 1);
    assert_eq!(not_ready.total_takes, 4);
    assert_eq!(not_ready.orphaned_takes, 1);
    assert_eq!(not_ready.failed_takes, 1);
    assert_eq!(not_ready.total_take_bytes, 8192);

    let ready_engines = vec![
        EngineAvailability {
            engine: Engine::ParakeetV2,
            dir: std::path::PathBuf::new(),
            installed: true,
            missing_files: vec![],
        },
        EngineAvailability {
            engine: Engine::CohereTranscribe2Nano,
            dir: std::path::PathBuf::new(),
            installed: false,
            missing_files: vec!["encoder-model.int8.onnx"],
        },
    ];
    let ready = build_workspace_diagnostics(&WorkspaceDiagnosticsInput {
        selected_engine: Engine::ParakeetV2,
        engines: &ready_engines,
        cleanup_opt_in: true,
        verbatim_first: true,
        attached_numbers_only: true,
        verbatim_apps: &inv,
        dictionary: &dict,
        snippets: &snips,
        takes,
    });
    assert!(ready.ready_to_dictate);
    assert!(ready.selected_engine_installed);
    assert_eq!(ready.installed_engines, 1);
    assert!(ready.cleanup_opt_in);
    assert!(ready.verbatim_first);
    assert!(ready.attached_numbers_only);
}
