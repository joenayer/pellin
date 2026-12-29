use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge;
use pellin_android_ffi::resilience::{
    evaluate_health, evaluate_lifecycle_trigger, AndroidHealthInput, HealthLevel, LifecycleAction,
    LifecycleTrigger, TriggerContext,
};
use pellin_android_ffi::take_bridge::{AndroidTakeBridge, MIN_WAV_BYTES};
use pellin_common::take_lifecycle::TakeStatus;

fn unique_temp_dir(tag: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock after epoch")
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "pellin-android-ffi-{tag}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn sample_valid_wav() -> Vec<u8> {
    let mut wav = vec![0u8; 44];
    wav[0..4].copy_from_slice(b"RIFF");
    wav[8..12].copy_from_slice(b"WAVE");
    wav.extend_from_slice(b"16khz-pcm-payload");
    assert!(wav.len() >= MIN_WAV_BYTES);
    wav
}

#[test]
fn boot_and_update_triggers_start_special_use_fgs_when_ready() {
    let ready = TriggerContext {
        bubble_enabled: true,
        overlay_granted: true,
        user_unlocked: true,
        foreground_service_running: false,
    };

    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::BootCompleted, &ready),
        LifecycleAction::StartSpecialUseForegroundService
    );
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::PackageReplaced, &ready),
        LifecycleAction::StartSpecialUseForegroundService
    );
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::AccessibilityConnected, &ready),
        LifecycleAction::StartSpecialUseForegroundService
    );
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::TaskRemoved, &ready),
        LifecycleAction::ScheduleWorkManagerRevival
    );
    // Once user is already unlocked, BOOT_COMPLETED is canonical; LockedBootCompleted is NoOp
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::LockedBootCompleted, &ready),
        LifecycleAction::NoOp
    );

    // Direct boot before first unlock must defer until user unlocks credential-encrypted storage
    let locked = TriggerContext {
        user_unlocked: false,
        ..ready
    };
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::LockedBootCompleted, &locked),
        LifecycleAction::WaitForUserUnlock
    );
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::BootCompleted, &locked),
        LifecycleAction::NoOp
    );

    // Never start FGS if user disabled the floating bubble or revoked overlay permission
    let disabled = TriggerContext {
        bubble_enabled: false,
        ..ready
    };
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::BootCompleted, &disabled),
        LifecycleAction::NoOp
    );
    let no_overlay = TriggerContext {
        overlay_granted: false,
        ..ready
    };
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::BootCompleted, &no_overlay),
        LifecycleAction::NoOp
    );
    // Already running -> idempotent NoOp
    let running = TriggerContext {
        foreground_service_running: true,
        ..ready
    };
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::AccessibilityConnected, &running),
        LifecycleAction::NoOp
    );
}

#[test]
fn samsung_one_ui_health_check_flags_battery_exemption_and_sleeping_apps() {
    let s24_unconfigured = AndroidHealthInput {
        manufacturer: "Samsung".to_string(),
        api_level: 35,
        ignoring_battery_optimizations: false,
        overlay_granted: true,
        mic_granted: true,
        notifications_granted: true,
        accessibility_enabled: true,
    };
    let report = evaluate_health(&s24_unconfigured);
    assert_eq!(report.level, HealthLevel::ActionRequired);
    assert!(report.is_samsung_one_ui);
    assert!(report
        .recommendations
        .iter()
        .any(|r| r.contains("Unrestricted") && r.contains("Never auto sleeping apps")));

    let s24_ready = AndroidHealthInput {
        ignoring_battery_optimizations: true,
        ..s24_unconfigured
    };
    let ready_report = evaluate_health(&s24_ready);
    assert_eq!(ready_report.level, HealthLevel::Healthy);
    assert!(ready_report.recommendations.is_empty());
}

