//! Built-in zero-latency application dictionary (ADR-003).
//!
//! Keeps ASR `greedy_search` completely untouched (0 ms decode penalty) and
//! applies deterministic post-decode replacements via an immutable
//! `AhoCorasick` (`MatchKind::LeftmostLongest`) automaton stored in a lock-free
//! `ArcSwap` for nanosecond reads and instant hot-reload.
//!
//! Case-insensitive matching uses ASCII case folding for zero-allocation
//! byte-level speed; whole-word boundaries are Unicode-aware and treat `_` as a
//! word character so `snake_case` identifiers are never mangled.

use std::collections::{HashMap, HashSet};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

/// Upper bound for persisted `dictionary.json` reads (4 MiB).
pub const MAX_DICTIONARY_BYTES: u64 = 4 * 1024 * 1024;
/// Upper bound on input byte length analyzed by [`suggest_candidates_from_edit`].
pub const MAX_EDIT_SUGGESTION_BYTES: usize = 8 * 1024;
/// Upper bound on whitespace-delimited tokens per side for LCS edit alignment.
pub const MAX_EDIT_SUGGESTION_TOKENS: usize = 256;
/// Maximum contiguous replaced token span per side treated as a dictionary candidate.
pub const MAX_EDIT_HUNK_TOKENS: usize = 3;

/// A candidate spoken -> written replacement inferred from a user's post-dictation edit.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EditSuggestion {
    /// Spoken surface form observed in the original transcript.
    pub spoken: String,
    /// Written form the user edited the transcript to.
    pub written: String,
}

use aho_corasick::{AhoCorasick, AhoCorasickBuilder, BuildError, MatchKind};
use arc_swap::ArcSwap;
use serde::{Deserialize, Serialize};

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

/// Lifecycle status of a dictionary entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntryStatus {
    /// Approved by the user and eligible for post-decode replacement.
    Active,
    /// Queued for review; never applied until explicitly approved.
    Staged,
}

/// Origin of a dictionary entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntrySource {
    /// Added directly by the user.
    Manual,
    /// Imported from a legacy `corrections.txt` or external file.
    Imported,
    /// Suggested automatically (e.g., from a user edit); starts `Staged`.
    Suggested,
}

/// A single spoken-to-written replacement rule in the user's dictionary.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DictionaryEntry {
    /// Stable entry identifier.
    pub id: String,
    /// Spoken surface variants that trigger this replacement.
    pub spoken: Vec<String>,
    /// Exact written form to paste when matched.
    pub written: String,
    /// When `true`, matches only exact byte-for-byte casing of `spoken`.
    /// When `false`, uses ASCII case-insensitive matching.
    pub case_sensitive: bool,
    /// When `true`, requires Unicode word boundaries (with `_` treated as a word char).
    pub whole_word: bool,
    /// Allows temporarily disabling an active entry without deleting it.
    pub enabled: bool,
    /// Approval status (`Active` vs `Staged`).
    pub status: EntryStatus,
    /// Provenance of the entry.
    pub source: EntrySource,
}

/// Read-only summary of dictionary entry counts, sovereignty status, provenance,
/// and deduplicated live replacement rules (ADR-003).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct DictionaryStats {
    /// Total entries in the store (`active_entries + staged_entries`).
    pub total_entries: usize,
    /// Entries with `EntryStatus::Active` (`active_enabled_entries + active_disabled_entries`).
    pub active_entries: usize,
    /// `Active` entries with `enabled == true`.
    pub active_enabled_entries: usize,
    /// `Active` entries with `enabled == false`.
    pub active_disabled_entries: usize,
    /// Entries awaiting explicit user approval (`EntryStatus::Staged`).
    pub staged_entries: usize,
    /// Entries added directly by the user (`EntrySource::Manual`).
    pub manual_entries: usize,
    /// Entries imported from `corrections.txt` or external files (`EntrySource::Imported`).
    pub imported_entries: usize,
    /// Entries suggested from post-dictation edits (`EntrySource::Suggested`).
    pub suggested_entries: usize,
    /// Number of unique compiled replacement rules that [`CompiledDictionary::compile`]
    /// activates (`Active` + `enabled` + non-empty `written`, deduplicated case-insensitively
    /// on trimmed `spoken` keys, keep-first).
    pub active_rules: usize,
}

/// Persistent store of active and staged dictionary entries.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct DictionaryStore {
    entries: Vec<DictionaryEntry>,
}

