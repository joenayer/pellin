//! Shared atomic `takes/` bridge for Pellin Android (ADR-001, ADR-005).

use std::io;
use std::path::Path;

use pellin_common::take_lifecycle::{TakeRecord, TakeStatus, TakeStore};
use serde::Serialize;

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

    /// Records a new take and durably commits its WAV bytes BEFORE decode begins.
    pub fn begin_and_commit_audio(
        &self,
        take_id: &str,
        wav_bytes: &[u8],
    ) -> io::Result<TakeRecord> {
        let _ = self.store.begin_recording(take_id)?;
        self.store.commit_audio(take_id, wav_bytes)
    }

    /// Marks any interrupted take whose WAV audio is intact as `Orphaned` so Android's
    /// `Past dictations` screen immediately offers one-tap `Try again`.
    pub fn recover_orphans_on_startup(&self) -> io::Result<Vec<TakeRecord>> {
        self.store.recover_orphans_on_startup()
    }

    /// Marks a take as pasted/delivered after ASR + dictionary pass succeed.
    pub fn mark_delivered(
        &self,
        take_id: &str,
        raw_text: String,
        final_text: String,
    ) -> io::Result<TakeRecord> {
        self.store.mark_delivered(take_id, raw_text, final_text)
    }

    /// Serializes all takes newest-first with fixed Pellin UI labels (`Try again` / `Paste again`).
    pub fn export_past_dictations_json(&self) -> io::Result<String> {
        let mut records = self.store.list_all()?;
        records.sort_by(|a, b| {
            b.created_unix_ms
                .cmp(&a.created_unix_ms)
                .then_with(|| b.take_id.cmp(&a.take_id))
        });

        let rows: Vec<AndroidPastDictationRow> = records
            .into_iter()
            .map(|rec| {
                let audio_available = rec
                    .wav_path
                    .metadata()
                    .map(|m| m.is_file() && m.len() > 0)
                    .unwrap_or(false);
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
