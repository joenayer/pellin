//! Pure-Rust view-models for Pellin's three native sheets:
//! `Past dictations`, `My words`, and `Settings`.

use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use pellin_common::take_lifecycle::{
    format_take_export_entries, has_valid_wav, read_bounded_json, write_atomic_json,
    TakeExportEntry, TakeExportFormat, TakeRecord, TakeRetentionPolicy, TakeStatus,
    TakeStorageStats, TakeStore,
};
use pellin_core::decode::{list_engine_availability, Engine, EngineAvailability};
use pellin_core::diagnostics::{
    build_workspace_diagnostics, TakeDiagnosticsSummary, WorkspaceDiagnostics,
    WorkspaceDiagnosticsInput,
};
use pellin_core::dictionary::{
    CompiledDictionary, DictionaryEntry, DictionaryStats, DictionaryStore, EntrySource,
    EntryStatus, LiveDictionary,
};
use pellin_core::snippets::{
    CompiledSnippets, LiveSnippets, SnippetEntry, SnippetStats, SnippetStore,
};
use pellin_core::target_app::{
    evaluate_target_app_policy, export_verbatim_apps_txt, import_verbatim_apps_txt,
    is_verbatim_locked_app, normalize_app_id_token, normalize_verbatim_apps,
    verbatim_apps_inventory, TargetAppContext, TargetAppPolicyEvaluation, VerbatimAppsImportReport,
    VerbatimAppsInventory, MAX_VERBATIM_APPS,
};
use serde::{Deserialize, Serialize};

use crate::vocab::{
    ACTION_PASTE_AGAIN, ACTION_TRY_AGAIN, LABEL_SHORTCUT_KEY, SHEET_MY_WORDS,
    SHEET_PAST_DICTATIONS, SHEET_SETTINGS,
};

/// Action button offered on a row in `Past dictations`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum DictationAction {
    /// Re-run decode on an orphaned or failed take whose WAV audio is intact.
    TryAgain,
    /// Paste previously decoded text again.
    PasteAgain,
}

/// Display row in `Past dictations`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DictationRow {
    pub take_id: String,
    pub created_unix_ms: u64,
    pub status: TakeStatus,
    pub display_text: String,
    pub audio_available: bool,
    pub primary_action: Option<DictationAction>,
}

impl DictationRow {
    /// Returns the fixed UI vocabulary label for the row's primary action.
    pub fn action_label(&self) -> Option<&'static str> {
        match self.primary_action {
            Some(DictationAction::TryAgain) => Some(ACTION_TRY_AGAIN),
            Some(DictationAction::PasteAgain) => Some(ACTION_PASTE_AGAIN),
            None => None,
        }
    }

    fn from_record(rec: TakeRecord) -> Self {
        let audio_available = has_valid_wav(&rec.wav_path);

        let has_pasteable_text = rec
            .delivered_text
            .as_deref()
            .or(rec.raw_text.as_deref())
            .map(|s| !s.trim().is_empty())
            .unwrap_or(false);

        let primary_action = match rec.status {
            TakeStatus::Delivered if has_pasteable_text => Some(DictationAction::PasteAgain),
            TakeStatus::Orphaned | TakeStatus::Failed if audio_available => {
                Some(DictationAction::TryAgain)
            }
            _ => None,
        };

        let display_text = rec
            .delivered_text
            .or(rec.raw_text)
            .or(rec.last_error)
            .unwrap_or_else(|| match rec.status {
                TakeStatus::Orphaned => "Audio saved — ready to try again".to_string(),
                TakeStatus::PendingDecode => "Decoding…".to_string(),
                TakeStatus::Recording => "Recording…".to_string(),
                TakeStatus::Delivered => String::new(),
                TakeStatus::Failed => "Take failed".to_string(),
            });

        Self {
            take_id: rec.take_id,
            created_unix_ms: rec.created_unix_ms,
            status: rec.status,
            display_text,
            audio_available,
            primary_action,
        }
    }
}

/// View-model for the `Past dictations` sheet.
#[derive(Debug, Default, Clone)]
pub struct PastDictationsModel {
    rows: Vec<DictationRow>,
    storage_stats: TakeStorageStats,
}

