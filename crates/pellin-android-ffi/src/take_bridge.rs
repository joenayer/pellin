//! Shared atomic `takes/` bridge for Pellin Android (ADR-001, ADR-005).
//!
//! Note on vocabulary: internal `TakeStatus::Delivered` mirrors `pellin-common` for storage
//! compatibility, while all UI-facing labels exported to Android strictly use Pellin's fixed
//! UI vocabulary (`Paste again`, `Try again` — never `"Deliver"`). Callers should invoke
//! [`AndroidTakeBridge::export_past_dictations_json`] on a background I/O dispatcher.

use std::fs::File;
use std::io::{self, Read};
use std::path::Path;
use std::sync::{Mutex, MutexGuard};

pub use pellin_common::take_lifecycle::{
    PruneReport, TakeExportFormat, TakeRetentionPolicy, TakeStorageStats, MIN_WAV_BYTES,
};
use pellin_common::take_lifecycle::{TakeRecord, TakeStatus, TakeStore};
use pellin_core::decode::{list_engine_availability, SAMPLE_RATE};
use pellin_core::diagnostics::{
    build_workspace_diagnostics, TakeDiagnosticsSummary, WorkspaceDiagnostics,
    WorkspaceDiagnosticsInput,
};
use pellin_core::postprocess::{
    postprocess_transcript, postprocess_transcript_with_snippets, trace_postprocess_with_snippets,
    PostprocessOptions, PostprocessTrace,
};
use pellin_core::target_app::TargetAppContext;
use pellin_core::wav::encode_pcm16_mono_wav;
use serde::Serialize;

use crate::dictionary_bridge::AndroidDictionaryBridge;
use crate::engine_bridge::AndroidSettingsBridge;
use crate::snippets_bridge::AndroidSnippetsBridge;

/// Maximum WAV payload accepted by the Android bridge (64 MiB).
pub const MAX_WAV_BYTES: usize = 64 * 1024 * 1024;

/// Fixed UI vocabulary action label for re-pasting a completed dictation.
pub const ACTION_PASTE_AGAIN: &str = "Paste again";

/// Fixed UI vocabulary action label for re-decoding an orphaned or failed take.
pub const ACTION_TRY_AGAIN: &str = "Try again";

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
///
/// All mutating operations are serialized internally via `op_lock` so concurrent
/// JNI/background threads cannot interleave read-check-write transitions.
pub struct AndroidTakeBridge {
    store: TakeStore,
    op_lock: Mutex<()>,
}

impl AndroidTakeBridge {
    /// Opens or creates the atomic take store at `dir`.
    pub fn open(dir: impl AsRef<Path>) -> io::Result<Self> {
        Ok(Self {
            store: TakeStore::new(dir)?,
            op_lock: Mutex::new(()),
        })
    }