impl DictionaryStore {
    /// Creates an empty dictionary store.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns a read-only view of all stored entries.
    #[must_use]
    pub fn entries(&self) -> &[DictionaryEntry] {
        &self.entries
    }

    /// Computes a read-only [`DictionaryStats`] summary across all entries in the store.
    ///
    /// Mirrors [`CompiledDictionary::compile`] deduplication rules so `active_rules`
    /// always equals `CompiledDictionary::compile(self.entries()).rule_count()`.
    #[must_use]
    pub fn stats(&self) -> DictionaryStats {
        let mut stats = DictionaryStats {
            total_entries: self.entries.len(),
            ..DictionaryStats::default()
        };
        let mut seen_spoken: HashSet<String> = HashSet::new();

        for entry in &self.entries {
            match entry.status {
                EntryStatus::Active => {
                    stats.active_entries += 1;
                    if entry.enabled {
                        stats.active_enabled_entries += 1;
                    } else {
                        stats.active_disabled_entries += 1;
                    }
                }
                EntryStatus::Staged => {
                    stats.staged_entries += 1;
                }
            }
            match entry.source {
                EntrySource::Manual => stats.manual_entries += 1,
                EntrySource::Imported => stats.imported_entries += 1,
                EntrySource::Suggested => stats.suggested_entries += 1,
            }
            if entry.status == EntryStatus::Active
                && entry.enabled
                && !entry.written.trim().is_empty()
            {
                for spoken in &entry.spoken {
                    let trimmed = spoken.trim();
                    if !trimmed.is_empty() && seen_spoken.insert(trimmed.to_ascii_lowercase()) {
                        stats.active_rules += 1;
                    }
                }
            }
        }

        stats
    }

    /// Appends a fully constructed entry to the store.
    pub fn add_entry(&mut self, entry: DictionaryEntry) {
        self.entries.push(entry);
    }

    /// Adds a candidate entry in `Staged` status; never activates automatically.
    pub fn stage_candidate(
        &mut self,
        spoken: Vec<String>,
        written: String,
        source: EntrySource,
    ) -> String {
        let id = next_entry_id(&written);
        self.entries.push(DictionaryEntry {
            id: id.clone(),
            spoken,
            written,
            case_sensitive: false,
            whole_word: true,
            enabled: true,
            status: EntryStatus::Staged,
            source,
        });
        id
    }

    /// Moves a `Staged` entry to `Active` after explicit user approval.
    /// Returns `true` only if a staged entry transitioned to `Active`.
    pub fn approve(&mut self, id: &str) -> bool {
        if let Some(entry) = self
            .entries
            .iter_mut()
            .find(|e| e.id == id && e.status == EntryStatus::Staged)
        {
            entry.status = EntryStatus::Active;
            true
        } else {
            false
        }
    }

    /// Rejects and removes a `Staged` entry; leaves `Active` entries untouched.
    pub fn reject(&mut self, id: &str) -> bool {
        let before = self.entries.len();
        self.entries
            .retain(|e| !(e.id == id && e.status == EntryStatus::Staged));
        self.entries.len() < before
    }

    /// Promotes every `Staged` entry to `Active` in order after explicit user batch
    /// approval, returning the IDs of the newly activated entries. Leaves already
    /// `Active` entries untouched (ADR-003).
    pub fn approve_all_staged(&mut self) -> Vec<String> {
        let mut approved = Vec::new();
        for entry in &mut self.entries {
            if entry.status == EntryStatus::Staged {
                entry.status = EntryStatus::Active;
                approved.push(entry.id.clone());
            }
        }
        approved
    }

    /// Rejects and removes every `Staged` entry in order, returning the removed IDs.
    /// Leaves all `Active` entries untouched (ADR-003).
    pub fn reject_all_staged(&mut self) -> Vec<String> {
        let mut rejected = Vec::new();
        self.entries.retain(|entry| {
            if entry.status == EntryStatus::Staged {
                rejected.push(entry.id.clone());
                false
            } else {
                true
            }
        });
        rejected
    }

    /// Enables or disables an entry by ID.
    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> bool {
        if let Some(entry) = self.entries.iter_mut().find(|e| e.id == id) {
            entry.enabled = enabled;
            true
        } else {
            false
        }
    }

    /// Enables or disables every `Active` entry in entry order, leaving all `Staged`
    /// entries untouched (ADR-003 staged sovereignty). Returns the IDs of `Active`
    /// entries whose `enabled` state actually changed.
    pub fn set_all_active_enabled(&mut self, enabled: bool) -> Vec<String> {
        let mut updated = Vec::new();
        for entry in &mut self.entries {
            if entry.status == EntryStatus::Active && entry.enabled != enabled {
                entry.enabled = enabled;
                updated.push(entry.id.clone());
            }
        }
        updated
    }