impl PastDictationsModel {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn title(&self) -> &'static str {
        SHEET_PAST_DICTATIONS
    }

    /// Loads all takes from `store`, ordered newest-first (`TakeStore::list_all` order),
    /// and refreshes cached [`TakeStorageStats`] in lockstep.
    ///
    /// Both reads run before mutating `self` so I/O errors never leave partial state;
    /// this model assumes single-writer desktop UI access (external concurrent mutations
    /// between `list_all` and `storage_stats` are outside this cache's lockstep scope).
    pub fn refresh(&mut self, store: &TakeStore) -> io::Result<()> {
        let records = store.list_all()?;
        let stats = store.storage_stats()?;
        self.rows = records.into_iter().map(DictationRow::from_record).collect();
        self.storage_stats = stats;
        Ok(())
    }

    /// Clears past takes matching `status_filter` (preserving active takes, and preserving
    /// `Orphaned` takes unless `include_orphaned` is `true` or `status_filter == Some(Orphaned)`)
    /// and immediately refreshes cached rows and storage stats in lockstep.
    pub fn clear_takes(
        &mut self,
        store: &TakeStore,
        status_filter: Option<TakeStatus>,
        include_orphaned: bool,
    ) -> io::Result<pellin_common::take_lifecycle::PruneReport> {
        let report = store.clear_takes(status_filter, include_orphaned)?;
        self.refresh(store)?;
        Ok(report)
    }

    pub fn rows(&self) -> &[DictationRow] {
        &self.rows
    }

    /// Returns the cached [`TakeStorageStats`] from the most recent [`Self::refresh`].
    #[must_use]
    pub fn storage_stats(&self) -> TakeStorageStats {
        self.storage_stats
    }

    /// Count of orphaned takes awaiting one-click `Try again`.
    pub fn orphaned_count(&self) -> usize {
        self.rows
            .iter()
            .filter(|r| r.status == TakeStatus::Orphaned && r.audio_available)
            .count()
    }

    /// Filters cached rows in-memory newest-first by case-insensitive substring `query`
    /// and optional [`TakeStatus`].
    ///
    /// Scope: intentionally matches only visible UI row fields (`display_text` and `take_id`);
    /// use [`Self::search`] when full record-level matching across `raw_text`, `delivered_text`,
    /// `last_error`, and `take_id` is needed.
    #[must_use]
    pub fn filter_rows(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
    ) -> Vec<&DictationRow> {
        let needle = query.trim().to_lowercase();
        self.rows
            .iter()
            .filter(|row| {
                if let Some(expected) = status_filter {
                    if row.status != expected {
                        return false;
                    }
                }
                if needle.is_empty() {
                    return true;
                }
                row.display_text.to_lowercase().contains(&needle)
                    || row.take_id.to_lowercase().contains(&needle)
            })
            .collect()
    }

    /// Searches `store` directly newest-first via [`TakeStore::search_takes`] and projects
    /// matching takes into [`DictationRow`] items.
    pub fn search(
        &self,
        store: &TakeStore,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
    ) -> io::Result<Vec<DictationRow>> {
        let records = store.search_takes(query, status_filter, limit)?;
        Ok(records.into_iter().map(DictationRow::from_record).collect())
    }

    /// Exports cached rows matching [`Self::filter_rows`] into portable plain text or Markdown
    /// using Pellin's fixed neutral vocabulary.
    #[must_use]
    pub fn export_filtered(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
        format: TakeExportFormat,
    ) -> String {
        let rows = self.filter_rows(query, status_filter);
        format_take_export_entries(
            rows.into_iter().map(|row| TakeExportEntry {
                take_id: &row.take_id,
                status: row.status,
                created_unix_ms: row.created_unix_ms,
                body: &row.display_text,
            }),
            format,
        )
    }

    /// Searches `store` directly via [`TakeStore::export_takes`] and returns a portable
    /// plain-text or Markdown export.
    pub fn export(
        &self,
        store: &TakeStore,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
        format: TakeExportFormat,
    ) -> io::Result<String> {
        store.export_takes(query, status_filter, limit, format)
    }
}

/// View-model for the `My words` dictionary manager sheet (ADR-003).
///
/// Enforces dictionary sovereignty: candidates always enter as `Staged` and never
/// affect `LiveDictionary` until explicitly approved by the user. All mutations
/// are transactional: a candidate `DictionaryStore` is validated/compiled and
/// saved atomically to disk before committing in-memory or live state.
pub struct MyWordsModel {
    store_path: PathBuf,
    store: DictionaryStore,
    live: Arc<LiveDictionary>,
}

impl MyWordsModel {
    /// Loads `store_path` if present (or initializes an empty store) and synchronizes `live`.
    ///
    /// Rejects symlinks (including dangling symlinks), directories, and files exceeding
    /// [`pellin_core::dictionary::MAX_DICTIONARY_BYTES`].
    pub fn load_or_new(
        store_path: impl AsRef<Path>,
        live: Arc<LiveDictionary>,
    ) -> io::Result<Self> {
        let store_path = store_path.as_ref().to_path_buf();
        let store = match DictionaryStore::load_json(&store_path) {
            Ok(store) => store,
            Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
            Err(err) => return Err(err),
        };
        live.try_reload(&store)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        Ok(Self {
            store_path,
            store,
            live,
        })
    }