    fn lock_ops(&self) -> MutexGuard<'_, ()> {
        self.op_lock.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Validates `wav_bytes` (size bounds + RIFF/WAVE header), creates the take record,
    /// and durably commits its WAV bytes BEFORE decode begins. If committing audio fails,
    /// transitions the take to `Failed` so it never stays stuck in `Recording`.
    pub fn begin_and_commit_audio(
        &self,
        take_id: &str,
        wav_bytes: &[u8],
    ) -> io::Result<TakeRecord> {
        validate_wav_bytes(wav_bytes)?;

        let _guard = self.lock_ops();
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

    /// Validates `take_id` and raw 16 kHz mono PCM16 samples from Android `AudioRecord`,
    /// encodes them into a canonical 44-byte RIFF/WAVE payload, and durably commits the
    /// take before decode.
    pub fn commit_pcm16_mono_audio(
        &self,
        take_id: &str,
        sample_rate_hz: u32,
        samples_i16: &[i16],
    ) -> io::Result<TakeRecord> {
        validate_take_id_fast(take_id)?;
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
        let _guard = self.lock_ops();
        self.store.recover_orphans_on_startup()
    }

    /// Internal state transition marking a take as pasted/completed after ASR + dictionary pass.
    pub fn mark_delivered(
        &self,
        take_id: &str,
        raw_text: String,
        final_text: String,
    ) -> io::Result<TakeRecord> {
        let _guard = self.lock_ops();
        self.store.mark_delivered(take_id, raw_text, final_text)
    }

    /// Applies the live zero-latency dictionary to `raw_text` for a `PendingDecode` take
    /// (verbatim-first, zero cleanup) and transitions it to `Delivered`.
    ///
    /// - Returns `NotFound` when `take_id` does not exist.
    /// - Returns `InvalidInput` without mutating state if the take is not in `PendingDecode`
    ///   (protecting `Delivered`, `Recording`, `Orphaned`, and `Failed` takes).
    /// - If `raw_text` or the post-dictionary output is blank/whitespace-only, transitions
    ///   the take to `Orphaned` when its RIFF/WAVE audio is intact (or `Failed` otherwise),
    ///   propagating any persistence error, and returns `InvalidInput`.
    pub fn complete_take_with_dictionary(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
    ) -> io::Result<TakeRecord> {
        self.complete_take_with_options(
            take_id,
            raw_text,
            dictionary,
            None,
            PostprocessOptions::default(),
        )
    }

    /// Runs the shared desktop/Android ADR-003 + ADR-004 post-decode pipeline (optional
    /// deterministic cleanup blocked in AI apps + 0 ms `LiveDictionary`) on a
    /// `PendingDecode` take and transitions it to `Delivered`.
    pub fn complete_take_with_postprocess(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
        settings: &AndroidSettingsBridge,
        target_is_ai_app: bool,
    ) -> io::Result<TakeRecord> {
        let opts = PostprocessOptions {
            cleanup_opt_in: settings.settings().cleanup_opt_in,
            target_is_ai_app,
        };
        self.complete_take_with_options(take_id, raw_text, dictionary, None, opts)
    }

    /// Runs the shared ADR-003 + ADR-004 post-decode pipeline using Android's active
    /// `EditorInfo.packageName` so AI apps (`com.anthropic.claude`, `com.openai.chatgpt`,
    /// `com.google.android.apps.bard`, etc.) automatically receive zero cleanup.
    pub fn complete_take_for_android_package(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
        settings: &AndroidSettingsBridge,
        package_name: &str,
    ) -> io::Result<TakeRecord> {
        let target = TargetAppContext::android_package(package_name);
        let opts = PostprocessOptions::for_target_app_with_verbatim_apps(
            settings.settings().cleanup_opt_in,
            &target,
            &settings.settings().verbatim_apps,
        );
        self.complete_take_with_options(take_id, raw_text, dictionary, None, opts)
    }

    /// Runs the shared ADR-003 + ADR-004 post-decode pipeline followed by single-pass
    /// offline voice snippet expansion using Android's active `EditorInfo.packageName`.
    ///
    /// Explicit user snippets remain active even inside AI apps where automatic cleanup is blocked.
    pub fn complete_take_with_snippets_for_android_package(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
        settings: &AndroidSettingsBridge,
        package_name: &str,
    ) -> io::Result<TakeRecord> {
        let target = TargetAppContext::android_package(package_name);
        let opts = PostprocessOptions::for_target_app_with_verbatim_apps(
            settings.settings().cleanup_opt_in,
            &target,
            &settings.settings().verbatim_apps,
        );
        self.complete_take_with_options(take_id, raw_text, dictionary, Some(snippets), opts)
    }

    /// Runs the shared ADR-003 + ADR-004 post-decode pipeline followed by single-pass
    /// offline voice snippet expansion using explicit `target_is_ai_app` classification.
    pub fn complete_take_with_snippets_and_settings(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
        settings: &AndroidSettingsBridge,
        target_is_ai_app: bool,
    ) -> io::Result<TakeRecord> {
        let opts = PostprocessOptions {
            cleanup_opt_in: settings.settings().cleanup_opt_in,
            target_is_ai_app,
        };
        self.complete_take_with_options(take_id, raw_text, dictionary, Some(snippets), opts)
    }

    /// Pure read-only stage-by-stage trace of Pellin's post-decode pipeline for Android
    /// Settings / Playground diagnostics without touching disk or takes.
    #[must_use]
    pub fn trace_postprocess(
        &self,
        raw: &str,
        target_package: &str,
        settings: &AndroidSettingsBridge,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
    ) -> PostprocessTrace {
        let target = TargetAppContext::android_package(target_package);
        trace_postprocess_with_snippets(
            raw,
            dictionary.live_dictionary(),
            snippets.live_snippets(),
            settings.settings().cleanup_opt_in,
            &target,
            &settings.settings().verbatim_apps,
        )
    }

    /// Serializes [`Self::trace_postprocess`] as JSON matching CLI `--trace-postprocess`.
    pub fn trace_postprocess_json(
        &self,
        raw: &str,
        target_package: &str,
        settings: &AndroidSettingsBridge,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
    ) -> io::Result<String> {
        #[derive(Serialize)]
        struct PolicyJson<'a> {
            app_class: &'static str,
            normalized_app_id: Option<&'a str>,
            is_builtin_ai_app: bool,
            matched_custom_verbatim_app: Option<&'a str>,
            verbatim_locked: bool,
            cleanup_opt_in: bool,
            effective_cleanup: bool,
        }

        #[derive(Serialize)]
        struct TraceJson<'a> {
            raw: &'a str,
            after_cleanup: &'a str,
            after_dictionary: &'a str,
            text: &'a str,
            cleanup_applied: bool,
            cleanup_changed: bool,
            dictionary_changed: bool,
            snippets_expanded: usize,
            active_rules: usize,
            active_snippets: usize,
            policy: PolicyJson<'a>,
        }

