//! Top-level pure-Rust `AppViewModel` coordinating the capsule and three native sheets.

use std::io;
use std::path::Path;
use std::sync::Arc;

use pellin_common::take_lifecycle::{PruneReport, TakeStore};
use pellin_core::dictionary::LiveDictionary;
use serde::{Deserialize, Serialize};

use crate::capsule::{CapsuleModel, CapsulePhase};
use crate::platform::NativeSurfaceAdapter;
use crate::sheets::{MyWordsModel, PastDictationsModel, SettingsModel};

/// Currently open native sheet (if any).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ActiveSheet {
    None,
    PastDictations,
    MyWords,
    Settings,
}

/// Unified pure-Rust UI view-model behind the thin OS adapter seam (ADR-002).
pub struct AppViewModel {
    capsule: CapsuleModel,
    past_dictations: PastDictationsModel,
    my_words: MyWordsModel,
    settings: SettingsModel,
    active_sheet: ActiveSheet,
}

impl AppViewModel {
    /// Creates a new `AppViewModel` bound to `dictionary_path` and `live_dictionary`,
    /// initializing `SettingsModel` with defaults.
    pub fn new(
        dictionary_path: impl AsRef<Path>,
        live_dictionary: Arc<LiveDictionary>,
    ) -> io::Result<Self> {
        let my_words = MyWordsModel::load_or_new(dictionary_path, live_dictionary)?;
        Ok(Self {
            capsule: CapsuleModel::new(),
            past_dictations: PastDictationsModel::new(),
            my_words,
            settings: SettingsModel::default(),
            active_sheet: ActiveSheet::None,
        })
    }

    /// Creates a new `AppViewModel` loading persistent settings from `settings_path`
    /// (or defaults if absent, enforcing ADR-004 tamper resistance).
    pub fn load_with_settings(
        dictionary_path: impl AsRef<Path>,
        settings_path: impl AsRef<Path>,
        live_dictionary: Arc<LiveDictionary>,
    ) -> io::Result<Self> {
        let my_words = MyWordsModel::load_or_new(dictionary_path, live_dictionary)?;
        let settings = SettingsModel::load_or_default(settings_path)?;
        Ok(Self {
            capsule: CapsuleModel::new(),
            past_dictations: PastDictationsModel::new(),
            my_words,
            settings,
            active_sheet: ActiveSheet::None,
        })
    }

    /// Atomically persists the current `SettingsModel` to `settings_path`.
    pub fn save_settings(&self, settings_path: impl AsRef<Path>) -> io::Result<()> {
        self.settings.save_atomic(settings_path)
    }

    pub fn capsule(&self) -> &CapsuleModel {
        &self.capsule
    }

    pub fn capsule_mut(&mut self) -> &mut CapsuleModel {
        &mut self.capsule
    }

    pub fn past_dictations(&self) -> &PastDictationsModel {
        &self.past_dictations
    }

    pub fn my_words(&self) -> &MyWordsModel {
        &self.my_words
    }

    pub fn my_words_mut(&mut self) -> &mut MyWordsModel {
        &mut self.my_words
    }

    pub fn settings(&self) -> &SettingsModel {
        &self.settings
    }

    pub fn settings_mut(&mut self) -> &mut SettingsModel {
        &mut self.settings
    }

    pub fn active_sheet(&self) -> ActiveSheet {
        self.active_sheet
    }

    /// Refreshes `Past dictations` from `take_store` without changing `active_sheet`.
    pub fn refresh_past_dictations(&mut self, take_store: &TakeStore) -> io::Result<()> {
        self.past_dictations.refresh(take_store)
    }

    /// Deletes a single terminal take (`Delivered`, `Failed`, or `Orphaned`) from `take_store`,
    /// dismisses any stale `RecoverableFailure` capsule referencing that take, and
    /// refreshes `Past dictations` (rows and cached storage stats) in lockstep.
    pub fn delete_take(&mut self, take_store: &TakeStore, take_id: &str) -> io::Result<u64> {
        let reclaimed = take_store.delete_take(take_id)?;
        if matches!(
            self.capsule.phase(),
            CapsulePhase::RecoverableFailure { take_id: active_id, .. } if active_id == take_id
        ) {
            self.capsule.dismiss();
        }
        self.past_dictations.refresh(take_store)?;
        Ok(reclaimed)
    }

    /// Enforces `self.settings.retention` against `take_store` (always preserving
    /// active and `Orphaned` takes), dismisses any stale `RecoverableFailure` capsule
    /// referencing a deleted take, and refreshes `Past dictations` in lockstep.
    pub fn prune_past_dictations(&mut self, take_store: &TakeStore) -> io::Result<PruneReport> {
        let report = take_store.prune_takes(self.settings.retention)?;
        if let CapsulePhase::RecoverableFailure { take_id, .. } = self.capsule.phase() {
            if report.deleted_take_ids.iter().any(|id| id == take_id) {
                self.capsule.dismiss();
            }
        }
        self.past_dictations.refresh(take_store)?;
        Ok(report)
    }

    /// Opens a native sheet, refreshing `Past dictations` from `take_store` when selected.
    pub fn open_sheet(&mut self, sheet: ActiveSheet, take_store: &TakeStore) -> io::Result<()> {
        if sheet == ActiveSheet::PastDictations {
            self.past_dictations.refresh(take_store)?;
        }
        self.active_sheet = sheet;
        Ok(())
    }

    /// Pushes the current capsule spec and active sheet (including `ActiveSheet::None`
    /// to close any open sheet) to the thin OS surface adapter.
    pub fn sync_surface(&self, adapter: &mut dyn NativeSurfaceAdapter) -> io::Result<()> {
        let spec = self.capsule.render_spec();
        adapter.render_capsule(&spec)?;
        adapter.open_sheet(self.active_sheet)?;
        Ok(())
    }
}
