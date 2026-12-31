//! Shared atomic `takes/` bridge for Pellin Android (ADR-001, ADR-005).
//!
//! Note on vocabulary: internal `TakeStatus::Delivered` mirrors `pellin-common` for storage
//! compatibility, while all UI-facing labels exported to Android strictly use Pellin's fixed
//! UI vocabulary (`Paste again`, `Try again` — never `"Deliver"`). Callers should invoke
//! [`AndroidTakeBridge::export_past_dictations_json`] on a background I/O dispatcher.

use std::io;
use std::path::Path;

pub use pellin_common::take_lifecycle::MIN_WAV_BYTES;
use pellin_common::take_lifecycle::{has_valid_wav, TakeRecord, TakeStatus, TakeStore};
use pellin_core::decode::SAMPLE_RATE;
use pellin_core::wav::encode_pcm16_mono_wav;
use serde::Serialize;

use crate::dictionary_bridge::AndroidDictionaryBridge;

/// Maximum WAV payload accepted by the Android bridge (64 MiB).
pub const MAX_WAV_BYTES: usize = 64 * 1024 * 1024;

/// Fixed-vocabulary row exported to Android's `Past dictations` UI.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct AndroidPastDictationRow {
    pub take_id: String,
    pub created_unix_ms: u64,
    pub status: TakeStatus,
    pub text: String,
    pub audio_available: bool,
    pub action_label: Option<&'static str>,
}

/// Bridge exposing atomic audio durability and startup orphan recovery to Android.
pub struct AndroidTakeBridge {
    store: TakeStore,
}

impl AndroidTakeBridge {
    /// Opens or creates the atomic take store at `dir`.
    pub fn open(dir: impl AsRef<Path>) -> io::Result<Self> {
        Ok(Self {
            store: TakeStore::new(dir)?,
        })
    }

