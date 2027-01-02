//! Shared ASR engine selection, pack availability, and ADR-004 settings persistence
//! bridge for Pellin Android (ADR-004, ADR-005).
//!
//! Keeps Android 100% in sync with desktop `SettingsModel`:
//! - Selectable offline engines (`parakeet-v2` default, `cohere-2-nano` high-accuracy).
//! - Atomic, bounded `settings.json` persistence (64 KiB cap, TOCTOU-safe reads).
//! - Non-negotiable ADR-004 invariants (`verbatim_first = true`, `attached_numbers_only = true`,
//!   zero cleanup inside AI apps even when `cleanup_opt_in = true`).

use std::io;
use std::path::{Path, PathBuf};

use pellin_common::take_lifecycle::{read_bounded_json, write_atomic_json, TakeRetentionPolicy};
use pellin_core::decode::Engine;
use pellin_core::target_app::{
    evaluate_target_app_policy, export_verbatim_apps_txt, import_verbatim_apps_txt,
    is_verbatim_locked_app, normalize_app_id_token, normalize_verbatim_apps,
    verbatim_apps_inventory, TargetAppContext, TargetAppPolicyEvaluation, VerbatimAppsImportReport,
    VerbatimAppsInventory, MAX_VERBATIM_APPS, MAX_VERBATIM_APPS_IMPORT_BYTES,
};
use serde::{Deserialize, Serialize};

/// Upper bound for persisted Android `settings.json` reads (64 KiB).
pub const MAX_ANDROID_SETTINGS_BYTES: usize = 64 * 1024;

/// Selectable offline ASR engine exposed in Pellin Android `Settings`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum AndroidEngineChoice {
    #[default]
    #[serde(rename = "parakeet-v2")]
    ParakeetV2,
    #[serde(rename = "cohere-2-nano")]
    CohereTranscribe2Nano,
}

impl AndroidEngineChoice {
    /// All selectable engines in display order.
    pub const ALL: &'static [AndroidEngineChoice] = &[
        AndroidEngineChoice::ParakeetV2,
        AndroidEngineChoice::CohereTranscribe2Nano,
    ];

    /// Canonical config identifier persisted in `settings.json`.
    #[must_use]
    pub fn config_id(self) -> &'static str {
        match self {
            AndroidEngineChoice::ParakeetV2 => "parakeet-v2",
            AndroidEngineChoice::CohereTranscribe2Nano => "cohere-2-nano",
        }
    }

    /// Human-readable engine label for the `Settings` sheet.
    #[must_use]
    pub fn display_name(self) -> &'static str {
        match self {
            AndroidEngineChoice::ParakeetV2 => "Parakeet TDT v2 (Default)",
            AndroidEngineChoice::CohereTranscribe2Nano => {
                "Cohere Transcribe 2 Nano (High Accuracy)"
            }
        }
    }

    /// Maps the Android engine choice to the canonical `pellin_core::decode::Engine`.
    #[must_use]
    pub fn to_core_engine(self) -> Engine {
        match self {
            AndroidEngineChoice::ParakeetV2 => Engine::ParakeetV2,
            AndroidEngineChoice::CohereTranscribe2Nano => Engine::CohereTranscribe2Nano,
        }
    }

    /// Maps a canonical `pellin_core::decode::Engine` back to the Android choice,
    /// returning `None` for engines not exposed in Settings (e.g. `ParakeetV3`).
    #[must_use]
    pub fn from_core_engine(engine: Engine) -> Option<Self> {
        match engine {
            Engine::ParakeetV2 => Some(AndroidEngineChoice::ParakeetV2),
            Engine::CohereTranscribe2Nano => Some(AndroidEngineChoice::CohereTranscribe2Nano),
            Engine::ParakeetV3 => None,
        }
    }

    /// Strictly parses an engine identifier from JNI/Kotlin callers.
    /// Rejects unknown IDs with `InvalidInput` instead of silently falling back.
    pub fn parse_config_id(raw: &str) -> io::Result<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "parakeet-v2" | "parakeet_v2" => Ok(AndroidEngineChoice::ParakeetV2),
            "cohere-2-nano"
            | "cohere-transcribe-2.0-nano"
            | "cohere-transcribe-2.0-nano-int8"
            | "cohere_transcribe_2_nano" => Ok(AndroidEngineChoice::CohereTranscribe2Nano),
            _ => Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown android engine id: {raw:?}"),
            )),
        }
    }
}

