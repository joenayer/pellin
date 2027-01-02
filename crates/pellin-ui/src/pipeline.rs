//! End-to-end desktop dictation pipeline controller (ADR-001 + ADR-002 + ADR-003 + ADR-004).
//!
//! Coordinates durable WAV-before-decode persistence (`TakeStore`), isolated worker
//! decoding (`DecodeExecutor` / `SupervisorDecodeExecutor`), zero-latency post-decode
//! dictionary application (`LiveDictionary`), verbatim-first ADR-004 enforcement,
//! clipboard/typing paste (`PasteSink`), and native UI state updates (`AppViewModel`).

use std::fs;
use std::io;
use std::sync::Arc;

use pellin_common::supervisor::Supervisor;
use pellin_common::take_lifecycle::{
    has_valid_wav, PruneReport, TakeRecord, TakeRetentionPolicy, TakeStatus, TakeStorageStats,
    TakeStore,
};
use pellin_core::dictionary::LiveDictionary;
use pellin_core::postprocess::{
    postprocess_transcript_with_snippets, trace_postprocess_with_snippets, PostprocessOptions,
    PostprocessTrace,
};
use pellin_core::snippets::LiveSnippets;
use pellin_core::target_app::TargetAppContext;
use pellin_core::wav;

use crate::app::AppViewModel;
use crate::platform::NativeSurfaceAdapter;

/// Required capture sample rate for Pellin ASR pipelines (16 kHz mono PCM16).
pub const PIPELINE_SAMPLE_RATE_HZ: u32 = 16_000;

/// Narrow seam for decoding a persisted take (backed by `Supervisor` in production).
pub trait DecodeExecutor {
    fn decode_take(
        &mut self,
        take_store: &TakeStore,
        take_id: &str,
        model_hint: Option<String>,
        post_decode: &dyn Fn(&str) -> String,
    ) -> io::Result<TakeRecord>;
}

/// Production `DecodeExecutor` backed by `pellin_common::supervisor::Supervisor`.
pub struct SupervisorDecodeExecutor<'a> {
    supervisor: &'a mut Supervisor,
}

impl<'a> SupervisorDecodeExecutor<'a> {
    pub fn new(supervisor: &'a mut Supervisor) -> Self {
        Self { supervisor }
    }
}

impl DecodeExecutor for SupervisorDecodeExecutor<'_> {
    fn decode_take(
        &mut self,
        take_store: &TakeStore,
        take_id: &str,
        model_hint: Option<String>,
        post_decode: &dyn Fn(&str) -> String,
    ) -> io::Result<TakeRecord> {
        let same_dir = match (
            fs::canonicalize(take_store.dir()),
            fs::canonicalize(self.supervisor.store().dir()),
        ) {
            (Ok(a), Ok(b)) => a == b,
            _ => take_store.dir() == self.supervisor.store().dir(),
        };
        if !same_dir {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "TakeStore directory mismatch between pipeline and supervisor",
            ));
        }
        self.supervisor
            .decode_with_recovery(take_id, model_hint, post_decode)
    }
}

/// Narrow seam for delivering final verbatim/dictionary-applied text into the active app.
pub trait PasteSink {
    fn paste(&mut self, text: &str) -> io::Result<()>;
}

/// Borrowed audio capture payload passed into `DictationPipeline::process_captured_audio`.
#[derive(Debug, Clone, Copy)]
pub struct CapturedAudio<'a> {
    pub take_id: &'a str,
    pub samples_i16: &'a [i16],
    pub sample_rate_hz: u32,
    pub target_is_ai_app: bool,
}

impl<'a> CapturedAudio<'a> {
    /// Builds a `CapturedAudio` payload while automatically classifying the focused
    /// target application via `PostprocessOptions::for_target_app` (ADR-004).
    #[must_use]
    pub fn for_target_app(
        take_id: &'a str,
        samples_i16: &'a [i16],
        sample_rate_hz: u32,
        target: &TargetAppContext,
    ) -> Self {
        let opts = PostprocessOptions::for_target_app(false, target);
        Self {
            take_id,
            samples_i16,
            sample_rate_hz,
            target_is_ai_app: opts.target_is_ai_app,
        }
    }
}