    pub fn title(&self) -> &'static str {
        SHEET_MY_WORDS
    }

    /// Returns a shared handle to the live zero-latency dictionary bound to this sheet.
    pub fn live_dictionary(&self) -> Arc<LiveDictionary> {
        Arc::clone(&self.live)
    }

    /// Number of compiled `Active` + `enabled` rules currently live in `LiveDictionary`.
    pub fn active_rule_count(&self) -> usize {
        self.live.rule_count()
    }

    /// Pure read-only dictionary sovereignty, provenance, and live rule count summary.
    #[must_use]
    pub fn stats(&self) -> DictionaryStats {
        self.store.stats()
    }

    pub fn active_entries(&self) -> Vec<&DictionaryEntry> {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Active)
            .collect()
    }

    pub fn staged_entries(&self) -> Vec<&DictionaryEntry> {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Staged)
            .collect()
    }

    /// Pure read-only search over dictionary entries with optional query, status,
    /// enabled, and limit filters. Never mutates disk or `LiveDictionary`.
    #[must_use]
    pub fn search_entries(
        &self,
        query: &str,
        status: Option<EntryStatus>,
        enabled: Option<bool>,
        limit: Option<usize>,
    ) -> Vec<&DictionaryEntry> {
        self.store.search_entries(query, status, enabled, limit)
    }

    /// Stages a new word candidate for user review. Trims whitespace and never mutates `LiveDictionary`.
    pub fn stage_candidate(
        &mut self,
        spoken: impl Into<String>,
        written: impl Into<String>,
        case_sensitive: bool,
        whole_word: bool,
    ) -> io::Result<String> {
        let spoken_trimmed = spoken.into().trim().to_string();
        let written_trimmed = written.into().trim().to_string();
        if spoken_trimmed.is_empty() || written_trimmed.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "spoken and written forms must be non-empty",
            ));
        }

        let mut staged_store = self.store.clone();
        let id = staged_store.stage_candidate(
            vec![spoken_trimmed],
            written_trimmed,
            EntrySource::Manual,
        );
        let mut next = DictionaryStore::new();
        for mut entry in staged_store.entries().iter().cloned() {
            if entry.id == id {
                entry.case_sensitive = case_sensitive;
                entry.whole_word = whole_word;
            }
            next.add_entry(entry);
        }

        next.save_atomic_json(&self.store_path)?;
        self.store = next;
        Ok(id)
    }

    /// Explicitly approves a `Staged` entry, validating compilation, persisting atomically,
    /// and hot-reloading `LiveDictionary`. Rolls back cleanly on any error.
    pub fn approve_staged(&mut self, id: &str) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.approve(id) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("staged entry not found: {id}"),
            ));
        }
        self.commit_active_change(next)
    }

    /// Rejects and removes a `Staged` entry without modifying active rules.
    pub fn reject_staged(&mut self, id: &str) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.reject(id) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("staged entry not found: {id}"),
            ));
        }
        next.save_atomic_json(&self.store_path)?;
        self.store = next;
        Ok(())
    }

    /// Promotes every `Staged` entry to `Active` in a single atomic transaction
    /// (pre-compile -> atomic save -> live swap). Returns the approved IDs, or an
    /// empty list without writing to disk if no staged entries exist.
    pub fn approve_all_staged(&mut self) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let approved = next.approve_all_staged();
        if approved.is_empty() {
            return Ok(approved);
        }
        self.commit_active_change(next)?;
        Ok(approved)
    }

    /// Rejects and removes every `Staged` entry in a single atomic save without
    /// modifying `Active` entries or `LiveDictionary` (ADR-003). Returns the removed
    /// IDs, or an empty list without writing to disk if no staged entries exist.
    pub fn reject_all_staged(&mut self) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let rejected = next.reject_all_staged();
        if rejected.is_empty() {
            return Ok(rejected);
        }
        next.save_atomic_json(&self.store_path)?;
        self.store = next;
        Ok(rejected)
    }

    /// Enables or disables any `Active` or `Staged` entry by ID without changing its
    /// status, validates compilation, persists atomically, and hot-reloads `LiveDictionary`.
    pub fn set_entry_enabled(&mut self, id: &str, enabled: bool) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.set_enabled(id, enabled) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("dictionary entry not found: {id}"),
            ));
        }
        self.commit_active_change(next)
    }

    /// Enables or disables every `Active` entry in a single atomic transaction
    /// (pre-compile -> atomic save -> live swap), leaving all `Staged` entries untouched
    /// (ADR-003) and skipping disk writes and recompilation when no entry changed.
    pub fn set_all_active_enabled(&mut self, enabled: bool) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let updated_ids = next.set_all_active_enabled(enabled);
        if !updated_ids.is_empty() {
            self.commit_active_change(next)?;
        }
        Ok(updated_ids)
    }

    /// Removes an entry by ID, validates compilation, persists atomically, and hot-reloads.
    pub fn remove_entry(&mut self, id: &str) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.remove(id) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("dictionary entry not found: {id}"),
            ));
        }
        self.commit_active_change(next)
    }

    /// Removes entries matching optional `status_filter` and `enabled_filter` in a
    /// single atomic transaction (pre-compile -> atomic save -> live swap), skipping
    /// disk writes and recompilation when no entry matched.
    pub fn clear_entries(
        &mut self,
        status_filter: Option<EntryStatus>,
        enabled_filter: Option<bool>,
    ) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let removed_ids = next.clear_entries(status_filter, enabled_filter);
        if !removed_ids.is_empty() {
            self.commit_active_change(next)?;
        }
        Ok(removed_ids)
    }

    /// Updates an existing `Active` or `Staged` entry in place while preserving its
    /// `id`, `status`, `source`, and `enabled` state.
    ///
    /// Active entries follow transactional pre-compile -> atomic save -> live swap;
    /// Staged entries persist atomically without touching `LiveDictionary` (ADR-003).
    pub fn update_entry(
        &mut self,
        id: &str,
        spoken: Vec<String>,
        written: String,
        case_sensitive: bool,
        whole_word: bool,
    ) -> io::Result<DictionaryEntry> {
        let mut next = self.store.clone();
        let updated = next.update_entry(id, spoken, written, case_sensitive, whole_word)?;
        if updated.status == EntryStatus::Active {
            self.commit_active_change(next)?;
        } else {
            next.save_atomic_json(&self.store_path)?;
            self.store = next;
        }
        Ok(updated)
    }

    /// Pure read-only preview of novel candidate replacements inferred from a user's
    /// post-dictation edit, excluding entries already present in `Active` or `Staged`.
    /// Never mutates disk or `LiveDictionary`.
    #[must_use]
    pub fn preview_edit_suggestions(
        &self,
        dictated: &str,
        edited: &str,
    ) -> Vec<pellin_core::dictionary::EditSuggestion> {
        self.store.preview_suggestions_from_edit(dictated, edited)
    }

    /// Infers candidate dictionary suggestions from a user's post-dictation edit,
    /// stages novel entries as `Staged` (`EntrySource::Suggested`), and persists
    /// atomically to disk when at least one new candidate was staged.
    ///
    /// Standing invariant (ADR-003): never mutates `LiveDictionary` or activates rules.
    pub fn record_user_edit(&mut self, dictated: &str, edited: &str) -> io::Result<Vec<String>> {
        let suggestions = pellin_core::dictionary::suggest_candidates_from_edit(dictated, edited);
        if suggestions.is_empty() {
            return Ok(Vec::new());
        }
        let mut next = self.store.clone();
        let ids = next.stage_suggestions(suggestions);
        if ids.is_empty() {
            return Ok(ids);
        }
        next.save_atomic_json(&self.store_path)?;
        self.store = next;
        Ok(ids)
    }

    /// Imports user-initiated `corrections.txt` lines as Active entries, validates compilation,
    /// persists atomically, and hot-reloads `LiveDictionary`.
    pub fn import_corrections_txt(&mut self, text: &str) -> io::Result<usize> {
        let mut next = self.store.clone();
        let count = next.import_corrections_txt(text, EntryStatus::Active);
        self.commit_active_change(next)?;
        Ok(count)
    }

    /// Exports active rules in `corrections.txt` format.
    pub fn export_corrections_txt(&self) -> String {
        self.store.export_corrections_txt()
    }

    /// Pre-compiles the dictionary before touching disk and swaps the live automaton
    /// infallibly after the atomic write so disk, in-memory, and live state never diverge.
    fn commit_active_change(&mut self, next: DictionaryStore) -> io::Result<()> {
        let compiled = CompiledDictionary::compile(next.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        next.save_atomic_json(&self.store_path)?;
        self.live.swap_compiled(compiled);
        self.store = next;
        Ok(())
    }
}

