//! Deterministic target-application classifier for ADR-004 AI-app protection.
//!
//! Standing invariant (ADR-004): AI chat and coding assistants ALWAYS receive
//! zero cleanup, even when the user opts into rule-based cleanup for other apps.
//! Sharing this classifier in `pellin-core` guarantees Windows (`.exe` / window
//! title), Linux (`app_id` / `WM_CLASS` / title), and Android (`packageName`)
//! apply identical rules with zero regex or runtime-allocation overhead.

/// Metadata describing the currently focused destination application.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct TargetAppContext {
    /// Executable name/path (Windows), `app_id`/`WM_CLASS` (Linux), or package name (Android).
    pub app_id: Option<String>,
    /// Active window or browser tab title, when available on desktop platforms.
    pub window_title: Option<String>,
}

impl TargetAppContext {
    /// Builds a desktop target context from an optional executable/app ID and window title.
    #[must_use]
    pub fn desktop(app_id: Option<&str>, window_title: Option<&str>) -> Self {
        Self {
            app_id: app_id
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string),
            window_title: window_title
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string),
        }
    }

    /// Builds an Android target context from `EditorInfo.packageName`.
    #[must_use]
    pub fn android_package(package_name: &str) -> Self {
        let trimmed = package_name.trim();
        Self {
            app_id: (!trimmed.is_empty()).then(|| trimmed.to_string()),
            window_title: None,
        }
    }
}

/// Classification of the destination application for ADR-004 cleanup gating.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TargetAppClass {
    /// AI chat or coding assistant — cleanup is unconditionally blocked.
    AiAssistant,
    /// Standard desktop or mobile application — respects user `cleanup_opt_in`.
    Standard,
}

impl TargetAppClass {
    /// Stable wire/JSON identifier for this classification.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AiAssistant => "ai_assistant",
            Self::Standard => "standard",
        }
    }
}

/// Diagnostic snapshot explaining why a target application is verbatim-locked or eligible
/// for optional cleanup under ADR-004 and user-configured custom verbatim apps.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TargetAppPolicyEvaluation {
    /// Built-in ADR-004 classification (`ai_assistant` vs `standard`).
    pub app_class: TargetAppClass,
    /// Canonical lowercase app/package token derived from `ctx.app_id`, if valid.
    pub normalized_app_id: Option<String>,
    /// `true` when matched by the built-in ADR-004 AI assistant classifier.
    pub is_builtin_ai_app: bool,
    /// Canonical custom verbatim app token that matched `ctx.app_id`, if any.
    pub matched_custom_verbatim_app: Option<String>,
    /// `true` when automatic cleanup is blocked (built-in AI app or custom verbatim app).
    pub verbatim_locked: bool,
    /// Configured `cleanup_opt_in` preference evaluated against this target.
    pub cleanup_opt_in: bool,
    /// Effective cleanup decision (`cleanup_opt_in && !verbatim_locked`).
    pub effective_cleanup: bool,
}

/// Complete read-only inventory of built-in ADR-004 verbatim rules and user-configured
/// custom verbatim-locked application identifiers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VerbatimAppsInventory {
    /// Built-in desktop executable / `app_id` tokens unconditionally locked to verbatim.
    pub builtin_desktop_app_ids: Vec<&'static str>,
    /// Built-in Android `packageName` tokens unconditionally locked to verbatim.
    pub builtin_android_packages: Vec<&'static str>,
    /// Built-in desktop window/tab title word-boundary phrases locked to verbatim.
    pub builtin_title_phrases: Vec<&'static str>,
    /// Built-in exact separator-delimited title segments locked to verbatim.
    pub builtin_title_exact_segments: Vec<&'static str>,
    /// User-configured custom verbatim-locked app tokens (normalized, deduplicated, bounded).
    pub custom_verbatim_apps: Vec<String>,
    /// Total count of built-in ADR-004 matching rules across all four rule categories.
    pub total_builtin_rules: usize,
    /// Total count of normalized user-configured custom verbatim-locked app tokens.
    pub total_custom_apps: usize,
    /// Maximum number of custom verbatim-locked app tokens permitted (`MAX_VERBATIM_APPS`).
    pub max_custom_apps: usize,
}

const ANDROID_AI_PACKAGES: &[&str] = &[
    "com.openai.chatgpt",
    "com.anthropic.claude",
    "com.google.android.apps.bard",
    "ai.perplexity.app.android",
    "com.deepseek.chat",
    "com.poe.android",
    "ai.x.grok",
    "com.microsoft.copilot",
    "ai.mistral.chat",
    "com.character.ai",
];