        let trace = self.trace_postprocess(raw, target_package, settings, dictionary, snippets);
        let dto = TraceJson {
            raw: &trace.raw,
            after_cleanup: &trace.after_cleanup,
            after_dictionary: &trace.after_dictionary,
            text: &trace.text,
            cleanup_applied: trace.cleanup_applied,
            cleanup_changed: trace.cleanup_changed,
            dictionary_changed: trace.dictionary_changed,
            snippets_expanded: trace.snippets_expanded,
            active_rules: trace.active_rules,
            active_snippets: trace.active_snippets,
            policy: PolicyJson {
                app_class: trace.policy.app_class.as_str(),
                normalized_app_id: trace.policy.normalized_app_id.as_deref(),
                is_builtin_ai_app: trace.policy.is_builtin_ai_app,
                matched_custom_verbatim_app: trace.policy.matched_custom_verbatim_app.as_deref(),
                verbatim_locked: trace.policy.verbatim_locked,
                cleanup_opt_in: trace.policy.cleanup_opt_in,
                effective_cleanup: trace.policy.effective_cleanup,
            },
        };
        serde_json::to_string(&dto)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    fn complete_take_with_options(
        &self,
        take_id: &str,
        raw_text: &str,
        dictionary: &AndroidDictionaryBridge,
        snippets: Option<&AndroidSnippetsBridge>,
        opts: PostprocessOptions,
    ) -> io::Result<TakeRecord> {
        let _guard = self.lock_ops();
        let rec = self.store.load_record(take_id)?;
        if rec.status != TakeStatus::PendingDecode {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "take {take_id:?} is {:?}, expected PendingDecode",
                    rec.status
                ),
            ));
        }

        let final_text = match snippets {
            Some(s) => {
                postprocess_transcript_with_snippets(
                    raw_text,
                    dictionary.live_dictionary(),
                    s.live_snippets(),
                    opts,
                )
                .text
            }
            None => postprocess_transcript(raw_text, dictionary.live_dictionary(), opts).text,
        };
        if raw_text.trim().is_empty() || final_text.trim().is_empty() {
            if has_valid_riff_wav(&rec.wav_path) {
                self.store.mark_orphaned(
                    take_id,
                    "asr returned blank transcript; audio preserved for Try again".to_string(),
                )?;
            } else {
                self.store.mark_failed(
                    take_id,
                    "asr returned blank transcript and WAV audio is missing".to_string(),
                )?;
            }
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "asr returned blank transcript",
            ));
        }
        self.store
            .mark_delivered(take_id, raw_text.to_string(), final_text)
    }

    /// Marks a non-delivered take as `Orphaned` when Android/One UI interrupts decode so
    /// its intact RIFF/WAVE audio stays surfaced for one-tap `Try again`.
    pub fn mark_orphaned(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        let _guard = self.lock_ops();
        let rec = self.store.load_record(take_id)?;
        if rec.status == TakeStatus::Delivered {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("take {take_id:?} is already delivered; cannot mark orphaned"),
            ));
        }
        if !has_valid_riff_wav(&rec.wav_path) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("take {take_id:?} has no intact WAV audio; cannot mark orphaned"),
            ));
        }
        self.store.mark_orphaned(take_id, reason)
    }

    /// Marks a non-delivered take as `Failed` with an error reason.
    pub fn mark_failed(&self, take_id: &str, reason: String) -> io::Result<TakeRecord> {
        let _guard = self.lock_ops();
        let rec = self.store.load_record(take_id)?;
        if rec.status == TakeStatus::Delivered {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("take {take_id:?} is already delivered; cannot mark failed"),
            ));
        }
        self.store.mark_failed(take_id, reason)
    }

    /// Validates an `Orphaned` or `Failed` take has intact RIFF/WAVE audio, increments its
    /// attempt counter, and transitions it to `PendingDecode` for a one-tap `Try again` decode.
    pub fn prepare_retry(&self, take_id: &str) -> io::Result<TakeRecord> {
        let _guard = self.lock_ops();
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
                    format!("take {take_id:?} is already delivered; use {ACTION_PASTE_AGAIN}"),
                ));
            }
            TakeStatus::Orphaned | TakeStatus::Failed => {}
        }
        if !has_valid_riff_wav(&rec.wav_path) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("cannot retry take {take_id:?}: WAV audio is missing or corrupt"),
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
        let _guard = self.lock_ops();
        let records = self.store.list_all()?;
        let rows = build_past_dictation_rows(records);
        serde_json::to_string(&rows)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Searches past dictations newest-first by case-insensitive substring `query`,
    /// optional [`TakeStatus`], and optional `limit`, serializing matching rows with
    /// fixed Pellin UI labels (`Try again` / `Paste again`). Must be called off the main thread.
    pub fn search_past_dictations_json(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
    ) -> io::Result<String> {
        let _guard = self.lock_ops();
        let records = self.store.search_takes(query, status_filter, limit)?;
        let rows = build_past_dictation_rows(records);
        serde_json::to_string(&rows)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Exports filtered past dictations newest-first into portable UTF-8 plain text or Markdown
    /// using Pellin's fixed neutral vocabulary. Must be called off the Android main thread.
    pub fn export_past_dictations_text(
        &self,
        query: &str,
        status_filter: Option<TakeStatus>,
        limit: Option<usize>,
        format: TakeExportFormat,
    ) -> io::Result<String> {
        let _guard = self.lock_ops();
        self.store.export_takes(query, status_filter, limit, format)
    }

    /// Safely deletes a single non-active take (`Delivered`, `Orphaned`, or `Failed`),
    /// returning total reclaimed bytes. Refuses active takes (`Recording`/`PendingDecode`).
    pub fn delete_take(&self, take_id: &str) -> io::Result<u64> {
        let _guard = self.lock_ops();
        self.store.delete_take(take_id)
    }

    /// Enforces bounded retention while unconditionally preserving active and `Orphaned` takes.
    pub fn prune_takes(&self, policy: TakeRetentionPolicy) -> io::Result<PruneReport> {
        let _guard = self.lock_ops();
        self.store.prune_takes(policy)
    }

    /// Clears past takes matching `status_filter` while unconditionally preserving active takes,
    /// and preserving `Orphaned` takes unless `include_orphaned` is `true` or
    /// `status_filter == Some(TakeStatus::Orphaned)`.
    pub fn clear_takes(
        &self,
        status_filter: Option<TakeStatus>,
        include_orphaned: bool,
    ) -> io::Result<PruneReport> {
        let _guard = self.lock_ops();
        self.store.clear_takes(status_filter, include_orphaned)
    }

    /// Parses an optional snake_case status token (`delivered`, `failed`, `orphaned`), runs
    /// [`Self::clear_takes`], and serializes the resulting [`PruneReport`] as JSON for Android
    /// Kotlin/JNI callers.
    pub fn clear_takes_json(
        &self,
        status_filter: Option<&str>,
        include_orphaned: bool,
    ) -> io::Result<String> {
        let parsed_status = match status_filter {
            Some(raw) => Some(TakeStatus::parse_str(raw).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("invalid take status filter: {raw:?}"),
                )
            })?),
            None => None,
        };
        let report = self.clear_takes(parsed_status, include_orphaned)?;
        serde_json::to_string(&report)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Runs [`Self::prune_takes`] and serializes the resulting [`PruneReport`] as JSON
    /// for Android Kotlin/JNI callers.
    pub fn prune_takes_json(&self, policy: TakeRetentionPolicy) -> io::Result<String> {
        let report = self.prune_takes(policy)?;
        serde_json::to_string(&report)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Runs [`Self::prune_takes_json`] with [`TakeRetentionPolicy::default`] for zero-arg JNI calls.
    pub fn prune_takes_default_json(&self) -> io::Result<String> {
        self.prune_takes_json(TakeRetentionPolicy::default())
    }

    /// Deserializes a full or partial JSON [`TakeRetentionPolicy`] (inheriting defaults for
    /// omitted fields via `#[serde(default)]`), runs [`Self::prune_takes`], and returns the
    /// JSON-serialized [`PruneReport`] for Android Kotlin/JNI callers.
    pub fn prune_takes_from_policy_json(&self, policy_json: &str) -> io::Result<String> {
        if policy_json.len() > pellin_common::take_lifecycle::MAX_TAKE_METADATA_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "policy_json exceeds maximum allowed size",
            ));
        }
        let policy: TakeRetentionPolicy = serde_json::from_str(policy_json)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e.to_string()))?;
        self.prune_takes_json(policy)
    }

    /// Computes a read-only storage and status summary across all valid takes on disk.
    pub fn storage_stats(&self) -> io::Result<TakeStorageStats> {
        let _guard = self.lock_ops();
        self.store.storage_stats()
    }

    /// Computes [`Self::storage_stats`] and serializes it as JSON for Android Kotlin/JNI callers.
    pub fn storage_stats_json(&self) -> io::Result<String> {
        let stats = self.storage_stats()?;
        serde_json::to_string(&stats)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Computes a read-only unified [`WorkspaceDiagnostics`] snapshot across Android
    /// engine packs, settings, dictionary, snippets, and take storage.
    pub fn workspace_diagnostics(
        &self,
        models_dir: &Path,
        settings: &AndroidSettingsBridge,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
    ) -> io::Result<WorkspaceDiagnostics> {
        let engines = list_engine_availability(models_dir);
        let verbatim_apps = settings.verbatim_apps_inventory();
        let dict_stats = dictionary.stats();
        let snip_stats = snippets.stats();
        let take_stats = self.storage_stats()?;
        let s = settings.settings();
        Ok(build_workspace_diagnostics(&WorkspaceDiagnosticsInput {
            selected_engine: s.engine.to_core_engine(),
            engines: &engines,
            cleanup_opt_in: s.cleanup_opt_in,
            verbatim_first: s.verbatim_first(),
            attached_numbers_only: s.attached_numbers_only(),
            verbatim_apps: &verbatim_apps,
            dictionary: &dict_stats,
            snippets: &snip_stats,
            takes: TakeDiagnosticsSummary {
                total_takes: take_stats.total_takes,
                orphaned_takes: take_stats.orphaned_takes,
                failed_takes: take_stats.failed_takes,
                total_take_bytes: take_stats.total_bytes(),
            },
        }))
    }

    /// Computes [`Self::workspace_diagnostics`] and serializes it as JSON matching
    /// CLI `--doctor` field order verbatim.
    pub fn workspace_diagnostics_json(
        &self,
        models_dir: &Path,
        settings: &AndroidSettingsBridge,
        dictionary: &AndroidDictionaryBridge,
        snippets: &AndroidSnippetsBridge,
    ) -> io::Result<String> {
        #[derive(Serialize)]
        struct WorkspaceDiagnosticsJson {
            ready_to_dictate: bool,
            selected_engine: &'static str,
            selected_engine_installed: bool,
            installed_engines: usize,
            total_engines: usize,
            cleanup_opt_in: bool,
            verbatim_first: bool,
            attached_numbers_only: bool,
            builtin_verbatim_rules: usize,
            custom_verbatim_apps: usize,
            total_word_entries: usize,
            active_word_rules: usize,
            staged_word_suggestions: usize,
            total_snippets: usize,
            active_snippet_patterns: usize,
            total_takes: usize,
            orphaned_takes: usize,
            failed_takes: usize,
            total_take_bytes: u64,
        }

        let WorkspaceDiagnostics {
            ready_to_dictate,
            selected_engine,
            selected_engine_installed,
            installed_engines,
            total_engines,
            cleanup_opt_in,
            verbatim_first,
            attached_numbers_only,
            builtin_verbatim_rules,
            custom_verbatim_apps,
            total_word_entries,
            active_word_rules,
            staged_word_suggestions,
            total_snippets,
            active_snippet_patterns,
            total_takes,
            orphaned_takes,
            failed_takes,
            total_take_bytes,
        } = self.workspace_diagnostics(models_dir, settings, dictionary, snippets)?;

        let dto = WorkspaceDiagnosticsJson {
            ready_to_dictate,
            selected_engine,
            selected_engine_installed,
            installed_engines,
            total_engines,
            cleanup_opt_in,
            verbatim_first,
            attached_numbers_only,
            builtin_verbatim_rules,
            custom_verbatim_apps,
            total_word_entries,
            active_word_rules,
            staged_word_suggestions,
            total_snippets,
            active_snippet_patterns,
            total_takes,
            orphaned_takes,
            failed_takes,
            total_take_bytes,
        };
        serde_json::to_string(&dto)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }
}