    /// Removes an entry of any status by ID.
    pub fn remove(&mut self, id: &str) -> bool {
        let before = self.entries.len();
        self.entries.retain(|e| e.id != id);
        self.entries.len() < before
    }

    /// Removes entries matching optional `status_filter` and `enabled_filter`,
    /// preserving the order of remaining entries. Returns removed entry IDs in
    /// original entry order.
    pub fn clear_entries(
        &mut self,
        status_filter: Option<EntryStatus>,
        enabled_filter: Option<bool>,
    ) -> Vec<String> {
        let mut removed = Vec::new();
        self.entries.retain(|entry| {
            let status_match = status_filter.is_none_or(|s| entry.status == s);
            let enabled_match = enabled_filter.is_none_or(|en| entry.enabled == en);
            if status_match && enabled_match {
                removed.push(entry.id.clone());
                false
            } else {
                true
            }
        });
        removed
    }

    /// Updates an existing entry's `spoken` variants, `written` form, `case_sensitive`,
    /// and `whole_word` flags in place while preserving `id`, `status` (`Active` vs
    /// `Staged`), `source`, and `enabled` state (ADR-003 staged sovereignty).
    pub fn update_entry(
        &mut self,
        id: &str,
        spoken: Vec<String>,
        written: String,
        case_sensitive: bool,
        whole_word: bool,
    ) -> io::Result<DictionaryEntry> {
        let clean_written = written.trim().to_string();
        if clean_written.is_empty() || clean_written.chars().any(char::is_control) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "written form must be non-empty and contain no control characters",
            ));
        }
        if spoken.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "spoken variants must be non-empty",
            ));
        }
        let mut deduped_spoken: Vec<String> = Vec::with_capacity(spoken.len());
        for raw in spoken {
            let trimmed = raw.trim();
            if trimmed.is_empty() || trimmed.chars().any(char::is_control) {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "spoken variant must be non-empty and contain no control characters",
                ));
            }
            let duplicate = if case_sensitive {
                deduped_spoken.iter().any(|existing| existing == trimmed)
            } else {
                deduped_spoken
                    .iter()
                    .any(|existing| existing.eq_ignore_ascii_case(trimmed))
            };
            if !duplicate {
                deduped_spoken.push(trimmed.to_string());
            }
        }
        let Some(entry) = self.entries.iter_mut().find(|e| e.id == id) else {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("dictionary entry not found: {id}"),
            ));
        };
        entry.spoken = deduped_spoken;
        entry.written = clean_written;
        entry.case_sensitive = case_sensitive;
        entry.whole_word = whole_word;
        Ok(entry.clone())
    }

    /// Pure read-only search over dictionary entries with optional query, status,
    /// enabled, and limit filters.
    ///
    /// Matches trimmed Unicode-lowercased `query` as a substring against `id`,
    /// `written`, or any `spoken` alias. `limit = Some(0)` returns an empty list.
    #[must_use]
    pub fn search_entries(
        &self,
        query: &str,
        status: Option<EntryStatus>,
        enabled: Option<bool>,
        limit: Option<usize>,
    ) -> Vec<&DictionaryEntry> {
        let needle = query.trim().to_lowercase();
        let iter = self.entries.iter().filter(|entry| {
            if let Some(expected_status) = status {
                if entry.status != expected_status {
                    return false;
                }
            }
            if let Some(expected_enabled) = enabled {
                if entry.enabled != expected_enabled {
                    return false;
                }
            }
            if needle.is_empty() {
                return true;
            }
            entry.id.to_lowercase().contains(&needle)
                || entry.written.to_lowercase().contains(&needle)
                || entry
                    .spoken
                    .iter()
                    .any(|spoken| spoken.to_lowercase().contains(&needle))
        });

        match limit {
            Some(max) => iter.take(max).collect(),
            None => iter.collect(),
        }
    }

    /// Pure read-only preview of novel candidate replacements inferred from a user's
    /// post-dictation edit, excluding any candidate whose ASCII-lowercased `spoken` form
    /// already exists in either `Active` or `Staged` entries.
    #[must_use]
    pub fn preview_suggestions_from_edit(
        &self,
        dictated: &str,
        edited: &str,
    ) -> Vec<EditSuggestion> {
        let suggestions = suggest_candidates_from_edit(dictated, edited);
        if suggestions.is_empty() {
            return Vec::new();
        }
        let mut seen_spoken: HashSet<String> = self
            .entries
            .iter()
            .flat_map(|e| e.spoken.iter().map(|sp| sp.trim().to_ascii_lowercase()))
            .filter(|s| !s.is_empty())
            .collect();

        suggestions
            .into_iter()
            .filter(|suggestion| {
                let key = suggestion.spoken.trim().to_ascii_lowercase();
                !key.is_empty() && seen_spoken.insert(key)
            })
            .collect()
    }

    /// Extracts candidate replacements from a user's post-dictation edit and stages
    /// novel entries as `EntryStatus::Staged` with `EntrySource::Suggested`.
    ///
    /// Skips any candidate whose ASCII-lowercased `spoken` form already exists in
    /// either `Active` or `Staged` entries, and never activates rules automatically
    /// (ADR-003 sovereignty). Returns the IDs of newly staged entries.
    pub fn stage_suggestions_from_edit(&mut self, dictated: &str, edited: &str) -> Vec<String> {
        let suggestions = self.preview_suggestions_from_edit(dictated, edited);
        self.stage_suggestions(suggestions)
    }

    /// Stages pre-extracted [`EditSuggestion`] candidates as `EntryStatus::Staged`
    /// with `EntrySource::Suggested`, deduplicating case-insensitively against
    /// existing `Active` and `Staged` entries.
    pub fn stage_suggestions(&mut self, suggestions: Vec<EditSuggestion>) -> Vec<String> {
        if suggestions.is_empty() {
            return Vec::new();
        }
        let mut seen_spoken: HashSet<String> = self
            .entries
            .iter()
            .flat_map(|e| e.spoken.iter().map(|sp| sp.trim().to_ascii_lowercase()))
            .filter(|s| !s.is_empty())
            .collect();

        let mut staged_ids = Vec::new();
        for suggestion in suggestions {
            let key = suggestion.spoken.trim().to_ascii_lowercase();
            if key.is_empty() || !seen_spoken.insert(key) {
                continue;
            }
            let id = self.stage_candidate(
                vec![suggestion.spoken],
                suggestion.written,
                EntrySource::Suggested,
            );
            staged_ids.push(id);
        }
        staged_ids
    }

    /// Persists the store atomically via exclusive sibling temp file + `sync_all` + rename.
    pub fn save_atomic_json(&self, path: &Path) -> io::Result<()> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)?;
            }
        }
        let payload = serde_json::to_vec_pretty(self)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;

        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("dictionary.json");
        let tmp_name = format!(
            ".{file_name}.{}.{}.tmp",
            std::process::id(),
            NEXT_ID.fetch_add(1, Ordering::Relaxed)
        );
        let tmp_path = path.with_file_name(tmp_name);

        let write_result = (|| -> io::Result<()> {
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp_path)?;
            file.write_all(&payload)?;
            file.write_all(b"\n")?;
            file.sync_all()?;
            Ok(())
        })();

        if let Err(err) = write_result {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }

        if let Err(err) = fs::rename(&tmp_path, path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }

        #[cfg(unix)]
        if let Some(parent) = path.parent() {
            let dir_path = if parent.as_os_str().is_empty() {
                Path::new(".")
            } else {
                parent
            };
            if let Ok(dir) = fs::File::open(dir_path) {
                let _ = dir.sync_all();
            }
        }

        Ok(())
    }

    /// Loads a previously saved `dictionary.json` store.
    ///
    /// Rejects symlinks and non-regular files (`InvalidInput`), verifies the opened
    /// file matches the pre-open metadata on Unix (`(dev, ino)` TOCTOU guard), and
    /// bounds reads to [`MAX_DICTIONARY_BYTES`] (`InvalidData`).
    pub fn load_json(path: &Path) -> io::Result<Self> {
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("dictionary path must not be a symlink: {}", path.display()),
            ));
        }
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("dictionary path is not a regular file: {}", path.display()),
            ));
        }
        if meta.len() > MAX_DICTIONARY_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "dictionary file exceeds maximum size ({MAX_DICTIONARY_BYTES} bytes): {}",
                    path.display()
                ),
            ));
        }
        let file = File::open(path)?;
        let open_meta = file.metadata()?;
        verify_opened_dictionary_file(path, &meta, &open_meta, MAX_DICTIONARY_BYTES)?;
        let cap = usize::try_from(open_meta.len())
            .unwrap_or(0)
            .min(MAX_DICTIONARY_BYTES as usize);
        let mut bytes = Vec::with_capacity(cap);
        file.take(MAX_DICTIONARY_BYTES.saturating_add(1))
            .read_to_end(&mut bytes)?;
        if bytes.len() as u64 > MAX_DICTIONARY_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "dictionary file exceeds maximum size ({MAX_DICTIONARY_BYTES} bytes): {}",
                    path.display()
                ),
            ));
        }
        serde_json::from_slice(&bytes).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))
    }

    /// Imports legacy `corrections.txt` (`heard -> written` or bare `written` lines).
    ///
    /// Strips `#` comments at start-of-line or preceded by whitespace (preserving terms
    /// like `C#` and `F#`), deduplicates on ASCII-lowercased `spoken` key (keep-first),
    /// and returns the number of newly added entries.
    pub fn import_corrections_txt(&mut self, text: &str, status: EntryStatus) -> usize {
        let mut seen_spoken: HashSet<String> = self
            .entries
            .iter()
            .flat_map(|e| e.spoken.iter().map(|sp| sp.trim().to_ascii_lowercase()))
            .filter(|s| !s.is_empty())
            .collect();

        let mut added = 0usize;
        for raw_line in text.lines() {
            let line = strip_comment(raw_line).trim();
            if line.is_empty() {
                continue;
            }
            let (spoken, written, is_bare) = if let Some((heard, correct)) = line.split_once("->") {
                let heard = heard.trim();
                let correct = correct.trim();
                if heard.is_empty() || correct.is_empty() {
                    continue;
                }
                (heard.to_string(), correct.to_string(), false)
            } else {
                (line.to_string(), line.to_string(), true)
            };

            let key = spoken.to_ascii_lowercase();
            if !seen_spoken.insert(key) {
                continue;
            }

            // A bare all-lowercase word from corrections.txt is a vocabulary hint, not a
            // rule to downgrade already-capitalized text (e.g., "Claude" -> "claude").
            let case_sensitive = is_bare && !written.chars().any(char::is_uppercase);

            let id = next_entry_id(&written);
            self.entries.push(DictionaryEntry {
                id,
                spoken: vec![spoken],
                written,
                case_sensitive,
                whole_word: true,
                enabled: true,
                status,
                source: EntrySource::Imported,
            });
            added += 1;
        }
        added
    }

    /// Exports `Active` + `enabled` entries with non-empty spoken/written text
    /// in `corrections.txt` format.
    #[must_use]
    pub fn export_corrections_txt(&self) -> String {
        let mut out = String::new();
        let mut seen_spoken: HashSet<String> = HashSet::new();
        for entry in &self.entries {
            if entry.status != EntryStatus::Active || !entry.enabled {
                continue;
            }
            let written = entry.written.trim();
            if written.is_empty() {
                continue;
            }
            for spoken in &entry.spoken {
                let spoken = spoken.trim();
                if spoken.is_empty() || !seen_spoken.insert(spoken.to_ascii_lowercase()) {
                    continue;
                }
                if spoken == written {
                    out.push_str(written);
                } else {
                    out.push_str(spoken);
                    out.push_str(" -> ");
                    out.push_str(written);
                }
                out.push('\n');
            }
        }
        out
    }
}

