//! Zero-latency offline voice snippets engine (Phase 3 / v0.4.0).
//!
//! Expands user-authored spoken triggers (for example, `"my calendly"` ->
//! `"https://cal.com/joel"` or `"sign off"` -> `"Best,\nJoel"`) in a single
//! non-recursive O(n) pass via an immutable `AhoCorasick`
//! (`MatchKind::LeftmostLongest`) automaton stored in a lock-free `ArcSwap`.
//!
//! Guarantees:
//! - Zero decode penalty (`greedy_search` untouched; runs post-decode).
//! - Single-pass non-recursive expansion (an expansion can never trigger
//!   another snippet, preventing infinite expansion loops).
//! - Unicode word-boundary enforcement with `_` treated as a word character
//!   so partial words and `snake_case` identifiers are never mangled.
//! - Hardened atomic JSON persistence (symlink/TOCTOU/size guards).

use std::collections::{HashMap, HashSet};
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use aho_corasick::{AhoCorasick, AhoCorasickBuilder, BuildError, MatchKind};
use arc_swap::ArcSwap;
use serde::{Deserialize, Serialize};

/// Upper bound for persisted `snippets.json` reads (4 MiB).
pub const MAX_SNIPPETS_BYTES: u64 = 4 * 1024 * 1024;
/// Upper bound on a single snippet trigger phrase in bytes.
pub const MAX_SNIPPET_TRIGGER_BYTES: usize = 256;
/// Upper bound on a single snippet expansion body in bytes (16 KiB).
pub const MAX_SNIPPET_EXPANSION_BYTES: usize = 16 * 1024;

static NEXT_SNIPPET_ID: AtomicU64 = AtomicU64::new(1);

/// Validation and CRUD errors for [`SnippetStore`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SnippetError {
    /// Trigger phrase is empty or whitespace-only.
    EmptyTrigger,
    /// Expansion body is empty.
    EmptyExpansion,
    /// Trigger phrase exceeds [`MAX_SNIPPET_TRIGGER_BYTES`].
    TriggerTooLong,
    /// Expansion body exceeds [`MAX_SNIPPET_EXPANSION_BYTES`].
    ExpansionTooLong,
    /// Another snippet already owns this ASCII-lowercased trigger phrase.
    DuplicateTrigger,
    /// Target snippet ID does not exist in the store.
    NotFound,
}

impl fmt::Display for SnippetError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::EmptyTrigger => write!(f, "snippet trigger must not be empty"),
            Self::EmptyExpansion => write!(f, "snippet expansion must not be empty"),
            Self::TriggerTooLong => {
                write!(
                    f,
                    "snippet trigger exceeds {MAX_SNIPPET_TRIGGER_BYTES} bytes"
                )
            }
            Self::ExpansionTooLong => write!(
                f,
                "snippet expansion exceeds {MAX_SNIPPET_EXPANSION_BYTES} bytes"
            ),
            Self::DuplicateTrigger => write!(f, "snippet trigger already exists"),
            Self::NotFound => write!(f, "snippet id not found"),
        }
    }
}

impl std::error::Error for SnippetError {}

impl From<SnippetError> for io::Error {
    fn from(err: SnippetError) -> Self {
        let kind = match err {
            SnippetError::EmptyTrigger
            | SnippetError::EmptyExpansion
            | SnippetError::TriggerTooLong
            | SnippetError::ExpansionTooLong => io::ErrorKind::InvalidInput,
            SnippetError::DuplicateTrigger => io::ErrorKind::AlreadyExists,
            SnippetError::NotFound => io::ErrorKind::NotFound,
        };
        io::Error::new(kind, err)
    }
}

/// A single spoken-trigger to verbatim-expansion voice snippet.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SnippetEntry {
    /// Stable snippet identifier.
    pub id: String,
    /// Spoken trigger phrase (trimmed; matched case-insensitively on word boundaries).
    pub trigger: String,
    /// Verbatim replacement text (may contain newlines, URLs, addresses, etc.).
    pub expansion: String,
    /// Allows temporarily disabling a snippet without deleting it.
    pub enabled: bool,
}