/// View-model for user-authored offline voice snippets (Phase 3 / v0.4.0).
///
/// All mutations follow a strict transactional prepare-then-swap sequence
/// (pre-compile `CompiledSnippets` -> `save_atomic_json` -> infallible `swap_compiled`)
/// so disk, in-memory, and lock-free `LiveSnippets` state never diverge.
pub struct SnippetsModel {
    store_path: PathBuf,
    store: SnippetStore,
    live: Arc<LiveSnippets>,
}

impl SnippetsModel {
    /// Loads `store_path` if present (or initializes an empty store) and synchronizes `live`.
    ///
    /// Rejects symlinks (including dangling symlinks), directories, oversized files,
    /// and invalid/duplicate entries.
    pub fn load_or_new(store_path: impl AsRef<Path>, live: Arc<LiveSnippets>) -> io::Result<Self> {
        let store_path = store_path.as_ref().to_path_buf();
        let store = match SnippetStore::load_json(&store_path) {
            Ok(store) => store,
            Err(err) if err.kind() == io::ErrorKind::NotFound => SnippetStore::new(),
            Err(err) => return Err(err),
        };
        let compiled = store
            .compile()
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        live.swap_compiled(compiled);
        Ok(Self {
            store_path,
            store,
            live,
        })
    }

    /// Returns a shared handle to the live zero-latency snippets matcher.
    pub fn live_snippets(&self) -> Arc<LiveSnippets> {
        Arc::clone(&self.live)
    }