#[derive(Debug, Clone)]
struct CompiledRule {
    raw_spoken: String,
    written: String,
    case_sensitive: bool,
    whole_word: bool,
}

/// Immutable compiled dictionary ready for lock-free concurrent reads.
#[derive(Debug)]
pub struct CompiledDictionary {
    automaton: Option<AhoCorasick>,
    rules: Vec<CompiledRule>,
    /// Fallback index by lowercased first byte, sorted by descending `raw_spoken.len()`.
    /// Consulted only when the `LeftmostLongest` hit at `abs_start` fails boundary or case checks.
    by_first_byte: HashMap<u8, Vec<usize>>,
}

impl CompiledDictionary {
    /// Compiles all `Active` + `enabled` entries with non-empty spoken/written text.
    ///
    /// Deduplicates conflicting ASCII-lowercased `spoken` keys (keep-first) so no
    /// unreachable shadowed rules are compiled.
    pub fn compile(entries: &[DictionaryEntry]) -> Result<Self, BuildError> {
        let mut patterns: Vec<String> = Vec::new();
        let mut rules: Vec<CompiledRule> = Vec::new();
        let mut seen_spoken: HashSet<String> = HashSet::new();

        for entry in entries {
            if entry.status != EntryStatus::Active || !entry.enabled {
                continue;
            }
            let written = entry.written.trim();
            if written.is_empty() {
                continue;
            }
            for spoken in &entry.spoken {
                let trimmed = spoken.trim();
                if trimmed.is_empty() {
                    continue;
                }
                if !seen_spoken.insert(trimmed.to_ascii_lowercase()) {
                    continue;
                }
                patterns.push(trimmed.to_string());
                rules.push(CompiledRule {
                    raw_spoken: trimmed.to_string(),
                    written: written.to_string(),
                    case_sensitive: entry.case_sensitive,
                    whole_word: entry.whole_word,
                });
            }
        }

        let automaton = if patterns.is_empty() {
            None
        } else {
            Some(
                AhoCorasickBuilder::new()
                    .ascii_case_insensitive(true)
                    .match_kind(MatchKind::LeftmostLongest)
                    .build(&patterns)?,
            )
        };

        let mut by_first_byte: HashMap<u8, Vec<usize>> = HashMap::new();
        for (idx, rule) in rules.iter().enumerate() {
            if let Some(&b) = rule.raw_spoken.as_bytes().first() {
                by_first_byte
                    .entry(b.to_ascii_lowercase())
                    .or_default()
                    .push(idx);
            }
        }
        for bucket in by_first_byte.values_mut() {
            bucket.sort_by(|&a, &b| {
                rules[b]
                    .raw_spoken
                    .len()
                    .cmp(&rules[a].raw_spoken.len())
                    .then_with(|| a.cmp(&b))
            });
        }

        Ok(Self {
            automaton,
            rules,
            by_first_byte,
        })
    }

