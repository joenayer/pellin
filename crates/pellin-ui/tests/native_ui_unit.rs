use std::path::PathBuf;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use pellin_common::take_lifecycle::{TakeStatus, TakeStore};
use pellin_core::dictionary::{DictionaryStore, EntryStatus, LiveDictionary};
use pellin_ui::app::{ActiveSheet, AppViewModel};
use pellin_ui::capsule::{CapsuleAction, CapsuleModel};
use pellin_ui::platform::{
    detect_linux_compositor, scale_dp_to_px, HeadlessSurfaceAdapter, LinuxCompositor,
    NativeSurfaceAdapter,
};
use pellin_ui::sheets::{DictationAction, MyWordsModel, PastDictationsModel, SettingsModel};
use pellin_ui::vocab::{
    contains_forbidden_vocabulary, ACTION_PASTE, ACTION_PASTE_AGAIN, ACTION_TRY_AGAIN,
    CAPSULE_HAS_LOGO, LABEL_SHORTCUT_KEY, SHEET_MY_WORDS, SHEET_PAST_DICTATIONS, SHEET_SETTINGS,
};

fn unique_temp_dir(tag: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock after epoch")
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("pellin-ui-{tag}-{}-{nanos}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn fixed_ui_vocabulary_and_logo_free_capsule_invariants_hold() {
    assert_eq!(ACTION_PASTE, "Paste");
    assert_eq!(ACTION_TRY_AGAIN, "Try again");
    assert_eq!(ACTION_PASTE_AGAIN, "Paste again");
    assert_eq!(SHEET_PAST_DICTATIONS, "Past dictations");
    assert_eq!(SHEET_MY_WORDS, "My words");
    assert_eq!(SHEET_SETTINGS, "Settings");
    assert_eq!(LABEL_SHORTCUT_KEY, "Shortcut key");
    const { assert!(!CAPSULE_HAS_LOGO, "capsule must never render a logo") };

    assert!(contains_forbidden_vocabulary("Deliver"));
    assert!(contains_forbidden_vocabulary("Deliver again"));
    assert!(contains_forbidden_vocabulary("Delivering now"));
    assert!(contains_forbidden_vocabulary("Delivery failed"));
    assert!(!contains_forbidden_vocabulary(ACTION_PASTE));
    assert!(!contains_forbidden_vocabulary(ACTION_PASTE_AGAIN));
}

#[test]
fn capsule_state_machine_never_steals_focus_and_never_shows_logo() {
    let mut capsule = CapsuleModel::new();
    let hidden = capsule.render_spec();
    assert!(!hidden.visible);
    assert!(!hidden.has_logo);
    assert!(hidden.no_activate);
    assert!(hidden.topmost);

    // Non-finite audio level is clamped safely to 0.0
    capsule.start_listening(f32::NAN, false);
    let nan_spec = capsule.render_spec();
    assert!(nan_spec.meter_bars.iter().all(|&b| b == 0.0));

    capsule.start_listening(1.5, true);
    let listening = capsule.render_spec();
    assert!(listening.visible);
    assert!(!listening.has_logo);
    assert!(listening
        .meter_bars
        .iter()
        .all(|&b| (0.0..=1.0).contains(&b)));
    assert!(!contains_forbidden_vocabulary(&listening.primary_label));

    capsule.mark_pasted("Hello Pellin");
    let pasted = capsule.render_spec();
    assert!(pasted.visible);
    assert!(!pasted.has_logo);
    assert!(!contains_forbidden_vocabulary(&pasted.primary_label));

    capsule.mark_recoverable_failure("take-001", "worker crashed mid-decode");
    let failed = capsule.render_spec();
    assert!(failed.visible);
    assert!(!failed.has_logo);
    assert_eq!(failed.primary_label, ACTION_TRY_AGAIN);
    assert_eq!(
        failed.secondary_action,
        Some(CapsuleAction::TryAgain {
            take_id: "take-001".to_string()
        })
    );

    capsule.dismiss();
    assert!(!capsule.render_spec().visible);
}

#[test]
fn past_dictations_surfaces_try_again_for_orphaned_and_paste_again_for_delivered() {
    let dir = unique_temp_dir("past-dictations");
    let store = TakeStore::new(&dir).expect("open take store");

    let t1 = store.begin_recording("take-100").expect("begin t1");
    store
        .commit_audio(&t1.take_id, &[b'R'; 64])
        .expect("commit t1");
    store
        .mark_delivered(
            &t1.take_id,
            "shipped text".to_string(),
            "shipped text".to_string(),
        )
        .expect("delivered");

    // Delivered take with empty text must NOT offer Paste again
    let t_empty = store.begin_recording("take-150").expect("begin t_empty");
    store
        .commit_audio(&t_empty.take_id, &[b'E'; 64])
        .expect("commit t_empty");
    store
        .mark_delivered(&t_empty.take_id, String::new(), String::new())
        .expect("delivered empty");

    let t2 = store.begin_recording("take-200").expect("begin t2");
    store
        .commit_audio(&t2.take_id, &[b'A'; 64])
        .expect("commit t2");
    // Simulate startup crash recovery marking t2 orphaned with intact audio
    let orphaned = store.recover_orphans_on_startup().expect("recover");
    assert_eq!(orphaned.len(), 1);

    let mut sheet = PastDictationsModel::new();
    sheet.refresh(&store).expect("refresh sheet");
    assert_eq!(sheet.title(), SHEET_PAST_DICTATIONS);
    assert_eq!(sheet.orphaned_count(), 1);
    assert_eq!(sheet.rows().len(), 3);

    let row_200 = sheet
        .rows()
        .iter()
        .find(|r| r.take_id == "take-200")
        .expect("take-200");
    assert_eq!(row_200.status, TakeStatus::Orphaned);
    assert!(row_200.audio_available);
    assert_eq!(row_200.primary_action, Some(DictationAction::TryAgain));
    assert_eq!(row_200.action_label(), Some(ACTION_TRY_AGAIN));

    let row_150 = sheet
        .rows()
        .iter()
        .find(|r| r.take_id == "take-150")
        .expect("take-150");
    assert_eq!(row_150.status, TakeStatus::Delivered);
    assert_eq!(row_150.primary_action, None);

    let row_100 = sheet
        .rows()
        .iter()
        .find(|r| r.take_id == "take-100")
        .expect("take-100");
    assert_eq!(row_100.status, TakeStatus::Delivered);
    assert_eq!(row_100.primary_action, Some(DictationAction::PasteAgain));
    assert_eq!(row_100.action_label(), Some(ACTION_PASTE_AGAIN));
    assert!(!contains_forbidden_vocabulary(
        row_100.action_label().expect("label")
    ));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_enforces_staged_to_active_sovereignty_trimming_and_transactional_rollback() {
    let dir = unique_temp_dir("my-words");
    let dict_path = dir.join("dictionary.json");
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));

    let mut my_words = MyWordsModel::load_or_new(&dict_path, Arc::clone(&live)).expect("load");
    assert_eq!(my_words.title(), SHEET_MY_WORDS);

    // Reject empty/whitespace-only spoken or written inputs
    assert!(my_words
        .stage_candidate("   ", "Pellin", false, true)
        .is_err());
    assert!(my_words
        .stage_candidate("pelen", "   ", false, true)
        .is_err());

    // Staging trims whitespace and must NOT activate in LiveDictionary
    let staged_id = my_words
        .stage_candidate("  pelen  ", "  Pellin  ", false, true)
        .expect("stage");
    assert_eq!(my_words.staged_entries().len(), 1);
    assert_eq!(my_words.staged_entries()[0].spoken, vec!["pelen"]);
    assert_eq!(my_words.staged_entries()[0].written, "Pellin");
    assert_eq!(my_words.active_entries().len(), 0);
    assert_eq!(live.apply("open pelen now"), "open pelen now");

    // Explicit approval promotes Staged -> Active, persists atomically, and hot-reloads LiveDictionary
    my_words.approve_staged(&staged_id).expect("approve");
    assert_eq!(my_words.staged_entries().len(), 0);
    assert_eq!(my_words.active_entries().len(), 1);
    assert_eq!(live.apply("open pelen now"), "open Pellin now");

    // Reload from disk in a fresh model to confirm atomic persistence
    let reloaded_live =
        Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let reloaded =
        MyWordsModel::load_or_new(&dict_path, Arc::clone(&reloaded_live)).expect("reload");
    assert_eq!(reloaded.active_entries().len(), 1);
    assert_eq!(reloaded_live.apply("open pelen now"), "open Pellin now");

    // Rejecting a second staged entry leaves active rules untouched
    let rejected_id = my_words
        .stage_candidate("rustlang", "RustLang", false, true)
        .expect("stage 2");
    my_words.reject_staged(&rejected_id).expect("reject");
    assert_eq!(my_words.staged_entries().len(), 0);
    assert_eq!(live.apply("rustlang"), "rustlang");

    // Import / export corrections.txt works seamlessly
    let imported = my_words
        .import_corrections_txt("claude code -> Claude Code\n# comment\nC#")
        .expect("import");
    assert_eq!(imported, 2);
    assert_eq!(
        live.apply("using claude code with c#"),
        "using Claude Code with C#"
    );
    let exported = my_words.export_corrections_txt();
    assert!(exported.contains("pelen -> Pellin"));
    assert!(exported.contains("claude code -> Claude Code"));

    // Verify JSON store file parses cleanly via DictionaryStore::load_json
    let disk_store = DictionaryStore::load_json(&dict_path).expect("load_json");
    let active_count = disk_store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .count();
    assert_eq!(active_count, 3);

    // Transactional rollback: if target path is an existing directory, save fails and
    // in-memory state must remain unchanged (zero drift).
    let unwritable_path = dir.join("blocked-dir");
    std::fs::create_dir_all(&unwritable_path).expect("create blocking dir");
    let bad_live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty"));
    // Point directly to a path inside a non-existent parent or directory-as-file
    let mut bad_model =
        MyWordsModel::load_or_new(dir.join("rollback.json"), Arc::clone(&bad_live)).expect("init");
    let ok_id = bad_model
        .stage_candidate("alpha", "Alpha", false, true)
        .expect("stage ok");
    bad_model.approve_staged(&ok_id).expect("approve ok");
    assert_eq!(bad_model.active_entries().len(), 1);

    // Replace rollback.json with a directory so subsequent save_atomic_json fails
    std::fs::remove_file(dir.join("rollback.json")).expect("rm file");
    std::fs::create_dir(dir.join("rollback.json")).expect("mkdir at file path");
    assert!(bad_model
        .stage_candidate("beta", "Beta", false, true)
        .is_err());
    assert_eq!(
        bad_model.staged_entries().len(),
        0,
        "failed save must not leave staged entry in memory"
    );
    assert_eq!(bad_model.active_entries().len(), 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_enforces_verbatim_first_and_ai_app_cleanup_block() {
    let mut settings = SettingsModel::default();
    assert_eq!(settings.title(), SHEET_SETTINGS);
    assert_eq!(settings.shortcut_label(), LABEL_SHORTCUT_KEY);
    assert!(settings.verbatim_first());
    assert!(!settings.cleanup_opt_in);
    assert!(settings.attached_numbers_only());
    assert!(!settings.effective_cleanup(false));
    assert!(!settings.effective_cleanup(true));

    // Even when user explicitly opts in to cleanup, AI apps ALWAYS receive zero cleanup (ADR-004)
    settings.set_cleanup_opt_in(true);
    assert!(settings.effective_cleanup(false));
    assert!(!settings.effective_cleanup(true));
}

#[test]
fn linux_compositor_detection_and_dpi_scaling_match_adr_002() {
    // GNOME/Mutter on Wayland does not support wlr-layer-shell -> must use fallback
    assert_eq!(
        detect_linux_compositor(Some("ubuntu:GNOME"), Some("wayland-0")),
        LinuxCompositor::GnomeMutter
    );
    assert!(!LinuxCompositor::GnomeMutter.supports_layer_shell());

    // Wayland with missing/empty XDG_CURRENT_DESKTOP falls back conservatively to Unknown
    assert_eq!(
        detect_linux_compositor(None, Some("wayland-0")),
        LinuxCompositor::Unknown
    );
    assert_eq!(
        detect_linux_compositor(Some(""), Some("wayland-0")),
        LinuxCompositor::Unknown
    );
    assert!(!LinuxCompositor::Unknown.supports_layer_shell());

    // Whitespace-only WAYLAND_DISPLAY is treated as X11
    assert_eq!(
        detect_linux_compositor(Some("GNOME"), Some("   ")),
        LinuxCompositor::X11
    );

    // wlroots compositors (Hyprland, Sway) & KDE Plasma support layer-shell
    assert_eq!(
        detect_linux_compositor(Some("Hyprland"), Some("wayland-1")),
        LinuxCompositor::Wlroots
    );
    assert!(LinuxCompositor::Wlroots.supports_layer_shell());

    assert_eq!(
        detect_linux_compositor(Some("KDE"), Some("wayland-0")),
        LinuxCompositor::KdePlasma
    );
    assert!(LinuxCompositor::KdePlasma.supports_layer_shell());

    assert_eq!(
        detect_linux_compositor(Some("XFCE"), None),
        LinuxCompositor::X11
    );

    // DPI scaling (96 DPI = 100%, 144 DPI = 150%, 192 DPI = 200%, 0 DPI falls back to 96)
    assert_eq!(scale_dp_to_px(120, 96), 120);
    assert_eq!(scale_dp_to_px(120, 144), 180);
    assert_eq!(scale_dp_to_px(120, 192), 240);
    assert_eq!(scale_dp_to_px(120, 0), 120);
}

#[test]
fn app_view_model_syncs_capsule_sheet_switches_and_sheet_close() {
    let dir = unique_temp_dir("app-vm");
    let store = TakeStore::new(&dir).expect("open store");
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let dict_path = dir.join("dictionary.json");

    let mut vm = AppViewModel::new(dict_path, live).expect("create vm");
    let mut adapter = HeadlessSurfaceAdapter::default();

    vm.capsule_mut().start_listening(0.6, false);
    vm.open_sheet(ActiveSheet::PastDictations, &store)
        .expect("open past dictations");
    vm.sync_surface(&mut adapter).expect("sync 1");

    // Closing the sheet must propagate ActiveSheet::None to the adapter
    vm.open_sheet(ActiveSheet::None, &store)
        .expect("close sheet");
    vm.sync_surface(&mut adapter).expect("sync 2");

    assert_eq!(adapter.rendered_capsules.len(), 2);
    assert!(!adapter.rendered_capsules[0].has_logo);
    assert_eq!(
        adapter.opened_sheets,
        vec![ActiveSheet::PastDictations, ActiveSheet::None]
    );
    assert!(!adapter.backend_info().uses_webview());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_engine_selection_defaults_to_parakeet_and_switches_to_cohere() {
    use pellin_ui::sheets::{AsrEngineChoice, SettingsModel};

    let mut settings = SettingsModel::default();
    assert_eq!(settings.engine, AsrEngineChoice::ParakeetV2);
    assert_eq!(settings.engine.config_id(), "parakeet-v2");
    assert!(settings.verbatim_first());

    settings.set_engine(AsrEngineChoice::CohereTranscribe2Nano);
    assert_eq!(settings.engine, AsrEngineChoice::CohereTranscribe2Nano);
    assert_eq!(settings.engine.config_id(), "cohere-2-nano");
    assert!(settings.verbatim_first());

    assert_eq!(
        AsrEngineChoice::ParakeetV2.display_name(),
        "Parakeet TDT v2 (Default)"
    );
    assert_eq!(
        AsrEngineChoice::CohereTranscribe2Nano.display_name(),
        "Cohere Transcribe 2 Nano (High Accuracy)"
    );

    // Serde wire names must match Config.engine (`config_id()`).
    use serde::de::value::{Error as SerdeValError, StrDeserializer};
    use serde::Deserialize;

    let parakeet = AsrEngineChoice::deserialize(StrDeserializer::<SerdeValError>::new(
        AsrEngineChoice::ParakeetV2.config_id(),
    ))
    .expect("deserialize parakeet-v2");
    assert_eq!(parakeet, AsrEngineChoice::ParakeetV2);

    let cohere = AsrEngineChoice::deserialize(StrDeserializer::<SerdeValError>::new(
        AsrEngineChoice::CohereTranscribe2Nano.config_id(),
    ))
    .expect("deserialize cohere-2-nano");
    assert_eq!(cohere, AsrEngineChoice::CohereTranscribe2Nano);

    assert!(
        AsrEngineChoice::deserialize(StrDeserializer::<SerdeValError>::new(
            "cohere-transcribe2-nano"
        ))
        .is_err(),
        "stale kebab-case name must be rejected"
    );
}

#[test]
fn past_dictations_refresh_caches_storage_stats_in_sync_with_rows() {
    let dir = unique_temp_dir("past_dictations_stats");
    let store = TakeStore::new(&dir).expect("init take store");

    let mut past = PastDictationsModel::new();
    assert_eq!(past.storage_stats().total_takes, 0);
    assert_eq!(past.storage_stats().total_bytes(), 0);

    let mut wav = vec![0u8; 160];
    wav[0..4].copy_from_slice(b"RIFF");
    wav[8..12].copy_from_slice(b"WAVE");
    store.begin_recording("p-deliv").unwrap();
    store.commit_audio("p-deliv", &wav).unwrap();
    store
        .mark_delivered("p-deliv", "hello".into(), "Hello.".into())
        .unwrap();

    store.begin_recording("p-orphan").unwrap();
    store.commit_audio("p-orphan", &wav).unwrap();
    store.mark_orphaned("p-orphan", "killed".into()).unwrap();

    past.refresh(&store).expect("refresh past dictations");
    assert_eq!(past.rows().len(), 2);
    let stats = past.storage_stats();
    assert_eq!(stats.total_takes, 2);
    assert_eq!(stats.delivered_takes, 1);
    assert_eq!(stats.orphaned_takes, 1);
    assert_eq!(stats.total_wav_bytes, 320);
    assert!(stats.total_meta_bytes > 0);
    assert_eq!(
        stats.total_bytes(),
        stats.total_wav_bytes + stats.total_meta_bytes
    );

    // Deleting a take and refreshing decrements cached stats in lockstep with rows.
    store.delete_take("p-deliv").expect("delete delivered take");
    past.refresh(&store).expect("refresh after delete");
    assert_eq!(past.rows().len(), 1);
    let after = past.storage_stats();
    assert_eq!(after.total_takes, 1);
    assert_eq!(after.delivered_takes, 0);
    assert_eq!(after.orphaned_takes, 1);
    assert_eq!(after.total_wav_bytes, 160);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn app_view_model_persists_settings_and_prunes_or_deletes_takes_clearing_stale_capsule() {
    let dir = unique_temp_dir("app_vm_settings_retention");
    let dict_path = dir.join("dictionary.json");
    let settings_path = dir.join("settings.json");
    let takes_dir = dir.join("takes");
    let store = TakeStore::new(&takes_dir).expect("init take store");
    let live = Arc::new(
        LiveDictionary::try_new(&pellin_core::dictionary::DictionaryStore::new())
            .expect("empty live dictionary"),
    );

    // 1) load_with_settings creates defaults when settings.json is absent, then persists atomically.
    let mut vm = AppViewModel::load_with_settings(&dict_path, &settings_path, Arc::clone(&live))
        .expect("load AppViewModel with missing settings");
    vm.settings_mut()
        .set_retention(pellin_common::take_lifecycle::TakeRetentionPolicy {
            max_delivered: 1,
            max_failed: 0,
            max_total_wav_bytes: None,
        });
    vm.save_settings(&settings_path)
        .expect("save settings atomically");

    // Reloading picks up persisted retention policy.
    let mut vm2 = AppViewModel::load_with_settings(&dict_path, &settings_path, live)
        .expect("reload AppViewModel with persisted settings");
    assert_eq!(vm2.settings().retention.max_delivered, 1);
    assert_eq!(vm2.settings().retention.max_failed, 0);
    assert!(vm2.settings().retention.max_total_wav_bytes.is_none());

    // 2) Populate 2 delivered, 1 failed, 1 orphaned takes.
    let mut wav = vec![0u8; 160];
    wav[0..4].copy_from_slice(b"RIFF");
    wav[8..12].copy_from_slice(b"WAVE");
    for id in ["vm-d1", "vm-d2"] {
        store.begin_recording(id).unwrap();
        store.commit_audio(id, &wav).unwrap();
        store.mark_delivered(id, "hi".into(), "Hi.".into()).unwrap();
    }
    store.begin_recording("vm-fail").unwrap();
    store.commit_audio("vm-fail", &wav).unwrap();
    store.mark_failed("vm-fail", "decode err".into()).unwrap();
    store.begin_recording("vm-orphan").unwrap();
    store.commit_audio("vm-orphan", &wav).unwrap();
    store.mark_orphaned("vm-orphan", "killed".into()).unwrap();

    // Point capsule at RecoverableFailure("vm-fail") then prune_past_dictations (max_failed=0, max_delivered=1).
    vm2.capsule_mut()
        .mark_recoverable_failure("vm-fail", "decode err");
    let report = vm2
        .prune_past_dictations(&store)
        .expect("prune past dictations");
    assert_eq!(report.deleted_take_ids.len(), 2);
    assert!(report.deleted_take_ids.iter().any(|id| id == "vm-fail"));
    assert_eq!(report.preserved_orphaned, 1);
    assert_eq!(
        *vm2.capsule().phase(),
        pellin_ui::capsule::CapsulePhase::Hidden
    );
    assert_eq!(vm2.past_dictations().rows().len(), 2);
    assert_eq!(vm2.past_dictations().storage_stats().total_takes, 2);
    assert_eq!(vm2.past_dictations().storage_stats().delivered_takes, 1);
    assert_eq!(vm2.past_dictations().storage_stats().orphaned_takes, 1);

    // 3) Deleting a different take preserves a RecoverableFailure capsule on a surviving take.
    store.begin_recording("vm-extra").unwrap();
    store.commit_audio("vm-extra", &wav).unwrap();
    store
        .mark_delivered("vm-extra", "extra".into(), "Extra.".into())
        .unwrap();
    vm2.capsule_mut()
        .mark_recoverable_failure("vm-orphan", "surviving failure");
    let extra_reclaimed = vm2
        .delete_take(&store, "vm-extra")
        .expect("delete unrelated take");
    assert!(extra_reclaimed >= 160);
    assert!(matches!(
        vm2.capsule().phase(),
        pellin_ui::capsule::CapsulePhase::RecoverableFailure { take_id, .. } if take_id == "vm-orphan"
    ));

    // 4) delete_take clears matching RecoverableFailure capsule and refreshes past_dictations.
    let remaining_delivered = vm2
        .past_dictations()
        .rows()
        .iter()
        .find(|r| r.take_id != "vm-orphan")
        .expect("remaining delivered take")
        .take_id
        .clone();
    vm2.capsule_mut()
        .mark_recoverable_failure(&remaining_delivered, "stale");
    let reclaimed = vm2
        .delete_take(&store, &remaining_delivered)
        .expect("delete remaining delivered");
    assert!(reclaimed >= 160);
    assert_eq!(
        *vm2.capsule().phase(),
        pellin_ui::capsule::CapsulePhase::Hidden
    );
    assert_eq!(vm2.past_dictations().rows().len(), 1);
    assert_eq!(vm2.past_dictations().storage_stats().total_takes, 1);
    assert_eq!(vm2.past_dictations().storage_stats().orphaned_takes, 1);

    // Deleting an active (non-terminal) take fails and leaves capsule & rows untouched.
    store.begin_recording("vm-active").unwrap();
    vm2.capsule_mut()
        .mark_recoverable_failure("vm-active", "keep me");
    assert!(vm2.delete_take(&store, "vm-active").is_err());
    assert!(matches!(
        vm2.capsule().phase(),
        pellin_ui::capsule::CapsulePhase::RecoverableFailure { take_id, .. } if take_id == "vm-active"
    ));
    assert_eq!(vm2.past_dictations().rows().len(), 1);
    assert_eq!(vm2.past_dictations().storage_stats().total_takes, 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_load_or_default_rejects_directory_and_unix_symlink() {
    let dir = unique_temp_dir("settings_symlink_guard");
    let dict_path = dir.join("dictionary.json");
    let settings_path = dir.join("settings.json");
    SettingsModel::default()
        .save_atomic(&settings_path)
        .expect("save settings");

    let live = Arc::new(
        LiveDictionary::try_new(&pellin_core::dictionary::DictionaryStore::new())
            .expect("empty live dictionary"),
    );

    let dir_err = SettingsModel::load_or_default(&dir).expect_err("directory must be rejected");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);
    let vm_dir_err = AppViewModel::load_with_settings(&dict_path, &dir, Arc::clone(&live))
        .err()
        .expect("AppViewModel::load_with_settings must reject directory settings path");
    assert_eq!(vm_dir_err.kind(), std::io::ErrorKind::InvalidInput);

    #[cfg(unix)]
    {
        let link = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &link).expect("create symlink");
        let link_err =
            SettingsModel::load_or_default(&link).expect_err("symlink settings must be rejected");
        assert_eq!(link_err.kind(), std::io::ErrorKind::InvalidInput);
        let vm_link_err = AppViewModel::load_with_settings(&dict_path, &link, live)
            .err()
            .expect("AppViewModel::load_with_settings must reject symlink settings path");
        assert_eq!(vm_link_err.kind(), std::io::ErrorKind::InvalidInput);
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_load_existing_handles_missing_invalid_oversized_and_valid() {
    let dir = unique_temp_dir("settings_load_existing");

    // 1) Missing path returns NotFound (does not synthesize defaults).
    let missing_path = dir.join("missing-settings.json");
    let missing_err =
        SettingsModel::load_existing(&missing_path).expect_err("missing settings must fail");
    assert_eq!(missing_err.kind(), std::io::ErrorKind::NotFound);

    // 2) Directory path returns InvalidInput.
    let dir_err = SettingsModel::load_existing(&dir).expect_err("directory must be rejected");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);

    // 3) Oversized file (> MAX_SETTINGS_BYTES) returns InvalidData.
    let oversized_path = dir.join("oversized-settings.json");
    std::fs::write(
        &oversized_path,
        vec![b' '; pellin_ui::sheets::MAX_SETTINGS_BYTES + 1],
    )
    .expect("write oversized settings");
    let oversized_err =
        SettingsModel::load_existing(&oversized_path).expect_err("oversized settings must fail");
    assert_eq!(oversized_err.kind(), std::io::ErrorKind::InvalidData);

    // 4) Valid file loads and normalizes blank shortcuts + tampered ADR-004 invariants.
    let valid_path = dir.join("valid-settings.json");
    std::fs::write(
        &valid_path,
        r#"{"shortcut_key":"  ","hands_free_chord":"Ctrl+Alt+F","engine":"cohere-2-nano","cleanup_opt_in":true,"verbatim_first":false,"attached_numbers_only":false}"#,
    )
    .expect("write valid settings");
    let loaded = SettingsModel::load_existing(&valid_path).expect("load existing settings");
    assert_eq!(loaded.shortcut_key, "Ctrl+Windows");
    assert_eq!(loaded.hands_free_chord, "Ctrl+Alt+F");
    assert_eq!(
        loaded.engine,
        pellin_ui::sheets::AsrEngineChoice::CohereTranscribe2Nano
    );
    assert!(loaded.cleanup_opt_in);
    assert!(loaded.verbatim_first());
    assert!(loaded.attached_numbers_only());

    // 5) Unix symlink returns InvalidInput.
    #[cfg(unix)]
    {
        let link = dir.join("existing-link.json");
        std::os::unix::fs::symlink(&valid_path, &link).expect("create symlink");
        let link_err = SettingsModel::load_existing(&link).expect_err("symlink must be rejected");
        assert_eq!(link_err.kind(), std::io::ErrorKind::InvalidInput);
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_load_or_new_rejects_directory_and_dangling_unix_symlink() {
    let dir = unique_temp_dir("my_words_symlink_guard");
    let live = Arc::new(
        LiveDictionary::try_new(&pellin_core::dictionary::DictionaryStore::new())
            .expect("empty live dictionary"),
    );

    let dir_err = MyWordsModel::load_or_new(&dir, Arc::clone(&live))
        .err()
        .expect("directory dictionary path must be rejected");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);

    #[cfg(unix)]
    {
        let dangling = dir.join("dangling-dict.json");
        std::os::unix::fs::symlink(dir.join("does-not-exist.json"), &dangling)
            .expect("create dangling symlink");
        let link_err = MyWordsModel::load_or_new(&dangling, live)
            .err()
            .expect("dangling symlink dictionary path must be rejected");
        assert_eq!(link_err.kind(), std::io::ErrorKind::InvalidInput);
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_set_entry_enabled_toggles_active_and_staged_entries_atomically() {
    let dir = unique_temp_dir("my_words_toggle");
    let dict_path = dir.join("dictionary.json");
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut model = MyWordsModel::load_or_new(&dict_path, Arc::clone(&live)).expect("init");

    assert_eq!(model.active_rule_count(), 0);

    let active_id = model
        .stage_candidate("veeqo", "Veeqo", false, true)
        .expect("stage active");
    model.approve_staged(&active_id).expect("approve active");
    let staged_id = model
        .stage_candidate("kling", "Kling", false, true)
        .expect("stage second");

    assert_eq!(model.active_rule_count(), 1);
    assert_eq!(live.apply("open veeqo"), "open Veeqo");

    // Disable active entry -> live dictionary reloads immediately and disk persists.
    model
        .set_entry_enabled(&active_id, false)
        .expect("disable active");
    assert_eq!(model.active_entries().len(), 1);
    assert!(!model.active_entries()[0].enabled);
    assert_eq!(model.active_rule_count(), 0);
    assert_eq!(live.apply("open veeqo"), "open veeqo");

    // Disable staged entry -> stays Staged without activating.
    model
        .set_entry_enabled(&staged_id, false)
        .expect("disable staged");
    assert_eq!(model.staged_entries().len(), 1);
    assert!(!model.staged_entries()[0].enabled);
    assert_eq!(model.active_rule_count(), 0);

    // Reload from disk verifies persistence of both disabled states.
    let reloaded_live =
        Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut reloaded =
        MyWordsModel::load_or_new(&dict_path, Arc::clone(&reloaded_live)).expect("reload");
    assert_eq!(reloaded.active_rule_count(), 0);
    assert_eq!(reloaded_live.apply("open veeqo"), "open veeqo");
    assert_eq!(reloaded.staged_entries().len(), 1);
    assert!(!reloaded.staged_entries()[0].enabled);

    // Re-enable active entry -> hot-reloads immediately.
    reloaded
        .set_entry_enabled(&active_id, true)
        .expect("re-enable active");
    assert_eq!(reloaded.active_rule_count(), 1);
    assert_eq!(reloaded_live.apply("open veeqo"), "open Veeqo");

    // Re-enable staged entry -> stays Staged without activating in live dictionary.
    reloaded
        .set_entry_enabled(&staged_id, true)
        .expect("re-enable staged");
    assert_eq!(reloaded.staged_entries().len(), 1);
    assert!(reloaded.staged_entries()[0].enabled);
    assert_eq!(reloaded.active_rule_count(), 1);
    assert_eq!(reloaded_live.apply("open kling"), "open kling");

    // Unknown ID returns NotFound.
    let err = reloaded
        .set_entry_enabled("missing-id", true)
        .expect_err("missing id must fail");
    assert_eq!(err.kind(), std::io::ErrorKind::NotFound);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_record_user_edit_stages_atomically_without_activating() {
    let dir = unique_temp_dir("my_words_record_edit");
    let dict_path = dir.join("dictionary.json");
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut model = MyWordsModel::load_or_new(&dict_path, Arc::clone(&live)).expect("init");

    let ids = model
        .record_user_edit("open claud and eleven labs", "open Claude and ElevenLabs")
        .expect("record edit");
    assert_eq!(ids.len(), 2);
    assert_eq!(model.staged_entries().len(), 2);
    assert!(model.active_entries().is_empty());
    assert_eq!(model.active_rule_count(), 0);
    assert_eq!(
        live.apply("open claud and eleven labs"),
        "open claud and eleven labs"
    );

    // Re-running same edit or punctuation-only edit stages nothing.
    assert!(model
        .record_user_edit("open claud and eleven labs", "open Claude and ElevenLabs")
        .expect("repeat edit")
        .is_empty());
    assert!(model
        .record_user_edit("hello world", "hello, world!")
        .expect("punct edit")
        .is_empty());

    // Reload from disk verifies staged Suggested persistence without live activation.
    let reloaded_live =
        Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut reloaded =
        MyWordsModel::load_or_new(&dict_path, Arc::clone(&reloaded_live)).expect("reload");
    assert_eq!(reloaded.staged_entries().len(), 2);
    assert!(reloaded
        .staged_entries()
        .iter()
        .all(|e| e.source == pellin_core::dictionary::EntrySource::Suggested));
    assert_eq!(reloaded.active_rule_count(), 0);

    // Explicit user approval activates only the approved entry.
    reloaded.approve_staged(&ids[0]).expect("approve first");
    assert_eq!(reloaded.active_rule_count(), 1);
    assert_eq!(
        reloaded_live.apply("open claud and eleven labs"),
        "open Claude and eleven labs"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_crud_persistence_hot_reload_and_security_guards() {
    use pellin_core::snippets::LiveSnippets;
    use pellin_ui::sheets::SnippetsModel;

    let dir = unique_temp_dir("snippets_model");
    let path = dir.join("snippets.json");
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&path, Arc::clone(&live)).expect("init empty");
    assert_eq!(model.active_pattern_count(), 0);
    assert!(model.entries().is_empty());

    // Add, update, toggle, and hot-reload
    let first = model
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add calendly");
    assert_eq!(model.active_pattern_count(), 1);
    assert_eq!(
        live.apply("book my calendly."),
        "book https://cal.com/joel."
    );

    // Duplicate trigger rejected with AlreadyExists and leaves state untouched
    let dup_err = model
        .add_snippet("MY CALENDLY", "other")
        .expect_err("duplicate trigger must fail");
    assert_eq!(dup_err.kind(), std::io::ErrorKind::AlreadyExists);

    // Empty trigger rejected with InvalidInput
    let empty_err = model
        .add_snippet("   ", "nonempty")
        .expect_err("empty trigger must fail");
    assert_eq!(empty_err.kind(), std::io::ErrorKind::InvalidInput);

    model
        .update_snippet(&first.id, "my calendly", "https://cal.com/pellin")
        .expect("update calendly");
    assert_eq!(
        live.apply("book my calendly"),
        "book https://cal.com/pellin"
    );

    // Disable & reload from disk
    model
        .set_enabled(&first.id, false)
        .expect("disable snippet");
    assert_eq!(model.active_pattern_count(), 0);
    assert_eq!(live.apply("book my calendly"), "book my calendly");

    let live2 = Arc::new(LiveSnippets::empty());
    let mut reloaded = SnippetsModel::load_or_new(&path, Arc::clone(&live2)).expect("reload");
    assert_eq!(reloaded.entries().len(), 1);
    assert_eq!(reloaded.active_pattern_count(), 0);

    reloaded
        .set_enabled(&first.id, true)
        .expect("re-enable snippet");
    assert_eq!(reloaded.active_pattern_count(), 1);
    assert_eq!(
        live2.apply("book my calendly"),
        "book https://cal.com/pellin"
    );

    // Remove & unknown ID NotFound
    reloaded.remove_snippet(&first.id).expect("remove snippet");
    assert_eq!(reloaded.active_pattern_count(), 0);
    let missing_err = reloaded
        .remove_snippet("missing-id")
        .expect_err("missing id must fail");
    assert_eq!(missing_err.kind(), std::io::ErrorKind::NotFound);

    // Reject directory
    let dir_err = SnippetsModel::load_or_new(&dir, Arc::new(LiveSnippets::empty()))
        .err()
        .expect("directory must fail");
    assert_eq!(dir_err.kind(), std::io::ErrorKind::InvalidInput);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_import_export_txt_atomic_persist_and_hot_reload() {
    let dir = unique_temp_dir("snippets_model_io");
    let path = dir.join("snippets.json");
    let live = std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty());
    let mut model =
        pellin_ui::sheets::SnippetsModel::load_or_new(&path, std::sync::Arc::clone(&live))
            .expect("load_or_new");

    let imported = model
        .import_snippets_txt(
            "# comment\nmy email -> joel@example.com\nsign off -> Best,\\nJoel\n",
            true,
        )
        .expect("import_snippets_txt");
    assert_eq!(imported, 2);
    assert_eq!(live.pattern_count(), 2);
    assert_eq!(live.apply("send to my email"), "send to joel@example.com");

    // Duplicate import is a no-op returning 0
    assert_eq!(
        model
            .import_snippets_txt("MY EMAIL -> other@example.com\n", true)
            .expect("dup import"),
        0
    );

    let exported = model.export_snippets_txt();
    assert!(exported.contains("my email -> joel@example.com\n"));
    assert!(exported.contains("sign off -> Best,\\nJoel\n"));

    // Reload from disk to confirm atomic persistence
    let reloaded = pellin_ui::sheets::SnippetsModel::load_or_new(
        &path,
        std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty()),
    )
    .expect("reload");
    assert_eq!(reloaded.entries().len(), 2);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_model_custom_verbatim_apps_persist_and_guard_cleanup() {
    let dir = unique_temp_dir("settings_verbatim_apps");
    let path = dir.join("settings.json");

    let mut settings = pellin_ui::sheets::SettingsModel::default();
    settings.set_cleanup_opt_in(true);
    assert!(settings.add_verbatim_app("C:\\Tools\\WezTerm.EXE"));
    assert!(!settings.add_verbatim_app("wezterm")); // duplicate
    assert!(!settings.add_verbatim_app("  ")); // invalid
    assert!(settings.add_verbatim_app("ghostty.desktop"));
    assert_eq!(
        settings.verbatim_apps,
        vec!["wezterm".to_string(), "ghostty".to_string()]
    );

    let term = pellin_core::target_app::TargetAppContext::desktop(Some("wezterm"), Some("zsh"));
    assert!(settings.is_verbatim_locked(&term));
    assert!(!settings.effective_cleanup_for_target(&term));

    let notes = pellin_core::target_app::TargetAppContext::desktop(Some("notepad.exe"), None);
    assert!(!settings.is_verbatim_locked(&notes));
    assert!(settings.effective_cleanup_for_target(&notes));

    settings.save_atomic(&path).expect("save_atomic");
    let mut reloaded =
        pellin_ui::sheets::SettingsModel::load_existing(&path).expect("load_existing");
    assert_eq!(
        reloaded.verbatim_apps,
        vec!["wezterm".to_string(), "ghostty".to_string()]
    );
    assert!(reloaded.remove_verbatim_app("WEZTERM.exe"));
    assert!(!reloaded.remove_verbatim_app("wezterm"));
    assert_eq!(reloaded.verbatim_apps, vec!["ghostty".to_string()]);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn past_dictations_model_filter_rows_and_search_parity() {
    let dir = unique_temp_dir("past_dictations_search");
    let store = pellin_common::take_lifecycle::TakeStore::new(&dir).expect("new store");
    let wav = vec![0u8; pellin_common::take_lifecycle::MIN_WAV_BYTES];

    store.begin_recording("take_a").unwrap();
    store.commit_audio("take_a", &wav).unwrap();
    store
        .mark_delivered(
            "take_a",
            "um ship raw_only_token release notes".to_string(),
            "Ship release notes".to_string(),
        )
        .unwrap();

    store.begin_recording("take_b").unwrap();
    store.commit_audio("take_b", &wav).unwrap();
    store
        .mark_orphaned("take_b", "worker interrupted on release".to_string())
        .unwrap();

    let mut model = pellin_ui::sheets::PastDictationsModel::new();
    model.refresh(&store).expect("refresh");

    let filtered = model.filter_rows("RELEASE", None);
    assert_eq!(filtered.len(), 2);

    // filter_rows intentionally searches visible UI fields (display_text + take_id),
    // while search() delegates to TakeStore::search_takes (record-level raw_text included).
    assert!(model.filter_rows("raw_only_token", None).is_empty());
    let raw_hits = model
        .search(&store, "raw_only_token", None, None)
        .expect("record-level search");
    assert_eq!(raw_hits.len(), 1);
    assert_eq!(raw_hits[0].take_id, "take_a");

    let orphaned_only = model.filter_rows(
        "release",
        Some(pellin_common::take_lifecycle::TakeStatus::Orphaned),
    );
    assert_eq!(orphaned_only.len(), 1);
    assert_eq!(orphaned_only[0].take_id, "take_b");
    assert_eq!(orphaned_only[0].action_label(), Some("Try again"));
    assert_ne!(orphaned_only[0].action_label(), Some("Deliver"));

    let searched = model
        .search(
            &store,
            "release",
            Some(pellin_common::take_lifecycle::TakeStatus::Delivered),
            Some(1),
        )
        .expect("search");
    assert_eq!(searched.len(), 1);
    assert_eq!(searched[0].take_id, "take_a");
    assert_eq!(searched[0].action_label(), Some("Paste again"));
    assert_ne!(searched[0].action_label(), Some("Deliver"));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn past_dictations_model_export_filtered_and_store_export_parity() {
    let dir = unique_temp_dir("past_dictations_export");
    let store = pellin_common::take_lifecycle::TakeStore::new(&dir).expect("new store");
    let wav = vec![0u8; pellin_common::take_lifecycle::MIN_WAV_BYTES];

    store.begin_recording("take_ui_1").unwrap();
    store.commit_audio("take_ui_1", &wav).unwrap();
    store
        .mark_delivered(
            "take_ui_1",
            "draft launch memo".to_string(),
            "Draft launch memo.".to_string(),
        )
        .unwrap();

    store.begin_recording("take_ui_2").unwrap();
    store.commit_audio("take_ui_2", &wav).unwrap();
    store
        .mark_orphaned("take_ui_2", "worker interrupted".to_string())
        .unwrap();

    let mut model = pellin_ui::sheets::PastDictationsModel::new();
    model.refresh(&store).expect("refresh");

    let md = model.export_filtered(
        "launch",
        Some(pellin_common::take_lifecycle::TakeStatus::Delivered),
        pellin_common::take_lifecycle::TakeExportFormat::Markdown,
    );
    assert!(md.starts_with("# Past dictations\n"), "got {md}");
    assert!(md.contains("## take_ui_1"), "got {md}");
    assert!(md.contains("Draft launch memo."), "got {md}");
    assert!(!md.contains("take_ui_2"), "got {md}");
    assert!(!md.to_lowercase().contains("deliver"), "got {md}");

    let txt = model
        .export(
            &store,
            "",
            None,
            Some(1),
            pellin_common::take_lifecycle::TakeExportFormat::Txt,
        )
        .expect("export");
    assert!(!txt.is_empty());
    assert!(!txt.to_lowercase().contains("deliver"), "got {txt}");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn dictionary_model_preview_edit_suggestions_is_read_only_and_deduplicates() {
    let dir = unique_temp_dir("dict_preview_edit");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("live"),
    );
    let mut model =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live).expect("load_or_new");

    let preview =
        model.preview_edit_suggestions("ask claud about pellin", "ask Claude about Pellin");
    assert_eq!(preview.len(), 2);
    assert_eq!(preview[0].spoken, "claud");
    assert_eq!(preview[0].written, "Claude");
    assert!(model.staged_entries().is_empty(), "preview must not stage");
    assert!(
        !dict_path.exists(),
        "preview must not create dictionary file"
    );

    let staged = model
        .record_user_edit("ask claud about pellin", "ask Claude about Pellin")
        .expect("record_user_edit");
    assert_eq!(staged.len(), 2);
    assert!(
        model
            .preview_edit_suggestions("ask CLAUD about PELLIN", "ask Claude about Pellin")
            .is_empty(),
        "already-staged entries must be excluded from preview"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_model_search_entries_is_read_only_and_filters_accurately() {
    use pellin_core::dictionary::EntryStatus;

    let dir = unique_temp_dir("my_words_search");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("live"),
    );
    let mut model =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live).expect("load_or_new");

    // Read-only search on empty store does not create dictionary.json
    assert!(model.search_entries("veeqo", None, None, None).is_empty());
    assert!(!dict_path.exists());

    model
        .import_corrections_txt("veeqo -> Veeqo\nclaud -> Claude\n")
        .expect("import");
    let staged_ids = model
        .record_user_edit("try eleven labs", "try ElevenLabs")
        .expect("record_user_edit");
    assert_eq!(staged_ids.len(), 1);

    let active_matches = model.search_entries("clau", Some(EntryStatus::Active), Some(true), None);
    assert_eq!(active_matches.len(), 1);
    assert_eq!(active_matches[0].written, "Claude");

    let staged_matches = model.search_entries("eleven", Some(EntryStatus::Staged), None, None);
    assert_eq!(staged_matches.len(), 1);
    assert_eq!(staged_matches[0].written, "ElevenLabs");

    assert!(model.search_entries("", None, None, Some(0)).is_empty());
    assert_eq!(model.search_entries("", None, None, Some(2)).len(), 2);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_search_snippets_is_read_only_and_filters_accurately() {
    let dir = unique_temp_dir("snippets_model_search");
    let snip_path = dir.join("snippets.json");
    let live = std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty());
    let mut model =
        pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, live).expect("load_or_new");

    // Read-only search on empty store does not create snippets.json
    assert!(model.search_snippets("cal", None, None).is_empty());
    assert!(!snip_path.exists());

    model
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add enabled");
    model
        .add_snippet_with_enabled("secret note", "hidden vault", false)
        .expect("add disabled");
    assert_eq!(model.active_pattern_count(), 1);

    let enabled = model.search_snippets("  CALENDLY ", Some(true), None);
    assert_eq!(enabled.len(), 1);
    assert_eq!(enabled[0].trigger, "my calendly");

    let disabled = model.search_snippets("vault", Some(false), None);
    assert_eq!(disabled.len(), 1);
    assert_eq!(disabled[0].trigger, "secret note");

    assert!(model.search_snippets("", None, Some(0)).is_empty());
    assert_eq!(model.search_snippets("", None, Some(1)).len(), 1);
    assert_eq!(model.active_pattern_count(), 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_model_update_entry_hot_reloads_active_and_keeps_staged_inactive() {
    use pellin_core::dictionary::EntryStatus;

    let dir = unique_temp_dir("my_words_update");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("live"),
    );
    let mut model = pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone())
        .expect("load_or_new");

    model
        .import_corrections_txt("veeqo -> Veeqo\n")
        .expect("import");
    let active_id = model.active_entries()[0].id.clone();
    assert_eq!(live.apply("open veeqo"), "open Veeqo");

    let updated = model
        .update_entry(
            &active_id,
            vec!["veeko".to_string()],
            "Veeqo Pro".to_string(),
            false,
            true,
        )
        .expect("update active");
    assert_eq!(updated.written, "Veeqo Pro");
    assert_eq!(updated.status, EntryStatus::Active);
    assert_eq!(live.apply("open veeko"), "open Veeqo Pro");
    assert_eq!(live.apply("open veeqo"), "open veeqo");

    let staged_ids = model
        .record_user_edit("ask claud now", "ask Claude now")
        .expect("record edit");
    assert_eq!(staged_ids.len(), 1);
    let staged_updated = model
        .update_entry(
            &staged_ids[0],
            vec!["clawd".to_string()],
            "Claude AI".to_string(),
            false,
            true,
        )
        .expect("update staged");
    assert_eq!(staged_updated.status, EntryStatus::Staged);
    assert_eq!(
        live.apply("ask clawd now"),
        "ask clawd now",
        "ADR-003: editing a staged entry must not activate it"
    );

    let err = model
        .update_entry(
            "missing-id",
            vec!["x".to_string()],
            "Y".to_string(),
            false,
            true,
        )
        .expect_err("missing id must fail");
    assert_eq!(err.kind(), std::io::ErrorKind::NotFound);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_model_batch_approve_and_reject_all_staged_enforce_sovereignty() {
    let dir = unique_temp_dir("my_words_batch_staged");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("live"),
    );
    let mut model = pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone())
        .expect("load_or_new");

    assert!(model
        .approve_all_staged()
        .expect("empty approve")
        .is_empty());
    assert!(model.reject_all_staged().expect("empty reject").is_empty());

    model
        .import_corrections_txt("veeqo -> Veeqo\n")
        .expect("import");
    let staged_a = model
        .record_user_edit("ask claud and kube", "ask Claude and kubectl")
        .expect("record edit");
    assert_eq!(staged_a.len(), 2);
    assert_eq!(live.apply("ask claud and kube"), "ask claud and kube");

    let approved = model.approve_all_staged().expect("approve all");
    assert_eq!(approved, staged_a);
    assert_eq!(model.active_entries().len(), 3);
    assert!(model.staged_entries().is_empty());
    assert_eq!(live.apply("ask claud and kube"), "ask Claude and kubectl");

    // Verify persistence on reload
    let reloaded =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone()).expect("reload");
    assert_eq!(reloaded.active_entries().len(), 3);
    assert!(reloaded.staged_entries().is_empty());

    // Stage 2 more and reject all without affecting active entries
    let staged_b = model
        .record_user_edit("check prome and graf", "check Prometheus and Grafana")
        .expect("record edit 2");
    assert_eq!(staged_b.len(), 2);
    let rejected = model.reject_all_staged().expect("reject all");
    assert_eq!(rejected, staged_b);
    assert!(model.staged_entries().is_empty());
    assert_eq!(model.active_entries().len(), 3);
    assert_eq!(live.apply("check prome and graf"), "check prome and graf");
    assert_eq!(live.apply("open veeqo"), "open Veeqo");

    let reloaded2 =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone()).expect("reload 2");
    assert_eq!(reloaded2.active_entries().len(), 3);
    assert!(reloaded2.staged_entries().is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn past_dictations_model_clear_takes_refreshes_rows_and_preserves_protected_takes() {
    let dir = unique_temp_dir("past_dictations_clear");
    let store = pellin_common::take_lifecycle::TakeStore::new(&dir).expect("take store");
    let wav = vec![0x52u8; pellin_common::take_lifecycle::MIN_WAV_BYTES + 32];

    store.begin_recording("take_pending").expect("begin");
    store.commit_audio("take_pending", &wav).expect("commit");

    store.begin_recording("take_orph").expect("begin");
    store.commit_audio("take_orph", &wav).expect("commit");
    store
        .mark_orphaned("take_orph", "worker crash".to_string())
        .expect("orphan");

    store.begin_recording("take_fail").expect("begin");
    store.commit_audio("take_fail", &wav).expect("commit");
    store
        .mark_failed("take_fail", "empty audio".to_string())
        .expect("fail");

    store.begin_recording("take_del").expect("begin");
    store.commit_audio("take_del", &wav).expect("commit");
    store
        .mark_delivered("take_del", "hello".to_string(), "hello".to_string())
        .expect("deliver");

    let mut model = pellin_ui::sheets::PastDictationsModel::new();
    model.refresh(&store).expect("refresh");
    assert_eq!(model.rows().len(), 4);
    assert_eq!(model.orphaned_count(), 1);

    // Refuses active status filter.
    let err = model
        .clear_takes(
            &store,
            Some(pellin_common::take_lifecycle::TakeStatus::Recording),
            true,
        )
        .expect_err("must reject Recording clear");
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);
    assert_eq!(model.rows().len(), 4);

    // Default clear removes Delivered + Failed and refreshes rows + stats in lockstep.
    let report = model
        .clear_takes(&store, None, false)
        .expect("clear default");
    assert_eq!(report.deleted_take_ids.len(), 2);
    assert_eq!(report.preserved_orphaned, 1);
    assert_eq!(report.preserved_active, 1);
    assert_eq!(model.rows().len(), 2);
    assert_eq!(model.storage_stats().total_takes, 2);
    assert_eq!(model.orphaned_count(), 1);

    // Clear with include_orphaned = true removes Orphaned while preserving PendingDecode.
    let report2 = model
        .clear_takes(&store, None, true)
        .expect("clear include orphaned");
    assert_eq!(report2.deleted_take_ids, vec!["take_orph".to_string()]);
    assert_eq!(report2.preserved_orphaned, 0);
    assert_eq!(report2.preserved_active, 1);
    assert_eq!(model.rows().len(), 1);
    assert_eq!(model.rows()[0].take_id, "take_pending");
    assert_eq!(model.orphaned_count(), 0);
    assert_eq!(model.storage_stats().total_takes, 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_set_all_enabled_hot_reloads_and_skips_noop_writes() {
    let dir = unique_temp_dir("snippets_model_batch_toggle");
    let snip_path = dir.join("snippets.json");
    let live = std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty());
    let mut model = pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, live.clone())
        .expect("load empty model");

    // Empty store no-op must not create a file on disk
    assert!(model
        .set_all_enabled(false)
        .expect("empty disable")
        .is_empty());
    assert!(model
        .set_all_enabled(true)
        .expect("empty enable")
        .is_empty());
    assert!(!snip_path.exists());

    let e1 = model
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = model
        .add_snippet_with_enabled("sign off", "Best, Joel", false)
        .expect("add e2");
    assert_eq!(model.active_pattern_count(), 1);
    assert_eq!(live.apply("book my calendly"), "book https://cal.com/joel");

    // Disable all -> only e1 changed, live matcher immediately drops to 0 patterns
    let disabled = model.set_all_enabled(false).expect("disable all");
    assert_eq!(disabled, vec![e1.id.clone()]);
    assert_eq!(model.active_pattern_count(), 0);
    assert_eq!(live.apply("book my calendly"), "book my calendly");

    // Repeated disable-all is a no-op
    assert!(model
        .set_all_enabled(false)
        .expect("noop disable")
        .is_empty());

    // Enable all -> both e1 and e2 enabled in order, live matcher immediately expands both
    let enabled = model.set_all_enabled(true).expect("enable all");
    assert_eq!(enabled, vec![e1.id.clone(), e2.id.clone()]);
    assert_eq!(model.active_pattern_count(), 2);
    assert_eq!(
        live.apply("my calendly and sign off"),
        "https://cal.com/joel and Best, Joel"
    );

    // Persisted cleanly on reload
    let reloaded =
        pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, live.clone()).expect("reload");
    assert_eq!(reloaded.entries().len(), 2);
    assert!(reloaded.entries().iter().all(|e| e.enabled));
    assert_eq!(reloaded.active_pattern_count(), 2);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_clear_snippets_hot_reloads_and_skips_noop_writes() {
    let dir = unique_temp_dir("snippets_model_clear_snippets");
    let snip_path = dir.join("snippets.json");
    let live = std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty());
    let mut model = pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, live.clone())
        .expect("load empty model");

    // Empty store no-op must not create snippets.json
    assert!(model
        .clear_snippets(None)
        .expect("empty clear all")
        .is_empty());
    assert!(model
        .clear_snippets(Some(true))
        .expect("empty clear enabled")
        .is_empty());
    assert!(model
        .clear_snippets(Some(false))
        .expect("empty clear disabled")
        .is_empty());
    assert!(!snip_path.exists());

    let e1 = model
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = model
        .add_snippet_with_enabled("sign off", "Best, Joel", false)
        .expect("add e2");
    let e3 = model
        .add_snippet("support email", "help@example.com")
        .expect("add e3");
    assert_eq!(model.active_pattern_count(), 2);
    assert_eq!(
        live.apply("my calendly / support email"),
        "https://cal.com/joel / help@example.com"
    );

    // Clear disabled only -> removes e2, keeps live matcher with 2 active patterns
    let removed_disabled = model.clear_snippets(Some(false)).expect("clear disabled");
    assert_eq!(removed_disabled, vec![e2.id.clone()]);
    assert_eq!(model.entries().len(), 2);
    assert_eq!(model.active_pattern_count(), 2);

    // Repeated clear disabled is a no-op and preserves exact persisted file bytes
    let raw_before = std::fs::read(&snip_path).expect("read snippets.json");
    assert!(model
        .clear_snippets(Some(false))
        .expect("noop clear disabled")
        .is_empty());
    let raw_after = std::fs::read(&snip_path).expect("re-read snippets.json");
    assert_eq!(raw_before, raw_after);

    // Clear all -> removes e1 and e3, live matcher immediately drops to 0 patterns
    let removed_all = model.clear_snippets(None).expect("clear all");
    assert_eq!(removed_all, vec![e1.id.clone(), e3.id.clone()]);
    assert!(model.entries().is_empty());
    assert_eq!(model.active_pattern_count(), 0);
    assert_eq!(
        live.apply("my calendly / support email"),
        "my calendly / support email"
    );

    // Persisted cleanly on reload
    let reloaded =
        pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, live.clone()).expect("reload");
    assert!(reloaded.entries().is_empty());
    assert_eq!(reloaded.active_pattern_count(), 0);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_model_set_all_active_enabled_hot_reloads_and_skips_noop_writes() {
    let dir = unique_temp_dir("my_words_model_batch_toggle");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("empty live dictionary"),
    );
    let mut model = pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone())
        .expect("load empty model");

    // Empty store no-op must not create dictionary.json
    assert!(model
        .set_all_active_enabled(false)
        .expect("empty disable")
        .is_empty());
    assert!(model
        .set_all_active_enabled(true)
        .expect("empty enable")
        .is_empty());
    assert!(!dict_path.exists());

    let a1 = model
        .stage_candidate("kuber netes", "Kubernetes", false, true)
        .expect("stage a1");
    let a2 = model
        .stage_candidate("post gres", "PostgreSQL", false, true)
        .expect("stage a2");
    let staged = model
        .stage_candidate("kube ctl", "kubectl", false, true)
        .expect("stage s1");
    model.approve_staged(&a1).expect("approve a1");
    model.approve_staged(&a2).expect("approve a2");
    model.set_entry_enabled(&a2, false).expect("disable a2");
    assert_eq!(live.rule_count(), 1);
    assert_eq!(live.apply("kuber netes"), "Kubernetes");

    // Disable all active -> only a1 changed; live matcher drops to 0 rules; staged untouched
    let disabled = model
        .set_all_active_enabled(false)
        .expect("disable all active");
    assert_eq!(disabled, vec![a1.clone()]);
    assert_eq!(live.rule_count(), 0);
    assert_eq!(live.apply("kuber netes"), "kuber netes");
    assert_eq!(model.staged_entries().len(), 1);
    assert_eq!(model.staged_entries()[0].id, staged);

    // Repeated disable-all is a no-op and preserves exact disk bytes
    let raw_before = std::fs::read(&dict_path).expect("read dictionary.json");
    assert!(model
        .set_all_active_enabled(false)
        .expect("noop disable")
        .is_empty());
    let raw_after = std::fs::read(&dict_path).expect("re-read dictionary.json");
    assert_eq!(raw_before, raw_after);

    // Enable all active -> both a1 and a2 enabled in order; staged remains staged (not live)
    let enabled = model
        .set_all_active_enabled(true)
        .expect("enable all active");
    assert_eq!(enabled, vec![a1, a2]);
    assert_eq!(live.rule_count(), 2);
    assert_eq!(
        live.apply("kuber netes and post gres with kube ctl"),
        "Kubernetes and PostgreSQL with kube ctl"
    );
    assert_eq!(model.staged_entries().len(), 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn my_words_model_clear_entries_hot_reloads_and_skips_noop_writes() {
    let dir = unique_temp_dir("my_words_model_clear_entries");
    let dict_path = dir.join("dictionary.json");
    let live = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("empty live dictionary"),
    );
    let mut model = pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live.clone())
        .expect("load empty model");

    // Empty store no-op must not create dictionary.json
    assert!(model
        .clear_entries(None, None)
        .expect("empty clear")
        .is_empty());
    assert!(!dict_path.exists());

    let a1 = model
        .stage_candidate("kuber netes", "Kubernetes", false, true)
        .expect("stage a1");
    let a2 = model
        .stage_candidate("post gres", "PostgreSQL", false, true)
        .expect("stage a2");
    let s1 = model
        .stage_candidate("kube ctl", "kubectl", false, true)
        .expect("stage s1");
    model.approve_staged(&a1).expect("approve a1");
    model.approve_staged(&a2).expect("approve a2");
    model.set_entry_enabled(&a2, false).expect("disable a2");
    assert_eq!(live.rule_count(), 1);

    // Clear disabled active entries -> a2 removed; live matcher still has a1
    let removed_disabled = model
        .clear_entries(
            Some(pellin_core::dictionary::EntryStatus::Active),
            Some(false),
        )
        .expect("clear disabled active");
    assert_eq!(removed_disabled, vec![a2]);
    assert_eq!(live.rule_count(), 1);
    assert_eq!(model.active_entries().len(), 1);
    assert_eq!(model.staged_entries().len(), 1);

    // Repeated no-op preserves exact disk bytes
    let raw_before = std::fs::read(&dict_path).expect("read dictionary.json");
    assert!(model
        .clear_entries(
            Some(pellin_core::dictionary::EntryStatus::Active),
            Some(false)
        )
        .expect("noop clear")
        .is_empty());
    let raw_after = std::fs::read(&dict_path).expect("re-read dictionary.json");
    assert_eq!(raw_before, raw_after);

    // Clear all -> a1 and s1 removed; live matcher drops to 0 rules
    let removed_all = model.clear_entries(None, None).expect("clear all");
    assert_eq!(removed_all, vec![a1, s1]);
    assert_eq!(live.rule_count(), 0);
    assert_eq!(live.apply("kuber netes"), "kuber netes");
    assert!(model.active_entries().is_empty());
    assert!(model.staged_entries().is_empty());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_model_reset_to_defaults_restores_all_fields_and_is_idempotent() {
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    // Already at defaults -> no-op
    assert!(!settings.reset_to_defaults());

    // Mutate every configurable field
    settings.shortcut_key = "Alt+Space".to_string();
    settings.hands_free_chord = "Alt+Shift+Space".to_string();
    settings.set_engine(pellin_ui::sheets::AsrEngineChoice::CohereTranscribe2Nano);
    settings.set_cleanup_opt_in(true);
    settings.set_retention(pellin_common::take_lifecycle::TakeRetentionPolicy {
        max_delivered: 7,
        max_failed: 3,
        max_total_wav_bytes: Some(123_456),
    });
    assert!(settings.add_verbatim_app("notepad.exe"));

    // Reset restores factory defaults and ADR-004 invariants
    assert!(settings.reset_to_defaults());
    assert_eq!(settings, pellin_ui::sheets::SettingsModel::default());
    assert!(settings.verbatim_first());
    assert!(settings.attached_numbers_only());
    assert!(settings.verbatim_apps.is_empty());
    assert!(!settings.cleanup_opt_in);

    // Repeated reset is an idempotent no-op
    assert!(!settings.reset_to_defaults());
}

#[test]
fn settings_model_clear_verbatim_apps_preserves_other_settings_and_builtin_ai_lock() {
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    // Already empty -> idempotent no-op
    assert!(settings.clear_verbatim_apps().is_empty());

    // Configure non-default settings + custom verbatim apps
    settings.shortcut_key = "Alt+Space".to_string();
    settings.hands_free_chord = "Alt+Shift+Space".to_string();
    settings.set_engine(pellin_ui::sheets::AsrEngineChoice::CohereTranscribe2Nano);
    settings.set_cleanup_opt_in(true);
    let custom_retention = pellin_common::take_lifecycle::TakeRetentionPolicy {
        max_delivered: 11,
        max_failed: 4,
        max_total_wav_bytes: Some(98_765),
    };
    settings.set_retention(custom_retention);
    assert!(settings.add_verbatim_app("notepad.exe"));
    assert!(settings.add_verbatim_app("obsidian.exe"));

    let notepad =
        pellin_core::target_app::TargetAppContext::desktop(Some("notepad.exe"), Some("Notes"));
    let claude =
        pellin_core::target_app::TargetAppContext::desktop(Some("claude.exe"), Some("Claude"));
    assert!(settings.is_verbatim_locked(&notepad));
    assert!(settings.is_verbatim_locked(&claude));

    // Clear removes custom apps in order while preserving all other settings & ADR-004 AI lock
    let removed = settings.clear_verbatim_apps();
    assert_eq!(removed, vec!["notepad", "obsidian"]);
    assert!(settings.verbatim_apps.is_empty());
    assert_eq!(settings.shortcut_key, "Alt+Space");
    assert_eq!(settings.hands_free_chord, "Alt+Shift+Space");
    assert_eq!(
        settings.engine,
        pellin_ui::sheets::AsrEngineChoice::CohereTranscribe2Nano
    );
    assert!(settings.cleanup_opt_in);
    assert_eq!(settings.retention, custom_retention);
    assert!(settings.verbatim_first());
    assert!(settings.attached_numbers_only());
    assert!(!settings.is_verbatim_locked(&notepad));
    assert!(settings.is_verbatim_locked(&claude));

    // Repeated clear is an idempotent no-op
    assert!(settings.clear_verbatim_apps().is_empty());
}

#[test]
fn settings_model_evaluate_target_app_reflects_adr004_custom_list_and_cleanup_opt_in() {
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    settings.set_cleanup_opt_in(true);
    assert!(settings.add_verbatim_app("obsidian.exe"));

    let claude =
        pellin_core::target_app::TargetAppContext::desktop(Some("claude.exe"), Some("Claude"));
    let claude_eval = settings.evaluate_target_app(&claude);
    assert!(claude_eval.is_builtin_ai_app);
    assert!(claude_eval.verbatim_locked);
    assert!(!claude_eval.effective_cleanup);

    let obsidian =
        pellin_core::target_app::TargetAppContext::desktop(Some("obsidian.exe"), Some("Vault"));
    let obsidian_eval = settings.evaluate_target_app(&obsidian);
    assert!(!obsidian_eval.is_builtin_ai_app);
    assert_eq!(
        obsidian_eval.matched_custom_verbatim_app.as_deref(),
        Some("obsidian")
    );
    assert!(obsidian_eval.verbatim_locked);
    assert!(!obsidian_eval.effective_cleanup);

    let mail =
        pellin_core::target_app::TargetAppContext::desktop(Some("thunderbird.exe"), Some("Inbox"));
    let mail_eval = settings.evaluate_target_app(&mail);
    assert!(!mail_eval.verbatim_locked);
    assert!(mail_eval.effective_cleanup);
}

#[test]
fn my_words_model_stats_tracks_sovereignty_and_matches_live_rule_count() {
    let dir = unique_temp_dir("my_words_stats");
    let dict_path = dir.join("dictionary.json");
    let live = Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("empty live"),
    );
    let mut model =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, live).expect("open model");

    let empty = model.stats();
    assert_eq!(empty.total_entries, 0);
    assert_eq!(empty.active_rules, 0);
    assert_eq!(empty.active_rules, model.active_rule_count());

    let id1 = model
        .stage_candidate("kuber netties", "Kubernetes", false, true)
        .expect("stage 1");
    let id2 = model
        .stage_candidate("post gres", "PostgreSQL", false, true)
        .expect("stage 2");
    let _staged_ids = model
        .record_user_edit("open claud", "open Claude")
        .expect("record edit");

    // Before approval: 0 active, 3 staged, 0 active_rules
    let before = model.stats();
    assert_eq!(before.total_entries, 3);
    assert_eq!(before.active_entries, 0);
    assert_eq!(before.staged_entries, 3);
    assert_eq!(before.manual_entries, 2);
    assert_eq!(before.suggested_entries, 1);
    assert_eq!(before.active_rules, 0);
    assert_eq!(before.active_rules, model.active_rule_count());

    // Approve both manual entries and disable id2
    model.approve_staged(&id1).expect("approve 1");
    model.approve_staged(&id2).expect("approve 2");
    model.set_entry_enabled(&id2, false).expect("disable 2");

    let after = model.stats();
    assert_eq!(after.total_entries, 3);
    assert_eq!(after.active_entries, 2);
    assert_eq!(after.active_enabled_entries, 1);
    assert_eq!(after.active_disabled_entries, 1);
    assert_eq!(after.staged_entries, 1);
    assert_eq!(after.active_rules, 1);
    assert_eq!(after.active_rules, model.active_rule_count());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn snippets_model_stats_tracks_enabled_multiline_bytes_and_live_patterns() {
    let dir = unique_temp_dir("snippets_model_stats");
    let snip_path = dir.join("snippets.json");
    let live = std::sync::Arc::new(pellin_core::snippets::LiveSnippets::empty());
    let mut model =
        pellin_ui::sheets::SnippetsModel::load_or_new(&snip_path, std::sync::Arc::clone(&live))
            .expect("load_or_new snippets");

    let empty = model.stats();
    assert_eq!(empty.total_snippets, 0);
    assert_eq!(empty.active_patterns, 0);
    assert_eq!(empty.active_patterns, live.pattern_count());
    assert!(!snip_path.exists());

    let e1 = model
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add 1");
    let e2 = model.add_snippet("sign off", "Best,\nJoel").expect("add 2");
    model.set_enabled(&e2.id, false).expect("disable 2");
    let _ = e1;

    let stats = model.stats();
    assert_eq!(stats.total_snippets, 2);
    assert_eq!(stats.enabled_snippets, 1);
    assert_eq!(stats.disabled_snippets, 1);
    assert_eq!(stats.active_patterns, 1);
    assert_eq!(stats.multiline_snippets, 1);
    assert_eq!(stats.total_expansion_bytes, 30);
    assert_eq!(stats.active_patterns, live.pattern_count());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn settings_model_verbatim_apps_inventory_reflects_builtin_and_custom_apps() {
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    let empty = settings.verbatim_apps_inventory();
    assert_eq!(empty.total_builtin_rules, 48);
    assert_eq!(empty.total_custom_apps, 0);
    assert!(empty.custom_verbatim_apps.is_empty());
    assert_eq!(
        empty.max_custom_apps,
        pellin_core::target_app::MAX_VERBATIM_APPS
    );

    assert!(settings.add_verbatim_app("Obsidian.exe"));
    assert!(settings.add_verbatim_app("com.termux"));
    let populated = settings.verbatim_apps_inventory();
    assert_eq!(populated.total_builtin_rules, 48);
    assert_eq!(populated.total_custom_apps, 2);
    assert_eq!(
        populated.custom_verbatim_apps,
        vec!["obsidian", "com.termux"]
    );
}

#[test]
fn settings_model_export_and_import_verbatim_apps_txt_updates_in_place() {
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    assert_eq!(settings.export_verbatim_apps_txt(), "");

    let first = settings.import_verbatim_apps_txt("# Apps\nObsidian.exe\ncom.termux\n");
    assert_eq!(first.added, 2);
    assert_eq!(first.total_custom_apps, 2);
    assert_eq!(
        settings.export_verbatim_apps_txt(),
        "obsidian\ncom.termux\n"
    );

    let second = settings.import_verbatim_apps_txt("obsidian\nnotion.app\n");
    assert_eq!(second.added, 1);
    assert_eq!(second.skipped_duplicates, 1);
    assert_eq!(second.total_custom_apps, 3);
    assert_eq!(
        settings.export_verbatim_apps_txt(),
        "obsidian\ncom.termux\nnotion\n"
    );
}

#[test]
fn workspace_diagnostics_aggregates_settings_dictionary_snippets_takes_and_engines() {
    let dir = unique_temp_dir("ui_workspace_diagnostics");
    let models_dir = dir.join("models");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    let mut settings = pellin_ui::sheets::SettingsModel::default();
    assert!(settings.add_verbatim_app("Obsidian.exe"));

    let live_dict = std::sync::Arc::new(
        pellin_core::dictionary::LiveDictionary::try_new(
            &pellin_core::dictionary::DictionaryStore::new(),
        )
        .expect("empty live dict"),
    );
    let mut dict =
        pellin_ui::sheets::MyWordsModel::load_or_new(&dict_path, std::sync::Arc::clone(&live_dict))
            .expect("load dict");
    let word_id = dict
        .stage_candidate("pell in", "Pellin", false, true)
        .expect("stage word");
    dict.approve_staged(&word_id).expect("approve word");

    let live_snips = std::sync::Arc::new(
        pellin_core::snippets::LiveSnippets::try_new(&pellin_core::snippets::SnippetStore::new())
            .expect("empty live snips"),
    );
    let mut snips = pellin_ui::sheets::SnippetsModel::load_or_new(
        &snip_path,
        std::sync::Arc::clone(&live_snips),
    )
    .expect("load snips");
    snips
        .add_snippet("my repo", "https://github.com/joenayer/pellin")
        .expect("add snippet");

    let takes = pellin_ui::sheets::PastDictationsModel::default();
    let diag =
        pellin_ui::sheets::workspace_diagnostics(&models_dir, &settings, &dict, &snips, &takes);
    assert!(!diag.ready_to_dictate);
    assert_eq!(diag.selected_engine, "parakeet-v2");
    assert_eq!(diag.total_engines, 3);
    assert_eq!(diag.installed_engines, 0);
    assert!(diag.verbatim_first);
    assert!(diag.attached_numbers_only);
    assert_eq!(diag.builtin_verbatim_rules, 48);
    assert_eq!(diag.custom_verbatim_apps, 1);
    assert_eq!(diag.total_word_entries, 1);
    assert_eq!(diag.active_word_rules, 1);
    assert_eq!(diag.total_snippets, 1);
    assert_eq!(diag.active_snippet_patterns, 1);
    assert_eq!(diag.total_takes, 0);

    let _ = std::fs::remove_dir_all(&dir);
}