    /// Returns all stored snippet entries (enabled and disabled).
    pub fn entries(&self) -> &[SnippetEntry] {
        self.store.entries()
    }

    /// Pure read-only snippet counts, expansion metrics, and live pattern summary.
    #[must_use]
    pub fn stats(&self) -> SnippetStats {
        self.store.stats()
    }

    /// Pure read-only offline search and filter across stored snippets.
    /// Never mutates disk or `LiveSnippets`.
    #[must_use]
    pub fn search_snippets(
        &self,
        query: &str,
        enabled: Option<bool>,
        limit: Option<usize>,
    ) -> Vec<&SnippetEntry> {
        self.store.search_snippets(query, enabled, limit)
    }

    /// Number of compiled enabled snippet triggers currently live in `LiveSnippets`.
    pub fn active_pattern_count(&self) -> usize {
        self.live.pattern_count()
    }

    /// Adds a new snippet with an explicit initial `enabled` state, persists atomically
    /// in a single transaction, and hot-reloads `LiveSnippets`.
    pub fn add_snippet_with_enabled(
        &mut self,
        trigger: &str,
        expansion: &str,
        enabled: bool,
    ) -> io::Result<SnippetEntry> {
        let mut next = self.store.clone();
        let mut entry = next.add_snippet(trigger, expansion)?;
        if !enabled {
            if !next.set_enabled(&entry.id, false) {
                return Err(io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("snippet not found: {}", entry.id),
                ));
            }
            entry.enabled = false;
        }
        self.commit_change(next)?;
        Ok(entry)
    }

    /// Adds a new enabled snippet, persists atomically, and hot-reloads `LiveSnippets`.
    pub fn add_snippet(&mut self, trigger: &str, expansion: &str) -> io::Result<SnippetEntry> {
        self.add_snippet_with_enabled(trigger, expansion, true)
    }

    /// Updates an existing snippet's trigger and expansion in place, persists atomically,
    /// and hot-reloads `LiveSnippets`.
    pub fn update_snippet(
        &mut self,
        id: &str,
        trigger: &str,
        expansion: &str,
    ) -> io::Result<SnippetEntry> {
        let mut next = self.store.clone();
        let entry = next.update_snippet(id, trigger, expansion)?;
        self.commit_change(next)?;
        Ok(entry)
    }

    /// Enables or disables a snippet by ID, persists atomically, and hot-reloads `LiveSnippets`.
    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.set_enabled(id, enabled) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("snippet not found: {id}"),
            ));
        }
        self.commit_change(next)
    }

    /// Enables or disables all stored snippets in a single transactional commit,
    /// skipping disk writes and matcher recompilation when no snippet changed.
    pub fn set_all_enabled(&mut self, enabled: bool) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let updated_ids = next.set_all_enabled(enabled);
        if !updated_ids.is_empty() {
            self.commit_change(next)?;
        }
        Ok(updated_ids)
    }

    /// Removes a snippet by ID, persists atomically, and hot-reloads `LiveSnippets`.
    pub fn remove_snippet(&mut self, id: &str) -> io::Result<()> {
        let mut next = self.store.clone();
        if !next.remove_snippet(id) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("snippet not found: {id}"),
            ));
        }
        self.commit_change(next)
    }

    /// Clears snippets matching `enabled_filter` in a single transactional commit,
    /// skipping disk writes and matcher recompilation when no snippet matched.
    pub fn clear_snippets(&mut self, enabled_filter: Option<bool>) -> io::Result<Vec<String>> {
        let mut next = self.store.clone();
        let removed_ids = next.clear_snippets(enabled_filter);
        if !removed_ids.is_empty() {
            self.commit_change(next)?;
        }
        Ok(removed_ids)
    }

    /// Imports snippets from portable `snippets.txt` text, persisting atomically and
    /// hot-reloading `LiveSnippets` in a single transaction if any new entries were added.
    pub fn import_snippets_txt(&mut self, text: &str, enabled: bool) -> io::Result<usize> {
        let mut next = self.store.clone();
        let added = next.import_snippets_txt(text, enabled);
        if added > 0 {
            self.commit_change(next)?;
        }
        Ok(added)
    }

    /// Exports enabled snippets in portable `snippets.txt` format.
    #[must_use]
    pub fn export_snippets_txt(&self) -> String {
        self.store.export_snippets_txt()
    }

    fn commit_change(&mut self, next: SnippetStore) -> io::Result<()> {
        let compiled = CompiledSnippets::compile(next.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        next.save_atomic_json(&self.store_path)?;
        self.live.swap_compiled(compiled);
        self.store = next;
        Ok(())
    }
}