    /// Applies all compiled rules to `text`, returning the rewritten string.
    #[must_use]
    pub fn apply(&self, text: &str) -> String {
        self.apply_with_stats(text).0
    }

    /// Applies all compiled rules to `text`, returning `(rewritten, replacement_count)`.
    #[must_use]
    pub fn apply_with_stats(&self, text: &str) -> (String, usize) {
        let Some(ac) = &self.automaton else {
            return (text.to_string(), 0);
        };
        if text.is_empty() {
            return (String::new(), 0);
        }

        let mut out = String::with_capacity(text.len());
        let mut cursor = 0usize;
        let mut replacements = 0usize;

        while cursor < text.len() {
            let Some(mat) = ac.find(&text[cursor..]) else {
                out.push_str(&text[cursor..]);
                break;
            };

            let abs_start = cursor + mat.start();
            let abs_end = cursor + mat.end();
            let primary_idx = mat.pattern().as_usize();
            let primary = &self.rules[primary_idx];

            let chosen = if rule_matches_at(text, abs_start, abs_end, primary) {
                Some((primary, abs_end))
            } else {
                self.find_fallback_at(text, abs_start, primary_idx)
            };

            if let Some((rule, end)) = chosen {
                out.push_str(&text[cursor..abs_start]);
                let matched = &text[abs_start..end];
                if matched != rule.written {
                    replacements += 1;
                }
                out.push_str(&rule.written);
                cursor = end;
            } else {
                let next_char_len = text[abs_start..].chars().next().map_or(1, char::len_utf8);
                let advance_to = abs_start + next_char_len;
                out.push_str(&text[cursor..advance_to]);
                cursor = advance_to;
            }
        }

        (out, replacements)
    }