const DESKTOP_AI_APP_IDS: &[&str] = &[
    "chatgpt",
    "claude",
    "cursor",
    "windsurf",
    "perplexity",
    "poe",
    "grok",
    "deepseek",
    "copilot",
    "lmstudio",
    "lm-studio",
    "jan",
    "ollama",
    "codex",
    "zed-ai",
    "t3code",
    "t3-code",
    "com.anthropic.claudefordesktop",
    "com.openai.chat",
    "com.todesktop.230313mzl4w4u92",
    "ai.perplexity.comet",
];

/// Unmistakable AI assistant tokens matched on ASCII alphanumeric word boundaries
/// inside desktop window or browser tab titles.
const TITLE_AI_WORD_PHRASES: &[&str] = &[
    "chatgpt",
    "claude",
    "google gemini",
    "perplexity",
    "deepseek",
    "github copilot",
    "microsoft copilot",
    "grok",
    "mistral",
    "le chat",
    "notebooklm",
    "poe.com",
    "windsurf",
];

/// Exact title-segment names for ambiguous short AI app names (`Gemini`, `Cursor`, `Poe`, `Copilot`).
/// Matched only when an entire separator-delimited segment (` - `, ` | `, ` — `, ` – `, ` · `)
/// equals the token, so `"Gemini - Google Chrome"` and `"main.rs - Cursor"` match while
/// `"CSS cursor property - MDN"` and `"Poems by Edgar Allan Poe - Wikipedia"` do not.
const TITLE_AI_EXACT_SEGMENTS: &[&str] = &["gemini", "cursor", "copilot", "poe"];

/// Classifies the target application according to ADR-004.
#[must_use]
pub fn classify_target_app(ctx: &TargetAppContext) -> TargetAppClass {
    if is_ai_app(ctx) {
        TargetAppClass::AiAssistant
    } else {
        TargetAppClass::Standard
    }
}

/// Maximum number of user-configured custom verbatim-locked app tokens.
pub const MAX_VERBATIM_APPS: usize = 256;

/// Maximum UTF-8 byte length of a single custom verbatim-locked app token.
pub const MAX_APP_ID_TOKEN_BYTES: usize = 128;

/// Maximum byte size accepted when importing a plain-text custom verbatim-apps list (64 KiB).
pub const MAX_VERBATIM_APPS_IMPORT_BYTES: u64 = 64 * 1024;

/// Summary counts produced when importing a plain-text custom verbatim-apps list.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VerbatimAppsImportReport {
    /// Number of newly added unique custom verbatim-locked app tokens.
    pub added: usize,
    /// Number of valid lines skipped because they already existed or repeated in the import.
    pub skipped_duplicates: usize,
    /// Number of non-empty, non-comment lines rejected by [`normalize_app_id_token`].
    pub skipped_invalid: usize,
    /// Number of new valid tokens skipped because [`MAX_VERBATIM_APPS`] was reached.
    pub skipped_over_cap: usize,
    /// Total count of custom verbatim-locked apps after the import.
    pub total_custom_apps: usize,
    /// Maximum number of custom verbatim-locked app tokens permitted (`MAX_VERBATIM_APPS`).
    pub max_custom_apps: usize,
}

/// Normalizes an application identifier (Windows `.exe` path, Linux `app_id`/`.desktop`,
/// macOS `.app`, or Android `packageName`) into a canonical lowercase token.
///
/// Returns `None` when the input is blank, contains control characters, or exceeds
/// [`MAX_APP_ID_TOKEN_BYTES`].
#[must_use]
pub fn normalize_app_id_token(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_end_matches(['/', '\\']);
    if trimmed.is_empty() || trimmed.chars().any(char::is_control) {
        return None;
    }
    let lowered = trimmed.to_ascii_lowercase();
    let basename = lowered
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(lowered.as_str());
    let stem = basename
        .strip_suffix(".exe")
        .or_else(|| basename.strip_suffix(".desktop"))
        .or_else(|| basename.strip_suffix(".app"))
        .unwrap_or(basename);
    (!stem.is_empty() && stem.len() <= MAX_APP_ID_TOKEN_BYTES).then(|| stem.to_string())
}