/// Selectable desktop ASR engine exposed by the Settings sheet.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum AsrEngineChoice {
    #[default]
    #[serde(rename = "parakeet-v2")]
    ParakeetV2,
    #[serde(rename = "cohere-2-nano")]
    CohereTranscribe2Nano,
}

impl AsrEngineChoice {
    pub fn config_id(self) -> &'static str {
        match self {
            AsrEngineChoice::ParakeetV2 => "parakeet-v2",
            AsrEngineChoice::CohereTranscribe2Nano => "cohere-2-nano",
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            AsrEngineChoice::ParakeetV2 => "Parakeet TDT v2 (Default)",
            AsrEngineChoice::CohereTranscribe2Nano => "Cohere Transcribe 2 Nano (High Accuracy)",
        }
    }

    /// Maps the UI engine choice to the canonical `pellin_core::decode::Engine`.
    pub fn to_core_engine(self) -> Engine {
        match self {
            AsrEngineChoice::ParakeetV2 => Engine::ParakeetV2,
            AsrEngineChoice::CohereTranscribe2Nano => Engine::CohereTranscribe2Nano,
        }
    }

    /// Maps a canonical `pellin_core::decode::Engine` back to the UI choice,
    /// returning `None` for engines not exposed in desktop Settings (e.g. `ParakeetV3`).
    pub fn from_core_engine(engine: Engine) -> Option<Self> {
        match engine {
            Engine::ParakeetV2 => Some(AsrEngineChoice::ParakeetV2),
            Engine::CohereTranscribe2Nano => Some(AsrEngineChoice::CohereTranscribe2Nano),
            Engine::ParakeetV3 => None,
        }
    }
}

/// Upper bound for persisted `settings.json` reads (64 KiB).
pub const MAX_SETTINGS_BYTES: usize = 64 * 1024;

/// View-model for the `Settings` sheet (ADR-004 invariants).
///
/// Non-negotiable product invariants (`verbatim_first`, `attached_numbers_only`) are
/// kept private with read-only getters so callers or config deserialization cannot
/// silently disable verbatim-first mode.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SettingsModel {
    pub shortcut_key: String,
    pub hands_free_chord: String,
    /// Selectable desktop ASR engine; defaults to Parakeet TDT v2.
    #[serde(default)]
    pub engine: AsrEngineChoice,
    /// Opt-in only; defaults to `false`.
    #[serde(default)]
    pub cleanup_opt_in: bool,
    /// Bounded take retention policy (`Delivered`/`Failed` caps); defaults to `TakeRetentionPolicy::default()`.
    #[serde(default)]
    pub retention: TakeRetentionPolicy,
    /// User-configured app IDs / executable stems / Android packages that always stay verbatim-locked
    /// (zero automatic cleanup), in addition to ADR-004's non-negotiable built-in AI assistant block.
    #[serde(default)]
    pub verbatim_apps: Vec<String>,
    /// Verbatim first, always (non-negotiable ADR-004 invariant).
    #[serde(skip, default = "default_true")]
    verbatim_first: bool,
    /// Attached numbers only (`"five dollars"` -> `"$5"`); prose numbers stay words.
    #[serde(skip, default = "default_true")]
    attached_numbers_only: bool,
}