    fn find_fallback_at<'a>(
        &'a self,
        text: &str,
        abs_start: usize,
        skip_idx: usize,
    ) -> Option<(&'a CompiledRule, usize)> {
        let first = text.as_bytes().get(abs_start)?.to_ascii_lowercase();
        let bucket = self.by_first_byte.get(&first)?;
        for &idx in bucket {
            if idx == skip_idx {
                continue;
            }
            let rule = &self.rules[idx];
            let end = abs_start + rule.raw_spoken.len();
            if end > text.len() || !text.is_char_boundary(end) {
                continue;
            }
            let candidate = &text[abs_start..end];
            if candidate.eq_ignore_ascii_case(&rule.raw_spoken)
                && rule_matches_at(text, abs_start, end, rule)
            {
                return Some((rule, end));
            }
        }
        None
    }

    /// Returns the number of active compiled replacement rules.
    #[must_use]
    pub fn rule_count(&self) -> usize {
        self.rules.len()
    }
}

/// Thread-safe, lock-free hot-reloadable dictionary handle backed by `ArcSwap`.
#[derive(Debug)]
pub struct LiveDictionary {
    inner: ArcSwap<CompiledDictionary>,
}

impl LiveDictionary {
    /// Compiles `store` into a new `LiveDictionary`.
    pub fn try_new(store: &DictionaryStore) -> Result<Self, BuildError> {
        let compiled = CompiledDictionary::compile(store.entries())?;
        Ok(Self {
            inner: ArcSwap::from_pointee(compiled),
        })
    }

