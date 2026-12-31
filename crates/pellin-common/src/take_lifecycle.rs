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

    /// Lists all valid takes in the store, newest first (tie-broken by `take_id` descending).
    /// Corrupted JSON files are logged to `stderr` and skipped so a single bad file
    /// never blocks recovery of healthy takes.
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
            match read_bounded_json::<TakeRecord>(&path, MAX_TAKE_METADATA_BYTES) {
                Ok(rec) => out.push(rec),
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

/// Opens `path` once, verifies it is a regular file within `max_bytes`, reads at most
/// `max_bytes + 1` bytes (TOCTOU-safe), and deserializes JSON into `T`.
pub fn read_bounded_json<T: DeserializeOwned>(path: &Path, max_bytes: usize) -> io::Result<T> {
    let file = File::open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("path is not a regular file: {}", path.display()),
        ));
    }
    if meta.len() > max_bytes as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "json file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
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
