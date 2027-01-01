//! Supervisor-owned atomic take-lifecycle store (ADR-001).
//!
//! Guarantees that captured audio is durably persisted to disk BEFORE the
//! isolated decode worker ever receives a `DecodeTake` request, and that any
//! mid-decode worker crash (such as Windows `0xc0000374`) promotes the take to
//! `Orphaned` instead of silently losing the recording.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

/// Minimum valid WAV byte length (44-byte RIFF/PCM header + at least 1 byte of audio payload).
pub const MIN_WAV_BYTES: usize = 45;

/// Upper bound for a persisted take metadata JSON file (1 MiB).
pub const MAX_TAKE_METADATA_BYTES: usize = 1024 * 1024;

/// Default maximum number of `Delivered` takes kept in `Past dictations` for `Paste again`.
pub const DEFAULT_MAX_DELIVERED_TAKES: usize = 50;

/// Default maximum number of `Failed` takes retained for diagnostics.
pub const DEFAULT_MAX_FAILED_TAKES: usize = 20;

/// Default total WAV storage budget (256 MiB) before oldest `Failed`/`Delivered` takes are pruned.
pub const DEFAULT_MAX_TOTAL_WAV_BYTES: u64 = 256 * 1024 * 1024;

/// Bounded retention policy for supervisor-owned takes (Desktop & Android parity).
///
/// Active (`Recording`, `PendingDecode`) and unrecovered (`Orphaned`) takes are
/// **never** pruned automatically, even when `max_total_wav_bytes` is exceeded.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct TakeRetentionPolicy {
    /// Maximum number of newest `Delivered` takes to retain.
    pub max_delivered: usize,
    /// Maximum number of newest `Failed` takes to retain.
    pub max_failed: usize,
    /// Optional total WAV byte budget across all takes; oldest `Failed` then oldest
    /// `Delivered` takes are evicted until within budget.
    pub max_total_wav_bytes: Option<u64>,
}

impl Default for TakeRetentionPolicy {
    fn default() -> Self {
        Self {
            max_delivered: DEFAULT_MAX_DELIVERED_TAKES,
            max_failed: DEFAULT_MAX_FAILED_TAKES,
            max_total_wav_bytes: Some(DEFAULT_MAX_TOTAL_WAV_BYTES),
        }
    }
}

/// Summary returned by [`TakeStore::prune_takes`].
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PruneReport {
    /// IDs of takes removed from disk.
    pub deleted_take_ids: Vec<String>,
    /// Total bytes reclaimed across removed `.wav` and `.json` files.
    pub reclaimed_bytes: u64,
    /// Count of `Orphaned` takes preserved for user `Try again`.
    pub preserved_orphaned: usize,
    /// Count of active (`Recording` + `PendingDecode`) takes preserved.
    pub preserved_active: usize,
}

/// Read-only storage usage summary returned by [`TakeStore::storage_stats`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct TakeStorageStats {
    /// Total valid takes indexed in the store.
    pub total_takes: usize,
    /// Count of `Delivered` takes.
    pub delivered_takes: usize,
    /// Count of `Orphaned` takes awaiting user `Try again`.
    pub orphaned_takes: usize,
    /// Count of `Failed` takes.
    pub failed_takes: usize,
    /// Count of active (`Recording` + `PendingDecode`) takes.
    pub active_takes: usize,
    /// Total bytes across regular `.wav` files belonging to valid takes.
    pub total_wav_bytes: u64,
    /// Total bytes across regular `.json` metadata files belonging to valid takes.
    pub total_meta_bytes: u64,
}

impl TakeStorageStats {
    /// Returns combined regular-file bytes (`total_wav_bytes + total_meta_bytes`), saturating.
    #[must_use]
    pub fn total_bytes(&self) -> u64 {
        self.total_wav_bytes.saturating_add(self.total_meta_bytes)
    }
}

/// Returns the byte length of `path` when it is a regular file, `0` when absent or
/// non-regular (e.g., symlink/dir), and propagates real I/O errors (e.g., `EACCES`/`EIO`).
fn regular_file_len(path: &Path) -> io::Result<u64> {
    match fs::symlink_metadata(path) {
        Ok(meta) => Ok(if meta.file_type().is_file() {
            meta.len()
        } else {
            0
        }),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(0),
        Err(err) => Err(err),
    }
}

/// Returns `true` when `path` is a regular file meeting `MIN_WAV_BYTES`.
#[must_use]
pub fn has_valid_wav(path: &Path) -> bool {
    fs::metadata(path).is_ok_and(|m| m.is_file() && m.len() >= MIN_WAV_BYTES as u64)
}

/// Lifecycle state of a single dictation take.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TakeStatus {
    /// Supervisor is currently recording audio.
    Recording,
    /// Audio WAV is durably on disk and queued/in-flight for decode.
    PendingDecode,
    /// Decode succeeded and post-processed text was pasted.
    Delivered,
    /// Worker died or supervisor restarted mid-decode; audio is intact for `Try again`.
    Orphaned,
    /// Non-recoverable failure (e.g., missing/empty audio or user-dismissed error).
    Failed,
}

