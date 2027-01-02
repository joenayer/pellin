//! Read-only unified workspace readiness and diagnostics summary across ASR engines,
//! ADR-004 settings, custom verbatim apps, personal dictionary, snippets, and takes.

use crate::decode::{Engine, EngineAvailability};
use crate::dictionary::DictionaryStats;
use crate::snippets::SnippetStats;
use crate::target_app::VerbatimAppsInventory;

/// Take-storage summary inputs supplied from `pellin-common` by higher layers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct TakeDiagnosticsSummary {
    /// Total valid takes indexed in the store.
    pub total_takes: usize,
    /// Count of `Orphaned` takes awaiting user `Try again`.
    pub orphaned_takes: usize,
    /// Count of `Failed` takes.
    pub failed_takes: usize,
    /// Combined regular-file bytes across `.wav` and `.json` take files.
    pub total_take_bytes: u64,
}

/// Unified read-only diagnostics snapshot summarizing Pellin's readiness and local stores.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WorkspaceDiagnostics {
    /// `true` when the selected ASR engine is installed and ADR-004 invariants hold.
    pub ready_to_dictate: bool,
    /// Canonical engine config identifier (`"parakeet-v2"`, `"parakeet-v3"`, or `"cohere-2-nano"`).
    pub selected_engine: &'static str,
    /// `true` when the currently selected ASR engine pack is installed on disk.
    pub selected_engine_installed: bool,
    /// Count of selectable ASR engines currently installed on disk.
    pub installed_engines: usize,
    /// Total number of selectable ASR engines evaluated.
    pub total_engines: usize,
    /// Configured `cleanup_opt_in` preference.
    pub cleanup_opt_in: bool,
    /// Enforced ADR-004 `verbatim_first` invariant.
    pub verbatim_first: bool,
    /// Enforced ADR-004 `attached_numbers_only` invariant.
    pub attached_numbers_only: bool,
    /// Total built-in ADR-004 verbatim-lock rules across all four categories.
    pub builtin_verbatim_rules: usize,
    /// Count of user-configured custom verbatim-locked apps.
    pub custom_verbatim_apps: usize,
    /// Total dictionary entries (active + staged).
    pub total_word_entries: usize,
    /// Count of compiled active dictionary rules.
    pub active_word_rules: usize,
    /// Count of staged dictionary suggestions awaiting approval.
    pub staged_word_suggestions: usize,
    /// Total configured snippet entries.
    pub total_snippets: usize,
    /// Count of compiled active snippet patterns.
    pub active_snippet_patterns: usize,
    /// Total valid takes indexed in storage.
    pub total_takes: usize,
    /// Count of `Orphaned` takes.
    pub orphaned_takes: usize,
    /// Count of `Failed` takes.
    pub failed_takes: usize,
    /// Total regular-file bytes used by takes on disk.
    pub total_take_bytes: u64,
}

/// Borrowed inputs for [`build_workspace_diagnostics`].
#[derive(Debug, Clone, Copy)]
pub struct WorkspaceDiagnosticsInput<'a> {
    /// Currently selected ASR engine.
    pub selected_engine: Engine,
    /// Availability snapshots for selectable ASR engines.
    pub engines: &'a [EngineAvailability],
    /// Configured `cleanup_opt_in` preference.
    pub cleanup_opt_in: bool,
    /// Enforced ADR-004 `verbatim_first` invariant.
    pub verbatim_first: bool,
    /// Enforced ADR-004 `attached_numbers_only` invariant.
    pub attached_numbers_only: bool,
    /// Built-in + custom verbatim-locked app inventory.
    pub verbatim_apps: &'a VerbatimAppsInventory,
    /// Personal dictionary statistics snapshot.
    pub dictionary: &'a DictionaryStats,
    /// Voice snippets statistics snapshot.
    pub snippets: &'a SnippetStats,
    /// Take-storage summary supplied from `pellin-common`.
    pub takes: TakeDiagnosticsSummary,
}

/// Builds a pure, deterministic [`WorkspaceDiagnostics`] snapshot from store stats
/// and engine availability without performing any I/O.
#[must_use]
pub fn build_workspace_diagnostics(input: &WorkspaceDiagnosticsInput<'_>) -> WorkspaceDiagnostics {
    let selected_engine_installed = input
        .engines
        .iter()
        .any(|avail| avail.engine == input.selected_engine && avail.installed);
    let installed_engines = input.engines.iter().filter(|avail| avail.installed).count();
    let total_engines = input.engines.len();
    let ready_to_dictate =
        selected_engine_installed && input.verbatim_first && input.attached_numbers_only;

    WorkspaceDiagnostics {
        ready_to_dictate,
        selected_engine: input.selected_engine.config_id(),
        selected_engine_installed,
        installed_engines,
        total_engines,
        cleanup_opt_in: input.cleanup_opt_in,
        verbatim_first: input.verbatim_first,
        attached_numbers_only: input.attached_numbers_only,
        builtin_verbatim_rules: input.verbatim_apps.total_builtin_rules,
        custom_verbatim_apps: input.verbatim_apps.total_custom_apps,
        total_word_entries: input.dictionary.total_entries,
        active_word_rules: input.dictionary.active_rules,
        staged_word_suggestions: input.dictionary.staged_entries,
        total_snippets: input.snippets.total_snippets,
        active_snippet_patterns: input.snippets.active_patterns,
        total_takes: input.takes.total_takes,
        orphaned_takes: input.takes.orphaned_takes,
        failed_takes: input.takes.failed_takes,
        total_take_bytes: input.takes.total_take_bytes,
    }
}