/// Read-only summary of stored voice snippets, expansion payload metrics,
/// and deduplicated compiled trigger count.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SnippetStats {
    /// Total snippets in the store (`enabled_snippets + disabled_snippets`).
    pub total_snippets: usize,
    /// Snippets with `enabled == true`.
    pub enabled_snippets: usize,
    /// Snippets with `enabled == false`.
    pub disabled_snippets: usize,
    /// Number of unique compiled trigger rules that [`CompiledSnippets::compile`]
    /// activates (`enabled` + non-empty trimmed `trigger` + non-empty `expansion`,
    /// deduplicated ASCII-case-insensitively on trimmed `trigger`, keep-first).
    pub active_patterns: usize,
    /// Snippets whose `expansion` contains at least one newline (`'\n'`).
    pub multiline_snippets: usize,
    /// Sum of `expansion.len()` in bytes across all stored snippets.
    pub total_expansion_bytes: usize,
}

/// Persistent store of user-authored voice snippets.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SnippetStore {
    entries: Vec<SnippetEntry>,
}

impl SnippetStore {
    /// Creates an empty snippet store.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns a read-only slice of all stored snippets.
    #[must_use]
    pub fn entries(&self) -> &[SnippetEntry] {
        &self.entries
    }

    /// Computes a read-only [`SnippetStats`] summary across all stored snippets.
    ///
    /// Mirrors [`CompiledSnippets::compile`] deduplication rules so `active_patterns`
    /// always equals `CompiledSnippets::compile(self.entries()).pattern_count()`.
    #[must_use]
    pub fn stats(&self) -> SnippetStats {
        let mut stats = SnippetStats {
            total_snippets: self.entries.len(),
            ..SnippetStats::default()
        };
        let mut seen_triggers: HashSet<String> = HashSet::new();

        for entry in &self.entries {
            if entry.enabled {
                stats.enabled_snippets += 1;
            } else {
                stats.disabled_snippets += 1;
            }
            if entry.expansion.contains('\n') {
                stats.multiline_snippets += 1;
            }
            stats.total_expansion_bytes = stats
                .total_expansion_bytes
                .saturating_add(entry.expansion.len());

            if entry.enabled && !entry.expansion.is_empty() {
                let trigger = entry.trigger.trim();
                if !trigger.is_empty() && seen_triggers.insert(trigger.to_ascii_lowercase()) {
                    stats.active_patterns += 1;
                }
            }
        }

        stats
    }

    /// Pure read-only offline search and filter across all stored snippets.
    ///
    /// Matches `query` (trimmed, case-insensitive Unicode substring) against `id`,
    /// `trigger`, and `expansion`; optionally filters by `enabled`; and caps output
    /// to `limit` when provided (`Some(0)` returns an empty list). Preserves store
    /// order and never mutates the store.
    #[must_use]
    pub fn search_snippets(
        &self,
        query: &str,
        enabled: Option<bool>,
        limit: Option<usize>,
    ) -> Vec<&SnippetEntry> {
        let needle = query.trim().to_lowercase();
        let iter = self.entries.iter().filter(|entry| {
            if let Some(want_enabled) = enabled {
                if entry.enabled != want_enabled {
                    return false;
                }
            }
            if needle.is_empty() {
                return true;
            }
            entry.id.to_lowercase().contains(&needle)
                || entry.trigger.to_lowercase().contains(&needle)
                || entry.expansion.to_lowercase().contains(&needle)
        });
        match limit {
            Some(max) => iter.take(max).collect(),
            None => iter.collect(),
        }
    }

    /// Adds a new enabled snippet after validating bounds and trigger uniqueness.
    pub fn add_snippet(
        &mut self,
        trigger: &str,
        expansion: &str,
    ) -> Result<SnippetEntry, SnippetError> {
        let clean_trigger = validate_snippet_fields(trigger, expansion)?;
        let key = clean_trigger.to_ascii_lowercase();
        if self
            .entries
            .iter()
            .any(|e| e.trigger.to_ascii_lowercase() == key)
        {
            return Err(SnippetError::DuplicateTrigger);
        }
        let id = next_unique_id(&self.entries);
        let entry = SnippetEntry {
            id,
            trigger: clean_trigger,
            expansion: expansion.to_string(),
            enabled: true,
        };
        self.entries.push(entry.clone());
        Ok(entry)
    }