    /// Recompiles `store` and atomically swaps the active automaton without blocking readers.
    pub fn try_reload(&self, store: &DictionaryStore) -> Result<(), BuildError> {
        let next = Arc::new(CompiledDictionary::compile(store.entries())?);
        self.inner.store(next);
        Ok(())
    }

    /// Atomically swaps a pre-compiled dictionary snapshot into the live handle without
    /// any fallible work (used for prepare-then-swap transactional persistence).
    pub fn swap_compiled(&self, compiled: CompiledDictionary) {
        self.inner.store(Arc::new(compiled));
    }

    /// Applies the currently loaded dictionary to `text`.
    #[must_use]
    pub fn apply(&self, text: &str) -> String {
        self.inner.load().apply(text)
    }

    /// Applies the currently loaded dictionary to `text`, returning `(rewritten, replacement_count)`.
    #[must_use]
    pub fn apply_with_stats(&self, text: &str) -> (String, usize) {
        self.inner.load().apply_with_stats(text)
    }

    /// Returns the number of active rules in the currently loaded dictionary.
    #[must_use]
    pub fn rule_count(&self) -> usize {
        self.inner.load().rule_count()
    }
}

fn rule_matches_at(text: &str, start: usize, end: usize, rule: &CompiledRule) -> bool {
    let boundary_ok = !rule.whole_word || is_unicode_word_boundary(text, start, end);
    let case_ok = !rule.case_sensitive || text[start..end] == rule.raw_spoken;
    boundary_ok && case_ok
}

fn is_word_char(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

fn is_unicode_word_boundary(text: &str, start: usize, end: usize) -> bool {
    let left_ok = text[..start]
        .chars()
        .next_back()
        .is_none_or(|c| !is_word_char(c));
    let right_ok = text[end..].chars().next().is_none_or(|c| !is_word_char(c));
    left_ok && right_ok
}

/// Strips `#` comments only when `#` begins the line (after optional whitespace)
/// or is preceded by ASCII whitespace, preserving terms like `C#` and `F#`.
fn strip_comment(raw_line: &str) -> &str {
    let trimmed_start = raw_line.trim_start();
    if trimmed_start.starts_with('#') {
        return "";
    }
    let bytes = raw_line.as_bytes();
    for i in 1..bytes.len() {
        if bytes[i] == b'#' && bytes[i - 1].is_ascii_whitespace() {
            return &raw_line[..i];
        }
    }
    raw_line
}

fn next_entry_id(written: &str) -> String {
    let seq = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let slug: String = written
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(16)
        .map(|c| c.to_ascii_lowercase())
        .collect();
    if slug.is_empty() {
        format!("entry-{seq}")
    } else {
        format!("{slug}-{seq}")
    }
}

fn verify_opened_dictionary_file(
    path: &Path,
    _pre_meta: &fs::Metadata,
    open_meta: &fs::Metadata,
    max_bytes: u64,
) -> io::Result<()> {
    if !open_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("dictionary path is not a regular file: {}", path.display()),
        ));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if (_pre_meta.dev(), _pre_meta.ino()) != (open_meta.dev(), open_meta.ino()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("dictionary file changed during open: {}", path.display()),
            ));
        }
    }
    if open_meta.len() > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "dictionary file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    Ok(())
}

