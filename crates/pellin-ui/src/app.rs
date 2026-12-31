//! Top-level pure-Rust `AppViewModel` coordinating the capsule and three native sheets.

use std::io;
use std::path::Path;
use std::sync::Arc;

use pellin_common::take_lifecycle::TakeStore;
use pellin_core::dictionary::LiveDictionary;
use serde::{Deserialize, Serialize};

use crate::capsule::CapsuleModel;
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
    /// Creates a new `AppViewModel` bound to `dictionary_path` and `live_dictionary`.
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