    /// Validates `wav_bytes`, creates the take record, and durably commits its WAV bytes
    /// BEFORE decode begins. If committing audio fails, transitions the take to `Failed`
    /// so it never stays stuck in `Recording`.
    pub fn begin_and_commit_audio(
        &self,
        take_id: &str,
        wav_bytes: &[u8],
    ) -> io::Result<TakeRecord> {
        if wav_bytes.len() < MIN_WAV_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "wav_bytes too short ({} bytes; minimum {MIN_WAV_BYTES} bytes)",
                    wav_bytes.len()
                ),
            ));
        }
        if wav_bytes.len() > MAX_WAV_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "wav_bytes exceeds maximum size ({} > {MAX_WAV_BYTES} bytes)",
                    wav_bytes.len()
                ),
            ));
        }

        let _ = self.store.begin_recording(take_id)?;
        match self.store.commit_audio(take_id, wav_bytes) {
            Ok(record) => Ok(record),
            Err(err) => {
                let _ = self
                    .store
                    .mark_failed(take_id, format!("audio commit failed: {err}"));
                Err(err)
            }
        }
    }

    /// Validates raw 16 kHz mono PCM16 samples from Android `AudioRecord`, encodes them
    /// into a canonical 44-byte RIFF/WAVE payload, and durably commits the take before decode.
    pub fn commit_pcm16_mono_audio(
        &self,
        take_id: &str,
        sample_rate_hz: u32,
        samples_i16: &[i16],
    ) -> io::Result<TakeRecord> {
        if sample_rate_hz != SAMPLE_RATE {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("expected {SAMPLE_RATE} Hz mono PCM16, got {sample_rate_hz} Hz"),
            ));
        }
        if samples_i16.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "samples_i16 must be non-empty",
            ));
        }
        let encoded_len = samples_i16
            .len()
            .checked_mul(2)
            .and_then(|n| n.checked_add(44))
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "samples_i16 length overflows WAV byte limit",
                )
            })?;
        if encoded_len > MAX_WAV_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("encoded WAV size ({encoded_len}) exceeds maximum {MAX_WAV_BYTES} bytes"),
            ));
        }

        let wav_bytes = encode_pcm16_mono_wav(sample_rate_hz, samples_i16);
        self.begin_and_commit_audio(take_id, &wav_bytes)
    }

    /// Marks any interrupted take whose WAV audio is intact as `Orphaned` so Android's
    /// `Past dictations` screen immediately offers one-tap `Try again`.
    pub fn recover_orphans_on_startup(&self) -> io::Result<Vec<TakeRecord>> {
        self.store.recover_orphans_on_startup()
    }

    /// Internal state transition marking a take as pasted/completed after ASR + dictionary pass.
    pub fn mark_delivered(
        &self,
        take_id: &str,
        raw_text: String,
        final_text: String,
    ) -> io::Result<TakeRecord> {
        self.store.mark_delivered(take_id, raw_text, final_text)
    }

    /// Applies the live zero-latency dictionary to `raw_text` and transitions the take to
    /// `Delivered`. If `raw_text` or the post-dictionary output is blank/whitespace-only,
    /// transitions the take to `Orphaned` (preserving intact WAV audio for `Try again`)
    /// and returns `InvalidInput`.
    pub fn complete_take_with_dictionary(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
    ) -> io::Result<TakeRecord> {
        let final_text = dictionary.apply_text(raw_text);
        if raw_text.trim().is_empty() || final_text.trim().is_empty() {
            let _ = self.store.mark_orphaned(
                take_id,
                "asr returned blank transcript; audio preserved for Try again".to_string(),
            );
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "asr returned blank transcript",
            ));
        }
        self.store
            .mark_delivered(take_id, raw_text.to_string(), final_text)
    }

    /// Marks a take as `Orphaned` when Android/One UI interrupts decode so the intact WAV
    /// stays surfaced for one-tap `Try again`.
    pub fn mark_orphaned(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        self.store.mark_orphaned(take_id, reason)
    }

    /// Marks a take as `Failed` with an error reason.
    pub fn mark_failed(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        self.store.mark_failed(take_id, reason)
    }

    /// Validates an `Orphaned` or `Failed` take has intact WAV audio, increments its attempt
    /// counter, and transitions it to `PendingDecode` for a one-tap `Try again` decode.
    pub fn prepare_retry(&self, take_id: &str) -> io::Result<TakeRecord> {
        let rec = self.store.load_record(take_id)?;
        match rec.status {
            TakeStatus::Recording | TakeStatus::PendingDecode => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "take {take_id:?} is already active ({:?}); cannot retry",
                        rec.status
                    ),
                ));
            }
            TakeStatus::Delivered => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("take {take_id:?} is already delivered; use Paste again"),
                ));
            }
            TakeStatus::Orphaned | TakeStatus::Failed => {}
        }
        if !has_valid_wav(&rec.wav_path) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("cannot retry take {take_id:?}: WAV audio is missing or truncated"),
            ));
        }
        self.store.record_attempt(take_id)
    }

    /// Returns the stored transcript for a `Delivered` take so Android's `Past dictations`
    /// screen can execute one-tap `Paste again`.
    pub fn paste_again_text(&self, take_id: &str) -> io::Result<String> {
        let rec = self.store.load_record(take_id)?;
        if rec.status != TakeStatus::Delivered {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("take {take_id:?} is not delivered ({:?})", rec.status),
            ));
        }
        let text = rec.delivered_text.or(rec.raw_text).unwrap_or_default();
        if text.trim().is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("take {take_id:?} has no pasteable text"),
            ));
        }
        Ok(text)
    }

    /// Serializes all takes newest-first with fixed Pellin UI labels (`Try again` / `Paste again`).
    /// Must be called off the Android main thread.
    pub fn export_past_dictations_json(&self) -> io::Result<String> {
        let records = self.store.list_all()?;

        let rows: Vec<AndroidPastDictationRow> = records
            .into_iter()
            .map(|rec| {
                let audio_available = has_valid_wav(&rec.wav_path);
                let text = rec
                    .delivered_text
                    .or(rec.raw_text)
                    .or(rec.last_error)
                    .unwrap_or_default();
                let action_label = match rec.status {
                    TakeStatus::Delivered if !text.trim().is_empty() => Some("Paste again"),
                    TakeStatus::Orphaned | TakeStatus::Failed if audio_available => {
                        Some("Try again")
                    }
                    _ => None,
                };
                AndroidPastDictationRow {
                    take_id: rec.take_id,
                    created_unix_ms: rec.created_unix_ms,
                    status: rec.status,
                    text,
                    audio_available,
                    action_label,
                }
            })
            .collect();

        serde_json::to_string(&rows)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }
}