impl TakeStatus {
    /// Parses a snake_case status token case-insensitively (trims whitespace).
    #[must_use]
    pub fn parse_str(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "recording" => Some(Self::Recording),
            "pending_decode" => Some(Self::PendingDecode),
            "delivered" => Some(Self::Delivered),
            "orphaned" => Some(Self::Orphaned),
            "failed" => Some(Self::Failed),
            _ => None,
        }
    }

    /// Returns a human-readable export status label that preserves Pellin's fixed
    /// vocabulary (never emitting `"deliver"` / `"delivered"` in user-facing exports).
    #[must_use]
    pub fn export_label(self) -> &'static str {
        match self {
            Self::Recording => "recording",
            Self::PendingDecode => "pending_decode",
            Self::Delivered => "saved",
            Self::Orphaned => "orphaned",
            Self::Failed => "failed",
        }
    }
}

/// Output format for portable offline past-dictations exports.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TakeExportFormat {
    /// Compact plain-text blocks separated by blank lines.
    Txt,
    /// Structured Markdown document with `# Past dictations` heading and per-take sections.
    Markdown,
}

impl TakeExportFormat {
    /// Parses a format token case-insensitively (`txt`, `text`, `md`, `markdown`).
    #[must_use]
    pub fn parse_str(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "txt" | "text" => Some(Self::Txt),
            "md" | "markdown" => Some(Self::Markdown),
            _ => None,
        }
    }
}

/// Borrowed single-take view used by [`format_take_export_entries`] to guarantee identical
/// plain-text and Markdown export formatting across core stores and UI view-models.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TakeExportEntry<'a> {
    pub take_id: &'a str,
    pub status: TakeStatus,
    pub created_unix_ms: u64,
    pub body: &'a str,
}

fn resolve_export_body(rec: &TakeRecord) -> &str {
    [
        rec.delivered_text.as_deref(),
        rec.raw_text.as_deref(),
        rec.last_error.as_deref(),
    ]
    .into_iter()
    .flatten()
    .map(str::trim)
    .find(|s| !s.is_empty())
    .unwrap_or("(no transcript)")
}

/// Formats `entries` (preserving caller order) into portable UTF-8 plain text or Markdown
/// using Pellin's fixed neutral vocabulary.
#[must_use]
pub fn format_take_export_entries<'a, I>(entries: I, format: TakeExportFormat) -> String
where
    I: IntoIterator<Item = TakeExportEntry<'a>>,
{
    let mut out = String::new();
    match format {
        TakeExportFormat::Txt => {
            for (idx, entry) in entries.into_iter().enumerate() {
                if idx > 0 {
                    out.push('\n');
                }
                let trimmed = entry.body.trim();
                let body = if trimmed.is_empty() {
                    "(no transcript)"
                } else {
                    trimmed
                };
                out.push_str(&format!(
                    "[{} | {} | {}]\n{}\n",
                    entry.take_id,
                    entry.status.export_label(),
                    entry.created_unix_ms,
                    body
                ));
            }
        }
        TakeExportFormat::Markdown => {
            out.push_str("# Past dictations\n");
            let mut count = 0usize;
            for entry in entries {
                count += 1;
                let trimmed = entry.body.trim();
                let body = if trimmed.is_empty() {
                    "(no transcript)"
                } else {
                    trimmed
                };
                out.push_str(&format!(
                    "\n## {}\n- Status: {}\n- Created (Unix ms): {}\n\n{}\n",
                    entry.take_id,
                    entry.status.export_label(),
                    entry.created_unix_ms,
                    body
                ));
            }
            if count == 0 {
                out.push_str("\n_No dictations found._\n");
            }
        }
    }
    out
}

/// Formats `records` (preserving caller order) into portable UTF-8 plain text or Markdown
/// using Pellin's fixed neutral vocabulary.
#[must_use]
pub fn format_takes_export(records: &[TakeRecord], format: TakeExportFormat) -> String {
    format_take_export_entries(
        records.iter().map(|rec| TakeExportEntry {
            take_id: &rec.take_id,
            status: rec.status,
            created_unix_ms: rec.created_unix_ms,
            body: resolve_export_body(rec),
        }),
        format,
    )
}

/// Durable metadata record for a dictation take.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TakeRecord {
    /// Stable, filename-safe take identifier.
    pub take_id: String,
    /// Creation timestamp in Unix milliseconds.
    pub created_unix_ms: u64,
    /// Path to the supervisor-owned WAV audio file.
    pub wav_path: PathBuf,
    /// Current lifecycle state.
    pub status: TakeStatus,
    /// Raw verbatim ASR output before post-decode dictionary pass.
    pub raw_text: Option<String>,
    /// Final text after post-decode dictionary pass.
    pub delivered_text: Option<String>,
    /// Number of decode attempts made so far.
    pub attempts: u32,
    /// Last decode/crash error message, if any.
    pub last_error: Option<String>,
}

/// Directory-backed atomic store for supervisor-owned takes.
#[derive(Debug, Clone)]
pub struct TakeStore {
    dir: PathBuf,
}

impl TakeStore {
    /// Opens or creates a take store at `dir`.
    pub fn new(dir: impl AsRef<Path>) -> io::Result<Self> {
        let dir = dir.as_ref().to_path_buf();
        fs::create_dir_all(&dir)?;
        Ok(Self { dir })
    }