    /// Updates an existing snippet's trigger and expansion in place.
    pub fn update_snippet(
        &mut self,
        id: &str,
        trigger: &str,
        expansion: &str,
    ) -> Result<SnippetEntry, SnippetError> {
        let clean_trigger = validate_snippet_fields(trigger, expansion)?;
        let key = clean_trigger.to_ascii_lowercase();
        if !self.entries.iter().any(|e| e.id == id) {
            return Err(SnippetError::NotFound);
        }
        if self
            .entries
            .iter()
            .any(|e| e.id != id && e.trigger.to_ascii_lowercase() == key)
        {
            return Err(SnippetError::DuplicateTrigger);
        }
        let entry = self
            .entries
            .iter_mut()
            .find(|e| e.id == id)
            .ok_or(SnippetError::NotFound)?;
        entry.trigger = clean_trigger;
        entry.expansion = expansion.to_string();
        Ok(entry.clone())
    }

    /// Enables or disables a snippet by ID. Returns `true` if the ID existed.
    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> bool {
        if let Some(entry) = self.entries.iter_mut().find(|e| e.id == id) {
            entry.enabled = enabled;
            true
        } else {
            false
        }
    }

    /// Enables or disables all stored snippets in entry order.
    /// Returns the IDs of snippets whose `enabled` state actually changed.
    pub fn set_all_enabled(&mut self, enabled: bool) -> Vec<String> {
        let mut updated = Vec::new();
        for entry in &mut self.entries {
            if entry.enabled != enabled {
                entry.enabled = enabled;
                updated.push(entry.id.clone());
            }
        }
        updated
    }

    /// Removes a snippet by ID. Returns `true` if a snippet was removed.
    pub fn remove_snippet(&mut self, id: &str) -> bool {
        let before = self.entries.len();
        self.entries.retain(|e| e.id != id);
        self.entries.len() < before
    }

    /// Clears stored snippets matching `enabled_filter` (`None` clears all, `Some(true)` clears
    /// only enabled, `Some(false)` clears only disabled), returning removed IDs in original entry order.
    pub fn clear_snippets(&mut self, enabled_filter: Option<bool>) -> Vec<String> {
        let mut removed = Vec::new();
        self.entries.retain(|entry| {
            let should_remove = enabled_filter.is_none_or(|want| entry.enabled == want);
            if should_remove {
                removed.push(entry.id.clone());
                false
            } else {
                true
            }
        });
        removed
    }