/// Persisted Android settings with non-negotiable ADR-004 invariants.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AndroidSettings {
    /// Selectable offline ASR engine; defaults to Parakeet TDT v2.
    #[serde(default)]
    pub engine: AndroidEngineChoice,
    /// Optional cleanup toggle; defaults to `false` and is always ignored in AI apps.
    #[serde(default)]
    pub cleanup_opt_in: bool,
    /// Bounded take retention policy (`Delivered`/`Failed` caps); defaults to `TakeRetentionPolicy::default()`.
    #[serde(default)]
    pub retention: TakeRetentionPolicy,
    /// User-configured app package names / IDs that always stay verbatim-locked (zero cleanup).
    #[serde(default)]
    pub verbatim_apps: Vec<String>,
    /// Verbatim first, always (non-negotiable ADR-004 invariant).
    #[serde(skip, default = "default_true")]
    verbatim_first: bool,
    /// Attached numbers only (`"five dollars"` -> `"$5"`); prose numbers stay words.
    #[serde(skip, default = "default_true")]
    attached_numbers_only: bool,
}

fn default_true() -> bool {
    true
}

impl Default for AndroidSettings {
    fn default() -> Self {
        Self {
            engine: AndroidEngineChoice::ParakeetV2,
            cleanup_opt_in: false,
            retention: TakeRetentionPolicy::default(),
            verbatim_apps: Vec::new(),
            verbatim_first: true,
            attached_numbers_only: true,
        }
    }
}

impl AndroidSettings {
    /// Standing invariant (ADR-004): dictation is always verbatim first.
    #[must_use]
    pub fn verbatim_first(&self) -> bool {
        self.verbatim_first
    }

    /// Standing invariant (ADR-004): attached numbers only; plain prose numbers stay words.
    #[must_use]
    pub fn attached_numbers_only(&self) -> bool {
        self.attached_numbers_only
    }

    /// Returns whether optional cleanup should run for the active target app.
    ///
    /// Standing invariant (ADR-004): dictation into AI apps ALWAYS receives zero cleanup.
    #[must_use]
    pub fn effective_cleanup(&self, target_is_ai_app: bool) -> bool {
        if target_is_ai_app {
            return false;
        }
        self.cleanup_opt_in
    }

    fn normalize_invariants(&mut self) {
        self.verbatim_apps = normalize_verbatim_apps(&self.verbatim_apps);
        self.verbatim_first = true;
        self.attached_numbers_only = true;
    }
}

#[derive(Debug, Serialize)]
struct AndroidSettingsExport {
    engine: AndroidEngineChoice,
    cleanup_opt_in: bool,
    retention: TakeRetentionPolicy,
    verbatim_first: bool,
    attached_numbers_only: bool,
    verbatim_apps: Vec<String>,
}

/// Transactional Android settings bridge backed by an atomic JSON file.
pub struct AndroidSettingsBridge {
    path: PathBuf,
    settings: AndroidSettings,
}