    /// Returns the root directory of the take store.
    #[must_use]
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// Creates a new `Recording` take record on disk.
    /// Rejects duplicate `take_id`s with `AlreadyExists` so prior takes/audio are never overwritten.
    pub fn begin_recording(&self, take_id: &str) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        if self.meta_path(take_id).exists() || self.wav_path(take_id).exists() {
            return Err(io::Error::new(
                io::ErrorKind::AlreadyExists,
                format!("take already exists: {take_id}"),
            ));
        }
        let rec = TakeRecord {
            take_id: take_id.to_string(),
            created_unix_ms: now_unix_ms(),
            wav_path: self.wav_path(take_id),
            status: TakeStatus::Recording,
            raw_text: None,
            delivered_text: None,
            attempts: 0,
            last_error: None,
        };
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Durably writes `wav_bytes` to `<take_id>.wav` BEFORE transitioning the take
    /// metadata to `PendingDecode`.
    pub fn commit_audio(&self, take_id: &str, wav_bytes: &[u8]) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        let mut rec = self.load_record(take_id)?;
        write_atomic_exclusive(&rec.wav_path, wav_bytes)?;
        rec.status = TakeStatus::PendingDecode;
        rec.last_error = None;
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Increments the decode attempt counter and persists the record.
    pub fn record_attempt(&self, take_id: &str) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        let mut rec = self.load_record(take_id)?;
        rec.attempts = rec.attempts.saturating_add(1);
        rec.status = TakeStatus::PendingDecode;
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Marks a take as `Delivered` with its raw and dictionary-processed text.
    pub fn mark_delivered(
        &self,
        take_id: &str,
        raw_text: String,
        delivered_text: String,
    ) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        let mut rec = self.load_record(take_id)?;
        rec.status = TakeStatus::Delivered;
        rec.raw_text = Some(raw_text);
        rec.delivered_text = Some(delivered_text);
        rec.last_error = None;
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Marks a take as `Orphaned` so the intact WAV is surfaced for automatic
    /// retry or one-click `Try again` in `Past dictations`.
    pub fn mark_orphaned(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        let mut rec = self.load_record(take_id)?;
        rec.status = TakeStatus::Orphaned;
        rec.last_error = Some(reason);
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Marks a take as `Failed` with an error reason.
    pub fn mark_failed(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        let mut rec = self.load_record(take_id)?;
        rec.status = TakeStatus::Failed;
        rec.last_error = Some(reason);
        self.save_record(&rec)?;
        Ok(rec)
    }

    /// Loads a single take record by ID using a bounded TOCTOU-safe read.
    pub fn load_record(&self, take_id: &str) -> io::Result<TakeRecord> {
        validate_take_id(take_id)?;
        read_bounded_json(&self.meta_path(take_id), MAX_TAKE_METADATA_BYTES)
    }

    /// Scans the store on supervisor startup and reconciles interrupted takes:
    /// - `PendingDecode` with non-empty WAV -> `Orphaned` (returned for recovery).
    /// - `PendingDecode` with missing/empty WAV -> `Failed`.
    /// - `Recording` with non-empty WAV -> `Orphaned` (returned for recovery).
    /// - `Recording` with missing/empty WAV -> `Failed`.
    pub fn recover_orphans_on_startup(&self) -> io::Result<Vec<TakeRecord>> {
        let mut recovered = Vec::new();
        for rec in self.list_all()? {
            let has_wav = has_valid_wav(&rec.wav_path);
            match rec.status {
                TakeStatus::PendingDecode => {
                    if has_wav {
                        let updated = self.mark_orphaned(
                            &rec.take_id,
                            "interrupted mid-decode before supervisor restart".to_string(),
                        )?;
                        recovered.push(updated);
                    } else {
                        let _ = self.mark_failed(
                            &rec.take_id,
                            "missing or empty wav file on supervisor startup".to_string(),
                        )?;
                    }
                }
                TakeStatus::Recording => {
                    if has_wav {
                        let updated = self.mark_orphaned(
                            &rec.take_id,
                            "interrupted mid-recording with surviving audio".to_string(),
                        )?;
                        recovered.push(updated);
                    } else {
                        let _ = self.mark_failed(
                            &rec.take_id,
                            "interrupted mid-recording before supervisor restart".to_string(),
                        )?;
                    }
                }
                TakeStatus::Delivered | TakeStatus::Orphaned | TakeStatus::Failed => {}
            }
        }
        Ok(recovered)
    }

    /// Lists all `Orphaned` takes ready for automatic retry or user `Try again`.
    pub fn list_orphaned(&self) -> io::Result<Vec<TakeRecord>> {
        Ok(self
            .list_all()?
            .into_iter()
            .filter(|r| r.status == TakeStatus::Orphaned)
            .collect())
    }

    /// Searches all valid takes newest-first, optionally filtering by case-insensitive
    /// substring `query` (matching `delivered_text`, `raw_text`, `take_id`, or `last_error`),
    /// optional [`TakeStatus`], and optional `limit`.
    pub fn search_takes(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
    ) -> io::Result<Vec<TakeRecord>> {
        let records = self.list_all()?;
        if limit == Some(0) {
            return Ok(Vec::new());
        }
        let needle = query.trim().to_lowercase();
        let filtered = records.into_iter().filter(|rec| {
            if let Some(expected) = status_filter {
                if rec.status != expected {
                    return false;
                }
            }
            if needle.is_empty() {
                return true;
            }
            rec.delivered_text
                .as_deref()
                .is_some_and(|s| s.to_lowercase().contains(&needle))
                || rec
                    .raw_text
                    .as_deref()
                    .is_some_and(|s| s.to_lowercase().contains(&needle))
                || rec.take_id.to_lowercase().contains(&needle)
                || rec
                    .last_error
                    .as_deref()
                    .is_some_and(|s| s.to_lowercase().contains(&needle))
        });
        let out: Vec<TakeRecord> = match limit {
            Some(max) => filtered.take(max).collect(),
            None => filtered.collect(),
        };
        Ok(out)
    }

    /// Searches takes via [`Self::search_takes`] and formats matching records into a
    /// portable UTF-8 plain-text or Markdown export.
    pub fn export_takes(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
        format: TakeExportFormat,
    ) -> io::Result<String> {
        let records = self.search_takes(query, status_filter, limit)?;
        Ok(format_takes_export(&records, format))
    }

    /// Safely deletes a single `Delivered`, `Orphaned`, or `Failed` take (both `.wav` and `.json`),
    /// returning total reclaimed bytes. Refuses to delete active (`Recording` or `PendingDecode`)
    /// takes with `InvalidInput` and returns `NotFound` when `take_id` does not exist.
    pub fn delete_take(&self, take_id: &str) -> io::Result<u64> {
        validate_take_id(take_id)?;
        let rec = self.load_record(take_id)?;
        if matches!(
            rec.status,
            TakeStatus::Recording | TakeStatus::PendingDecode
        ) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "cannot delete active take {take_id:?} in {:?} state",
                    rec.status
                ),
            ));
        }

        let wav_path = self.wav_path(take_id);
        let meta_path = self.meta_path(take_id);
        let mut reclaimed = 0u64;

        // Remove metadata `.json` BEFORE `.wav` so a mid-delete error never leaves a
        // dangling `.json` record pointing at missing audio.
        let meta_len = fs::symlink_metadata(&meta_path)
            .ok()
            .filter(|m| m.file_type().is_file())
            .map(|m| m.len())
            .unwrap_or(0);
        fs::remove_file(&meta_path)?;
        reclaimed = reclaimed.saturating_add(meta_len);

        match fs::symlink_metadata(&wav_path) {
            Ok(meta) => {
                let len = if meta.file_type().is_file() {
                    meta.len()
                } else {
                    0
                };
                match fs::remove_file(&wav_path) {
                    Ok(()) => reclaimed = reclaimed.saturating_add(len),
                    Err(err) if err.kind() == io::ErrorKind::NotFound => {}
                    Err(err) => return Err(err),
                }
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(err),
        }

        Ok(reclaimed)
    }

    /// Enforces `policy` by pruning excess or over-budget `Failed` and `Delivered` takes
    /// (oldest first, `Failed` before `Delivered` when enforcing `max_total_wav_bytes`),
    /// while unconditionally preserving all `Recording`, `PendingDecode`, and `Orphaned` takes.
    ///
    /// Note: During Phase B (`max_total_wav_bytes`), oldest `Failed`/`Delivered` records are
    /// evicted in chronological order even if their WAV is already absent (0 bytes) as
    /// intentional hygiene for stale metadata. Concurrent deletions (`NotFound`) or takes
    /// that transition to active mid-sweep (`InvalidInput`) are skipped cleanly without
    /// aborting the sweep.
    pub fn prune_takes(&self, policy: TakeRetentionPolicy) -> io::Result<PruneReport> {
        let records = self.list_all()?;
        let mut preserved_orphaned = 0usize;
        let mut preserved_active = 0usize;
        let mut protected_wav_bytes = 0u64;
        let mut delivered: Vec<(String, u64)> = Vec::new();
        let mut failed: Vec<(String, u64)> = Vec::new();

        for rec in records {
            let wav_bytes = regular_file_len(&self.wav_path(&rec.take_id))?;
            match rec.status {
                TakeStatus::Orphaned => {
                    preserved_orphaned += 1;
                    protected_wav_bytes = protected_wav_bytes.saturating_add(wav_bytes);
                }
                TakeStatus::Recording | TakeStatus::PendingDecode => {
                    preserved_active += 1;
                    protected_wav_bytes = protected_wav_bytes.saturating_add(wav_bytes);
                }
                TakeStatus::Delivered => delivered.push((rec.take_id, wav_bytes)),
                TakeStatus::Failed => failed.push((rec.take_id, wav_bytes)),
            }
        }

        let mut to_delete: Vec<String> = Vec::new();

        // Phase A: count caps (lists are already ordered newest-first).
        if failed.len() > policy.max_failed {
            for (id, _) in failed.drain(policy.max_failed..) {
                to_delete.push(id);
            }
        }
        if delivered.len() > policy.max_delivered {
            for (id, _) in delivered.drain(policy.max_delivered..) {
                to_delete.push(id);
            }
        }

        // Phase B: optional total WAV byte cap — evict oldest Failed first, then oldest Delivered.
        if let Some(max_bytes) = policy.max_total_wav_bytes {
            let failed_bytes = failed
                .iter()
                .map(|(_, b)| *b)
                .fold(0u64, u64::saturating_add);
            let delivered_bytes = delivered
                .iter()
                .map(|(_, b)| *b)
                .fold(0u64, u64::saturating_add);
            let mut total_wav_bytes = protected_wav_bytes
                .saturating_add(failed_bytes)
                .saturating_add(delivered_bytes);
            while total_wav_bytes > max_bytes {
                if let Some((id, bytes)) = failed.pop() {
                    total_wav_bytes = total_wav_bytes.saturating_sub(bytes);
                    to_delete.push(id);
                } else if let Some((id, bytes)) = delivered.pop() {
                    total_wav_bytes = total_wav_bytes.saturating_sub(bytes);
                    to_delete.push(id);
                } else {
                    break;
                }
            }
        }

        let mut deleted_take_ids = Vec::with_capacity(to_delete.len());
        let mut reclaimed_bytes = 0u64;
        for id in to_delete {
            match self.delete_take(&id) {
                Ok(freed) => {
                    reclaimed_bytes = reclaimed_bytes.saturating_add(freed);
                    deleted_take_ids.push(id);
                }
                Err(err) if err.kind() == io::ErrorKind::NotFound => continue,
                Err(err) if err.kind() == io::ErrorKind::InvalidInput => {
                    preserved_active += 1;
                    continue;
                }
                Err(err) => return Err(err),
            }
        }

        Ok(PruneReport {
            deleted_take_ids,
            reclaimed_bytes,
            preserved_orphaned,
            preserved_active,
        })
    }

    /// Clears past takes matching `status_filter` while unconditionally preserving active
    /// (`Recording`, `PendingDecode`) takes.
    ///
    /// When `status_filter` is `None`, clears all `Delivered` and `Failed` takes and preserves
    /// `Orphaned` takes unless `include_orphaned` is `true`. Explicitly passing
    /// `Some(TakeStatus::Orphaned)` clears `Orphaned` takes directly. Explicitly passing an
    /// active status (`Recording` or `PendingDecode`) fails closed with `InvalidInput`.
    pub fn clear_takes(
        &self,
        status_filter: Option<TakeStatus>,
        include_orphaned: bool,
    ) -> io::Result<PruneReport> {
        if matches!(
            status_filter,
            Some(TakeStatus::Recording | TakeStatus::PendingDecode)
        ) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "refusing to clear active in-flight takes (`recording` or `pending_decode`)",
            ));
        }

        let records = self.list_all()?;
        let mut preserved_orphaned = 0usize;
        let mut preserved_active = 0usize;
        let mut to_delete: Vec<String> = Vec::new();

        for rec in records {
            match rec.status {
                TakeStatus::Recording | TakeStatus::PendingDecode => {
                    preserved_active += 1;
                }
                TakeStatus::Orphaned => {
                    let should_delete = status_filter == Some(TakeStatus::Orphaned)
                        || (status_filter.is_none() && include_orphaned);
                    if should_delete {
                        to_delete.push(rec.take_id);
                    } else {
                        preserved_orphaned += 1;
                    }
                }
                TakeStatus::Delivered => {
                    if status_filter.is_none() || status_filter == Some(TakeStatus::Delivered) {
                        to_delete.push(rec.take_id);
                    }
                }
                TakeStatus::Failed => {
                    if status_filter.is_none() || status_filter == Some(TakeStatus::Failed) {
                        to_delete.push(rec.take_id);
                    }
                }
            }
        }

        let mut deleted_take_ids = Vec::with_capacity(to_delete.len());
        let mut reclaimed_bytes = 0u64;
        for id in to_delete {
            match self.delete_take(&id) {
                Ok(freed) => {
                    reclaimed_bytes = reclaimed_bytes.saturating_add(freed);
                    deleted_take_ids.push(id);
                }
                Err(err) if err.kind() == io::ErrorKind::NotFound => continue,
                Err(err) if err.kind() == io::ErrorKind::InvalidInput => {
                    preserved_active += 1;
                    continue;
                }
                Err(err) => return Err(err),
            }
        }

        Ok(PruneReport {
            deleted_take_ids,
            reclaimed_bytes,
            preserved_orphaned,
            preserved_active,
        })
    }

    /// Computes a read-only storage and status summary across all valid takes in the store.
    pub fn storage_stats(&self) -> io::Result<TakeStorageStats> {
        let records = self.list_all()?;
        let mut stats = TakeStorageStats {
            total_takes: records.len(),
            ..TakeStorageStats::default()
        };
        for rec in records {
            match rec.status {
                TakeStatus::Delivered => stats.delivered_takes += 1,
                TakeStatus::Orphaned => stats.orphaned_takes += 1,
                TakeStatus::Failed => stats.failed_takes += 1,
                TakeStatus::Recording | TakeStatus::PendingDecode => stats.active_takes += 1,
            }
            let wav_bytes = regular_file_len(&self.wav_path(&rec.take_id))?;
            let meta_bytes = regular_file_len(&self.meta_path(&rec.take_id))?;
            stats.total_wav_bytes = stats.total_wav_bytes.saturating_add(wav_bytes);
            stats.total_meta_bytes = stats.total_meta_bytes.saturating_add(meta_bytes);
        }
        Ok(stats)
    }

    /// Lists all valid takes in the store, newest first (tie-broken by `take_id` descending).
    /// Corrupted JSON files or files whose filename stem does not match `rec.take_id` are
    /// logged to `stderr` and skipped so a single bad/renamed file never blocks recovery
    /// or misdirects pruning.
    pub fn list_all(&self) -> io::Result<Vec<TakeRecord>> {
        let mut out = Vec::new();
        for entry in fs::read_dir(&self.dir)? {
            let entry = entry?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            if path
                .file_name()
                .and_then(|s| s.to_str())
                .is_some_and(|n| n.starts_with('.'))
            {
                continue;
            }
            let stem = path.file_stem().and_then(|s| s.to_str());
            match read_bounded_json::<TakeRecord>(&path, MAX_TAKE_METADATA_BYTES) {
                Ok(rec) if stem == Some(rec.take_id.as_str()) => out.push(rec),
                Ok(rec) => {
                    eprintln!(
                        "WARN: skipping take metadata {} with mismatched take_id {:?}",
                        path.display(),
                        rec.take_id
                    );
                }
                Err(err) => {
                    eprintln!(
                        "WARN: skipping corrupt take metadata {}: {err}",
                        path.display()
                    );
                }
            }
        }
        out.sort_by(|a, b| {
            b.created_unix_ms
                .cmp(&a.created_unix_ms)
                .then_with(|| b.take_id.cmp(&a.take_id))
        });
        Ok(out)
    }

    fn meta_path(&self, take_id: &str) -> PathBuf {
        self.dir.join(format!("{take_id}.json"))
    }

    fn wav_path(&self, take_id: &str) -> PathBuf {
        self.dir.join(format!("{take_id}.wav"))
    }

    fn save_record(&self, rec: &TakeRecord) -> io::Result<()> {
        let mut payload = serde_json::to_vec_pretty(rec)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        payload.push(b'\n');
        write_atomic_exclusive(&self.meta_path(&rec.take_id), &payload)
    }
}