    /// Imports voice snippets from portable line-oriented `snippets.txt` text (`trigger -> expansion`).
    ///
    /// Ignores blank lines, `#` full-line comments, malformed lines without `->`, invalid entries,
    /// and case-insensitive duplicate triggers. Supports `\\`, `\n`, `\r`, and `\t` escapes in
    /// expansions so multiline snippets round-trip losslessly. Returns the count of newly added entries.
    pub fn import_snippets_txt(&mut self, text: &str, enabled: bool) -> usize {
        let mut added = 0usize;
        for raw_line in text.lines() {
            let trimmed = raw_line.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') {
                continue;
            }
            let Some((raw_trigger, raw_expansion)) = trimmed.split_once("->") else {
                continue;
            };
            let trigger = raw_trigger.trim();
            let expansion_raw = raw_expansion.trim();
            if trigger.is_empty() || expansion_raw.is_empty() {
                continue;
            }
            let expansion = unescape_snippet_txt_value(expansion_raw);
            if let Ok(entry) = self.add_snippet(trigger, &expansion) {
                if !enabled {
                    let toggled = self.set_enabled(&entry.id, false);
                    debug_assert!(toggled, "newly added snippet ID must exist");
                }
                added += 1;
            }
        }
        added
    }

    /// Exports enabled snippets in portable `snippets.txt` format (`trigger -> expansion\n`).
    ///
    /// Escapes `\`, `\n`, `\r`, and `\t` in expansions so multiline snippets round-trip losslessly.
    #[must_use]
    pub fn export_snippets_txt(&self) -> String {
        let mut out = String::new();
        for entry in &self.entries {
            if !entry.enabled {
                continue;
            }
            let trigger = entry.trigger.trim();
            if trigger.is_empty() || entry.expansion.trim().is_empty() {
                continue;
            }
            out.push_str(trigger);
            out.push_str(" -> ");
            out.push_str(&escape_snippet_txt_value(&entry.expansion));
            out.push('\n');
        }
        out
    }

    /// Compiles all enabled snippets into an immutable zero-latency matcher.
    pub fn compile(&self) -> Result<CompiledSnippets, BuildError> {
        CompiledSnippets::compile(&self.entries)
    }

    /// Persists the snippet store atomically via exclusive sibling temp file + `sync_all` + rename.
    ///
    /// Rejects existing symlink targets (`InvalidInput`) so writes never traverse symlinks.
    pub fn save_atomic_json(&self, path: &Path) -> io::Result<()> {
        if let Ok(meta) = fs::symlink_metadata(path) {
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("snippets path must not be a symlink: {}", path.display()),
                ));
            }
            if !meta.is_file() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("snippets path is not a regular file: {}", path.display()),
                ));
            }
        }
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)?;
            }
        }
        let payload = serde_json::to_vec_pretty(self)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        if (payload.len() as u64).saturating_add(1) > MAX_SNIPPETS_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "snippets payload exceeds maximum size ({MAX_SNIPPETS_BYTES} bytes): {}",
                    path.display()
                ),
            ));
        }

        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("snippets.json");
        let tmp_name = format!(
            ".{file_name}.{}.{}.tmp",
            std::process::id(),
            NEXT_SNIPPET_ID.fetch_add(1, Ordering::Relaxed)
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

    /// Loads a previously saved `snippets.json` store with hardened I/O checks.
    ///
    /// Rejects symlinks and non-regular files (`InvalidInput`), verifies the opened
    /// file matches pre-open metadata on Unix (`(dev, ino)` TOCTOU guard), and
    /// bounds reads to [`MAX_SNIPPETS_BYTES`] (`InvalidData`).
    pub fn load_json(path: &Path) -> io::Result<Self> {
        let meta = fs::symlink_metadata(path)?;
        if meta.file_type().is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("snippets path must not be a symlink: {}", path.display()),
            ));
        }
        if !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("snippets path is not a regular file: {}", path.display()),
            ));
        }
        if meta.len() > MAX_SNIPPETS_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "snippets file exceeds maximum size ({MAX_SNIPPETS_BYTES} bytes): {}",
                    path.display()
                ),
            ));
        }
        let file = File::open(path)?;
        let open_meta = file.metadata()?;
        verify_opened_snippets_file(path, &meta, &open_meta, MAX_SNIPPETS_BYTES)?;
        let cap = usize::try_from(open_meta.len())
            .unwrap_or(0)
            .min(MAX_SNIPPETS_BYTES as usize);
        let mut bytes = Vec::with_capacity(cap);
        file.take(MAX_SNIPPETS_BYTES.saturating_add(1))
            .read_to_end(&mut bytes)?;
        if bytes.len() as u64 > MAX_SNIPPETS_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "snippets file exceeds maximum size ({MAX_SNIPPETS_BYTES} bytes): {}",
                    path.display()
                ),
            ));
        }
        let mut store: Self = serde_json::from_slice(&bytes)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        validate_loaded_store(&mut store)?;
        Ok(store)
    }
}

#[derive(Debug, Clone)]
struct CompiledSnippetRule {
    trigger: String,
    expansion: String,
}

/// Immutable compiled snippet matcher built from enabled [`SnippetEntry`] rows.
#[derive(Debug, Clone)]
pub struct CompiledSnippets {
    automaton: Option<AhoCorasick>,
    rules: Vec<CompiledSnippetRule>,
    by_first_byte: HashMap<u8, Vec<usize>>,
}

impl CompiledSnippets {
    /// Compiles all enabled, non-empty snippet entries into an `AhoCorasick` matcher.
    pub fn compile(entries: &[SnippetEntry]) -> Result<Self, BuildError> {
        let mut patterns: Vec<String> = Vec::new();
        let mut rules: Vec<CompiledSnippetRule> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();

        for entry in entries {
            if !entry.enabled {
                continue;
            }
            let trigger = entry.trigger.trim();
            if trigger.is_empty() || entry.expansion.is_empty() {
                continue;
            }
            let key = trigger.to_ascii_lowercase();
            if !seen.insert(key) {
                continue;
            }
            patterns.push(trigger.to_string());
            rules.push(CompiledSnippetRule {
                trigger: trigger.to_string(),
                expansion: entry.expansion.clone(),
            });
        }

        if patterns.is_empty() {
            return Ok(Self {
                automaton: None,
                rules,
                by_first_byte: HashMap::new(),
            });
        }

        let mut by_first_byte: HashMap<u8, Vec<usize>> = HashMap::new();
        for (idx, rule) in rules.iter().enumerate() {
            if let Some(&first) = rule.trigger.as_bytes().first() {
                by_first_byte
                    .entry(first.to_ascii_lowercase())
                    .or_default()
                    .push(idx);
            }
        }
        for bucket in by_first_byte.values_mut() {
            bucket.sort_by(|&a, &b| rules[b].trigger.len().cmp(&rules[a].trigger.len()));
        }

        let automaton = AhoCorasickBuilder::new()
            .match_kind(MatchKind::LeftmostLongest)
            .ascii_case_insensitive(true)
            .build(&patterns)?;

        Ok(Self {
            automaton: Some(automaton),
            rules,
            by_first_byte,
        })
    }