impl AndroidSettingsBridge {
    /// Opens an existing `settings.json` or initializes defaults when `path` does not exist.
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = path.as_ref().to_path_buf();
        let mut settings =
            match read_bounded_json::<AndroidSettings>(&path, MAX_ANDROID_SETTINGS_BYTES) {
                Ok(loaded) => loaded,
                Err(err) if err.kind() == io::ErrorKind::NotFound => AndroidSettings::default(),
                Err(err) => return Err(err),
            };
        settings.normalize_invariants();
        Ok(Self { path, settings })
    }

    /// Returns the active settings snapshot.
    #[must_use]
    pub fn settings(&self) -> &AndroidSettings {
        &self.settings
    }

    /// Persists a new ASR engine choice atomically before updating in-memory state.
    pub fn set_engine(&mut self, engine: AndroidEngineChoice) -> io::Result<()> {
        let mut next = self.settings.clone();
        next.engine = engine;
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(())
    }

    /// Strictly parses `engine_id` and persists it atomically.
    pub fn set_engine_by_id(&mut self, engine_id: &str) -> io::Result<AndroidEngineChoice> {
        let choice = AndroidEngineChoice::parse_config_id(engine_id)?;
        self.set_engine(choice)?;
        Ok(choice)
    }

    /// Persists the optional cleanup toggle atomically before updating in-memory state.
    pub fn set_cleanup_opt_in(&mut self, enabled: bool) -> io::Result<()> {
        let mut next = self.settings.clone();
        next.cleanup_opt_in = enabled;
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(())
    }

    /// Persists a new [`TakeRetentionPolicy`] atomically before updating in-memory state.
    pub fn set_retention(&mut self, retention: TakeRetentionPolicy) -> io::Result<()> {
        let mut next = self.settings.clone();
        next.retention = retention;
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(())
    }

    /// Deserializes a full or partial JSON [`TakeRetentionPolicy`] (inheriting defaults for
    /// omitted fields via `#[serde(default)]`) and persists it atomically for Kotlin/JNI callers.
    pub fn set_retention_from_json(
        &mut self,
        policy_json: &str,
    ) -> io::Result<TakeRetentionPolicy> {
        if policy_json.len() > MAX_ANDROID_SETTINGS_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "policy_json exceeds maximum allowed size",
            ));
        }
        let policy: TakeRetentionPolicy = serde_json::from_str(policy_json)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e.to_string()))?;
        self.set_retention(policy)?;
        Ok(policy)
    }

    /// Returns whether optional cleanup should run for the active target app (ADR-004).
    #[must_use]
    pub fn effective_cleanup(&self, target_is_ai_app: bool) -> bool {
        self.settings.effective_cleanup(target_is_ai_app)
    }

    /// Adds a custom verbatim-locked Android package/app ID atomically if valid and not already present.
    pub fn add_verbatim_app(&mut self, app_id: &str) -> io::Result<bool> {
        let Some(token) = normalize_app_id_token(app_id) else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid verbatim app id: {app_id:?}"),
            ));
        };
        if self.settings.verbatim_apps.contains(&token) {
            return Ok(false);
        }
        if self.settings.verbatim_apps.len() >= MAX_VERBATIM_APPS {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("verbatim_apps limit reached (max {MAX_VERBATIM_APPS})"),
            ));
        }
        let mut next = self.settings.clone();
        next.verbatim_apps.push(token);
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(true)
    }

    /// Removes a custom verbatim-locked Android package/app ID atomically if present.
    pub fn remove_verbatim_app(&mut self, app_id: &str) -> io::Result<bool> {
        let Some(token) = normalize_app_id_token(app_id) else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid verbatim app id: {app_id:?}"),
            ));
        };
        if !self.settings.verbatim_apps.contains(&token) {
            return Ok(false);
        }
        let mut next = self.settings.clone();
        next.verbatim_apps.retain(|entry| entry != &token);
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(true)
    }

    /// Removes all custom verbatim-locked Android package/app IDs atomically while
    /// preserving all other settings and built-in ADR-004 AI app locks. Skips disk
    /// writes when already empty and returns the removed IDs in original order.
    pub fn clear_verbatim_apps(&mut self) -> io::Result<Vec<String>> {
        if self.settings.verbatim_apps.is_empty() {
            return Ok(Vec::new());
        }
        let mut next = self.settings.clone();
        let removed = std::mem::take(&mut next.verbatim_apps);
        next.normalize_invariants();
        write_atomic_json(&self.path, &next)?;
        self.settings = next;
        Ok(removed)
    }

    /// Removes all custom verbatim-locked Android package/app IDs (skipping disk writes
    /// on no-op) and returns a JSON payload containing `removed_apps`, `removed_count`,
    /// `remaining_count`, and the resulting `settings` snapshot.
    pub fn clear_verbatim_apps_json(&mut self) -> io::Result<String> {
        let removed = self.clear_verbatim_apps()?;
        let payload = serde_json::json!({
            "removed_apps": removed,
            "removed_count": removed.len(),
            "remaining_count": self.settings.verbatim_apps.len(),
            "settings": AndroidSettingsExport {
                engine: self.settings.engine,
                cleanup_opt_in: self.settings.cleanup_opt_in,
                retention: self.settings.retention,
                verbatim_first: self.settings.verbatim_first(),
                attached_numbers_only: self.settings.attached_numbers_only(),
                verbatim_apps: self.settings.verbatim_apps.clone(),
            },
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Returns `true` when `package_name` is verbatim-locked (built-in AI app or user-configured).
    #[must_use]
    pub fn is_verbatim_locked_package(&self, package_name: &str) -> bool {
        let target = TargetAppContext::android_package(package_name);
        is_verbatim_locked_app(&target, &self.settings.verbatim_apps)
    }

    /// Evaluates ADR-004 + custom verbatim-app cleanup policy for an Android `package_name`.
    #[must_use]
    pub fn evaluate_target_package(&self, package_name: &str) -> TargetAppPolicyEvaluation {
        let target = TargetAppContext::android_package(package_name);
        evaluate_target_app_policy(
            &target,
            &self.settings.verbatim_apps,
            self.settings.cleanup_opt_in,
        )
    }

    /// Evaluates ADR-004 + custom verbatim-app cleanup policy for an Android `package_name`
    /// and returns a JSON diagnostic payload matching CLI `--check-target-app`.
    pub fn evaluate_target_package_json(&self, package_name: &str) -> io::Result<String> {
        if normalize_app_id_token(package_name).is_none() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid target package name: {package_name:?}"),
            ));
        }
        let eval = self.evaluate_target_package(package_name);
        let payload = serde_json::json!({
            "app_class": eval.app_class.as_str(),
            "normalized_app_id": eval.normalized_app_id,
            "is_builtin_ai_app": eval.is_builtin_ai_app,
            "matched_custom_verbatim_app": eval.matched_custom_verbatim_app,
            "verbatim_locked": eval.verbatim_locked,
            "cleanup_opt_in": eval.cleanup_opt_in,
            "effective_cleanup": eval.effective_cleanup,
            "verbatim_first": self.settings.verbatim_first(),
            "attached_numbers_only": self.settings.attached_numbers_only(),
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Returns the complete read-only inventory of built-in ADR-004 verbatim rules
    /// and user-configured custom verbatim-locked apps for Android UI display.
    #[must_use]
    pub fn verbatim_apps_inventory(&self) -> VerbatimAppsInventory {
        verbatim_apps_inventory(&self.settings.verbatim_apps)
    }

    /// Exports the complete read-only inventory of built-in ADR-004 verbatim rules
    /// and user-configured custom verbatim-locked apps as JSON matching CLI `--list-verbatim-apps`.
    pub fn verbatim_apps_inventory_json(&self) -> io::Result<String> {
        #[derive(Serialize)]
        struct VerbatimAppsInventoryJson {
            builtin_desktop_app_ids: Vec<&'static str>,
            builtin_android_packages: Vec<&'static str>,
            builtin_title_phrases: Vec<&'static str>,
            builtin_title_exact_segments: Vec<&'static str>,
            custom_verbatim_apps: Vec<String>,
            total_builtin_rules: usize,
            total_custom_apps: usize,
            max_custom_apps: usize,
        }

        let VerbatimAppsInventory {
            builtin_desktop_app_ids,
            builtin_android_packages,
            builtin_title_phrases,
            builtin_title_exact_segments,
            custom_verbatim_apps,
            total_builtin_rules,
            total_custom_apps,
            max_custom_apps,
        } = self.verbatim_apps_inventory();

        let dto = VerbatimAppsInventoryJson {
            builtin_desktop_app_ids,
            builtin_android_packages,
            builtin_title_phrases,
            builtin_title_exact_segments,
            custom_verbatim_apps,
            total_builtin_rules,
            total_custom_apps,
            max_custom_apps,
        };
        serde_json::to_string(&dto)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Exports user-configured custom verbatim-locked apps as plain text (one per line).
    #[must_use]
    pub fn export_verbatim_apps_txt(&self) -> String {
        export_verbatim_apps_txt(&self.settings.verbatim_apps)
    }

    /// Imports user-configured custom verbatim-locked apps from plain text, persisting
    /// atomically only when at least one new token is added.
    pub fn import_verbatim_apps_txt(
        &mut self,
        raw_txt: &str,
    ) -> io::Result<VerbatimAppsImportReport> {
        if raw_txt.len() as u64 > MAX_VERBATIM_APPS_IMPORT_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("verbatim apps import exceeds {MAX_VERBATIM_APPS_IMPORT_BYTES} bytes"),
            ));
        }
        let (merged, report) = import_verbatim_apps_txt(&self.settings.verbatim_apps, raw_txt);
        if report.added > 0 {
            let mut next = self.settings.clone();
            next.verbatim_apps = merged;
            write_atomic_json(&self.path, &next)?;
            self.settings = next;
        }
        Ok(report)
    }

    /// Imports user-configured custom verbatim-locked apps from plain text and returns
    /// a JSON report matching CLI `--import-verbatim-apps`.
    pub fn import_verbatim_apps_txt_json(&mut self, raw_txt: &str) -> io::Result<String> {
        #[derive(Serialize)]
        struct VerbatimAppsImportReportJson {
            added: usize,
            skipped_duplicates: usize,
            skipped_invalid: usize,
            skipped_over_cap: usize,
            total_custom_apps: usize,
            max_custom_apps: usize,
        }

        let VerbatimAppsImportReport {
            added,
            skipped_duplicates,
            skipped_invalid,
            skipped_over_cap,
            total_custom_apps,
            max_custom_apps,
        } = self.import_verbatim_apps_txt(raw_txt)?;

        let dto = VerbatimAppsImportReportJson {
            added,
            skipped_duplicates,
            skipped_invalid,
            skipped_over_cap,
            total_custom_apps,
            max_custom_apps,
        };
        serde_json::to_string(&dto)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Exports the current settings (including enforced ADR-004 flags) as JSON for Android UI.
    pub fn export_settings_json(&self) -> io::Result<String> {
        let dto = AndroidSettingsExport {
            engine: self.settings.engine,
            cleanup_opt_in: self.settings.cleanup_opt_in,
            retention: self.settings.retention,
            verbatim_first: self.settings.verbatim_first(),
            attached_numbers_only: self.settings.attached_numbers_only(),
            verbatim_apps: self.settings.verbatim_apps.clone(),
        };
        serde_json::to_string(&dto)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }

    /// Resets all Android settings to factory defaults atomically, skipping disk writes
    /// when already at defaults. Returns `Ok(true)` if any setting changed, or `Ok(false)`
    /// on an idempotent no-op.
    pub fn reset_to_defaults(&mut self) -> io::Result<bool> {
        let defaults = AndroidSettings::default();
        if self.settings == defaults {
            return Ok(false);
        }
        write_atomic_json(&self.path, &defaults)?;
        self.settings = defaults;
        Ok(true)
    }

    /// Resets all Android settings to factory defaults (skipping disk writes on no-op)
    /// and returns a JSON payload containing `reset` and the resulting `settings` snapshot.
    pub fn reset_to_defaults_json(&mut self) -> io::Result<String> {
        let reset = self.reset_to_defaults()?;
        let payload = serde_json::json!({
            "reset": reset,
            "settings": AndroidSettingsExport {
                engine: self.settings.engine,
                cleanup_opt_in: self.settings.cleanup_opt_in,
                retention: self.settings.retention,
                verbatim_first: self.settings.verbatim_first(),
                attached_numbers_only: self.settings.attached_numbers_only(),
                verbatim_apps: self.settings.verbatim_apps.clone(),
            },
        });
        serde_json::to_string(&payload)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
    }
}

/// On-disk model pack status row exported to Pellin Android's `Settings` screen.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct AndroidEngineStatus {
    pub config_id: &'static str,
    pub display_name: &'static str,
    pub model_dir_name: &'static str,
    pub installed: bool,
    pub missing_files: Vec<&'static str>,
    pub supports_hotwords: bool,
    pub max_chunk_seconds: Option<u32>,
}

/// Inspects `models_dir` and returns live pack availability for all selectable Android engines.
#[must_use]
pub fn list_engine_availability(models_dir: &Path) -> Vec<AndroidEngineStatus> {
    AndroidEngineChoice::ALL
        .iter()
        .map(|&choice| {
            let core_engine = choice.to_core_engine();
            let avail = core_engine.check_availability(models_dir);
            AndroidEngineStatus {
                config_id: choice.config_id(),
                display_name: choice.display_name(),
                model_dir_name: core_engine.model_dir_name(),
                installed: avail.installed,
                missing_files: avail.missing_files,
                supports_hotwords: core_engine.supports_hotwords(),
                max_chunk_seconds: core_engine.max_chunk_seconds(),
            }
        })
        .collect()
}

/// Serializes live engine pack availability as JSON for Android's `Settings` sheet.
pub fn list_engine_availability_json(models_dir: &Path) -> io::Result<String> {
    let statuses = list_engine_availability(models_dir);
    serde_json::to_string(&statuses)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))
}