fn build_past_dictation_rows(records: Vec<TakeRecord>) -> Vec<AndroidPastDictationRow> {
    records
        .into_iter()
        .map(|rec| {
            let audio_available = has_valid_riff_wav(&rec.wav_path);
            let has_pasteable_text = rec
                .delivered_text
                .as_deref()
                .or(rec.raw_text.as_deref())
                .is_some_and(|s| !s.trim().is_empty());
            let action_label = match rec.status {
                TakeStatus::Delivered if has_pasteable_text => Some(ACTION_PASTE_AGAIN),
                TakeStatus::Orphaned | TakeStatus::Failed if audio_available => {
                    Some(ACTION_TRY_AGAIN)
                }
                _ => None,
            };
            let text = rec
                .delivered_text
                .or(rec.raw_text)
                .or(rec.last_error)
                .unwrap_or_else(|| match rec.status {
                    TakeStatus::Orphaned => "Audio saved — ready to try again".to_string(),
                    TakeStatus::PendingDecode => "Decoding…".to_string(),
                    TakeStatus::Recording => "Recording…".to_string(),
                    TakeStatus::Delivered => String::new(),
                    TakeStatus::Failed => "Take failed".to_string(),
                });
            AndroidPastDictationRow {
                take_id: rec.take_id,
                created_unix_ms: rec.created_unix_ms,
                status: rec.status,
                text,
                audio_available,
                action_label,
            }
        })
        .collect()
}

fn validate_take_id_fast(take_id: &str) -> io::Result<()> {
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

fn validate_wav_bytes(wav_bytes: &[u8]) -> io::Result<()> {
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
    if &wav_bytes[0..4] != b"RIFF" || &wav_bytes[8..12] != b"WAVE" {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "wav_bytes missing RIFF/WAVE magic header",
        ));
    }
    Ok(())
}

fn has_valid_riff_wav(path: &Path) -> bool {
    let Ok(mut file) = File::open(path) else {
        return false;
    };
    let Ok(meta) = file.metadata() else {
        return false;
    };
    if !meta.is_file() || meta.len() < MIN_WAV_BYTES as u64 {
        return false;
    }
    let mut header = [0u8; 12];
    if file.read_exact(&mut header).is_err() {
        return false;
    }
    &header[0..4] == b"RIFF" && &header[8..12] == b"WAVE"
}
