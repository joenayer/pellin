//! Shared deterministic post-decode transcript pipeline (ADR-003 + ADR-004).
//!
//! Guarantees Windows, Linux, and Android produce byte-identical transcripts from
//! the same raw ASR text, `LiveDictionary`, and ADR-004 settings:
//! 1. Verbatim-first by default (`cleanup_opt_in = false`) — zero rewrites, prose
//!    numbers stay words.
//! 2. AI apps ALWAYS receive zero cleanup (`target_is_ai_app = true` overrides
//!    `cleanup_opt_in`).
//! 3. When `cleanup_opt_in && !target_is_ai_app`, runs deterministic rule-based
//!    [`crate::cleanup::clean`] (standalone fillers, adjacent duplicates,
//!    self-corrections via `apply_self_correction`, spoken edits via
//!    `apply_spoken_edits`, spacing, and sentence capitalization).
//! 4. Applies the user-approved zero-latency [`LiveDictionary`] (`Aho-Corasick`)
//!    *after* `cleanup::clean` so user `My words` rules always take final
//!    precedence. Because cleanup runs first, fillers/duplicates are removed and
//!    the opening word is sentence-capitalized before dictionary matching
//!    (affecting `case_sensitive: true` lowercase entries at sentence start).

use crate::cleanup::{clean, CleanupSettings};
use crate::dictionary::LiveDictionary;
use crate::snippets::LiveSnippets;
use crate::target_app::{is_ai_app, is_verbatim_locked_app, TargetAppContext};

/// Options controlling the shared deterministic post-decode pipeline (ADR-004).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct PostprocessOptions {
    /// User opt-in for deterministic rule-based cleanup. Defaults to `false`.
    pub cleanup_opt_in: bool,
    /// True when the active target app is an AI chat or coding assistant.
    /// Standing invariant (ADR-004): AI apps ALWAYS receive zero cleanup.
    pub target_is_ai_app: bool,
}

impl PostprocessOptions {
    /// Builds post-processing options from user opt-in and a [`TargetAppContext`],
    /// automatically enforcing ADR-004's unconditional AI-app cleanup block.
    #[must_use]
    pub fn for_target_app(cleanup_opt_in: bool, target: &TargetAppContext) -> Self {
        Self {
            cleanup_opt_in,
            target_is_ai_app: is_ai_app(target),
        }
    }

    /// Builds post-processing options from user opt-in, a [`TargetAppContext`], and
    /// user-configured custom verbatim-locked apps, preserving ADR-004's unconditional
    /// built-in AI-app cleanup block.
    #[must_use]
    pub fn for_target_app_with_verbatim_apps(
        cleanup_opt_in: bool,
        target: &TargetAppContext,
        custom_verbatim_apps: &[String],
    ) -> Self {
        Self {
            cleanup_opt_in,
            target_is_ai_app: is_verbatim_locked_app(target, custom_verbatim_apps),
        }
    }

    /// Returns `true` only when cleanup is opted in AND the target is not an AI app.
    #[must_use]
    pub fn cleanup_enabled(self) -> bool {
        self.cleanup_opt_in && !self.target_is_ai_app
    }
}

/// Result of running [`postprocess_transcript`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PostprocessOutput {
    /// Final transcript text ready for delivery/pasting.
    pub text: String,
    /// Whether deterministic rule-based cleanup was enabled and executed
    /// (`opts.cleanup_enabled()`), regardless of whether `text` differs from `raw`.
    pub cleanup_applied: bool,
}

/// Runs Pellin's deterministic ADR-003 / ADR-004 post-decode pipeline.
#[must_use]
pub fn postprocess_transcript(
    raw: &str,
    dictionary: &LiveDictionary,
    opts: PostprocessOptions,
) -> PostprocessOutput {
    let cleanup_applied = opts.cleanup_enabled();
    let stage1 = if cleanup_applied {
        clean(raw, &CleanupSettings::default())
    } else {
        raw.to_string()
    };
    let text = dictionary.apply(&stage1);
    PostprocessOutput {
        text,
        cleanup_applied,
    }
}

/// Result of running [`postprocess_transcript_with_snippets`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PostprocessWithSnippetsOutput {
    /// Final transcript text ready for delivery/pasting.
    pub text: String,
    /// Whether deterministic rule-based cleanup was enabled and executed.
    pub cleanup_applied: bool,
    /// Number of user-authored voice snippets expanded in this pass.
    pub snippets_expanded: usize,
}

/// Runs Pellin's deterministic ADR-003 / ADR-004 post-decode pipeline followed by
/// single-pass zero-latency voice snippet expansion.
///
/// Snippets run *after* `LiveDictionary` so spoken dictionary fixes can feed into
/// snippet triggers while expanded snippet bodies (URLs, emails, addresses) are
/// pasted verbatim. Because snippets are explicit user-authored shortcuts rather
/// than automatic cleanup, they remain active even inside AI apps.
#[must_use]
pub fn postprocess_transcript_with_snippets(
    raw: &str,
    dictionary: &LiveDictionary,
    snippets: &LiveSnippets,
    opts: PostprocessOptions,
) -> PostprocessWithSnippetsOutput {
    let base = postprocess_transcript(raw, dictionary, opts);
    let (text, snippets_expanded) = snippets.apply_with_stats(&base.text);
    PostprocessWithSnippetsOutput {
        text,
        cleanup_applied: base.cleanup_applied,
        snippets_expanded,
    }
}