fn validate_take_id(take_id: &str) -> io::Result<()> {
    if take_id.is_empty()
        || take_id.len() > 128
        || !take_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid take_id: {take_id:?}"),
        ));
    }
    Ok(())
}

/// Serializes `value` as pretty JSON (with trailing newline) and writes it atomically
/// to `path` via an exclusive sibling temp file + `sync_all` + rename.
pub fn write_atomic_json<T: Serialize>(path: &Path, value: &T) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let mut payload = serde_json::to_vec_pretty(value)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    payload.push(b'\n');
    write_atomic_exclusive(path, &payload)
}

/// Rejects symlinks and non-regular files (`InvalidInput`), opens `path` once,
/// verifies the opened file matches pre-open metadata on Unix (`(dev, ino)` TOCTOU
/// guard) and stays within `max_bytes`, reads at most `max_bytes + 1` bytes, and
/// deserializes JSON into `T`.
pub fn read_bounded_json<T: DeserializeOwned>(path: &Path, max_bytes: usize) -> io::Result<T> {
    let pre_meta = fs::symlink_metadata(path)?;
    if pre_meta.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("json path must not be a symlink: {}", path.display()),
        ));
    }
    if !pre_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("path is not a regular file: {}", path.display()),
        ));
    }
    if pre_meta.len() > max_bytes as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "json file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    let file = File::open(path)?;
    let meta = file.metadata()?;
    verify_opened_json_file(path, &pre_meta, &meta, max_bytes)?;
    let cap = usize::try_from(meta.len()).unwrap_or(0).min(max_bytes);
    let mut buf = Vec::with_capacity(cap);
    file.take((max_bytes as u64).saturating_add(1))
        .read_to_end(&mut buf)?;
    if buf.len() > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "json file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    serde_json::from_slice(&buf).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))
}