/// Result of a dictation capture, `Try again` retry, or `Paste again` action.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DictationOutcome {
    Pasted {
        take_id: String,
        raw_text: String,
        delivered_text: String,
        cleanup_eligible: bool,
    },
    PasteFailed {
        take_id: String,
        delivered_text: String,
        error: String,
    },
    DecodeFailed {
        take_id: String,
        status: TakeStatus,
        error: String,
    },
}

/// Coordinates `AppViewModel`, `TakeStore`, `LiveDictionary`, and `LiveSnippets` across capture,
/// startup orphan recovery, `Try again` (with engine hot-swap), and `Paste again`.
pub struct DictationPipeline {
    app: AppViewModel,
    take_store: TakeStore,
    live_dictionary: Arc<LiveDictionary>,
    live_snippets: Arc<LiveSnippets>,
}

impl DictationPipeline {
    /// Creates a `DictationPipeline` using the `LiveDictionary` already bound to `app.my_words()`
    /// and an empty `LiveSnippets` handle.
    pub fn new(app: AppViewModel, take_store: TakeStore) -> Self {
        Self::with_snippets(app, take_store, Arc::new(LiveSnippets::empty()))
    }

    /// Creates a `DictationPipeline` with both `LiveDictionary` (from `app.my_words()`) and
    /// a live zero-latency `LiveSnippets` handle.
    pub fn with_snippets(
        app: AppViewModel,
        take_store: TakeStore,
        live_snippets: Arc<LiveSnippets>,
    ) -> Self {
        let live_dictionary = app.my_words().live_dictionary();
        Self {
            app,
            take_store,
            live_dictionary,
            live_snippets,
        }
    }

    pub fn app(&self) -> &AppViewModel {
        &self.app
    }

    pub fn app_mut(&mut self) -> &mut AppViewModel {
        &mut self.app
    }

    pub fn take_store(&self) -> &TakeStore {
        &self.take_store
    }

    pub fn live_dictionary(&self) -> &Arc<LiveDictionary> {
        &self.live_dictionary
    }

    pub fn live_snippets(&self) -> &Arc<LiveSnippets> {
        &self.live_snippets
    }