    /// Returns the number of compiled active snippet triggers.
    #[must_use]
    pub fn pattern_count(&self) -> usize {
        self.rules.len()
    }

    /// Applies single-pass non-recursive snippet expansion to `text`.
    #[must_use]
    pub fn apply(&self, text: &str) -> String {
        self.apply_with_stats(text).0
    }

    /// Applies snippet expansion and returns `(expanded_text, expansion_count)`.
    #[must_use]
    pub fn apply_with_stats(&self, text: &str) -> (String, usize) {
        let Some(automaton) = &self.automaton else {
            return (text.to_string(), 0);
        };
        if text.is_empty() {
            return (String::new(), 0);
        }

        let mut out = String::with_capacity(text.len());
        let mut cursor = 0usize;
        let mut count = 0usize;

        while cursor < text.len() {
            let Some(mat) = automaton.find(&text[cursor..]) else {
                out.push_str(&text[cursor..]);
                break;
            };

            let abs_start = cursor + mat.start();
            let abs_end = cursor + mat.end();
            let primary_idx = mat.pattern().as_usize();
            let primary = &self.rules[primary_idx];

            let chosen = if text.is_char_boundary(abs_start)
                && text.is_char_boundary(abs_end)
                && has_word_boundaries(text, abs_start, abs_end)
            {
                Some((primary, abs_end))
            } else if text.is_char_boundary(abs_start) {
                self.find_fallback_at(text, abs_start, primary_idx)
            } else {
                None
            };

            if let Some((rule, end)) = chosen {
                out.push_str(&text[cursor..abs_start]);
                out.push_str(&rule.expansion);
                cursor = end;
                count += 1;
            } else {
                let advance_start = if text.is_char_boundary(abs_start) {
                    abs_start
                } else {
                    cursor
                };
                let next_char_len = text[advance_start..]
                    .chars()
                    .next()
                    .map_or(1, char::len_utf8);
                let advance_to = advance_start + next_char_len;
                out.push_str(&text[cursor..advance_to]);
                cursor = advance_to;
            }
        }

        if count == 0 {
            return (text.to_string(), 0);
        }
        (out, count)
    }

    fn find_fallback_at<'a>(
        &'a self,
        text: &str,
        abs_start: usize,
        skip_idx: usize,
    ) -> Option<(&'a CompiledSnippetRule, usize)> {
        let first = text.as_bytes().get(abs_start)?.to_ascii_lowercase();
        let bucket = self.by_first_byte.get(&first)?;
        for &idx in bucket {
            if idx == skip_idx {
                continue;
            }
            let rule = &self.rules[idx];
            let end = abs_start + rule.trigger.len();
            if end > text.len() || !text.is_char_boundary(end) {
                continue;
            }
            let candidate = &text[abs_start..end];
            if candidate.eq_ignore_ascii_case(&rule.trigger)
                && has_word_boundaries(text, abs_start, end)
            {
                return Some((rule, end));
            }
        }
        None
    }
}

/// Thread-safe, lock-free hot-reloadable snippet handle backed by `ArcSwap`.
#[derive(Debug)]
pub struct LiveSnippets {
    inner: ArcSwap<CompiledSnippets>,
}

impl LiveSnippets {
    /// Compiles `store` into a new [`LiveSnippets`] handle.
    pub fn try_new(store: &SnippetStore) -> Result<Self, BuildError> {
        let compiled = store.compile()?;
        Ok(Self {
            inner: ArcSwap::from_pointee(compiled),
        })
    }

    /// Creates an empty [`LiveSnippets`] handle with zero triggers.
    #[must_use]
    pub fn empty() -> Self {
        Self {
            inner: ArcSwap::from_pointee(CompiledSnippets {
                automaton: None,
                rules: Vec::new(),
                by_first_byte: HashMap::new(),
            }),
        }
    }

