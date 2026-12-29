//! Shared zero-latency `Aho-Corasick` dictionary bridge for Pellin Android (ADR-003, ADR-005).

use std::io;
use std::path::{Path, PathBuf};

use pellin_core::dictionary::{
    CompiledDictionary, DictionaryStore, EntrySource, EntryStatus, LiveDictionary,
};

/// Transactional wrapper over `pellin-core::dictionary` for Android JNI/UniFFI callers.
///
/// Enforces `Staged -> Active` sovereignty and guarantees atomic disk persistence before
/// committing in-memory or live state.
pub struct AndroidDictionaryBridge {
    path: PathBuf,
    store: DictionaryStore,
    live: LiveDictionary,
}

impl AndroidDictionaryBridge {
    /// Opens an existing `dictionary.json` or initializes an empty store at `path`.
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = path.as_ref().to_path_buf();
        let store = if path.exists() {
            DictionaryStore::load_json(&path)?
        } else {
            DictionaryStore::new()
        };
        let live = LiveDictionary::try_new(&store)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        Ok(Self { path, store, live })
    }

    /// Applies all active dictionary rules in a single lock-free `Aho-Corasick` pass.
    pub fn apply_text(&self, text: &str) -> String {
        self.live.apply(text)
    }

    /// Number of `Active` rules currently loaded.
    pub fn active_count(&self) -> usize {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Active)
            .count()
    }

    /// Number of `Staged` candidates awaiting user approval.
    pub fn staged_count(&self) -> usize {
        self.store
            .entries()
            .iter()
            .filter(|e| e.status == EntryStatus::Staged)
            .count()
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

    /// Imports user-initiated `corrections.txt` lines as Active entries and hot-reloads.
    pub fn import_corrections_txt(&mut self, text: &str) -> io::Result<usize> {
        let mut next = self.store.clone();
        let count = next.import_corrections_txt(text, EntryStatus::Active);
        self.commit_active_change(next)?;
        Ok(count)
    }

    /// Exports active rules in desktop-compatible `corrections.txt` format.
    pub fn export_corrections_txt(&self) -> String {
        self.store.export_corrections_txt()
    }

    fn commit_active_change(&mut self, next: DictionaryStore) -> io::Result<()> {
        CompiledDictionary::compile(next.entries())
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        next.save_atomic_json(&self.path)?;
        self.live
            .try_reload(&next)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        self.store = next;
        Ok(())
    }
}