fn verify_opened_json_file(
    path: &Path,
    _pre_meta: &fs::Metadata,
    open_meta: &fs::Metadata,
    max_bytes: usize,
) -> io::Result<()> {
    if !open_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("path is not a regular file: {}", path.display()),
        ));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if (_pre_meta.dev(), _pre_meta.ino()) != (open_meta.dev(), open_meta.ino()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("json file changed during open: {}", path.display()),
            ));
        }
    }
    if open_meta.len() > max_bytes as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "json file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    Ok(())
}

/// Atomically writes `bytes` to `path` via an exclusive sibling temp file + `sync_all` + rename.
/// On Windows, `fs::rename` uses `MoveFileExW(MOVEFILE_REPLACE_EXISTING)` and retries briefly
/// on transient `PermissionDenied` sharing violations (e.g., Defender/indexer scans).
fn write_atomic_exclusive(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid file path"))?;
    let tmp_name = format!(
        ".{file_name}.{}.{}.tmp",
        std::process::id(),
        TMP_SEQ.fetch_add(1, Ordering::Relaxed)
    );
    let tmp_path = path.with_file_name(tmp_name);

    let write_res = (|| -> io::Result<()> {
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Err(err) = rename_with_retry(&tmp_path, path) {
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

fn rename_with_retry(src: &Path, dst: &Path) -> io::Result<()> {
    #[cfg(windows)]
    {
        for attempt in 0..3 {
            match fs::rename(src, dst) {
                Ok(()) => return Ok(()),
                Err(err) if err.kind() == io::ErrorKind::PermissionDenied => {
                    std::thread::sleep(std::time::Duration::from_millis(15 * (attempt + 1)));
                }
                Err(err) => return Err(err),
            }
        }
        fs::rename(src, dst)
    }
    #[cfg(not(windows))]
    {
        fs::rename(src, dst)
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    #[test]
    fn verify_opened_json_file_rejects_dev_ino_mismatch() {
        let dir = std::env::temp_dir().join(format!(
            "pellin_json_toctou_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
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
        let err = verify_opened_json_file(&file_a, &pre_meta, &open_meta, 1024)
            .expect_err("swapped inode must be rejected");
        assert_eq!(err.kind(), io::ErrorKind::InvalidInput);
        assert!(err.to_string().contains("changed during open"));

        let same_open = File::open(&file_a).unwrap().metadata().unwrap();
        verify_opened_json_file(&file_a, &pre_meta, &same_open, 1024)
            .expect("matching inode must succeed");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn search_takes_filters_case_insensitively_by_query_status_and_limit() {
        let dir = std::env::temp_dir().join(format!(
            "pellin_search_takes_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let store = TakeStore::new(&dir).expect("new TakeStore");
        let wav = vec![0u8; MIN_WAV_BYTES];

        store.begin_recording("take_01").unwrap();
        store.commit_audio("take_01", &wav).unwrap();
        store
            .mark_delivered(
                "take_01",
                "raw invoice alpha".to_string(),
                "Shipped Invoice Alpha".to_string(),
            )
            .unwrap();

        store.begin_recording("take_02").unwrap();
        store.commit_audio("take_02", &wav).unwrap();
        store
            .mark_orphaned(
                "take_02",
                "worker crashed during invoice decode".to_string(),
            )
            .unwrap();

        store.begin_recording("take_03").unwrap();
        store.commit_audio("take_03", &wav).unwrap();
        store
            .mark_delivered(
                "take_03",
                "quarterly roadmap".to_string(),
                "Quarterly Roadmap".to_string(),
            )
            .unwrap();

        // Case-insensitive query matches delivered_text, raw_text, take_id, and last_error
        let invoice_hits = store.search_takes("INVOICE", None, None).unwrap();
        assert_eq!(invoice_hits.len(), 2);
        let ids: Vec<&str> = invoice_hits.iter().map(|r| r.take_id.as_str()).collect();
        assert!(ids.contains(&"take_01"));
        assert!(ids.contains(&"take_02"));

        // Combined query + status filter
        let orphaned_hits = store
            .search_takes("invoice", Some(TakeStatus::Orphaned), None)
            .unwrap();
        assert_eq!(orphaned_hits.len(), 1);
        assert_eq!(orphaned_hits[0].take_id, "take_02");

        // Status-only filter + limit
        let delivered_one = store
            .search_takes("", Some(TakeStatus::Delivered), Some(1))
            .unwrap();
        assert_eq!(delivered_one.len(), 1);

        // Limit 0 returns empty
        let none = store.search_takes("", None, Some(0)).unwrap();
        assert!(none.is_empty());

        // TakeStatus::parse_str parity
        assert_eq!(
            TakeStatus::parse_str("delivered"),
            Some(TakeStatus::Delivered)
        );
        assert_eq!(
            TakeStatus::parse_str("ORPHANED"),
            Some(TakeStatus::Orphaned)
        );
        assert_eq!(
            TakeStatus::parse_str("pending_decode"),
            Some(TakeStatus::PendingDecode)
        );
        assert_eq!(TakeStatus::parse_str("invalid"), None);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn export_takes_formats_txt_and_markdown_with_filters_and_neutral_vocabulary() {
        let dir = std::env::temp_dir().join(format!(
            "pellin_export_takes_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let store = TakeStore::new(&dir).expect("new TakeStore");
        let wav = vec![0u8; MIN_WAV_BYTES];

        store.begin_recording("take_exp_1").unwrap();
        store.commit_audio("take_exp_1", &wav).unwrap();
        store
            .mark_delivered(
                "take_exp_1",
                "ship quarterly report".to_string(),
                "Ship quarterly report.".to_string(),
            )
            .unwrap();

        store.begin_recording("take_exp_2").unwrap();
        store.commit_audio("take_exp_2", &wav).unwrap();
        store
            .mark_orphaned("take_exp_2", "decode interrupted".to_string())
            .unwrap();

        assert_eq!(
            TakeExportFormat::parse_str("txt"),
            Some(TakeExportFormat::Txt)
        );
        assert_eq!(
            TakeExportFormat::parse_str("TEXT"),
            Some(TakeExportFormat::Txt)
        );
        assert_eq!(
            TakeExportFormat::parse_str("md"),
            Some(TakeExportFormat::Markdown)
        );
        assert_eq!(
            TakeExportFormat::parse_str("Markdown"),
            Some(TakeExportFormat::Markdown)
        );
        assert_eq!(TakeExportFormat::parse_str("pdf"), None);

        let txt = store
            .export_takes(
                "quarterly",
                Some(TakeStatus::Delivered),
                None,
                TakeExportFormat::Txt,
            )
            .unwrap();
        assert!(txt.contains("[take_exp_1 | saved |"), "got {txt}");
        assert!(txt.contains("Ship quarterly report."), "got {txt}");
        assert!(!txt.contains("take_exp_2"), "got {txt}");
        assert!(
            !txt.to_lowercase().contains("deliver"),
            "must not emit deliver: {txt}"
        );

        let md = store
            .export_takes("", None, Some(2), TakeExportFormat::Markdown)
            .unwrap();
        assert!(md.starts_with("# Past dictations\n"), "got {md}");
        assert!(md.contains("## take_exp_1"), "got {md}");
        assert!(md.contains("## take_exp_2"), "got {md}");
        assert!(
            !md.to_lowercase().contains("deliver"),
            "must not emit deliver: {md}"
        );

        let empty_md = store
            .export_takes("no_match_xyz", None, None, TakeExportFormat::Markdown)
            .unwrap();
        assert!(
            empty_md.contains("_No dictations found._"),
            "got {empty_md}"
        );

        let empty_txt = store
            .export_takes("no_match_xyz", None, None, TakeExportFormat::Txt)
            .unwrap();
        assert!(empty_txt.is_empty(), "got {empty_txt}");

        // Whitespace-only delivered_text must fall back to non-empty raw_text.
        let ws_record = TakeRecord {
            take_id: "take_ws".to_string(),
            created_unix_ms: 1_700_000_009_000,
            wav_path: dir.join("take_ws.wav"),
            status: TakeStatus::Delivered,
            raw_text: Some("  raw fallback transcript  ".to_string()),
            delivered_text: Some("   \t  ".to_string()),
            attempts: 1,
            last_error: None,
        };
        let ws_txt = format_takes_export(&[ws_record], TakeExportFormat::Txt);
        assert!(
            ws_txt.contains("raw fallback transcript"),
            "expected raw_text fallback, got {ws_txt}"
        );
        assert!(
            !ws_txt.contains("(no transcript)"),
            "must not emit placeholder when raw_text is non-empty: {ws_txt}"
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn clear_takes_respects_status_filter_and_protects_active_and_orphaned_by_default() {
        let dir = std::env::temp_dir().join(format!(
            "pellin_clear_takes_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let store = TakeStore::new(&dir).unwrap();

        // Empty store is a clean no-op.
        let empty = store.clear_takes(None, false).unwrap();
        assert!(empty.deleted_take_ids.is_empty());
        assert_eq!(empty.reclaimed_bytes, 0);
        assert_eq!(empty.preserved_orphaned, 0);
        assert_eq!(empty.preserved_active, 0);

        let wav = vec![0x52u8; MIN_WAV_BYTES + 64];
        // Active: Recording
        store.begin_recording("take_rec").unwrap();
        // Active: PendingDecode
        store.begin_recording("take_pending").unwrap();
        store.commit_audio("take_pending", &wav).unwrap();
        // Orphaned
        store.begin_recording("take_orph").unwrap();
        store.commit_audio("take_orph", &wav).unwrap();
        store
            .mark_orphaned("take_orph", "worker crash".to_string())
            .unwrap();
        // Failed
        store.begin_recording("take_fail").unwrap();
        store.commit_audio("take_fail", &wav).unwrap();
        store
            .mark_failed("take_fail", "empty audio".to_string())
            .unwrap();
        // Delivered x2
        for id in ["take_del_1", "take_del_2"] {
            store.begin_recording(id).unwrap();
            store.commit_audio(id, &wav).unwrap();
            store
                .mark_delivered(id, "hello".to_string(), "hello".to_string())
                .unwrap();
        }

        // Explicitly targeting active statuses must fail closed with InvalidInput.
        for active_status in [TakeStatus::Recording, TakeStatus::PendingDecode] {
            let err = store
                .clear_takes(Some(active_status), true)
                .expect_err("must refuse active status clear");
            assert_eq!(err.kind(), io::ErrorKind::InvalidInput);
        }
        assert_eq!(store.list_all().unwrap().len(), 6);

        // Clear only Failed.
        let fail_rep = store.clear_takes(Some(TakeStatus::Failed), false).unwrap();
        assert_eq!(fail_rep.deleted_take_ids, vec!["take_fail".to_string()]);
        assert!(fail_rep.reclaimed_bytes > 0);
        assert_eq!(fail_rep.preserved_orphaned, 1);
        assert_eq!(fail_rep.preserved_active, 2);

        // Default clear (None, include_orphaned = false): clears Delivered, preserves Orphaned & Active.
        let del_rep = store.clear_takes(None, false).unwrap();
        assert_eq!(del_rep.deleted_take_ids.len(), 2);
        assert!(del_rep.deleted_take_ids.contains(&"take_del_1".to_string()));
        assert!(del_rep.deleted_take_ids.contains(&"take_del_2".to_string()));
        assert!(del_rep.reclaimed_bytes > 0);
        assert_eq!(del_rep.preserved_orphaned, 1);
        assert_eq!(del_rep.preserved_active, 2);
        assert!(store.load_record("take_orph").is_ok());

        // Explicit Orphaned status clears Orphaned while still preserving Active.
        let orph_rep = store
            .clear_takes(Some(TakeStatus::Orphaned), false)
            .unwrap();
        assert_eq!(orph_rep.deleted_take_ids, vec!["take_orph".to_string()]);
        assert!(orph_rep.reclaimed_bytes > 0);
        assert_eq!(orph_rep.preserved_orphaned, 0);
        assert_eq!(orph_rep.preserved_active, 2);

        // Re-seed Delivered + Orphaned and clear all with include_orphaned = true.
        store.begin_recording("take_del_3").unwrap();
        store.commit_audio("take_del_3", &wav).unwrap();
        store
            .mark_delivered("take_del_3", "hi".to_string(), "hi".to_string())
            .unwrap();
        store.begin_recording("take_orph_2").unwrap();
        store.commit_audio("take_orph_2", &wav).unwrap();
        store
            .mark_orphaned("take_orph_2", "crash".to_string())
            .unwrap();

        let all_rep = store.clear_takes(None, true).unwrap();
        assert_eq!(all_rep.deleted_take_ids.len(), 2);
        assert!(all_rep.deleted_take_ids.contains(&"take_del_3".to_string()));
        assert!(all_rep
            .deleted_take_ids
            .contains(&"take_orph_2".to_string()));
        assert_eq!(all_rep.preserved_orphaned, 0);
        assert_eq!(all_rep.preserved_active, 2);

        let remaining: Vec<String> = store
            .list_all()
            .unwrap()
            .into_iter()
            .map(|r| r.take_id)
            .collect();
        assert_eq!(remaining.len(), 2);
        assert!(remaining.contains(&"take_rec".to_string()));
        assert!(remaining.contains(&"take_pending".to_string()));

        let _ = fs::remove_dir_all(&dir);
    }
}