    /// Reconciles interrupted takes on startup, refreshes `Past dictations`, and
    /// surfaces the newest orphaned take on the floating capsule for one-click `Try again`.
    pub fn startup_recover(
        &mut self,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<Vec<TakeRecord>> {
        let recovered = self.take_store.recover_orphans_on_startup()?;
        self.app.refresh_past_dictations(&self.take_store)?;
        if let Some(newest_orphan) = self
            .app
            .past_dictations()
            .rows()
            .iter()
            .find(|r| r.status == TakeStatus::Orphaned && r.audio_available)
        {
            let take_id = newest_orphan.take_id.clone();
            let message = newest_orphan.display_text.clone();
            self.app
                .capsule_mut()
                .mark_recoverable_failure(take_id, message);
        }
        self.app.sync_surface(adapter)?;
        Ok(recovered)
    }

    /// Persists captured 16 kHz mono PCM16 audio durably BEFORE decode, runs the
    /// configured ASR engine, applies `LiveDictionary`, pastes, and updates the UI.
    pub fn process_captured_audio(
        &mut self,
        capture: CapturedAudio<'_>,
        decoder: &mut dyn DecodeExecutor,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        if capture.sample_rate_hz != PIPELINE_SAMPLE_RATE_HZ {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "unsupported sample rate {} Hz; expected {PIPELINE_SAMPLE_RATE_HZ} Hz",
                    capture.sample_rate_hz
                ),
            ));
        }
        if capture.samples_i16.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "captured audio must contain at least one PCM16 sample",
            ));
        }

        let wav_bytes = wav::encode_pcm16_mono_wav(capture.sample_rate_hz, capture.samples_i16);
        self.take_store.begin_recording(capture.take_id)?;
        self.take_store.commit_audio(capture.take_id, &wav_bytes)?;

        self.decode_and_paste(
            capture.take_id,
            capture.target_is_ai_app,
            decoder,
            paster,
            adapter,
        )
    }

    /// Re-runs decode on an `Orphaned` or `Failed` take using the currently selected
    /// engine in `SettingsModel` (enabling engine hot-swap recovery). If the take is
    /// already `Delivered`, delegates directly to `paste_again` without re-decoding.
    pub fn retry_take(
        &mut self,
        take_id: &str,
        target_is_ai_app: bool,
        decoder: &mut dyn DecodeExecutor,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        let rec = self.take_store.load_record(take_id)?;
        match rec.status {
            TakeStatus::Delivered => return self.paste_again(take_id, paster, adapter),
            TakeStatus::Recording | TakeStatus::PendingDecode => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "take {take_id} is still active ({:?}) and cannot be retried",
                        rec.status
                    ),
                ));
            }
            TakeStatus::Orphaned | TakeStatus::Failed => {}
        }
        if !has_valid_wav(&rec.wav_path) {
            let reason = format!("wav file missing or invalid: {}", rec.wav_path.display());
            let failed = self.take_store.mark_failed(take_id, reason.clone())?;
            self.app
                .capsule_mut()
                .mark_non_recoverable_failure(reason.clone());
            self.app.refresh_past_dictations(&self.take_store)?;
            self.app.sync_surface(adapter)?;
            return Ok(DictationOutcome::DecodeFailed {
                take_id: failed.take_id,
                status: failed.status,
                error: reason,
            });
        }

        self.decode_and_paste(take_id, target_is_ai_app, decoder, paster, adapter)
    }

    /// Re-runs decode on an `Orphaned` or `Failed` take while automatically classifying
    /// the focused destination application via `PostprocessOptions::for_target_app`.
    pub fn retry_take_for_target_app(
        &mut self,
        take_id: &str,
        target: &TargetAppContext,
        decoder: &mut dyn DecodeExecutor,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        let opts = PostprocessOptions::for_target_app_with_verbatim_apps(
            self.app.settings().cleanup_opt_in,
            target,
            &self.app.settings().verbatim_apps,
        );
        self.retry_take(take_id, opts.target_is_ai_app, decoder, paster, adapter)
    }

    /// Safely deletes a single non-active take from disk, clears any stale
    /// `RecoverableFailure` capsule referencing it, and refreshes `Past dictations`.
    pub fn delete_take(
        &mut self,
        take_id: &str,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<u64> {
        let reclaimed = self.take_store.delete_take(take_id)?;
        self.app.capsule_mut().dismiss_if_take(take_id);
        self.app.refresh_past_dictations(&self.take_store)?;
        self.app.sync_surface(adapter)?;
        Ok(reclaimed)
    }

    /// Prunes excess or over-budget `Failed`/`Delivered` takes while preserving all active
    /// and `Orphaned` takes, clears any stale capsule referencing a pruned take, and
    /// refreshes `Past dictations`.
    pub fn prune_takes(
        &mut self,
        policy: TakeRetentionPolicy,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<PruneReport> {
        let report = self.take_store.prune_takes(policy)?;
        for id in &report.deleted_take_ids {
            self.app.capsule_mut().dismiss_if_take(id);
        }
        self.app.refresh_past_dictations(&self.take_store)?;
        self.app.sync_surface(adapter)?;
        Ok(report)
    }

    /// Prunes excess or over-budget `Failed`/`Delivered` takes using the active
    /// `SettingsModel::retention` policy, clearing any stale capsule and refreshing `Past dictations`.
    pub fn prune_with_settings(
        &mut self,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<PruneReport> {
        let policy = self.app.settings().retention;
        self.prune_takes(policy, adapter)
    }

    /// Returns a read-only storage and status summary across all valid takes on disk.
    pub fn storage_stats(&self) -> io::Result<TakeStorageStats> {
        self.take_store.storage_stats()
    }

    /// Pastes a previously decoded take again without invoking the ASR worker.
    pub fn paste_again(
        &mut self,
        take_id: &str,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        let rec = self.take_store.load_record(take_id)?;
        let raw_text = rec
            .raw_text
            .clone()
            .or_else(|| rec.delivered_text.clone())
            .unwrap_or_default();
        let delivered_text = rec
            .delivered_text
            .clone()
            .or(rec.raw_text)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("take {take_id} has no pasteable text"),
                )
            })?;

        self.deliver_text(take_id, raw_text, delivered_text, false, paster, adapter)
    }

    /// Pure read-only stage-by-stage trace of Pellin's post-decode pipeline
    /// against the active `LiveDictionary`, `LiveSnippets`, and `SettingsModel`
    /// without writing to disk or mutating capsule/take state.
    #[must_use]
    pub fn trace_postprocess(&self, raw: &str, target: &TargetAppContext) -> PostprocessTrace {
        trace_postprocess_with_snippets(
            raw,
            &self.live_dictionary,
            &self.live_snippets,
            self.app.settings().cleanup_opt_in,
            target,
            &self.app.settings().verbatim_apps,
        )
    }

    fn decode_and_paste(
        &mut self,
        take_id: &str,
        target_is_ai_app: bool,
        decoder: &mut dyn DecodeExecutor,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        self.app.capsule_mut().set_working(0);
        self.app.sync_surface(adapter)?;

        let model_hint = Some(self.app.settings().engine.config_id().to_string());
        let opts = PostprocessOptions {
            cleanup_opt_in: self.app.settings().cleanup_opt_in,
            target_is_ai_app,
        };
        let cleanup_eligible = opts.cleanup_enabled();
        let live = Arc::clone(&self.live_dictionary);
        let snippets = Arc::clone(&self.live_snippets);
        let post_decode =
            move |raw: &str| postprocess_transcript_with_snippets(raw, &live, &snippets, opts).text;

        let rec = match decoder.decode_take(&self.take_store, take_id, model_hint, &post_decode) {
            Ok(rec) => rec,
            Err(err) => {
                self.app
                    .capsule_mut()
                    .mark_recoverable_failure(take_id, err.to_string());
                let _ = self.app.sync_surface(adapter);
                return Err(err);
            }
        };
        if rec.status == TakeStatus::Delivered {
            let raw_text = rec.raw_text.unwrap_or_default();
            let delivered_text = rec.delivered_text.unwrap_or_else(|| raw_text.clone());
            if raw_text.trim().is_empty() || delivered_text.trim().is_empty() {
                let (updated, reason) = if has_valid_wav(&rec.wav_path) {
                    let reason =
                        "asr returned blank transcript; audio preserved for Try again".to_string();
                    let orphaned = self.take_store.mark_orphaned(take_id, reason.clone())?;
                    (orphaned, reason)
                } else {
                    let reason =
                        "asr returned blank transcript and WAV audio is missing".to_string();
                    let failed = self.take_store.mark_failed(take_id, reason.clone())?;
                    (failed, reason)
                };
                if updated.status == TakeStatus::Orphaned {
                    self.app
                        .capsule_mut()
                        .mark_recoverable_failure(take_id, "No speech detected — try again");
                } else {
                    self.app
                        .capsule_mut()
                        .mark_non_recoverable_failure("Audio unavailable — dictate again");
                }
                self.app.refresh_past_dictations(&self.take_store)?;
                self.app.sync_surface(adapter)?;
                return Ok(DictationOutcome::DecodeFailed {
                    take_id: updated.take_id,
                    status: updated.status,
                    error: reason,
                });
            }
            return self.deliver_text(
                take_id,
                raw_text,
                delivered_text,
                cleanup_eligible,
                paster,
                adapter,
            );
        }

        let error = rec
            .last_error
            .unwrap_or_else(|| format!("decode ended in status {:?}", rec.status));
        self.app
            .capsule_mut()
            .mark_recoverable_failure(take_id, error.clone());
        self.app.refresh_past_dictations(&self.take_store)?;
        self.app.sync_surface(adapter)?;
        Ok(DictationOutcome::DecodeFailed {
            take_id: rec.take_id,
            status: rec.status,
            error,
        })
    }

    fn deliver_text(
        &mut self,
        take_id: &str,
        raw_text: String,
        delivered_text: String,
        cleanup_eligible: bool,
        paster: &mut dyn PasteSink,
        adapter: &mut dyn NativeSurfaceAdapter,
    ) -> io::Result<DictationOutcome> {
        let outcome = match paster.paste(&delivered_text) {
            Ok(()) => {
                self.app.capsule_mut().mark_pasted(delivered_text.clone());
                DictationOutcome::Pasted {
                    take_id: take_id.to_string(),
                    raw_text,
                    delivered_text,
                    cleanup_eligible,
                }
            }
            Err(err) => {
                let err_msg = err.to_string();
                self.app
                    .capsule_mut()
                    .mark_recoverable_failure(take_id, format!("Paste failed: {err_msg}"));
                DictationOutcome::PasteFailed {
                    take_id: take_id.to_string(),
                    delivered_text,
                    error: err_msg,
                }
            }
        };
        self.app.refresh_past_dictations(&self.take_store)?;
        self.app.sync_surface(adapter)?;
        Ok(outcome)
    }
}