fn default_true() -> bool {
    true
}

impl Default for SettingsModel {
    fn default() -> Self {
        Self {
            shortcut_key: "Ctrl+Windows".to_string(),
            hands_free_chord: "Ctrl+Windows+Space".to_string(),
            engine: AsrEngineChoice::ParakeetV2,
            cleanup_opt_in: false,
            retention: TakeRetentionPolicy::default(),
            verbatim_apps: Vec::new(),
            verbatim_first: true,
            attached_numbers_only: true,
        }
    }
}

impl SettingsModel {
    pub fn title(&self) -> &'static str {
        SHEET_SETTINGS
    }

    pub fn shortcut_label(&self) -> &'static str {
        LABEL_SHORTCUT_KEY
    }

    /// Standing invariant (ADR-004): dictation is always verbatim first.
    pub fn verbatim_first(&self) -> bool {
        self.verbatim_first
    }

    /// Standing invariant (ADR-004): attached numbers only; plain prose numbers stay words.
    pub fn attached_numbers_only(&self) -> bool {
        self.attached_numbers_only
    }

    pub fn set_engine(&mut self, engine: AsrEngineChoice) {
        self.engine = engine;
    }

    pub fn set_cleanup_opt_in(&mut self, enabled: bool) {
        self.cleanup_opt_in = enabled;
    }

    pub fn set_retention(&mut self, retention: TakeRetentionPolicy) {
        self.retention = retention;
    }

    /// Adds a custom verbatim-locked application identifier (normalized and bounded to
    /// `MAX_VERBATIM_APPS`). Returns `true` if newly added.
    pub fn add_verbatim_app(&mut self, app_id: &str) -> bool {
        let Some(token) = normalize_app_id_token(app_id) else {
            return false;
        };
        if self.verbatim_apps.len() >= MAX_VERBATIM_APPS || self.verbatim_apps.contains(&token) {
            return false;
        }
        self.verbatim_apps.push(token);
        true
    }

    /// Removes a custom verbatim-locked application identifier. Returns `true` if removed.
    pub fn remove_verbatim_app(&mut self, app_id: &str) -> bool {
        let Some(token) = normalize_app_id_token(app_id) else {
            return false;
        };
        let before = self.verbatim_apps.len();
        self.verbatim_apps.retain(|entry| entry != &token);
        self.verbatim_apps.len() < before
    }

    /// Removes all custom verbatim-locked application identifiers while preserving all
    /// other settings and built-in ADR-004 AI app locks. Returns the removed identifiers
    /// in their original order (empty when already empty).
    pub fn clear_verbatim_apps(&mut self) -> Vec<String> {
        std::mem::take(&mut self.verbatim_apps)
    }

    /// Resets all settings to factory defaults (restoring ADR-004 invariants, default
    /// shortcuts, Parakeet TDT v2, `cleanup_opt_in = false`, default retention, and an
    /// empty `verbatim_apps` list). Returns `true` if any setting changed, or `false`
    /// if already at defaults.
    pub fn reset_to_defaults(&mut self) -> bool {
        let defaults = Self::default();
        if *self == defaults {
            return false;
        }
        *self = defaults;
        true
    }

    /// Returns `true` when `target` is verbatim-locked (built-in AI assistant or user-configured).
    #[must_use]
    pub fn is_verbatim_locked(&self, target: &TargetAppContext) -> bool {
        is_verbatim_locked_app(target, &self.verbatim_apps)
    }

    /// Evaluates ADR-004 + custom verbatim-app cleanup policy for `target`.
    #[must_use]
    pub fn evaluate_target_app(&self, target: &TargetAppContext) -> TargetAppPolicyEvaluation {
        evaluate_target_app_policy(target, &self.verbatim_apps, self.cleanup_opt_in)
    }

    /// Returns the complete read-only inventory of built-in ADR-004 verbatim rules
    /// and this model's user-configured custom verbatim-locked apps.
    #[must_use]
    pub fn verbatim_apps_inventory(&self) -> VerbatimAppsInventory {
        verbatim_apps_inventory(&self.verbatim_apps)
    }

    /// Exports user-configured custom verbatim-locked apps as plain text (one per line).
    #[must_use]
    pub fn export_verbatim_apps_txt(&self) -> String {
        export_verbatim_apps_txt(&self.verbatim_apps)
    }

    /// Imports user-configured custom verbatim-locked apps from plain text into this
    /// settings model in place, returning structured import counts.
    pub fn import_verbatim_apps_txt(&mut self, raw_txt: &str) -> VerbatimAppsImportReport {
        let (merged, report) = import_verbatim_apps_txt(&self.verbatim_apps, raw_txt);
        self.verbatim_apps = merged;
        report
    }

    /// Returns whether optional cleanup should run for `target` (ADR-004 + custom verbatim apps).
    #[must_use]
    pub fn effective_cleanup_for_target(&self, target: &TargetAppContext) -> bool {
        self.effective_cleanup(self.is_verbatim_locked(target))
    }

    /// Returns whether optional cleanup should run for the active target app.
    ///
    /// Standing invariant (ADR-004): dictation into AI apps ALWAYS receives zero cleanup.
    pub fn effective_cleanup(&self, target_is_ai_app: bool) -> bool {
        if target_is_ai_app {
            return false;
        }
        self.cleanup_opt_in
    }

    /// Loads settings from an existing file at `path`, returning `NotFound` if absent.
    ///
    /// Rejects symlinks and non-regular files, enforces ADR-004 invariants
    /// (`verbatim_first`, `attached_numbers_only`), and restores default shortcut
    /// strings if a persisted file contains blank values.
    pub fn load_existing(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = path.as_ref();
        let meta = std::fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("settings path must not be a symlink: {}", path.display()),
            ));
        }
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("settings path is not a regular file: {}", path.display()),
            ));
        }
        let mut loaded = read_bounded_json::<Self>(path, MAX_SETTINGS_BYTES)?;
        loaded.normalize_invariants();
        Ok(loaded)
    }

    /// Loads settings from `path`, returning defaults when the file does not exist.
    ///
    /// Rejects symlinks and non-regular files, enforces ADR-004 invariants
    /// (`verbatim_first`, `attached_numbers_only`), and restores default shortcut
    /// strings if a persisted file contains blank values.
    pub fn load_or_default(path: impl AsRef<Path>) -> io::Result<Self> {
        match Self::load_existing(path) {
            Ok(loaded) => Ok(loaded),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(Self::default()),
            Err(err) => Err(err),
        }
    }

    /// Atomically persists settings to `path` (exclusive temp file + `sync_all` + rename).
    pub fn save_atomic(&self, path: impl AsRef<Path>) -> io::Result<()> {
        let mut normalized = self.clone();
        normalized.normalize_invariants();
        write_atomic_json(path.as_ref(), &normalized)
    }

    /// Inspects `models_dir` and returns live pack availability for all selectable engines.
    pub fn engine_availability(models_dir: &Path) -> Vec<EngineAvailability> {
        list_engine_availability(models_dir)
    }

    fn normalize_invariants(&mut self) {
        let defaults = Self::default();
        self.shortcut_key = self.shortcut_key.trim().to_string();
        if self.shortcut_key.is_empty() {
            self.shortcut_key = defaults.shortcut_key;
        }
        self.hands_free_chord = self.hands_free_chord.trim().to_string();
        if self.hands_free_chord.is_empty() {
            self.hands_free_chord = defaults.hands_free_chord;
        }
        self.verbatim_apps = normalize_verbatim_apps(&self.verbatim_apps);
        self.verbatim_first = true;
        self.attached_numbers_only = true;
    }
}