#[test]
fn android_dictionary_bridge_enforces_sovereignty_and_fast_apply() {
    let dir = unique_temp_dir("dict");
    let path = dir.join("dictionary.json");
    let mut bridge = AndroidDictionaryBridge::open(&path).expect("open missing dict bridge");

    // Empty / whitespace spoken or written is rejected cleanly
    assert!(bridge.stage_candidate("   ", "Pellin").is_err());
    assert!(bridge.stage_candidate("pelen", "  ").is_err());

    // Stage -> never active until approved
    let id = bridge
        .stage_candidate(" pelen ", " Pellin ")
        .expect("stage candidate");
    assert_eq!(bridge.apply_text("open pelen now"), "open pelen now");
    assert_eq!(bridge.staged_count(), 1);
    assert_eq!(bridge.active_count(), 0);

    // Approve -> prepare-then-swap active immediately & persisted atomically
    bridge.approve_staged(&id).expect("approve");
    assert_eq!(bridge.apply_text("open pelen now"), "open Pellin now");
    assert_eq!(bridge.active_count(), 1);

    // Import corrections.txt & reopen from disk
    let imported = bridge
        .import_corrections_txt("claude code -> Claude Code\nC#")
        .expect("import");
    assert_eq!(imported, 2);
    drop(bridge);

    let reopened = AndroidDictionaryBridge::open(&path).expect("reopen");
    assert_eq!(
        reopened.apply_text("open pelen with claude code and c#"),
        "open Pellin with Claude Code and C#"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_persists_audio_atomically_validates_wav_and_recovers_orphans() {
    let dir = unique_temp_dir("takes");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");

    // Reject empty or header-only (<= 44 byte) WAV before creating a Recording take
    assert!(bridge.begin_and_commit_audio("short-take", b"").is_err());
    assert!(bridge
        .begin_and_commit_audio("header-only", &[0u8; 44])
        .is_err());
    let empty_snapshot = bridge.export_past_dictations_json().expect("empty json");
    assert_eq!(empty_snapshot, "[]");

    let rec = bridge
        .begin_and_commit_audio("android-take-1", &sample_valid_wav())
        .expect("commit audio");
    assert_eq!(rec.status, TakeStatus::PendingDecode);

    // Simulate OS killing the Android worker mid-decode before delivery
    let recovered = bridge.recover_orphans_on_startup().expect("recover");
    assert_eq!(recovered.len(), 1);
    assert_eq!(recovered[0].take_id, "android-take-1");
    assert_eq!(recovered[0].status, TakeStatus::Orphaned);

    // Also add a completed take and verify UI vocabulary strictly uses "Paste again" / "Try again"
    let _ = bridge
        .begin_and_commit_audio("android-take-2", &sample_valid_wav())
        .expect("commit second audio");
    let _ = bridge
        .mark_delivered(
            "android-take-2",
            "hello world".to_string(),
            "hello world".to_string(),
        )
        .expect("mark delivered");

    let snapshot_json = bridge.export_past_dictations_json().expect("export json");
    assert!(snapshot_json.contains("android-take-1"));
    assert!(snapshot_json.contains("Try again"));
    assert!(snapshot_json.contains("android-take-2"));
    assert!(snapshot_json.contains("Paste again"));
    // UI action labels must never expose "Deliver"
    assert!(!snapshot_json.contains("\"Deliver\""));

    // Blank delivered take must have action_label == null (no empty "Paste again" button),
    // and export_past_dictations_json must remain deterministically ordered.
    let _ = bridge
        .begin_and_commit_audio("android-take-3", &sample_valid_wav())
        .expect("commit third audio");
    let _ = bridge
        .mark_delivered("android-take-3", "   ".to_string(), "   ".to_string())
        .expect("mark blank delivered");
    let rows: Vec<serde_json::Value> =
        serde_json::from_str(&bridge.export_past_dictations_json().expect("export")).unwrap();
    assert_eq!(rows.len(), 3);
    let blank_row = rows
        .iter()
        .find(|r| r["take_id"] == "android-take-3")
        .expect("blank take present");
    assert!(blank_row["action_label"].is_null());

    let _ = std::fs::remove_dir_all(&dir);
}