/// Normalizes, deduplicates (preserving first-seen order), and bounds a list of
/// user-configured verbatim-locked application identifiers to [`MAX_VERBATIM_APPS`].
#[must_use]
pub fn normalize_verbatim_apps(apps: &[String]) -> Vec<String> {
    let mut out = Vec::new();
    for raw in apps {
        if out.len() >= MAX_VERBATIM_APPS {
            break;
        }
        if let Some(token) = normalize_app_id_token(raw) {
            if !out.contains(&token) {
                out.push(token);
            }
        }
    }
    out
}

/// Returns the complete read-only inventory of built-in ADR-004 verbatim rules
/// together with normalized, deduplicated, bounded `custom_verbatim_apps`.
#[must_use]
pub fn verbatim_apps_inventory(custom_verbatim_apps: &[String]) -> VerbatimAppsInventory {
    let builtin_desktop_app_ids = DESKTOP_AI_APP_IDS.to_vec();
    let builtin_android_packages = ANDROID_AI_PACKAGES.to_vec();
    let builtin_title_phrases = TITLE_AI_WORD_PHRASES.to_vec();
    let builtin_title_exact_segments = TITLE_AI_EXACT_SEGMENTS.to_vec();
    let normalized_custom = normalize_verbatim_apps(custom_verbatim_apps);
    let total_builtin_rules = builtin_desktop_app_ids.len()
        + builtin_android_packages.len()
        + builtin_title_phrases.len()
        + builtin_title_exact_segments.len();
    let total_custom_apps = normalized_custom.len();
    VerbatimAppsInventory {
        builtin_desktop_app_ids,
        builtin_android_packages,
        builtin_title_phrases,
        builtin_title_exact_segments,
        custom_verbatim_apps: normalized_custom,
        total_builtin_rules,
        total_custom_apps,
        max_custom_apps: MAX_VERBATIM_APPS,
    }
}

/// Exports normalized user-configured custom verbatim-locked apps as plain text
/// (one canonical token per line with a trailing newline, or empty when none exist).
#[must_use]
pub fn export_verbatim_apps_txt(custom_verbatim_apps: &[String]) -> String {
    let normalized = normalize_verbatim_apps(custom_verbatim_apps);
    if normalized.is_empty() {
        return String::new();
    }
    let mut out = String::new();
    for token in normalized {
        out.push_str(&token);
        out.push('\n');
    }
    out
}

/// Imports a plain-text custom verbatim-apps list (one app ID/path per line; blank
/// lines and `#` comment lines are ignored; optional leading UTF-8 BOM is stripped)
/// into `existing`, returning the merged bounded list and structured import counts.
#[must_use]
pub fn import_verbatim_apps_txt(
    existing: &[String],
    raw_txt: &str,
) -> (Vec<String>, VerbatimAppsImportReport) {
    let mut merged = normalize_verbatim_apps(existing);
    let mut added = 0usize;
    let mut skipped_duplicates = 0usize;
    let mut skipped_invalid = 0usize;
    let mut skipped_over_cap = 0usize;

    let body = raw_txt.strip_prefix('\u{feff}').unwrap_or(raw_txt);
    for line in body.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let Some(token) = normalize_app_id_token(trimmed) else {
            skipped_invalid += 1;
            continue;
        };
        if merged.contains(&token) {
            skipped_duplicates += 1;
            continue;
        }
        if merged.len() >= MAX_VERBATIM_APPS {
            skipped_over_cap += 1;
            continue;
        }
        merged.push(token);
        added += 1;
    }

    let total_custom_apps = merged.len();
    (
        merged,
        VerbatimAppsImportReport {
            added,
            skipped_duplicates,
            skipped_invalid,
            skipped_over_cap,
            total_custom_apps,
            max_custom_apps: MAX_VERBATIM_APPS,
        },
    )
}

/// Evaluates ADR-004 + custom verbatim-app policy for `ctx` and returns a structured
/// diagnostic explaining whether cleanup is blocked and why.
#[must_use]
pub fn evaluate_target_app_policy(
    ctx: &TargetAppContext,
    custom_verbatim_apps: &[String],
    cleanup_opt_in: bool,
) -> TargetAppPolicyEvaluation {
    let app_class = classify_target_app(ctx);
    let is_builtin_ai_app = app_class == TargetAppClass::AiAssistant;
    let normalized_app_id = ctx.app_id.as_deref().and_then(normalize_app_id_token);
    let matched_custom_verbatim_app = normalized_app_id.as_ref().and_then(|app_id| {
        custom_verbatim_apps
            .iter()
            .filter_map(|entry| normalize_app_id_token(entry))
            .find(|entry| entry == app_id)
    });
    let verbatim_locked = is_builtin_ai_app || matched_custom_verbatim_app.is_some();
    let effective_cleanup = cleanup_opt_in && !verbatim_locked;
    TargetAppPolicyEvaluation {
        app_class,
        normalized_app_id,
        is_builtin_ai_app,
        matched_custom_verbatim_app,
        verbatim_locked,
        cleanup_opt_in,
        effective_cleanup,
    }
}