/// Computes a read-only unified [`WorkspaceDiagnostics`] snapshot across engine
/// availability, ADR-004 settings, personal dictionary, snippets, and past dictations.
#[must_use]
pub fn workspace_diagnostics(
    models_dir: &Path,
    settings: &SettingsModel,
    dictionary: &MyWordsModel,
    snippets: &SnippetsModel,
    takes: &PastDictationsModel,
) -> WorkspaceDiagnostics {
    let engines = SettingsModel::engine_availability(models_dir);
    let verbatim_apps = settings.verbatim_apps_inventory();
    let dict_stats = dictionary.stats();
    let snip_stats = snippets.stats();
    let take_stats = takes.storage_stats();
    build_workspace_diagnostics(&WorkspaceDiagnosticsInput {
        selected_engine: settings.engine.to_core_engine(),
        engines: &engines,
        cleanup_opt_in: settings.cleanup_opt_in,
        verbatim_first: settings.verbatim_first(),
        attached_numbers_only: settings.attached_numbers_only(),
        verbatim_apps: &verbatim_apps,
        dictionary: &dict_stats,
        snippets: &snip_stats,
        takes: TakeDiagnosticsSummary {
            total_takes: take_stats.total_takes,
            orphaned_takes: take_stats.orphaned_takes,
            failed_takes: take_stats.failed_takes,
            total_take_bytes: take_stats.total_bytes(),
        },
    })
}
