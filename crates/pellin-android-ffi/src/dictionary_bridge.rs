//! Shared zero-latency `Aho-Corasick` dictionary bridge for Pellin Android (ADR-003, ADR-005).
//!
//! Thread-safety: JNI/UniFFI hosts must wrap [`AndroidDictionaryBridge`] in a `Mutex` (or
//! single-writer actor) for `&mut self` mutations and convert `io::Error` into host errors
//! without panicking across the FFI boundary.

use std::io;
use std::path::{Path, PathBuf};

use pellin_core::dictionary::{
    CompiledDictionary, DictionaryStats, DictionaryStore, EntrySource, EntryStatus, LiveDictionary,
};

/// Transactional wrapper over `pellin-core::dictionary` for Android JNI/UniFFI callers.
///
/// Enforces `Staged -> Active` sovereignty and uses a strict prepare-then-swap sequence
/// (compile -> atomic disk write -> infallible `ArcSwap` store) so disk and live memory
/// never split-brain.
pub struct AndroidDictionaryBridge {
    path: PathBuf,
    store: DictionaryStore,
    live: LiveDictionary,
}

impl AndroidDictionaryBridge {
    /// Opens an existing `dictionary.json` or initializes an empty store when `path` does not exist.
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = path.as_ref().to_path_buf();
        let store = match DictionaryStore::load_json(&path) {
            Ok(loaded) => loaded,
            Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
            Err(err) => return Err(err),
        };
        let live = LiveDictionary::try_new(&store)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        Ok(Self { path, store, live })
    }

    /// Applies all active dictionary rules in a single lock-free `Aho-Corasick` pass.
    pub fn apply_text(&self, text: &str) -> String {
        self.live.apply(text)
    }

    pub(crate) fn live_dictionary(&self) -> &LiveDictionary {
        &self.live
    }

    /// Number of `Active` entries currently stored (including disabled entries).
    pub fn active_count(&self) -> usize {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Active)
            .count()
    }

    /// Number of compiled `Active` + `enabled` rules currently live in `Aho-Corasick`.
    pub fn active_rule_count(&self) -> usize {
        self.live.rule_count()
    }

    /// Number of `Staged` candidates awaiting user approval.
    pub fn staged_count(&self) -> usize {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Staged)
            .count()
    }

    /// Serializes all stored dictionary entries (`Active` and `Staged`) as a JSON array
    /// for Android `My words` UI rendering.
    pub fn list_entries_json(&self) -> io::Result<String> {
        serde_json::to_string(self.store.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Stages a new candidate entry without altering active rules.
    pub fn stage_candidate(&mut self, spoken: &str, written: &str) -> io::Result<String> {
        let spoken_t = spoken.trim().to_string();
        let written_t = written.trim().to_string();
        if spoken_t.is_empty() || written_t.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "spoken and written forms must be non-empty",
            ));
        }

        let mut next = self.store.clone();
        let id = next.stage_candidate(vec![spoken_t], written_t, EntrySource::Manual);
        next.save_atomic_json(&self.path)?;
        self.store = next;
        Ok(id)
    }

    /// Promotes a `Staged` entry to `Active`, persists atomically, and hot-reloads.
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
        next.save_atomic_json(&self.path)?;
        self.store = next;
        Ok(())
    }

    /// Promotes every `Staged` entry to `Active` in a single atomic transaction
    /// (pre-compile -> atomic save -> live swap) and returns a JSON summary.
    pub fn approve_all_staged_json(&mut self) -> io::Result<String> {
        let mut next = self.store.clone();
        let approved_ids = next.approve_all_staged();
        if !approved_ids.is_empty() {
            self.commit_active_change(next)?;
        }
        let payload = serde_json::json!({
            "approved_ids": approved_ids,
            "approved_count": approved_ids.len(),
            "active_count": self.active_count(),
            "staged_count": self.staged_count(),
            "active_rules": self.active_rule_count(),
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Rejects and removes every `Staged` entry in a single atomic save without
    /// touching `Active` entries or `LiveDictionary` (ADR-003), returning a JSON summary.
    pub fn reject_all_staged_json(&mut self) -> io::Result<String> {
        let mut next = self.store.clone();
        let rejected_ids = next.reject_all_staged();
        if !rejected_ids.is_empty() {
            next.save_atomic_json(&self.path)?;
            self.store = next;
        }
        let payload = serde_json::json!({
            "rejected_ids": rejected_ids,
            "rejected_count": rejected_ids.len(),
            "active_count": self.active_count(),
            "staged_count": self.staged_count(),
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Enables or disables any `Active` or `Staged` entry by ID without changing its
    /// status, persists atomically, and hot-reloads `LiveDictionary`.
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
    /// (ADR-003) and skipping disk writes when no entry changed, returning a JSON summary.
    pub fn set_all_active_enabled_json(&mut self, enabled: bool) -> io::Result<String> {
        let mut next = self.store.clone();
        let updated_ids = next.set_all_active_enabled(enabled);
        if !updated_ids.is_empty() {
            self.commit_active_change(next)?;
        }
        let payload = serde_json::json!({
            "updated_ids": updated_ids,
            "updated_count": updated_ids.len(),
            "enabled": enabled,
            "active_count": self.active_count(),
            "staged_count": self.staged_count(),
            "active_rules": self.active_rule_count(),
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Removes any `Active` or `Staged` entry by ID, validates compilation, persists
    /// atomically, and hot-reloads `LiveDictionary`.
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
    /// disk writes when no entry matched, and returning a JSON summary.
    pub fn clear_entries_json(
        &mut self,
        status_filter: Option<EntryStatus>,
        enabled_filter: Option<bool>,
    ) -> io::Result<String> {
        let mut next = self.store.clone();
        let removed_ids = next.clear_entries(status_filter, enabled_filter);
        if !removed_ids.is_empty() {
            self.commit_active_change(next)?;
        }
        let payload = serde_json::json!({
            "removed_ids": removed_ids,
            "removed_count": removed_ids.len(),
            "active_count": self.active_count(),
            "staged_count": self.staged_count(),
            "remaining_count": self.store.entries().len(),
            "active_rules": self.active_rule_count(),
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Updates an existing `Active` or `Staged` entry in place and returns its updated
    /// JSON representation. Preserves `id`, `status`, `source`, and `enabled` state;
    /// editing a `Staged` entry persists atomically without activating it (ADR-003).
    pub fn update_entry_json(
        &mut self,
        id: &str,
        spoken: Vec<String>,
        written: &str,
        case_sensitive: bool,
        whole_word: bool,
    ) -> io::Result<String> {
        let mut next = self.store.clone();
        let updated =
            next.update_entry(id, spoken, written.to_string(), case_sensitive, whole_word)?;
        if updated.status == EntryStatus::Active {
            self.commit_active_change(next)?;
        } else {
            next.save_atomic_json(&self.path)?;
            self.store = next;
        }
        serde_json::to_string(&updated)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Pure read-only search over dictionary entries with optional query, status
    /// (`"active"` or `"staged"`), enabled, and limit filters, serialized as a JSON
    /// array of [`DictionaryEntry`] objects. Never mutates disk or `LiveDictionary`.
    pub fn search_entries_json(
        &self,
        query: &str,
        status_filter: Option<&str>,
        enabled_filter: Option<bool>,
        limit: Option<usize>,
    ) -> io::Result<String> {
        let status = match status_filter {
            None => None,
            Some(raw) => match raw.trim().to_ascii_lowercase().as_str() {
                "active" => Some(EntryStatus::Active),
                "staged" => Some(EntryStatus::Staged),
                _ => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        format!("invalid status filter {raw:?} (expected active or staged)"),
                    ));
                }
            },
        };
        let matched = self
            .store
            .search_entries(query, status, enabled_filter, limit);
        serde_json::to_string(&matched)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Pure read-only preview of novel candidate replacements inferred from a user's
    /// post-dictation edit, serialized as a JSON array of `{spoken, written}` objects.
    /// Never mutates disk or `LiveDictionary`.
    pub fn preview_user_edit_json(&self, dictated: &str, edited: &str) -> io::Result<String> {
        let suggestions = self.store.preview_suggestions_from_edit(dictated, edited);
        serde_json::to_string(&suggestions)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Infers candidate dictionary suggestions from a user's post-dictation edit,
    /// stages novel entries as `Staged` (`EntrySource::Suggested`), and persists
    /// atomically to disk when at least one new candidate was staged.
    ///
    /// Standing invariant (ADR-003): never mutates `LiveDictionary` or activates rules.
    /// Returns a JSON array of newly staged entry IDs for Android UI badge updates.
    pub fn record_user_edit_json(&mut self, dictated: &str, edited: &str) -> io::Result<String> {
        let suggestions = pellin_core::dictionary::suggest_candidates_from_edit(dictated, edited);
        if suggestions.is_empty() {
            return Ok("[]".to_string());
        }
        let mut next = self.store.clone();
        let ids = next.stage_suggestions(suggestions);
        if !ids.is_empty() {
            next.save_atomic_json(&self.path)?;
            self.store = next;
        }
        serde_json::to_string(&ids)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Imports user-initiated `corrections.txt` lines as Active entries and hot-reloads.
    pub fn import_corrections_txt(&mut self, text: &str) -> io::Result<usize> {
        let mut next = self.store.clone();
        let count = next.import_corrections_txt(text, EntryStatus::Active);
        self.commit_active_change(next)?;
        Ok(count)
    }

    /// Pure read-only dictionary sovereignty, provenance, and live rule count summary.
    #[must_use]
    pub fn stats(&self) -> DictionaryStats {
        self.store.stats()
    }

    /// Serializes [`Self::stats`] as JSON for Android `My words` header badges and diagnostics.
    pub fn stats_json(&self) -> io::Result<String> {
        serde_json::to_string(&self.stats())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Exports active rules in desktop-compatible `corrections.txt` format.
    pub fn export_corrections_txt(&self) -> String {
        self.store.export_corrections_txt()
    }

    fn commit_active_change(&mut self, next: DictionaryStore) -> io::Result<()> {
        // 1. Prepare: compile the immutable automaton before touching disk.
        let compiled = CompiledDictionary::compile(next.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        // 2. Persist atomically to disk.
        next.save_atomic_json(&self.path)?;
        // 3. Infallible swap into the lock-free live handle and store.
        self.live.swap_compiled(compiled);
        self.store = next;
        Ok(())
    }
}
