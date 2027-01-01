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