/// Returns `true` when `ctx` must receive zero automatic cleanup (verbatim-locked):
/// either because it matches a built-in AI assistant (standing ADR-004 invariant)
/// or because its `app_id` matches any user-configured entry in `custom_verbatim_apps`.
#[must_use]
pub fn is_verbatim_locked_app(ctx: &TargetAppContext, custom_verbatim_apps: &[String]) -> bool {
    if is_ai_app(ctx) {
        return true;
    }
    let Some(app_id) = ctx.app_id.as_deref().and_then(normalize_app_id_token) else {
        return false;
    };
    custom_verbatim_apps
        .iter()
        .filter_map(|entry| normalize_app_id_token(entry))
        .any(|entry| entry == app_id)
}

/// Returns `true` when `ctx` identifies an AI chat or coding assistant.
#[must_use]
pub fn is_ai_app(ctx: &TargetAppContext) -> bool {
    if let Some(app_id) = ctx.app_id.as_deref() {
        if matches_ai_app_id(app_id) {
            return true;
        }
    }
    if let Some(title) = ctx.window_title.as_deref() {
        if matches_ai_window_title(title) {
            return true;
        }
    }
    false
}

fn matches_ai_app_id(raw_id: &str) -> bool {
    let trimmed = raw_id.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lowered = trimmed.to_ascii_lowercase();
    if ANDROID_AI_PACKAGES.contains(&lowered.as_str()) {
        return true;
    }
    let basename = lowered
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(lowered.as_str());
    let stem = basename
        .strip_suffix(".exe")
        .or_else(|| basename.strip_suffix(".desktop"))
        .or_else(|| basename.strip_suffix(".app"))
        .unwrap_or(basename);
    ANDROID_AI_PACKAGES.contains(&stem) || DESKTOP_AI_APP_IDS.contains(&stem)
}

fn matches_ai_window_title(raw_title: &str) -> bool {
    let trimmed = raw_title.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lowered = trimmed.to_ascii_lowercase();
    if TITLE_AI_WORD_PHRASES
        .iter()
        .any(|phrase| contains_ascii_word_phrase(&lowered, phrase))
    {
        return true;
    }
    matches_exact_title_segment(&lowered)
}

fn matches_exact_title_segment(lowered: &str) -> bool {
    let mut rest = lowered;
    loop {
        let next_sep = [" - ", " | ", " — ", " – ", " · "]
            .iter()
            .filter_map(|sep| rest.find(sep).map(|idx| (idx, sep.len())))
            .min_by_key(|&(idx, _)| idx);
        match next_sep {
            Some((idx, sep_len)) => {
                let seg = rest[..idx].trim();
                if TITLE_AI_EXACT_SEGMENTS.contains(&seg) {
                    return true;
                }
                rest = &rest[idx + sep_len..];
            }
            None => {
                return TITLE_AI_EXACT_SEGMENTS.contains(&rest.trim());
            }
        }
    }
}

fn contains_ascii_word_phrase(haystack: &str, needle: &str) -> bool {
    debug_assert!(
        !needle.is_empty() && needle.is_ascii(),
        "TITLE_AI_WORD_PHRASES entries must be non-empty ASCII"
    );
    let needle_len = needle.len();
    let mut start = 0;
    while let Some(rel) = haystack[start..].find(needle) {
        let idx = start + rel;
        let end = idx + needle_len;
        let before_ok = haystack[..idx]
            .chars()
            .next_back()
            .is_none_or(|c| !c.is_alphanumeric());
        let after_ok = haystack[end..]
            .chars()
            .next()
            .is_none_or(|c| !c.is_alphanumeric());
        if before_ok && after_ok {
            return true;
        }
        // `needle` is non-empty ASCII, so `haystack.as_bytes()[idx]` is a single ASCII byte
        // and `idx + 1` is always a valid UTF-8 char boundary.
        start = idx + 1;
    }
    false
}
