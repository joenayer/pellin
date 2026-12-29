use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge;
use pellin_android_ffi::resilience::{
    evaluate_health, evaluate_lifecycle_trigger, AndroidHealthInput, HealthLevel, LifecycleAction,
    LifecycleTrigger, TriggerContext,
};
use pellin_android_ffi::take_bridge::AndroidTakeBridge;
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

#[test]
fn boot_and_update_triggers_start_special_use_fgs_when_ready() {
    let ready = TriggerContext {
        bubble_enabled: true,
        overlay_granted: true,
        mic_granted: true,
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

    // Direct boot before first unlock must defer until user unlocks credential-encrypted storage
    let locked = TriggerContext {
        user_unlocked: false,
        ..ready
    };
    assert_eq!(
        evaluate_lifecycle_trigger(LifecycleTrigger::LockedBootCompleted, &locked),
        LifecycleAction::WaitForUserUnlock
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
    let mut bridge = AndroidDictionaryBridge::open(&path).expect("open dict bridge");

    // Stage -> never active until approved
    let id = bridge
        .stage_candidate("pelen", "Pellin")
        .expect("stage candidate");
    assert_eq!(bridge.apply_text("open pelen now"), "open pelen now");
    assert_eq!(bridge.staged_count(), 1);
    assert_eq!(bridge.active_count(), 0);

    // Approve -> active immediately & persisted atomically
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
fn android_take_bridge_persists_audio_atomically_and_recovers_orphans() {
    let dir = unique_temp_dir("takes");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");

    let rec = bridge
        .begin_and_commit_audio("android-take-1", b"RIFF-16khz-pcm")
        .expect("commit audio");
    assert_eq!(rec.status, TakeStatus::PendingDecode);

    // Simulate OS killing the Android worker mid-decode before delivery
    let recovered = bridge.recover_orphans_on_startup().expect("recover");
    assert_eq!(recovered.len(), 1);
    assert_eq!(recovered[0].take_id, "android-take-1");
    assert_eq!(recovered[0].status, TakeStatus::Orphaned);

    let snapshot_json = bridge.export_past_dictations_json().expect("export json");
    assert!(snapshot_json.contains("android-take-1"));
    assert!(snapshot_json.contains("Try again"));

    let _ = std::fs::remove_dir_all(&dir);
}
