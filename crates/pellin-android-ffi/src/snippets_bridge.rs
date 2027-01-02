//! Shared zero-latency `Aho-Corasick` offline voice snippets bridge for Pellin Android (Phase 3 / v0.4.0).
//!
//! Thread-safety: JNI/UniFFI hosts must wrap [`AndroidSnippetsBridge`] in a `Mutex` (or
//! single-writer actor) for `&mut self` mutations and convert `io::Error` into host errors
//! without panicking across the FFI boundary.

use std::io;
use std::path::{Path, PathBuf};

use pellin_core::snippets::{CompiledSnippets, LiveSnippets, SnippetStats, SnippetStore};

/// Transactional wrapper over `pellin-core::snippets` for Android JNI/UniFFI callers.
///
/// Uses a strict prepare-then-swap sequence (compile -> atomic disk write -> infallible
/// `ArcSwap` store) so disk, in-memory store, and live matcher never split-brain.
pub struct AndroidSnippetsBridge {
    path: PathBuf,
    store: SnippetStore,
    live: LiveSnippets,
}

impl AndroidSnippetsBridge {
    /// Opens an existing `snippets.json` or initializes an empty store when `path` does not exist.
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = path.as_ref().to_path_buf();
        let store = match SnippetStore::load_json(&path) {
            Ok(loaded) => loaded,
            Err(err) if err.kind() == io::ErrorKind::NotFound => SnippetStore::new(),
            Err(err) => return Err(err),
        };
        let live = LiveSnippets::try_new(&store)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        Ok(Self { path, store, live })
    }

    /// Applies single-pass non-recursive snippet expansion in lock-free `Aho-Corasick`.
    pub fn apply_text(&self, text: &str) -> String {
        self.live.apply(text)
    }

    pub(crate) fn live_snippets(&self) -> &LiveSnippets {
        &self.live
    }

    /// Total number of stored snippets (enabled and disabled).
    pub fn snippet_count(&self) -> usize {
        self.store.entries().len()
    }

    /// Number of compiled enabled snippet triggers currently live in `Aho-Corasick`.
    pub fn active_pattern_count(&self) -> usize {
        self.live.pattern_count()
    }

    /// Pure read-only snippet counts, expansion metrics, and live pattern summary.
    #[must_use]
    pub fn stats(&self) -> SnippetStats {
        self.store.stats()
    }

    /// Serializes [`Self::stats`] as JSON for Android snippet sheet badges and diagnostics.
    pub fn stats_json(&self) -> io::Result<String> {
        serde_json::to_string(&self.stats())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Serializes all stored snippets as a JSON array for Android UI rendering.
    pub fn list_snippets_json(&self) -> io::Result<String> {
        serde_json::to_string(self.store.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Pure read-only offline search across stored snippets, returning matching entries
    /// as a JSON array for Android UI rendering. Never mutates disk or `LiveSnippets`.
    pub fn search_snippets_json(
        &self,
        query: &str,
        enabled_filter: Option<bool>,
        limit: Option<usize>,
    ) -> io::Result<String> {
        let matches = self.store.search_snippets(query, enabled_filter, limit);
        serde_json::to_string(&matches)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Adds a new enabled snippet, persists atomically, and hot-reloads `LiveSnippets`.
    /// Returns the newly assigned snippet ID.
    pub fn add_snippet(&mut self, trigger: &str, expansion: &str) -> io::Result<String> {
        let mut next = self.store.clone();
        let entry = next.add_snippet(trigger, expansion)?;
        self.commit_change(next)?;
        Ok(entry.id)
    }

    /// Updates an existing snippet's trigger and expansion, persists atomically, and hot-reloads.
    pub fn update_snippet(&mut self, id: &str, trigger: &str, expansion: &str) -> io::Result<()> {
        let mut next = self.store.clone();
        let _ = next.update_snippet(id, trigger, expansion)?;
        self.commit_change(next)
    }

    /// Enables or disables a snippet by ID, persists atomically, and hot-reloads.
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
    /// skipping disk writes when no snippet changed, and returns a JSON summary.
    pub fn set_all_enabled_json(&mut self, enabled: bool) -> io::Result<String> {
        #[derive(serde::Serialize)]
        struct BatchToggleSnippetsPayload<'a> {
            updated_ids: &'a [String],
            updated_count: usize,
            enabled: bool,
            total_count: usize,
            active_patterns: usize,
        }

        let mut next = self.store.clone();
        let updated_ids = next.set_all_enabled(enabled);
        if !updated_ids.is_empty() {
            self.commit_change(next)?;
        }
        let payload = BatchToggleSnippetsPayload {
            updated_ids: &updated_ids,
            updated_count: updated_ids.len(),
            enabled,
            total_count: self.store.entries().len(),
            active_patterns: self.live.pattern_count(),
        };
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Removes a snippet by ID, persists atomically, and hot-reloads.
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
    /// skipping disk writes when no snippet matched, and returns a JSON summary.
    pub fn clear_snippets_json(&mut self, enabled_filter: Option<bool>) -> io::Result<String> {
        #[derive(serde::Serialize)]
        struct ClearSnippetsPayload<'a> {
            removed_ids: &'a [String],
            removed_count: usize,
            remaining_count: usize,
            active_patterns: usize,
        }

        let mut next = self.store.clone();
        let removed_ids = next.clear_snippets(enabled_filter);
        if !removed_ids.is_empty() {
            self.commit_change(next)?;
        }
        let payload = ClearSnippetsPayload {
            removed_ids: &removed_ids,
            removed_count: removed_ids.len(),
            remaining_count: self.store.entries().len(),
            active_patterns: self.live.pattern_count(),
        };
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Imports snippets from portable `snippets.txt` text, persisting atomically and
    /// hot-reloading in a single transaction if any new entries were added.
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
        next.save_atomic_json(&self.path)?;
        self.live.swap_compiled(compiled);
        self.store = next;
        Ok(())
    }
}