    /// Atomically swaps in a freshly compiled snapshot from `store`.
    pub fn reload(&self, store: &SnippetStore) -> Result<(), BuildError> {
        let compiled = store.compile()?;
        self.swap_compiled(compiled);
        Ok(())
    }

    /// Infallibly swaps in a pre-compiled [`CompiledSnippets`] snapshot.
    ///
    /// Intended for transactional callers that compile before atomic disk
    /// persistence and swap only after disk commit succeeds.
    pub fn swap_compiled(&self, compiled: CompiledSnippets) {
        self.inner.store(Arc::new(compiled));
    }

    /// Returns the number of currently active snippet triggers.
    #[must_use]
    pub fn pattern_count(&self) -> usize {
        self.inner.load().pattern_count()
    }

    /// Applies single-pass non-recursive snippet expansion.
    #[must_use]
    pub fn apply(&self, text: &str) -> String {
        self.inner.load().apply(text)
    }

    /// Applies snippet expansion and returns `(expanded_text, expansion_count)`.
    #[must_use]
    pub fn apply_with_stats(&self, text: &str) -> (String, usize) {
        self.inner.load().apply_with_stats(text)
    }
}

fn validate_loaded_store(store: &mut SnippetStore) -> io::Result<()> {
    let mut seen_ids: HashSet<String> = HashSet::with_capacity(store.entries.len());
    let mut seen_triggers: HashSet<String> = HashSet::with_capacity(store.entries.len());
    for entry in &mut store.entries {
        if entry.id.trim().is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "snippet id must not be empty",
            ));
        }
        if !seen_ids.insert(entry.id.clone()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("duplicate snippet id: {}", entry.id),
            ));
        }
        let clean_trigger = validate_snippet_fields(&entry.trigger, &entry.expansion)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        let key = clean_trigger.to_ascii_lowercase();
        if !seen_triggers.insert(key) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("duplicate snippet trigger: {clean_trigger}"),
            ));
        }
        entry.trigger = clean_trigger;
    }
    Ok(())
}

fn validate_snippet_fields(trigger: &str, expansion: &str) -> Result<String, SnippetError> {
    let trimmed = trigger.trim();
    if trimmed.is_empty() {
        return Err(SnippetError::EmptyTrigger);
    }
    if trimmed.len() > MAX_SNIPPET_TRIGGER_BYTES {
        return Err(SnippetError::TriggerTooLong);
    }
    if expansion.is_empty() {
        return Err(SnippetError::EmptyExpansion);
    }
    if expansion.len() > MAX_SNIPPET_EXPANSION_BYTES {
        return Err(SnippetError::ExpansionTooLong);
    }
    Ok(trimmed.to_string())
}

fn next_unique_id(entries: &[SnippetEntry]) -> String {
    loop {
        let candidate = format!("snip-{}", NEXT_SNIPPET_ID.fetch_add(1, Ordering::Relaxed));
        if !entries.iter().any(|e| e.id == candidate) {
            return candidate;
        }
    }
}

fn is_word_char(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

fn has_word_boundaries(text: &str, start: usize, end: usize) -> bool {
    let left_ok = text[..start]
        .chars()
        .next_back()
        .is_none_or(|ch| !is_word_char(ch));
    let right_ok = text[end..]
        .chars()
        .next()
        .is_none_or(|ch| !is_word_char(ch));
    left_ok && right_ok
}

fn verify_opened_snippets_file(
    path: &Path,
    pre_meta: &fs::Metadata,
    open_meta: &fs::Metadata,
    max_bytes: u64,
) -> io::Result<()> {
    if !open_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("snippets path is not a regular file: {}", path.display()),
        ));
    }
    if open_meta.len() > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "snippets file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if pre_meta.dev() != open_meta.dev() || pre_meta.ino() != open_meta.ino() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("snippets file changed during open: {}", path.display()),
            ));
        }
    }
    #[cfg(not(unix))]
    let _ = pre_meta;
    Ok(())
}

fn escape_snippet_txt_value(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            other => out.push(other),
        }
    }
    out
}

fn unescape_snippet_txt_value(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(ch) = chars.next() {
        if ch == '\\' {
            match chars.next() {
                Some('\\') => out.push('\\'),
                Some('n') => out.push('\n'),
                Some('r') => out.push('\r'),
                Some('t') => out.push('\t'),
                Some(other) => {
                    out.push('\\');
                    out.push(other);
                }
                None => out.push('\\'),
            }
        } else {
            out.push(ch);
        }
    }
    out
}