/// Deterministically extracts bounded spoken -> written replacement candidates from a
/// user's post-dictation edit using exact-token LCS alignment.
///
/// Filters out punctuation-only edits, pure insertions/deletions, numeric-only tokens
/// (ADR-004), single-character spoken tokens, whole-sentence rewrites (> 3 tokens per
/// replaced hunk), and oversized inputs (> [`MAX_EDIT_SUGGESTION_BYTES`] bytes or >
/// [`MAX_EDIT_SUGGESTION_TOKENS`] tokens per side). Deduplicates by ASCII-lowercased
/// `spoken` key (keep-first).
#[must_use]
pub fn suggest_candidates_from_edit(dictated: &str, edited: &str) -> Vec<EditSuggestion> {
    if dictated == edited
        || dictated.len() > MAX_EDIT_SUGGESTION_BYTES
        || edited.len() > MAX_EDIT_SUGGESTION_BYTES
    {
        return Vec::new();
    }

    let orig = tokenize_for_edit_diff(dictated);
    let edit = tokenize_for_edit_diff(edited);
    if orig.is_empty()
        || edit.is_empty()
        || orig.len() > MAX_EDIT_SUGGESTION_TOKENS
        || edit.len() > MAX_EDIT_SUGGESTION_TOKENS
    {
        return Vec::new();
    }

    let n = orig.len();
    let m = edit.len();
    let stride = m + 1;
    let mut dp = vec![0u16; (n + 1) * stride];
    for i in (0..n).rev() {
        for j in (0..m).rev() {
            dp[i * stride + j] = if orig[i] == edit[j] {
                dp[(i + 1) * stride + (j + 1)] + 1
            } else {
                dp[(i + 1) * stride + j].max(dp[i * stride + (j + 1)])
            };
        }
    }

    let mut anchors: Vec<(usize, usize)> = Vec::new();
    let (mut i, mut j) = (0usize, 0usize);
    while i < n && j < m {
        if orig[i] == edit[j] {
            anchors.push((i, j));
            i += 1;
            j += 1;
        } else if dp[(i + 1) * stride + j] >= dp[i * stride + (j + 1)] {
            i += 1;
        } else {
            j += 1;
        }
    }
    let has_anchor = !anchors.is_empty();
    anchors.push((n, m));

    let mut out = Vec::new();
    let mut seen_spoken: HashSet<String> = HashSet::new();
    let (mut prev_i, mut prev_j) = (0usize, 0usize);

    for (anchor_i, anchor_j) in anchors {
        let orig_span = &orig[prev_i..anchor_i];
        let edit_span = &edit[prev_j..anchor_j];
        let zero_anchor_multi_rewrite = !has_anchor && orig_span.len() >= 2 && edit_span.len() >= 2;
        if !orig_span.is_empty()
            && !edit_span.is_empty()
            && !zero_anchor_multi_rewrite
            && orig_span.len() <= MAX_EDIT_HUNK_TOKENS
            && edit_span.len() <= MAX_EDIT_HUNK_TOKENS
        {
            let spoken = orig_span.join(" ");
            let written = edit_span.join(" ");
            if spoken != written
                && spoken.chars().count() >= 2
                && !is_numeric_only(&spoken)
                && !is_numeric_only(&written)
                && seen_spoken.insert(spoken.to_ascii_lowercase())
            {
                out.push(EditSuggestion { spoken, written });
            }
        }
        prev_i = anchor_i.saturating_add(1);
        prev_j = anchor_j.saturating_add(1);
    }

    out
}

fn tokenize_for_edit_diff(text: &str) -> Vec<&str> {
    text.split_whitespace()
        .map(trim_edge_punct)
        .filter(|tok| !tok.is_empty())
        .collect()
}

fn trim_edge_punct(token: &str) -> &str {
    let trimmed_start = token.trim_start_matches(|c: char| !c.is_alphanumeric());
    trimmed_start.trim_end_matches(|c: char| !c.is_alphanumeric() && c != '#' && c != '+')
}

fn is_numeric_only(s: &str) -> bool {
    s.chars().any(char::is_numeric) && !s.chars().any(char::is_alphabetic)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    #[test]
    fn verify_opened_dictionary_file_rejects_dev_ino_mismatch() {
        let dir = std::env::temp_dir().join(format!(
            "pellin_dict_toctou_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let file_a = dir.join("a.json");
        let file_b = dir.join("b.json");
        fs::write(&file_a, b"{}").unwrap();
        fs::write(&file_b, b"{}").unwrap();

        let pre_meta = fs::symlink_metadata(&file_a).unwrap();
        let open_meta = File::open(&file_b).unwrap().metadata().unwrap();
        let err =
            verify_opened_dictionary_file(&file_a, &pre_meta, &open_meta, MAX_DICTIONARY_BYTES)
                .expect_err("swapped inode must be rejected");
        assert_eq!(err.kind(), io::ErrorKind::InvalidInput);
        assert!(err.to_string().contains("changed during open"));

        let same_open = File::open(&file_a).unwrap().metadata().unwrap();
        verify_opened_dictionary_file(&file_a, &pre_meta, &same_open, MAX_DICTIONARY_BYTES)
            .expect("matching inode must succeed");

        let _ = fs::remove_dir_all(&dir);
    }
}
