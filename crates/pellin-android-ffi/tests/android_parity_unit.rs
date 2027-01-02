use std::fs;
use std::io;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge;
use pellin_android_ffi::engine_bridge::{
    list_engine_availability, list_engine_availability_json, AndroidEngineChoice,
    AndroidSettingsBridge, MAX_ANDROID_SETTINGS_BYTES,
};
use pellin_android_ffi::take_bridge::AndroidTakeBridge;
use pellin_common::take_lifecycle::TakeStatus;
use pellin_core::decode::{Engine, SAMPLE_RATE};
use pellin_core::wav::read_pcm16_mono_wav;

fn temp_dir(prefix: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("{prefix}_{}_{nanos}", std::process::id()));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn settings_bridge_defaults_and_atomic_persistence_roundtrip() {
    let dir = temp_dir("pellin_android_settings_rt");
    let path = dir.join("settings.json");

    let mut bridge = AndroidSettingsBridge::open(&path).expect("open missing settings");
    assert_eq!(bridge.settings().engine, AndroidEngineChoice::ParakeetV2);
    assert!(!bridge.settings().cleanup_opt_in);
    assert!(bridge.settings().verbatim_first());
    assert!(bridge.settings().attached_numbers_only());
    assert!(!bridge.effective_cleanup(false));
    assert!(!bridge.effective_cleanup(true));

    let chosen = bridge
        .set_engine_by_id("cohere-2-nano")
        .expect("select cohere-2-nano");
    assert_eq!(chosen, AndroidEngineChoice::CohereTranscribe2Nano);
    assert_eq!(chosen.to_core_engine(), Engine::CohereTranscribe2Nano);
    assert_eq!(
        AndroidEngineChoice::from_core_engine(Engine::ParakeetV3),
        None
    );

    bridge.set_cleanup_opt_in(true).expect("enable cleanup");

    let reloaded = AndroidSettingsBridge::open(&path).expect("reload settings");
    assert_eq!(
        reloaded.settings().engine,
        AndroidEngineChoice::CohereTranscribe2Nano
    );
    assert!(reloaded.settings().cleanup_opt_in);
    assert!(reloaded.settings().verbatim_first());
    assert!(reloaded.settings().attached_numbers_only());

    let json = reloaded
        .export_settings_json()
        .expect("export settings json");
    let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json");
    assert_eq!(parsed["engine"], "cohere-2-nano");
    assert_eq!(parsed["cleanup_opt_in"], true);
    assert_eq!(parsed["verbatim_first"], true);
    assert_eq!(parsed["attached_numbers_only"], true);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn settings_bridge_enforces_adr004_tamper_resistance_and_ai_app_cleanup_block() {
    let dir = temp_dir("pellin_android_settings_tamper");
    let path = dir.join("settings.json");

    fs::write(
        &path,
        r#"{
  "engine": "parakeet-v2",
  "cleanup_opt_in": true,
  "verbatim_first": false,
  "attached_numbers_only": false
}"#,
    )
    .expect("write tampered json");

    let bridge = AndroidSettingsBridge::open(&path).expect("open tampered settings");
    assert!(bridge.settings().verbatim_first());
    assert!(bridge.settings().attached_numbers_only());
    assert!(bridge.effective_cleanup(false));
    assert!(!bridge.effective_cleanup(true));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn settings_bridge_rejects_oversized_and_unknown_engine_id() {
    let dir = temp_dir("pellin_android_settings_bounds");
    let oversized_path = dir.join("oversized.json");
    fs::write(&oversized_path, vec![b' '; MAX_ANDROID_SETTINGS_BYTES + 1])
        .expect("write oversized file");

    let err = AndroidSettingsBridge::open(&oversized_path)
        .err()
        .expect("must reject oversized settings");
    assert_eq!(err.kind(), io::ErrorKind::InvalidData);

    let ok_path = dir.join("ok.json");
    let mut bridge = AndroidSettingsBridge::open(&ok_path).expect("open ok");
    let bad_err = bridge
        .set_engine_by_id("whisper-large")
        .expect_err("must reject unknown engine id");
    assert_eq!(bad_err.kind(), io::ErrorKind::InvalidInput);
    assert_eq!(bridge.settings().engine, AndroidEngineChoice::ParakeetV2);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn list_engine_availability_reports_missing_and_installed_packs() {
    let dir = temp_dir("pellin_android_engines");

    let initial = list_engine_availability(&dir);
    assert_eq!(initial.len(), 2);
    assert!(initial.iter().all(|e| !e.installed));

    let cohere_dir = dir.join(Engine::CohereTranscribe2Nano.model_dir_name());
    fs::create_dir_all(&cohere_dir).expect("create cohere dir");
    for file in Engine::CohereTranscribe2Nano.required_model_files() {
        fs::write(cohere_dir.join(file), b"non-empty").expect("write model file");
    }

    let updated = list_engine_availability(&dir);
    let parakeet = updated
        .iter()
        .find(|e| e.config_id == "parakeet-v2")
        .expect("parakeet entry");
    let cohere = updated
        .iter()
        .find(|e| e.config_id == "cohere-2-nano")
        .expect("cohere entry");

    assert!(!parakeet.installed);
    assert_eq!(parakeet.missing_files.len(), 4);
    assert!(parakeet.supports_hotwords);
    assert_eq!(parakeet.max_chunk_seconds, None);

    assert!(cohere.installed);
    assert!(cohere.missing_files.is_empty());
    assert!(!cohere.supports_hotwords);
    assert_eq!(cohere.max_chunk_seconds, Some(32));

    let json = list_engine_availability_json(&dir).expect("serialize availability");
    let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json");
    assert_eq!(parsed.as_array().map(|a| a.len()), Some(2));
    assert_eq!(parsed[1]["config_id"], "cohere-2-nano");
    assert_eq!(parsed[1]["installed"], true);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_commit_pcm16_mono_audio_encodes_valid_wav_and_rejects_invalid_inputs() {
    let dir = temp_dir("pellin_android_pcm16");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");

    let bad_rate = bridge
        .commit_pcm16_mono_audio("bad_rate", 48_000, &[100, -100])
        .expect_err("reject non-16kHz");
    assert_eq!(bad_rate.kind(), io::ErrorKind::InvalidInput);

    let empty = bridge
        .commit_pcm16_mono_audio("empty_pcm", SAMPLE_RATE, &[])
        .expect_err("reject empty pcm");
    assert_eq!(empty.kind(), io::ErrorKind::InvalidInput);

    let samples: Vec<i16> = vec![0, 500, -500, 12_345, -12_345, 32_767, -32_768];
    let rec = bridge
        .commit_pcm16_mono_audio("take_pcm_1", SAMPLE_RATE, &samples)
        .expect("commit valid pcm16");
    assert_eq!(rec.status, TakeStatus::PendingDecode);

    let decoded = read_pcm16_mono_wav(&rec.wav_path).expect("parse committed wav");
    assert_eq!(decoded.sample_rate, SAMPLE_RATE);
    assert_eq!(decoded.samples, samples);

    let dup = bridge
        .commit_pcm16_mono_audio("take_pcm_1", SAMPLE_RATE, &samples)
        .expect_err("reject duplicate take_id");
    assert_eq!(dup.kind(), io::ErrorKind::AlreadyExists);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_prepare_retry_guards_active_and_delivered_and_missing_wav() {
    let dir = temp_dir("pellin_android_retry");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");

    let samples = vec![120i16; 320];
    let rec = bridge
        .commit_pcm16_mono_audio("take_retry_1", SAMPLE_RATE, &samples)
        .expect("commit audio");
    assert_eq!(rec.status, TakeStatus::PendingDecode);

    // Active PendingDecode cannot be retried
    let active_err = bridge
        .prepare_retry("take_retry_1")
        .expect_err("reject active PendingDecode retry");
    assert_eq!(active_err.kind(), io::ErrorKind::InvalidInput);

    // Orphaned with intact WAV can be retried
    let orphaned = bridge
        .mark_orphaned("take_retry_1", "worker killed by One UI".to_string())
        .expect("mark orphaned");
    assert_eq!(orphaned.status, TakeStatus::Orphaned);

    let retried = bridge
        .prepare_retry("take_retry_1")
        .expect("prepare retry on orphaned take");
    assert_eq!(retried.status, TakeStatus::PendingDecode);
    assert_eq!(retried.attempts, 1);

    // Delivered cannot be retried
    bridge
        .mark_delivered(
            "take_retry_1",
            "hello world".to_string(),
            "hello world".to_string(),
        )
        .expect("mark delivered");
    let delivered_err = bridge
        .prepare_retry("take_retry_1")
        .expect_err("reject delivered retry");
    assert_eq!(delivered_err.kind(), io::ErrorKind::InvalidInput);

    // Failed take with deleted WAV fails with NotFound
    let rec2 = bridge
        .commit_pcm16_mono_audio("take_retry_missing_wav", SAMPLE_RATE, &samples)
        .expect("commit audio 2");
    bridge
        .mark_failed("take_retry_missing_wav", "decode error".to_string())
        .expect("mark failed");
    fs::remove_file(&rec2.wav_path).expect("delete wav");
    let missing_err = bridge
        .prepare_retry("take_retry_missing_wav")
        .expect_err("reject missing wav");
    assert_eq!(missing_err.kind(), io::ErrorKind::NotFound);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_complete_with_dictionary_handles_blank_and_paste_again_works() {
    let dir = temp_dir("pellin_android_paste_again");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");
    let mut dict =
        AndroidDictionaryBridge::open(dir.join("dictionary.json")).expect("open dictionary");
    let staged_id = dict
        .stage_candidate("pell in", "Pellin")
        .expect("stage word");
    dict.approve_staged(&staged_id).expect("approve word");

    let samples = vec![42i16; 160];
    bridge
        .commit_pcm16_mono_audio("take_paste_1", SAMPLE_RATE, &samples)
        .expect("commit audio");

    // Blank transcript is rejected and leaves take Orphaned for Try again.
    let blank_err = bridge
        .complete_take_with_dictionary("take_paste_1", " \n\t ", &dict)
        .expect_err("reject blank transcript");
    assert_eq!(blank_err.kind(), io::ErrorKind::InvalidInput);

    let not_ready = bridge
        .paste_again_text("take_paste_1")
        .expect_err("reject paste_again on orphaned take");
    assert_eq!(not_ready.kind(), io::ErrorKind::InvalidInput);

    // Retry from Orphaned, then complete with 0 ms dictionary rewrite.
    let retried = bridge
        .prepare_retry("take_paste_1")
        .expect("retry orphaned");
    assert_eq!(retried.attempts, 1);

    let delivered = bridge
        .complete_take_with_dictionary("take_paste_1", "ship pell in", &dict)
        .expect("deliver valid text with dictionary");
    assert_eq!(delivered.status, TakeStatus::Delivered);
    assert_eq!(delivered.delivered_text.as_deref(), Some("ship Pellin"));

    let text = bridge
        .paste_again_text("take_paste_1")
        .expect("paste_again_text");
    assert_eq!(text, "ship Pellin");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_round2_guards_missing_delivered_corrupt_wav_and_invalid_id() {
    let dir = temp_dir("pellin_android_round2_guards");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");
    let dict = AndroidDictionaryBridge::open(dir.join("dictionary.json")).expect("open dictionary");

    // Invalid take_id rejected before WAV encoding/allocation.
    let bad_id = bridge
        .commit_pcm16_mono_audio("../escape", SAMPLE_RATE, &[10, 20])
        .expect_err("reject path traversal take_id");
    assert_eq!(bad_id.kind(), io::ErrorKind::InvalidInput);

    // Non-RIFF garbage >= 45 bytes is rejected by begin_and_commit_audio.
    let garbage = vec![b'X'; 64];
    let bad_wav = bridge
        .begin_and_commit_audio("garbage_wav", &garbage)
        .expect_err("reject non-RIFF payload");
    assert_eq!(bad_wav.kind(), io::ErrorKind::InvalidInput);

    // Missing take_id on complete_take_with_dictionary returns NotFound even on blank text.
    let missing = bridge
        .complete_take_with_dictionary("does_not_exist", "   ", &dict)
        .expect_err("missing take must return NotFound");
    assert_eq!(missing.kind(), io::ErrorKind::NotFound);

    // Delivered take cannot be downgraded by complete_take_with_dictionary, mark_orphaned, or mark_failed.
    let samples = vec![77i16; 160];
    let rec = bridge
        .commit_pcm16_mono_audio("take_delivered_guard", SAMPLE_RATE, &samples)
        .expect("commit audio");
    bridge
        .complete_take_with_dictionary("take_delivered_guard", "final words", &dict)
        .expect("deliver take");

    let dup_blank = bridge
        .complete_take_with_dictionary("take_delivered_guard", "   ", &dict)
        .expect_err("must not downgrade Delivered on blank text");
    assert_eq!(dup_blank.kind(), io::ErrorKind::InvalidInput);

    let orphan_err = bridge
        .mark_orphaned("take_delivered_guard", "late crash".to_string())
        .expect_err("must not mark Delivered as Orphaned");
    assert_eq!(orphan_err.kind(), io::ErrorKind::InvalidInput);

    let fail_err = bridge
        .mark_failed("take_delivered_guard", "late failure".to_string())
        .expect_err("must not mark Delivered as Failed");
    assert_eq!(fail_err.kind(), io::ErrorKind::InvalidInput);

    // Still Delivered and pasteable.
    assert_eq!(
        bridge
            .paste_again_text("take_delivered_guard")
            .expect("still pasteable"),
        "final words"
    );

    // Corrupt WAV on disk causes prepare_retry to return NotFound.
    let rec2 = bridge
        .commit_pcm16_mono_audio("take_corrupt_wav", SAMPLE_RATE, &samples)
        .expect("commit audio 2");
    bridge
        .mark_orphaned("take_corrupt_wav", "killed".to_string())
        .expect("mark orphaned");
    fs::write(&rec2.wav_path, vec![0u8; 64]).expect("corrupt wav on disk");
    let corrupt_retry = bridge
        .prepare_retry("take_corrupt_wav")
        .expect_err("reject corrupt non-RIFF WAV on retry");
    assert_eq!(corrupt_retry.kind(), io::ErrorKind::NotFound);

    // Sanity: original delivered take's WAV is untouched.
    assert!(rec.wav_path.exists());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_postprocess_parity_fallback_strings_and_missing_wav_blank_branch() {
    let dir = temp_dir("pellin_android_slice12_parity");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");
    let mut dict =
        AndroidDictionaryBridge::open(dir.join("dictionary.json")).expect("open dictionary");
    let id = dict
        .stage_candidate("pell in", "Pellin")
        .expect("stage word");
    dict.approve_staged(&id).expect("approve word");

    let mut settings =
        AndroidSettingsBridge::open(dir.join("settings.json")).expect("open settings");
    settings.set_cleanup_opt_in(true).expect("enable cleanup");

    let samples = vec![99i16; 160];

    // 1) Non-AI app with cleanup_opt_in=true runs deterministic cleanup + dictionary.
    bridge
        .commit_pcm16_mono_audio("take_clean", SAMPLE_RATE, &samples)
        .expect("commit clean take");
    let cleaned = bridge
        .complete_take_with_postprocess(
            "take_clean",
            "um ship ship pell in",
            &dict,
            &settings,
            false,
        )
        .expect("complete with cleanup");
    assert_eq!(cleaned.status, TakeStatus::Delivered);
    assert_eq!(cleaned.delivered_text.as_deref(), Some("Ship Pellin."));

    // 2) AI app blocks cleanup even with cleanup_opt_in=true (ADR-004).
    bridge
        .commit_pcm16_mono_audio("take_ai", SAMPLE_RATE, &samples)
        .expect("commit ai take");
    let ai_verbatim = bridge
        .complete_take_with_postprocess("take_ai", "um ship ship pell in", &dict, &settings, true)
        .expect("complete in ai app");
    assert_eq!(ai_verbatim.status, TakeStatus::Delivered);
    assert_eq!(
        ai_verbatim.delivered_text.as_deref(),
        Some("um ship ship Pellin")
    );

    // 3) PendingDecode take with deleted WAV receiving blank transcript marks Failed (not Orphaned).
    let missing_rec = bridge
        .commit_pcm16_mono_audio("take_blank_no_wav", SAMPLE_RATE, &samples)
        .expect("commit missing-wav take");
    fs::remove_file(&missing_rec.wav_path).expect("delete wav before decode completes");
    let blank_err = bridge
        .complete_take_with_dictionary("take_blank_no_wav", "   ", &dict)
        .expect_err("blank transcript returns InvalidInput");
    assert_eq!(blank_err.kind(), io::ErrorKind::InvalidInput);

    // 4) PendingDecode take with no text/error shows "Decoding…" fallback in export JSON,
    // and Delivered rows expose "Paste again" (never "Deliver").
    bridge
        .commit_pcm16_mono_audio("take_pending", SAMPLE_RATE, &samples)
        .expect("commit pending take");

    let json = bridge
        .export_past_dictations_json()
        .expect("export past dictations");
    let rows: Vec<serde_json::Value> = serde_json::from_str(&json).expect("valid json");

    let clean_row = rows
        .iter()
        .find(|r| r["take_id"] == "take_clean")
        .expect("clean row");
    assert_eq!(clean_row["action_label"], "Paste again");
    assert_eq!(clean_row["text"], "Ship Pellin.");

    let pending_row = rows
        .iter()
        .find(|r| r["take_id"] == "take_pending")
        .expect("pending row");
    assert_eq!(pending_row["text"], "Decoding…");
    assert!(pending_row["action_label"].is_null());

    let missing_row = rows
        .iter()
        .find(|r| r["take_id"] == "take_blank_no_wav")
        .expect("missing wav row");
    assert_eq!(missing_row["status"], "failed");
    assert_eq!(
        missing_row["text"],
        "asr returned blank transcript and WAV audio is missing"
    );
    assert_eq!(missing_row["audio_available"], false);
    assert!(missing_row["action_label"].is_null());

    // 5) Verify all remaining export_past_dictations_json fallback strings when
    // delivered_text/raw_text/last_error are all absent (Recording, Orphaned, Delivered, Failed).
    let store = pellin_common::take_lifecycle::TakeStore::new(&dir).expect("open store");
    store
        .begin_recording("take_fallback_recording")
        .expect("begin recording");
    for (id, status_str) in [
        ("take_fallback_orphaned", "orphaned"),
        ("take_fallback_delivered", "delivered"),
        ("take_fallback_failed", "failed"),
    ] {
        let wav_path = dir.join(format!("{id}.wav"));
        let meta_path = dir.join(format!("{id}.json"));
        let meta = serde_json::json!({
            "take_id": id,
            "created_unix_ms": 1_700_000_000_000_u64,
            "status": status_str,
            "wav_path": wav_path,
            "raw_text": null,
            "delivered_text": null,
            "last_error": null,
            "attempts": 0
        });
        fs::write(&meta_path, serde_json::to_string(&meta).unwrap()).expect("write meta");
    }

    let fallback_json = bridge
        .export_past_dictations_json()
        .expect("export fallback rows");
    let fallback_rows: Vec<serde_json::Value> =
        serde_json::from_str(&fallback_json).expect("valid fallback json");

    let rec_row = fallback_rows
        .iter()
        .find(|r| r["take_id"] == "take_fallback_recording")
        .expect("recording fallback row");
    assert_eq!(rec_row["text"], "Recording…");

    let orph_row = fallback_rows
        .iter()
        .find(|r| r["take_id"] == "take_fallback_orphaned")
        .expect("orphaned fallback row");
    assert_eq!(orph_row["text"], "Audio saved — ready to try again");

    let deliv_row = fallback_rows
        .iter()
        .find(|r| r["take_id"] == "take_fallback_delivered")
        .expect("delivered fallback row");
    assert_eq!(deliv_row["text"], "");

    let fail_row = fallback_rows
        .iter()
        .find(|r| r["take_id"] == "take_fallback_failed")
        .expect("failed fallback row");
    assert_eq!(fail_row["text"], "Take failed");

    // 6) Package-based ADR-004 classification blocks cleanup for Android AI apps
    // (Claude, Gemini) and allows cleanup for standard apps (WhatsApp).
    bridge
        .commit_pcm16_mono_audio("take_pkg_claude", SAMPLE_RATE, &samples)
        .expect("commit claude pkg take");
    let pkg_claude = bridge
        .complete_take_for_android_package(
            "take_pkg_claude",
            "um ship ship pell in",
            &dict,
            &settings,
            "com.anthropic.claude",
        )
        .expect("complete claude pkg take");
    assert_eq!(
        pkg_claude.delivered_text.as_deref(),
        Some("um ship ship Pellin")
    );

    bridge
        .commit_pcm16_mono_audio("take_pkg_whatsapp", SAMPLE_RATE, &samples)
        .expect("commit whatsapp pkg take");
    let pkg_whatsapp = bridge
        .complete_take_for_android_package(
            "take_pkg_whatsapp",
            "um ship ship pell in",
            &dict,
            &settings,
            "com.whatsapp",
        )
        .expect("complete whatsapp pkg take");
    assert_eq!(pkg_whatsapp.delivered_text.as_deref(), Some("Ship Pellin."));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn take_bridge_delete_and_prune_parity_with_json_report() {
    let dir = temp_dir("take_bridge_retention");
    let bridge = AndroidTakeBridge::open(&dir).expect("open take bridge");
    let dict = AndroidDictionaryBridge::open(dir.join("dictionary.json")).expect("open dict");
    let samples = vec![1_000_i16; 160];

    // 1) Active PendingDecode take must refuse delete_take.
    bridge
        .commit_pcm16_mono_audio("take_android_active", SAMPLE_RATE, &samples)
        .expect("commit active take");
    assert_eq!(
        bridge
            .delete_take("take_android_active")
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidInput
    );

    // 2) Orphaned take must be preserved by prune_takes.
    bridge
        .commit_pcm16_mono_audio("take_android_orphan", SAMPLE_RATE, &samples)
        .expect("commit orphan take");
    let store = pellin_common::take_lifecycle::TakeStore::new(&dir).expect("open store");
    store
        .mark_orphaned("take_android_orphan", "killed by One UI".to_string())
        .expect("mark orphan");

    // 3) Create 3 Delivered takes with ordered timestamps.
    for (id, ts) in [
        ("take_android_d1", 1_700_000_001_000_u64),
        ("take_android_d2", 1_700_000_002_000_u64),
        ("take_android_d3", 1_700_000_003_000_u64),
    ] {
        bridge
            .commit_pcm16_mono_audio(id, SAMPLE_RATE, &samples)
            .expect("commit delivered take");
        bridge
            .complete_take_with_dictionary(id, "hello world", &dict)
            .expect("complete take");
        let meta_path = dir.join(format!("{id}.json"));
        let mut val: serde_json::Value =
            serde_json::from_slice(&fs::read(&meta_path).unwrap()).unwrap();
        val["created_unix_ms"] = serde_json::json!(ts);
        fs::write(&meta_path, serde_json::to_vec_pretty(&val).unwrap()).unwrap();
    }

    // Prune keeping at most 1 delivered take via JNI-friendly partial JSON policy helper.
    let report_json = bridge
        .prune_takes_from_policy_json(r#"{"max_delivered": 1}"#)
        .expect("prune takes from partial policy json");
    let report: pellin_android_ffi::take_bridge::PruneReport =
        serde_json::from_str(&report_json).expect("deserialize prune report");
    assert_eq!(report.preserved_orphaned, 1);
    assert_eq!(report.preserved_active, 1);
    assert_eq!(
        report.deleted_take_ids,
        vec!["take_android_d2".to_string(), "take_android_d1".to_string()]
    );
    assert!(report.reclaimed_bytes > 0);

    // Zero-arg default policy helper succeeds cleanly and preserves remaining takes.
    let default_json = bridge
        .prune_takes_default_json()
        .expect("prune takes default json");
    let default_report: pellin_android_ffi::take_bridge::PruneReport =
        serde_json::from_str(&default_json).expect("deserialize default report");
    assert!(default_report.deleted_take_ids.is_empty());

    // Explicit delete_take on newest delivered take succeeds.
    let freed = bridge
        .delete_take("take_android_d3")
        .expect("delete delivered take");
    assert!(freed > 0);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_retention_and_take_storage_stats_parity() {
    let dir = temp_dir("android_retention_settings_stats");
    let settings_path = dir.join("settings.json");

    // 1) AndroidSettingsBridge defaults retention and persists partial JSON updates atomically.
    let mut settings_bridge = AndroidSettingsBridge::open(&settings_path).expect("open settings");
    assert_eq!(
        settings_bridge.settings().retention,
        pellin_common::take_lifecycle::TakeRetentionPolicy::default()
    );

    let applied = settings_bridge
        .set_retention_from_json(r#"{"max_delivered": 1}"#)
        .expect("set retention from partial json");
    assert_eq!(applied.max_delivered, 1);
    assert_eq!(
        applied.max_failed,
        pellin_common::take_lifecycle::TakeRetentionPolicy::default().max_failed
    );

    let exported: serde_json::Value = serde_json::from_str(
        &settings_bridge
            .export_settings_json()
            .expect("export settings json"),
    )
    .expect("parse exported settings");
    assert_eq!(exported["retention"]["max_delivered"], serde_json::json!(1));
    assert_eq!(exported["verbatim_first"], serde_json::json!(true));
    assert_eq!(exported["attached_numbers_only"], serde_json::json!(true));

    // Reopen verifies atomic persistence.
    let reopened = AndroidSettingsBridge::open(&settings_path).expect("reopen settings");
    assert_eq!(reopened.settings().retention.max_delivered, 1);

    // 2) AndroidTakeBridge storage_stats & storage_stats_json report counts and bytes accurately.
    let take_bridge = AndroidTakeBridge::open(dir.join("takes")).expect("open take bridge");
    let dict = AndroidDictionaryBridge::open(dir.join("dictionary.json")).expect("open dict");
    let samples = vec![1_000_i16; 160];

    for id in ["take_a1", "take_a2"] {
        take_bridge
            .commit_pcm16_mono_audio(id, SAMPLE_RATE, &samples)
            .expect("commit take");
        take_bridge
            .complete_take_with_dictionary(id, "hello world", &dict)
            .expect("complete take");
    }

    let stats_json = take_bridge
        .storage_stats_json()
        .expect("storage stats json");
    let stats: pellin_android_ffi::take_bridge::TakeStorageStats =
        serde_json::from_str(&stats_json).expect("deserialize stats");
    assert_eq!(stats.total_takes, 2);
    assert_eq!(stats.delivered_takes, 2);
    assert!(stats.total_wav_bytes > 0);
    assert!(stats.total_meta_bytes > 0);

    let report = take_bridge
        .prune_takes(reopened.settings().retention)
        .expect("prune with persisted settings");
    assert_eq!(report.deleted_take_ids.len(), 1);

    let after = take_bridge.storage_stats().expect("stats after prune");
    assert_eq!(after.total_takes, 1);
    assert_eq!(after.delivered_takes, 1);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_list_toggle_and_remove_parity() {
    let dir = temp_dir("android_dict_crud_parity");
    let path = dir.join("dictionary.json");
    let mut bridge = AndroidDictionaryBridge::open(&path).expect("open empty dict bridge");

    assert_eq!(bridge.active_count(), 0);
    assert_eq!(bridge.active_rule_count(), 0);
    assert_eq!(bridge.list_entries_json().expect("empty list"), "[]");

    // Stage and approve an entry, plus keep a second entry staged.
    let active_id = bridge
        .stage_candidate("veeqo", "Veeqo")
        .expect("stage active");
    bridge.approve_staged(&active_id).expect("approve active");
    let staged_id = bridge
        .stage_candidate("kling", "Kling")
        .expect("stage second");

    assert_eq!(bridge.active_count(), 1);
    assert_eq!(bridge.active_rule_count(), 1);
    assert_eq!(bridge.staged_count(), 1);
    assert_eq!(
        bridge.apply_text("open veeqo and kling"),
        "open Veeqo and kling"
    );

    // list_entries_json exposes both entries with accurate status and enabled flags.
    let entries: Vec<serde_json::Value> =
        serde_json::from_str(&bridge.list_entries_json().expect("list json"))
            .expect("parse entries json");
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0]["id"], active_id);
    assert_eq!(entries[0]["written"], "Veeqo");
    assert_eq!(entries[0]["status"], "active");
    assert_eq!(entries[0]["enabled"], true);
    assert_eq!(entries[1]["id"], staged_id);
    assert_eq!(entries[1]["status"], "staged");
    assert_eq!(entries[1]["enabled"], true);

    // Disable active entry -> stops applying immediately, active_rule_count drops to 0, persists.
    bridge
        .set_entry_enabled(&active_id, false)
        .expect("disable active");
    assert_eq!(bridge.active_count(), 1);
    assert_eq!(bridge.active_rule_count(), 0);
    assert_eq!(bridge.apply_text("open veeqo"), "open veeqo");

    // Toggling a staged entry updates enabled without promoting it to Active.
    bridge
        .set_entry_enabled(&staged_id, false)
        .expect("disable staged");
    assert_eq!(bridge.staged_count(), 1);
    assert_eq!(bridge.active_rule_count(), 0);

    // Reopen from disk confirms both disabled states persisted atomically.
    drop(bridge);
    let mut reopened = AndroidDictionaryBridge::open(&path).expect("reopen");
    assert_eq!(reopened.active_count(), 1);
    assert_eq!(reopened.active_rule_count(), 0);
    assert_eq!(reopened.apply_text("open veeqo"), "open veeqo");
    let reopened_entries: Vec<serde_json::Value> =
        serde_json::from_str(&reopened.list_entries_json().expect("reopened list json"))
            .expect("parse reopened entries json");
    assert_eq!(reopened_entries[1]["id"], staged_id);
    assert_eq!(reopened_entries[1]["status"], "staged");
    assert_eq!(reopened_entries[1]["enabled"], false);

    // Re-enable active entry -> hot-reloads live dictionary immediately.
    reopened
        .set_entry_enabled(&active_id, true)
        .expect("re-enable active");
    assert_eq!(reopened.active_rule_count(), 1);
    assert_eq!(reopened.apply_text("open veeqo"), "open Veeqo");

    // Re-enable staged entry -> stays Staged and never activates in live dictionary.
    reopened
        .set_entry_enabled(&staged_id, true)
        .expect("re-enable staged");
    assert_eq!(reopened.staged_count(), 1);
    assert_eq!(reopened.active_rule_count(), 1);
    assert_eq!(reopened.apply_text("open kling"), "open kling");

    // Missing IDs return NotFound cleanly.
    let err_toggle = reopened
        .set_entry_enabled("does-not-exist", false)
        .expect_err("missing toggle must fail");
    assert_eq!(err_toggle.kind(), std::io::ErrorKind::NotFound);
    let err_remove = reopened
        .remove_entry("does-not-exist")
        .expect_err("missing remove must fail");
    assert_eq!(err_remove.kind(), std::io::ErrorKind::NotFound);

    // Remove active and staged entries -> hot-reloads and persists.
    reopened.remove_entry(&active_id).expect("remove active");
    assert_eq!(reopened.active_count(), 0);
    assert_eq!(reopened.active_rule_count(), 0);
    assert_eq!(reopened.apply_text("open veeqo"), "open veeqo");

    reopened.remove_entry(&staged_id).expect("remove staged");
    assert_eq!(reopened.staged_count(), 0);
    assert_eq!(
        reopened.list_entries_json().expect("empty after remove"),
        "[]"
    );

    drop(reopened);
    let final_bridge = AndroidDictionaryBridge::open(&path).expect("reopen empty");
    assert_eq!(
        final_bridge.list_entries_json().expect("reopened empty"),
        "[]"
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_record_user_edit_stages_and_persists_without_activating() {
    let dir = temp_dir("android_dict_record_edit");
    let path = dir.join("dictionary.json");
    let mut bridge = AndroidDictionaryBridge::open(&path).expect("open empty");

    let ids_json = bridge
        .record_user_edit_json("open claud and eleven labs", "open Claude and ElevenLabs")
        .expect("record edit json");
    let ids: Vec<String> = serde_json::from_str(&ids_json).expect("parse ids json");
    assert_eq!(ids.len(), 2);
    assert_eq!(bridge.staged_count(), 2);
    assert_eq!(bridge.active_count(), 0);
    assert_eq!(bridge.active_rule_count(), 0);
    assert_eq!(
        bridge.apply_text("open claud and eleven labs"),
        "open claud and eleven labs"
    );

    // Repeat edit returns empty JSON array without duplicating entries.
    assert_eq!(
        bridge
            .record_user_edit_json("open claud and eleven labs", "open Claude and ElevenLabs")
            .expect("repeat edit json"),
        "[]"
    );

    // Reopen from disk confirms both staged Suggested entries persisted.
    drop(bridge);
    let mut reopened = AndroidDictionaryBridge::open(&path).expect("reopen");
    assert_eq!(reopened.staged_count(), 2);
    assert_eq!(reopened.active_rule_count(), 0);
    let entries: Vec<serde_json::Value> =
        serde_json::from_str(&reopened.list_entries_json().expect("list json"))
            .expect("parse entries");
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0]["status"], "staged");
    assert_eq!(entries[0]["source"], "suggested");
    assert_eq!(entries[1]["status"], "staged");
    assert_eq!(entries[1]["source"], "suggested");

    // Explicit approval activates only the approved entry.
    reopened.approve_staged(&ids[0]).expect("approve first");
    assert_eq!(reopened.active_rule_count(), 1);
    assert_eq!(
        reopened.apply_text("open claud and eleven labs"),
        "open Claude and eleven labs"
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_crud_and_take_bridge_expansion_parity() {
    use pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge;

    let dir = temp_dir("android_snippets_parity");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");
    let settings_path = dir.join("settings.json");
    let takes_dir = dir.join("takes");

    let mut dict = AndroidDictionaryBridge::open(&dict_path).expect("open dict");
    let wid = dict
        .stage_candidate("pell in", "Pellin")
        .expect("stage word");
    dict.approve_staged(&wid).expect("approve word");

    let mut snippets = AndroidSnippetsBridge::open(&snip_path).expect("open snippets");
    assert_eq!(snippets.snippet_count(), 0);
    assert_eq!(snippets.active_pattern_count(), 0);

    let sid = snippets
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add repo snippet");
    let sid2 = snippets
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add sign off");
    assert_eq!(snippets.snippet_count(), 2);
    assert_eq!(snippets.active_pattern_count(), 2);

    // Duplicate rejected with AlreadyExists
    let dup = snippets
        .add_snippet("SIGN OFF", "Cheers")
        .expect_err("dup must fail");
    assert_eq!(dup.kind(), std::io::ErrorKind::AlreadyExists);
    let empty_err = snippets
        .add_snippet(" ", "value")
        .expect_err("empty trigger must fail");
    assert_eq!(empty_err.kind(), std::io::ErrorKind::InvalidInput);

    // Update, persist & reopen
    snippets
        .update_snippet(&sid2, "sign off", "Warmly,\nJoel")
        .expect("update sign off");
    drop(snippets);
    let mut reopened = AndroidSnippetsBridge::open(&snip_path).expect("reopen snippets");
    assert_eq!(reopened.snippet_count(), 2);
    let listed: Vec<serde_json::Value> =
        serde_json::from_str(&reopened.list_snippets_json().expect("list json"))
            .expect("parse list");
    assert_eq!(listed.len(), 2);

    // Complete take inside an AI Android app (cleanup blocked, snippets still expand!)
    let mut settings = AndroidSettingsBridge::open(&settings_path).expect("open settings");
    settings.set_cleanup_opt_in(true).expect("enable cleanup");
    let takes = AndroidTakeBridge::open(&takes_dir).expect("open takes");
    takes
        .commit_pcm16_mono_audio("and-snip-1", 16_000, &[400_i16; 320])
        .expect("commit audio");

    let rec = takes
        .complete_take_with_snippets_for_android_package(
            "and-snip-1",
            "um check pell in repo please sign off",
            &dict,
            &reopened,
            &settings,
            "com.anthropic.claude",
        )
        .expect("complete take with snippets");
    assert_eq!(
        rec.delivered_text.as_deref(),
        Some("um check https://github.com/joenayer/pellin please Warmly,\nJoel")
    );

    // Also verify explicit target_is_ai_app=false path (cleanup + snippets both active)
    takes
        .commit_pcm16_mono_audio("and-snip-2", 16_000, &[400_i16; 320])
        .expect("commit audio 2");
    let rec2 = takes
        .complete_take_with_snippets_and_settings(
            "and-snip-2",
            "um check pell in repo please sign off",
            &dict,
            &reopened,
            &settings,
            false,
        )
        .expect("complete take with snippets and settings");
    assert_eq!(
        rec2.delivered_text.as_deref(),
        Some("Check https://github.com/joenayer/pellin please Warmly,\nJoel.")
    );

    // Toggle disabled + remove
    reopened.set_enabled(&sid, false).expect("disable");
    assert_eq!(reopened.active_pattern_count(), 1);
    assert_eq!(reopened.apply_text("pellin repo"), "pellin repo");
    reopened.remove_snippet(&sid).expect("remove");
    assert_eq!(reopened.snippet_count(), 1);
    let not_found = reopened
        .remove_snippet("missing")
        .expect_err("missing id must fail");
    assert_eq!(not_found.kind(), std::io::ErrorKind::NotFound);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_import_export_txt_parity() {
    let dir = temp_dir("android_snippets_io");
    let path = dir.join("snippets.json");
    let mut bridge = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&path)
        .expect("open AndroidSnippetsBridge");

    let imported = bridge
        .import_snippets_txt(
            "my link -> https://pellin.dev\nsign off -> Cheers,\\nJoel\n",
            true,
        )
        .expect("import_snippets_txt");
    assert_eq!(imported, 2);
    assert_eq!(bridge.active_pattern_count(), 2);
    assert_eq!(bridge.apply_text("open my link"), "open https://pellin.dev");

    let exported = bridge.export_snippets_txt();
    assert!(exported.contains("my link -> https://pellin.dev\n"));
    assert!(exported.contains("sign off -> Cheers,\\nJoel\n"));

    let reopened =
        pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&path).expect("reopen");
    assert_eq!(reopened.active_pattern_count(), 2);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_and_take_bridge_custom_verbatim_apps_parity() {
    let dir = temp_dir("android_verbatim_apps");
    let settings_path = dir.join("settings.json");
    let dict_path = dir.join("dict.json");
    let takes_dir = dir.join("takes");

    let mut settings =
        pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
            .expect("open settings");
    settings.set_cleanup_opt_in(true).expect("enable cleanup");
    assert!(settings
        .add_verbatim_app("com.termux")
        .expect("add com.termux"));
    assert!(!settings
        .add_verbatim_app("COM.TERMUX")
        .expect("duplicate no-op"));
    assert!(settings.is_verbatim_locked_package("com.termux"));
    assert!(settings.is_verbatim_locked_package("com.anthropic.claude"));
    assert!(!settings.is_verbatim_locked_package("com.whatsapp"));

    let exported = settings.export_settings_json().expect("export json");
    assert!(exported.contains(r#""verbatim_apps":["com.termux"]"#));

    let dict = pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
        .expect("open dict");
    let takes =
        pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&takes_dir).expect("open takes");
    let rec_termux = takes
        .commit_pcm16_mono_audio("take_termux", SAMPLE_RATE, &[0, 500, -500])
        .expect("commit termux");
    let done_termux = takes
        .complete_take_for_android_package(
            &rec_termux.take_id,
            "um ship ship now",
            &dict,
            &settings,
            "com.termux",
        )
        .expect("complete termux");
    assert_eq!(
        done_termux.delivered_text.as_deref(),
        Some("um ship ship now")
    );

    // Removing com.termux restores cleanup for that package while keeping built-in AI apps locked
    assert!(settings
        .remove_verbatim_app("com.termux")
        .expect("remove com.termux"));
    assert!(!settings.is_verbatim_locked_package("com.termux"));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_search_past_dictations_json_parity() {
    let dir = temp_dir("android_search_takes");
    let takes = pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&dir).expect("open takes");

    let r1 = takes
        .commit_pcm16_mono_audio("take_alpha", SAMPLE_RATE, &[0, 400, -400])
        .expect("commit alpha");
    takes
        .mark_delivered(
            &r1.take_id,
            "deploy alpha build".to_string(),
            "Deploy Alpha Build".to_string(),
        )
        .expect("deliver alpha");

    let r2 = takes
        .commit_pcm16_mono_audio("take_beta", SAMPLE_RATE, &[0, 400, -400])
        .expect("commit beta");
    takes
        .mark_orphaned(&r2.take_id, "alpha interrupted".to_string())
        .expect("orphan beta");

    let json = takes
        .search_past_dictations_json(
            "ALPHA",
            Some(pellin_common::take_lifecycle::TakeStatus::Delivered),
            Some(5),
        )
        .expect("search_past_dictations_json");
    assert!(json.contains("take_alpha"), "got {json}");
    assert!(json.contains("Paste again"), "got {json}");
    assert!(!json.contains("take_beta"), "got {json}");
    assert!(!json.contains("Deliver"), "must never emit Deliver");

    let all_alpha = takes
        .search_past_dictations_json("alpha", None, Some(1))
        .expect("search limit 1");
    let parsed: serde_json::Value = serde_json::from_str(&all_alpha).expect("valid json");
    assert_eq!(parsed.as_array().unwrap().len(), 1);

    let orphaned_json = takes
        .search_past_dictations_json(
            "alpha",
            Some(pellin_common::take_lifecycle::TakeStatus::Orphaned),
            None,
        )
        .expect("search orphaned");
    assert!(orphaned_json.contains("take_beta"), "got {orphaned_json}");
    assert!(orphaned_json.contains("Try again"), "got {orphaned_json}");
    assert!(
        !orphaned_json.contains("Deliver"),
        "must never emit Deliver"
    );

    let empty_json = takes
        .search_past_dictations_json("alpha", None, Some(0))
        .expect("search limit 0");
    assert_eq!(empty_json, "[]");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_export_past_dictations_text_parity() {
    let dir = temp_dir("android_export_takes");
    let takes = pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&dir).expect("open takes");

    let r1 = takes
        .commit_pcm16_mono_audio("take_and_1", SAMPLE_RATE, &[0, 400, -400])
        .expect("commit 1");
    takes
        .mark_delivered(
            &r1.take_id,
            "sync offline notes".to_string(),
            "Sync offline notes.".to_string(),
        )
        .expect("deliver 1");

    let md = takes
        .export_past_dictations_text(
            "offline",
            Some(pellin_common::take_lifecycle::TakeStatus::Delivered),
            Some(5),
            pellin_android_ffi::take_bridge::TakeExportFormat::Markdown,
        )
        .expect("export md");
    assert!(md.starts_with("# Past dictations\n"), "got {md}");
    assert!(md.contains("## take_and_1"), "got {md}");
    assert!(md.contains("Sync offline notes."), "got {md}");
    assert!(!md.to_lowercase().contains("deliver"), "got {md}");

    let empty_txt = takes
        .export_past_dictations_text(
            "offline",
            None,
            Some(0),
            pellin_android_ffi::take_bridge::TakeExportFormat::Txt,
        )
        .expect("export limit 0");
    assert!(empty_txt.is_empty(), "got {empty_txt}");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_preview_user_edit_json_parity() {
    let dir = temp_dir("android_dict_preview");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open bridge");

    let preview_json = bridge
        .preview_user_edit_json("tell claud hi", "tell Claude hi")
        .expect("preview_user_edit_json");
    assert!(
        preview_json.contains("\"spoken\":\"claud\""),
        "got {preview_json}"
    );
    assert!(
        preview_json.contains("\"written\":\"Claude\""),
        "got {preview_json}"
    );
    assert_eq!(bridge.staged_count(), 0, "preview must not stage");
    assert!(!dict_path.exists(), "preview must not create file");

    let staged_json = bridge
        .record_user_edit_json("tell claud hi", "tell Claude hi")
        .expect("record_user_edit_json");
    assert!(
        staged_json.starts_with('[') && staged_json.len() > 2,
        "got {staged_json}"
    );
    assert_eq!(bridge.staged_count(), 1);
    assert_eq!(bridge.active_count(), 0, "ADR-003 staged sovereignty");

    let after_json = bridge
        .preview_user_edit_json("tell CLAUD hi", "tell Claude hi")
        .expect("preview after stage");
    assert_eq!(after_json, "[]");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_search_entries_json_parity_and_guards() {
    let dir = temp_dir("android_dict_search");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open bridge");

    assert_eq!(
        bridge.search_entries_json("", None, None, None).unwrap(),
        "[]"
    );
    assert!(!dict_path.exists());

    bridge
        .import_corrections_txt("veeqo -> Veeqo\n")
        .expect("import");
    let staged_id = bridge
        .stage_candidate("claud", "Claude")
        .expect("stage_candidate");
    assert!(!staged_id.is_empty());

    let active_json = bridge
        .search_entries_json("veeqo", Some("active"), Some(true), None)
        .expect("search active");
    assert!(
        active_json.contains("\"written\":\"Veeqo\""),
        "got {active_json}"
    );
    assert!(!active_json.contains("Claude"), "got {active_json}");

    let staged_json = bridge
        .search_entries_json("CLAUD", Some("staged"), None, Some(1))
        .expect("search staged");
    assert!(
        staged_json.contains("\"written\":\"Claude\""),
        "got {staged_json}"
    );

    assert_eq!(
        bridge.search_entries_json("", None, None, Some(0)).unwrap(),
        "[]"
    );

    let err = bridge
        .search_entries_json("", Some("bogus"), None, None)
        .expect_err("invalid status filter must fail");
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_search_snippets_json_parity() {
    let dir = temp_dir("android_snippets_search");
    let snip_path = dir.join("snippets.json");
    let mut bridge = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open bridge");

    assert_eq!(bridge.search_snippets_json("", None, None).unwrap(), "[]");
    assert!(!snip_path.exists());

    let e1 = bridge
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add e1");
    let e2 = bridge
        .add_snippet("secret note", "hidden vault")
        .expect("add e2");
    bridge.set_enabled(&e2, false).expect("disable e2");
    assert!(!e1.is_empty());

    let enabled_json = bridge
        .search_snippets_json("  CALENDLY ", Some(true), None)
        .expect("search enabled");
    assert!(
        enabled_json.contains("\"trigger\":\"my calendly\""),
        "got {enabled_json}"
    );
    assert!(!enabled_json.contains("secret note"), "got {enabled_json}");

    let disabled_json = bridge
        .search_snippets_json("VAULT", Some(false), Some(1))
        .expect("search disabled");
    assert!(
        disabled_json.contains("\"trigger\":\"secret note\""),
        "got {disabled_json}"
    );

    assert_eq!(
        bridge.search_snippets_json("", None, Some(0)).unwrap(),
        "[]"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_update_entry_json_parity_and_sovereignty() {
    let dir = temp_dir("android_dict_update");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open bridge");

    bridge
        .import_corrections_txt("veeqo -> Veeqo\n")
        .expect("import");
    let list_json = bridge.list_entries_json().expect("list");
    let active_id = list_json
        .split("\"id\":\"")
        .nth(1)
        .and_then(|s| s.split('"').next())
        .expect("active id")
        .to_string();

    let updated_json = bridge
        .update_entry_json(
            &active_id,
            vec!["veeko".to_string()],
            "Veeqo Pro",
            false,
            true,
        )
        .expect("update active");
    assert!(
        updated_json.contains("\"written\":\"Veeqo Pro\""),
        "got {updated_json}"
    );
    assert!(
        updated_json.contains("\"status\":\"active\""),
        "got {updated_json}"
    );
    assert_eq!(bridge.apply_text("open veeko"), "open Veeqo Pro");

    let staged_id = bridge
        .stage_candidate("claud", "Claude")
        .expect("stage candidate");
    let staged_json = bridge
        .update_entry_json(
            &staged_id,
            vec!["clawd".to_string()],
            "Claude AI",
            false,
            true,
        )
        .expect("update staged");
    assert!(
        staged_json.contains("\"status\":\"staged\""),
        "got {staged_json}"
    );
    assert_eq!(
        bridge.apply_text("ask clawd"),
        "ask clawd",
        "ADR-003: editing staged entry must not activate it"
    );

    let err_missing = bridge
        .update_entry_json("missing", vec!["a".to_string()], "B", false, true)
        .expect_err("missing id must fail");
    assert_eq!(err_missing.kind(), std::io::ErrorKind::NotFound);

    let err_empty = bridge
        .update_entry_json(&active_id, vec![], "Veeqo", false, true)
        .expect_err("empty spoken must fail");
    assert_eq!(err_empty.kind(), std::io::ErrorKind::InvalidInput);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_batch_approve_and_reject_all_staged_json_parity() {
    let dir = temp_dir("android_dict_batch_staged");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open bridge");

    let empty_app = bridge.approve_all_staged_json().expect("empty approve all");
    assert!(
        empty_app.contains("\"approved_count\":0"),
        "got {empty_app}"
    );
    let empty_rej = bridge.reject_all_staged_json().expect("empty reject all");
    assert!(
        empty_rej.contains("\"rejected_count\":0"),
        "got {empty_rej}"
    );

    bridge
        .import_corrections_txt("veeqo -> Veeqo\n")
        .expect("import");
    let s1 = bridge.stage_candidate("claud", "Claude").expect("stage 1");
    let s2 = bridge.stage_candidate("kube", "kubectl").expect("stage 2");
    assert_eq!(
        bridge.apply_text("ask claud about kube"),
        "ask claud about kube"
    );

    let app_json = bridge.approve_all_staged_json().expect("approve all");
    assert!(app_json.contains(&format!("\"{s1}\"")), "got {app_json}");
    assert!(app_json.contains(&format!("\"{s2}\"")), "got {app_json}");
    assert!(app_json.contains("\"approved_count\":2"), "got {app_json}");
    assert!(app_json.contains("\"active_count\":3"), "got {app_json}");
    assert!(app_json.contains("\"staged_count\":0"), "got {app_json}");
    assert!(app_json.contains("\"active_rules\":3"), "got {app_json}");
    assert_eq!(
        bridge.apply_text("ask claud about kube"),
        "ask Claude about kubectl"
    );

    let r1 = bridge
        .stage_candidate("prome", "Prometheus")
        .expect("stage 3");
    let r2 = bridge.stage_candidate("graf", "Grafana").expect("stage 4");
    let rej_json = bridge.reject_all_staged_json().expect("reject all");
    assert!(rej_json.contains(&format!("\"{r1}\"")), "got {rej_json}");
    assert!(rej_json.contains(&format!("\"{r2}\"")), "got {rej_json}");
    assert!(rej_json.contains("\"rejected_count\":2"), "got {rej_json}");
    assert!(rej_json.contains("\"active_count\":3"), "got {rej_json}");
    assert!(rej_json.contains("\"staged_count\":0"), "got {rej_json}");
    assert_eq!(bridge.apply_text("check prome"), "check prome");
    assert_eq!(bridge.apply_text("open veeqo"), "open Veeqo");

    let reloaded = pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
        .expect("reopen bridge");
    assert_eq!(reloaded.active_count(), 3);
    assert_eq!(reloaded.staged_count(), 0);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_clear_takes_json_parity_and_guards() {
    let dir = temp_dir("android_clear_takes");
    let bridge =
        pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&dir).expect("open bridge");
    let pcm = vec![100i16; 320];

    bridge
        .commit_pcm16_mono_audio("take_pending", 16_000, &pcm)
        .expect("commit pending");
    bridge
        .commit_pcm16_mono_audio("take_orph", 16_000, &pcm)
        .expect("commit orph");
    bridge
        .mark_orphaned("take_orph", "crash".to_string())
        .expect("orphan");
    bridge
        .commit_pcm16_mono_audio("take_fail", 16_000, &pcm)
        .expect("commit fail");
    bridge
        .mark_failed("take_fail", "no audio".to_string())
        .expect("fail");
    bridge
        .commit_pcm16_mono_audio("take_del", 16_000, &pcm)
        .expect("commit del");
    bridge
        .mark_delivered("take_del", "hi".to_string(), "hi".to_string())
        .expect("deliver");

    // Reject unknown, blank, or active statuses.
    for bad in ["", "   ", "bogus", "recording", "pending_decode"] {
        let err = bridge
            .clear_takes_json(Some(bad), true)
            .expect_err("must reject invalid status");
        assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);
    }

    // Clear only failed.
    let fail_json = bridge
        .clear_takes_json(Some("failed"), false)
        .expect("clear failed");
    assert!(fail_json.contains("\"take_fail\""), "got {fail_json}");
    assert!(
        fail_json.contains("\"preserved_orphaned\":1"),
        "got {fail_json}"
    );
    assert!(
        fail_json.contains("\"preserved_active\":1"),
        "got {fail_json}"
    );

    // Clear default (delivered, preserving orphaned + active).
    let del_json = bridge.clear_takes_json(None, false).expect("clear default");
    assert!(del_json.contains("\"take_del\""), "got {del_json}");
    assert!(
        del_json.contains("\"preserved_orphaned\":1"),
        "got {del_json}"
    );
    assert!(
        del_json.contains("\"preserved_active\":1"),
        "got {del_json}"
    );

    // Clear with include_orphaned = true.
    let orph_json = bridge
        .clear_takes_json(None, true)
        .expect("clear include orphaned");
    assert!(orph_json.contains("\"take_orph\""), "got {orph_json}");
    assert!(
        orph_json.contains("\"preserved_orphaned\":0"),
        "got {orph_json}"
    );
    assert!(
        orph_json.contains("\"preserved_active\":1"),
        "got {orph_json}"
    );
    assert_eq!(bridge.storage_stats().expect("stats").total_takes, 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_set_all_enabled_json_parity_and_noop_guard() {
    let dir = temp_dir("android_snippets_batch_toggle");
    let snip_path = dir.join("snippets.json");
    let mut bridge = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open snippets bridge");

    // Empty store no-op returns zero counts and does not create snippets.json
    let empty_json = bridge.set_all_enabled_json(false).expect("empty disable");
    assert!(
        empty_json.contains("\"updated_ids\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"updated_count\":0"),
        "got {empty_json}"
    );
    assert!(empty_json.contains("\"enabled\":false"), "got {empty_json}");
    assert!(empty_json.contains("\"total_count\":0"), "got {empty_json}");
    assert!(
        empty_json.contains("\"active_patterns\":0"),
        "got {empty_json}"
    );
    assert!(!snip_path.exists());

    let id1 = bridge
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add 1");
    let id2 = bridge.add_snippet("sign off", "Best, Joel").expect("add 2");
    bridge.set_enabled(&id2, false).expect("disable 2");
    assert_eq!(bridge.active_pattern_count(), 1);

    // Disable all -> only id1 changed
    let disable_json = bridge.set_all_enabled_json(false).expect("disable all");
    assert!(
        disable_json.contains(&format!("\"updated_ids\":[\"{id1}\"]")),
        "got {disable_json}"
    );
    assert!(
        disable_json.contains("\"updated_count\":1"),
        "got {disable_json}"
    );
    assert!(
        disable_json.contains("\"enabled\":false"),
        "got {disable_json}"
    );
    assert!(
        disable_json.contains("\"total_count\":2"),
        "got {disable_json}"
    );
    assert!(
        disable_json.contains("\"active_patterns\":0"),
        "got {disable_json}"
    );
    assert_eq!(bridge.apply_text("my calendly"), "my calendly");

    // Enable all -> both id1 and id2 enabled
    let enable_json = bridge.set_all_enabled_json(true).expect("enable all");
    assert!(
        enable_json.contains(&format!("\"updated_ids\":[\"{id1}\",\"{id2}\"]")),
        "got {enable_json}"
    );
    assert!(
        enable_json.contains("\"updated_count\":2"),
        "got {enable_json}"
    );
    assert!(
        enable_json.contains("\"enabled\":true"),
        "got {enable_json}"
    );
    assert!(
        enable_json.contains("\"total_count\":2"),
        "got {enable_json}"
    );
    assert!(
        enable_json.contains("\"active_patterns\":2"),
        "got {enable_json}"
    );
    assert_eq!(
        bridge.apply_text("my calendly / sign off"),
        "https://cal.com/joel / Best, Joel"
    );

    // Repeated enable-all is a no-op
    let noop_json = bridge.set_all_enabled_json(true).expect("noop enable");
    assert!(noop_json.contains("\"updated_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"updated_count\":0"), "got {noop_json}");
    assert!(
        noop_json.contains("\"active_patterns\":2"),
        "got {noop_json}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_clear_snippets_json_parity_and_noop_guard() {
    let dir = temp_dir("android_snippets_clear");
    let snip_path = dir.join("snippets.json");
    let mut bridge = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open snippets bridge");

    // Empty store no-op returns zero counts and does not create snippets.json
    let empty_json = bridge.clear_snippets_json(None).expect("empty clear");
    assert!(
        empty_json.contains("\"removed_ids\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"removed_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"remaining_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_patterns\":0"),
        "got {empty_json}"
    );
    assert!(!snip_path.exists());

    let id1 = bridge
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add 1");
    let id2 = bridge.add_snippet("sign off", "Best, Joel").expect("add 2");
    let id3 = bridge
        .add_snippet("support email", "help@example.com")
        .expect("add 3");
    bridge.set_enabled(&id2, false).expect("disable 2");
    assert_eq!(bridge.active_pattern_count(), 2);

    // Clear disabled only -> removes id2, leaves id1 & id3 active
    let clear_dis = bridge
        .clear_snippets_json(Some(false))
        .expect("clear disabled");
    assert!(
        clear_dis.contains(&format!("\"removed_ids\":[\"{id2}\"]")),
        "got {clear_dis}"
    );
    assert!(clear_dis.contains("\"removed_count\":1"), "got {clear_dis}");
    assert!(
        clear_dis.contains("\"remaining_count\":2"),
        "got {clear_dis}"
    );
    assert!(
        clear_dis.contains("\"active_patterns\":2"),
        "got {clear_dis}"
    );
    assert_eq!(
        bridge.apply_text("my calendly / support email"),
        "https://cal.com/joel / help@example.com"
    );

    // Repeated clear disabled is a no-op
    let noop = bridge
        .clear_snippets_json(Some(false))
        .expect("noop clear disabled");
    assert!(noop.contains("\"removed_ids\":[]"), "got {noop}");
    assert!(noop.contains("\"removed_count\":0"), "got {noop}");
    assert!(noop.contains("\"remaining_count\":2"), "got {noop}");
    assert!(noop.contains("\"active_patterns\":2"), "got {noop}");

    // Clear all -> removes id1 & id3 in order, active_patterns drops to 0
    let clear_all = bridge.clear_snippets_json(None).expect("clear all");
    assert!(
        clear_all.contains(&format!("\"removed_ids\":[\"{id1}\",\"{id3}\"]")),
        "got {clear_all}"
    );
    assert!(clear_all.contains("\"removed_count\":2"), "got {clear_all}");
    assert!(
        clear_all.contains("\"remaining_count\":0"),
        "got {clear_all}"
    );
    assert!(
        clear_all.contains("\"active_patterns\":0"),
        "got {clear_all}"
    );
    assert_eq!(bridge.snippet_count(), 0);
    assert_eq!(bridge.active_pattern_count(), 0);
    assert_eq!(bridge.apply_text("my calendly"), "my calendly");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_set_all_active_enabled_json_parity_and_sovereignty() {
    let dir = temp_dir("android_dict_batch_toggle");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open dictionary bridge");

    // Empty store no-op returns zero counts and does not create dictionary.json
    let empty_json = bridge
        .set_all_active_enabled_json(false)
        .expect("empty disable");
    assert!(
        empty_json.contains("\"updated_ids\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"updated_count\":0"),
        "got {empty_json}"
    );
    assert!(empty_json.contains("\"enabled\":false"), "got {empty_json}");
    assert!(
        empty_json.contains("\"active_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"staged_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_rules\":0"),
        "got {empty_json}"
    );
    assert!(!dict_path.exists());

    let a1 = bridge
        .stage_candidate("kuber netes", "Kubernetes")
        .expect("stage a1");
    let a2 = bridge
        .stage_candidate("post gres", "PostgreSQL")
        .expect("stage a2");
    let _staged = bridge
        .stage_candidate("kube ctl", "kubectl")
        .expect("stage s1");
    bridge.approve_staged(&a1).expect("approve a1");
    bridge.approve_staged(&a2).expect("approve a2");
    bridge.set_entry_enabled(&a2, false).expect("disable a2");
    assert_eq!(bridge.active_rule_count(), 1);

    // Disable all active -> only a1 changed; active_rules drops to 0; staged_count stays 1
    let dis_json = bridge
        .set_all_active_enabled_json(false)
        .expect("disable all active");
    assert!(
        dis_json.contains(&format!("\"updated_ids\":[\"{a1}\"]")),
        "got {dis_json}"
    );
    assert!(dis_json.contains("\"updated_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"enabled\":false"), "got {dis_json}");
    assert!(dis_json.contains("\"active_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"staged_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"active_rules\":0"), "got {dis_json}");
    assert_eq!(bridge.apply_text("kuber netes"), "kuber netes");

    // Enable all active -> both a1 and a2 enabled in order; staged remains inactive
    let en_json = bridge
        .set_all_active_enabled_json(true)
        .expect("enable all active");
    assert!(
        en_json.contains(&format!("\"updated_ids\":[\"{a1}\",\"{a2}\"]")),
        "got {en_json}"
    );
    assert!(en_json.contains("\"updated_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"enabled\":true"), "got {en_json}");
    assert!(en_json.contains("\"active_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"staged_count\":1"), "got {en_json}");
    assert!(en_json.contains("\"active_rules\":2"), "got {en_json}");
    assert_eq!(
        bridge.apply_text("kuber netes / post gres / kube ctl"),
        "Kubernetes / PostgreSQL / kube ctl"
    );

    // Repeated enable-all is a no-op
    let noop_json = bridge
        .set_all_active_enabled_json(true)
        .expect("noop enable");
    assert!(noop_json.contains("\"updated_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"updated_count\":0"), "got {noop_json}");
    assert!(noop_json.contains("\"active_rules\":2"), "got {noop_json}");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_clear_entries_json_parity_and_noop_guard() {
    let dir = temp_dir("android_dict_clear_entries");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open dictionary bridge");

    // Empty store no-op returns zero counts and does not create dictionary.json
    let empty_json = bridge.clear_entries_json(None, None).expect("empty clear");
    assert!(
        empty_json.contains("\"removed_ids\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"removed_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"staged_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"remaining_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_rules\":0"),
        "got {empty_json}"
    );
    assert!(!dict_path.exists());

    let a1 = bridge
        .stage_candidate("kuber netes", "Kubernetes")
        .expect("stage a1");
    let a2 = bridge
        .stage_candidate("post gres", "PostgreSQL")
        .expect("stage a2");
    let s1 = bridge
        .stage_candidate("kube ctl", "kubectl")
        .expect("stage s1");
    bridge.approve_staged(&a1).expect("approve a1");
    bridge.approve_staged(&a2).expect("approve a2");
    bridge.set_entry_enabled(&a2, false).expect("disable a2");

    // Clear disabled active entries -> only a2 removed; a1 + s1 remain
    let dis_json = bridge
        .clear_entries_json(
            Some(pellin_core::dictionary::EntryStatus::Active),
            Some(false),
        )
        .expect("clear disabled active");
    assert!(
        dis_json.contains(&format!("\"removed_ids\":[\"{a2}\"]")),
        "got {dis_json}"
    );
    assert!(dis_json.contains("\"removed_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"active_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"staged_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"remaining_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"active_rules\":1"), "got {dis_json}");

    // Clear all -> a1 and s1 removed; live matcher drops to 0 rules
    let all_json = bridge.clear_entries_json(None, None).expect("clear all");
    assert!(
        all_json.contains(&format!("\"removed_ids\":[\"{a1}\",\"{s1}\"]")),
        "got {all_json}"
    );
    assert!(all_json.contains("\"removed_count\":2"), "got {all_json}");
    assert!(all_json.contains("\"active_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"staged_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"remaining_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"active_rules\":0"), "got {all_json}");
    assert_eq!(bridge.apply_text("kuber netes"), "kuber netes");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_bridge_reset_to_defaults_json_parity_and_noop_guard() {
    let dir = temp_dir("android_settings_reset_defaults");
    let settings_path = dir.join("settings.json");
    let mut bridge = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("open settings bridge");

    // Missing/default settings no-op must return reset=false and NOT create settings.json
    let empty_json = bridge
        .reset_to_defaults_json()
        .expect("empty reset_to_defaults_json");
    assert!(empty_json.contains("\"reset\":false"), "got {empty_json}");
    assert!(
        empty_json.contains("\"engine\":\"parakeet-v2\""),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"cleanup_opt_in\":false"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"verbatim_first\":true"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"attached_numbers_only\":true"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"verbatim_apps\":[]"),
        "got {empty_json}"
    );
    assert!(!settings_path.exists());

    // Mutate settings
    bridge
        .set_engine(pellin_android_ffi::engine_bridge::AndroidEngineChoice::CohereTranscribe2Nano)
        .expect("set engine");
    bridge.set_cleanup_opt_in(true).expect("set cleanup");
    bridge
        .set_retention(pellin_common::take_lifecycle::TakeRetentionPolicy {
            max_delivered: 9,
            max_failed: 2,
            max_total_wav_bytes: Some(50_000),
        })
        .expect("set retention");
    assert!(bridge
        .add_verbatim_app("com.example.terminal")
        .expect("add verbatim app"));
    assert!(settings_path.exists());

    // Reset restores factory defaults atomically and returns reset=true
    let reset_json = bridge
        .reset_to_defaults_json()
        .expect("reset_to_defaults_json");
    assert!(reset_json.contains("\"reset\":true"), "got {reset_json}");
    assert!(
        reset_json.contains("\"engine\":\"parakeet-v2\""),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"cleanup_opt_in\":false"),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"verbatim_first\":true"),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"attached_numbers_only\":true"),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"max_delivered\":50"),
        "got {reset_json}"
    );
    assert!(reset_json.contains("\"max_failed\":20"), "got {reset_json}");
    assert!(
        reset_json.contains("\"max_total_wav_bytes\":268435456"),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"verbatim_apps\":[]"),
        "got {reset_json}"
    );
    assert_eq!(
        *bridge.settings(),
        pellin_android_ffi::engine_bridge::AndroidSettings::default()
    );

    // Repeated reset is an idempotent no-op preserving exact disk bytes
    let raw_before = std::fs::read(&settings_path).expect("read settings.json");
    let noop_json = bridge
        .reset_to_defaults_json()
        .expect("noop reset_to_defaults_json");
    assert!(noop_json.contains("\"reset\":false"), "got {noop_json}");
    let raw_after = std::fs::read(&settings_path).expect("re-read settings.json");
    assert_eq!(raw_before, raw_after);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_bridge_clear_verbatim_apps_is_atomic_idempotent_and_preserves_settings() {
    let dir = std::env::temp_dir().join(format!(
        "pellin-android-clear-verbatim-apps-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let settings_path = dir.join("settings.json");

    let mut bridge = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("open");

    // 1. Missing/empty no-op does not create settings.json
    let empty_json = bridge
        .clear_verbatim_apps_json()
        .expect("empty clear_verbatim_apps_json");
    assert!(
        empty_json.contains("\"removed_apps\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"removed_count\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"remaining_count\":0"),
        "got {empty_json}"
    );
    assert!(!settings_path.exists());

    // 2. Customize non-verbatim settings + add custom verbatim packages
    bridge
        .set_engine(pellin_android_ffi::engine_bridge::AndroidEngineChoice::CohereTranscribe2Nano)
        .expect("set_engine");
    bridge.set_cleanup_opt_in(true).expect("set_cleanup_opt_in");
    bridge
        .set_retention(pellin_common::take_lifecycle::TakeRetentionPolicy {
            max_delivered: 12,
            max_failed: 5,
            max_total_wav_bytes: Some(54_321),
        })
        .expect("set_retention");
    assert!(bridge
        .add_verbatim_app("com.example.notes")
        .expect("add_verbatim_app 1"));
    assert!(bridge
        .add_verbatim_app("com.example.mail")
        .expect("add_verbatim_app 2"));
    assert!(bridge.is_verbatim_locked_package("com.example.notes"));
    assert!(bridge.is_verbatim_locked_package("com.openai.chatgpt"));

    // 3. Clear custom verbatim apps while preserving all other settings and built-in AI lock
    let clear_json = bridge
        .clear_verbatim_apps_json()
        .expect("clear_verbatim_apps_json");
    assert!(
        clear_json.contains("\"removed_apps\":[\"com.example.notes\",\"com.example.mail\"]"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"removed_count\":2"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"remaining_count\":0"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"engine\":\"cohere-2-nano\""),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"cleanup_opt_in\":true"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"max_delivered\":12"),
        "got {clear_json}"
    );
    assert!(clear_json.contains("\"max_failed\":5"), "got {clear_json}");
    assert!(
        clear_json.contains("\"max_total_wav_bytes\":54321"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"verbatim_first\":true"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"attached_numbers_only\":true"),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"verbatim_apps\":[]"),
        "got {clear_json}"
    );
    assert!(!bridge.is_verbatim_locked_package("com.example.notes"));
    assert!(bridge.is_verbatim_locked_package("com.openai.chatgpt"));

    // 4. Reload from disk confirms atomic persistence
    let reloaded = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("reload");
    assert!(reloaded.settings().verbatim_apps.is_empty());
    assert!(reloaded.settings().cleanup_opt_in);
    assert_eq!(
        reloaded.settings().engine,
        pellin_android_ffi::engine_bridge::AndroidEngineChoice::CohereTranscribe2Nano
    );

    // 5. Repeat clear is an idempotent no-op preserving exact disk bytes
    let raw_before = std::fs::read(&settings_path).expect("read settings.json");
    let noop_json = bridge
        .clear_verbatim_apps_json()
        .expect("noop clear_verbatim_apps_json");
    assert!(noop_json.contains("\"removed_count\":0"), "got {noop_json}");
    let raw_after = std::fs::read(&settings_path).expect("re-read settings.json");
    assert_eq!(raw_before, raw_after);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_bridge_evaluate_target_package_json_reports_policy_and_guards() {
    let dir = std::env::temp_dir().join(format!(
        "pellin-android-check-target-app-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let settings_path = dir.join("settings.json");

    let mut bridge = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("open");
    bridge.set_cleanup_opt_in(true).expect("set_cleanup_opt_in");
    assert!(bridge
        .add_verbatim_app("com.example.notes")
        .expect("add_verbatim_app"));

    // 1. Built-in AI package -> ai_assistant, verbatim_locked=true, effective_cleanup=false
    let ai_json = bridge
        .evaluate_target_package_json("com.openai.chatgpt")
        .expect("evaluate ai");
    assert!(
        ai_json.contains("\"app_class\":\"ai_assistant\""),
        "got {ai_json}"
    );
    assert!(
        ai_json.contains("\"normalized_app_id\":\"com.openai.chatgpt\""),
        "got {ai_json}"
    );
    assert!(
        ai_json.contains("\"is_builtin_ai_app\":true"),
        "got {ai_json}"
    );
    assert!(
        ai_json.contains("\"matched_custom_verbatim_app\":null"),
        "got {ai_json}"
    );
    assert!(
        ai_json.contains("\"verbatim_locked\":true"),
        "got {ai_json}"
    );
    assert!(ai_json.contains("\"cleanup_opt_in\":true"), "got {ai_json}");
    assert!(
        ai_json.contains("\"effective_cleanup\":false"),
        "got {ai_json}"
    );
    assert!(ai_json.contains("\"verbatim_first\":true"), "got {ai_json}");
    assert!(
        ai_json.contains("\"attached_numbers_only\":true"),
        "got {ai_json}"
    );

    // 2. Custom verbatim package -> standard, matched_custom_verbatim_app="com.example.notes", effective_cleanup=false
    let custom_json = bridge
        .evaluate_target_package_json("com.example.notes")
        .expect("evaluate custom");
    assert!(
        custom_json.contains("\"app_class\":\"standard\""),
        "got {custom_json}"
    );
    assert!(
        custom_json.contains("\"is_builtin_ai_app\":false"),
        "got {custom_json}"
    );
    assert!(
        custom_json.contains("\"matched_custom_verbatim_app\":\"com.example.notes\""),
        "got {custom_json}"
    );
    assert!(
        custom_json.contains("\"verbatim_locked\":true"),
        "got {custom_json}"
    );
    assert!(
        custom_json.contains("\"effective_cleanup\":false"),
        "got {custom_json}"
    );

    // 3. Standard unlocked package -> effective_cleanup=true
    let std_json = bridge
        .evaluate_target_package_json("com.example.mail")
        .expect("evaluate standard");
    assert!(
        std_json.contains("\"verbatim_locked\":false"),
        "got {std_json}"
    );
    assert!(
        std_json.contains("\"effective_cleanup\":true"),
        "got {std_json}"
    );

    // 4. Invalid/blank package rejected
    assert!(bridge.evaluate_target_package_json("   ").is_err());
    assert!(bridge.evaluate_target_package_json("bad\nid").is_err());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_dictionary_bridge_stats_json_reports_counts_and_matches_live_rules() {
    let dir = temp_dir("android_dict_stats");
    let dict_path = dir.join("dictionary.json");
    let mut bridge =
        pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
            .expect("open dictionary bridge");

    // 1. Empty store returns all-zero counts without creating dictionary.json
    let empty_json = bridge.stats_json().expect("empty stats_json");
    assert!(
        empty_json.contains("\"total_entries\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_rules\":0"),
        "got {empty_json}"
    );
    assert!(!dict_path.exists());

    // 2. Seed mixed active (enabled + disabled), imported, and staged suggested entries
    let id1 = bridge
        .stage_candidate("kuber netties", "Kubernetes")
        .expect("stage 1");
    let id2 = bridge
        .stage_candidate("post gres", "PostgreSQL")
        .expect("stage 2");
    bridge.approve_staged(&id1).expect("approve 1");
    bridge.approve_staged(&id2).expect("approve 2");
    bridge.set_entry_enabled(&id2, false).expect("disable 2");
    let imported = bridge
        .import_corrections_txt("graph ql -> GraphQL\n")
        .expect("import");
    assert_eq!(imported, 1);
    let _ = bridge
        .record_user_edit_json("open claud", "open Claude")
        .expect("record edit");

    let stats = bridge.stats();
    assert_eq!(stats.total_entries, 4);
    assert_eq!(stats.active_entries, 3);
    assert_eq!(stats.active_enabled_entries, 2);
    assert_eq!(stats.active_disabled_entries, 1);
    assert_eq!(stats.staged_entries, 1);
    assert_eq!(stats.manual_entries, 2);
    assert_eq!(stats.imported_entries, 1);
    assert_eq!(stats.suggested_entries, 1);
    assert_eq!(stats.active_rules, 2);
    assert_eq!(stats.active_rules, bridge.active_rule_count());

    let json = bridge.stats_json().expect("stats_json");
    assert!(json.contains("\"total_entries\":4"), "got {json}");
    assert!(json.contains("\"active_entries\":3"), "got {json}");
    assert!(json.contains("\"active_enabled_entries\":2"), "got {json}");
    assert!(json.contains("\"active_disabled_entries\":1"), "got {json}");
    assert!(json.contains("\"staged_entries\":1"), "got {json}");
    assert!(json.contains("\"manual_entries\":2"), "got {json}");
    assert!(json.contains("\"imported_entries\":1"), "got {json}");
    assert!(json.contains("\"suggested_entries\":1"), "got {json}");
    assert!(json.contains("\"active_rules\":2"), "got {json}");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_snippets_bridge_stats_json_reports_counts_and_matches_live_patterns() {
    let dir = temp_dir("android_snippets_stats");
    let snip_path = dir.join("snippets.json");
    let mut bridge = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open snippets bridge");

    // 1. Empty store returns exact all-zero 6-key JSON without creating snippets.json
    let empty_json = bridge.stats_json().expect("empty stats_json");
    assert_eq!(
        empty_json,
        "{\"total_snippets\":0,\"enabled_snippets\":0,\"disabled_snippets\":0,\"active_patterns\":0,\"multiline_snippets\":0,\"total_expansion_bytes\":0}"
    );
    assert!(!snip_path.exists());

    // 2. Seed enabled single-line + disabled multi-line + enabled multi-line snippets
    let _id1 = bridge
        .add_snippet("my calendly", "https://cal.com/joel")
        .expect("add 1");
    let id2 = bridge
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add 2");
    let _id3 = bridge
        .add_snippet("office addr", "123 Main St\nSuite 400")
        .expect("add 3");
    bridge.set_enabled(&id2, false).expect("disable 2");

    let stats = bridge.stats();
    assert_eq!(stats.total_snippets, 3);
    assert_eq!(stats.enabled_snippets, 2);
    assert_eq!(stats.disabled_snippets, 1);
    assert_eq!(stats.active_patterns, 2);
    assert_eq!(stats.multiline_snippets, 2);
    assert_eq!(stats.total_expansion_bytes, 51);
    assert_eq!(stats.active_patterns, bridge.active_pattern_count());

    let json = bridge.stats_json().expect("stats_json");
    assert_eq!(
        json,
        "{\"total_snippets\":3,\"enabled_snippets\":2,\"disabled_snippets\":1,\"active_patterns\":2,\"multiline_snippets\":2,\"total_expansion_bytes\":51}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_trace_postprocess_json_matches_stages_and_policy_parity() {
    let dir = temp_dir("android_trace_postprocess");
    let takes_dir = dir.join("takes");
    let settings_path = dir.join("settings.json");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    let takes = pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&takes_dir)
        .expect("open takes bridge");
    let mut settings =
        pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
            .expect("open settings bridge");
    settings.set_cleanup_opt_in(true).expect("enable cleanup");
    settings
        .add_verbatim_app("md.obsidian")
        .expect("add custom verbatim app");

    let mut dict = pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
        .expect("open dict bridge");
    let word_id = dict
        .stage_candidate("pell in", "Pellin")
        .expect("stage word");
    dict.approve_staged(&word_id).expect("approve word");

    let mut snips = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open snippets bridge");
    snips
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add snippet");

    // 1. Standard Android app: all 3 stages execute
    let trace = takes.trace_postprocess(
        "um open pell in repo",
        "com.slack",
        &settings,
        &dict,
        &snips,
    );
    assert!(trace.cleanup_applied);
    assert!(trace.cleanup_changed);
    assert!(trace.dictionary_changed);
    assert_eq!(trace.after_cleanup, "Open pell in repo.");
    assert_eq!(trace.after_dictionary, "Open Pellin repo.");
    assert_eq!(trace.text, "Open https://github.com/joenayer/pellin.");
    assert_eq!(trace.snippets_expanded, 1);
    assert_eq!(trace.active_rules, 1);
    assert_eq!(trace.active_snippets, 1);

    let json = takes
        .trace_postprocess_json(
            "um open pell in repo",
            "com.slack",
            &settings,
            &dict,
            &snips,
        )
        .expect("trace_postprocess_json");
    assert_eq!(
        json,
        "{\"raw\":\"um open pell in repo\",\"after_cleanup\":\"Open pell in repo.\",\"after_dictionary\":\"Open Pellin repo.\",\"text\":\"Open https://github.com/joenayer/pellin.\",\"cleanup_applied\":true,\"cleanup_changed\":true,\"dictionary_changed\":true,\"snippets_expanded\":1,\"active_rules\":1,\"active_snippets\":1,\"policy\":{\"app_class\":\"standard\",\"normalized_app_id\":\"com.slack\",\"is_builtin_ai_app\":false,\"matched_custom_verbatim_app\":null,\"verbatim_locked\":false,\"cleanup_opt_in\":true,\"effective_cleanup\":true}}"
    );

    // 2. Custom verbatim Android app: cleanup blocked, dictionary + snippets active
    let custom_json = takes
        .trace_postprocess_json(
            "um open pell in repo",
            "MD.OBSIDIAN",
            &settings,
            &dict,
            &snips,
        )
        .expect("custom verbatim trace json");
    assert_eq!(
        custom_json,
        "{\"raw\":\"um open pell in repo\",\"after_cleanup\":\"um open pell in repo\",\"after_dictionary\":\"um open Pellin repo\",\"text\":\"um open https://github.com/joenayer/pellin\",\"cleanup_applied\":false,\"cleanup_changed\":false,\"dictionary_changed\":true,\"snippets_expanded\":1,\"active_rules\":1,\"active_snippets\":1,\"policy\":{\"app_class\":\"standard\",\"normalized_app_id\":\"md.obsidian\",\"is_builtin_ai_app\":false,\"matched_custom_verbatim_app\":\"md.obsidian\",\"verbatim_locked\":true,\"cleanup_opt_in\":true,\"effective_cleanup\":false}}"
    );

    // 3. Built-in AI app (ChatGPT Android): cleanup unconditionally blocked
    let ai_trace = takes.trace_postprocess(
        "um open pell in repo",
        "com.openai.chatgpt",
        &settings,
        &dict,
        &snips,
    );
    assert!(ai_trace.policy.is_builtin_ai_app);
    assert!(ai_trace.policy.verbatim_locked);
    assert!(!ai_trace.cleanup_applied);
    assert_eq!(ai_trace.text, "um open https://github.com/joenayer/pellin");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_bridge_verbatim_apps_inventory_json_matches_schema_order() {
    let dir = temp_dir("android_verbatim_apps_inventory");
    let settings_path = dir.join("settings.json");
    let mut bridge = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("load_or_default");

    let empty = bridge.verbatim_apps_inventory();
    assert_eq!(empty.total_builtin_rules, 48);
    assert_eq!(empty.total_custom_apps, 0);
    assert!(!settings_path.exists());

    assert!(bridge
        .add_verbatim_app("Obsidian.exe")
        .expect("add obsidian"));
    assert!(bridge.add_verbatim_app("com.termux").expect("add termux"));
    let json = bridge
        .verbatim_apps_inventory_json()
        .expect("verbatim_apps_inventory_json");

    // Verify exact 8-key schema order
    let expected_keys = [
        "\"builtin_desktop_app_ids\":[",
        "\"builtin_android_packages\":[",
        "\"builtin_title_phrases\":[",
        "\"builtin_title_exact_segments\":[",
        "\"custom_verbatim_apps\":[\"obsidian\",\"com.termux\"]",
        "\"total_builtin_rules\":48",
        "\"total_custom_apps\":2",
        "\"max_custom_apps\":256}",
    ];
    let mut last_pos = 0usize;
    for key in expected_keys {
        let pos = json
            .find(key)
            .unwrap_or_else(|| panic!("missing key {key} in {json}"));
        assert!(pos >= last_pos, "key {key} out of order in {json}");
        last_pos = pos + key.len();
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_settings_bridge_export_and_import_verbatim_apps_txt_json_parity() {
    let dir = temp_dir("android_verbatim_apps_io");
    let settings_path = dir.join("settings.json");
    let mut bridge = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("open");

    // Empty export & no-op import must not create settings file
    assert_eq!(bridge.export_verbatim_apps_txt(), "");
    let noop_json = bridge
        .import_verbatim_apps_txt_json("# comment only\n\n")
        .expect("noop import json");
    assert_eq!(
        noop_json,
        "{\"added\":0,\"skipped_duplicates\":0,\"skipped_invalid\":0,\"skipped_over_cap\":0,\"total_custom_apps\":0,\"max_custom_apps\":256}"
    );
    assert!(!settings_path.exists());

    // Populated import persists atomically and returns exact 6-key JSON
    let json = bridge
        .import_verbatim_apps_txt_json("Obsidian.exe\ncom.termux\nobsidian\nbad\x07app\n")
        .expect("import json");
    assert_eq!(
        json,
        "{\"added\":2,\"skipped_duplicates\":1,\"skipped_invalid\":1,\"skipped_over_cap\":0,\"total_custom_apps\":2,\"max_custom_apps\":256}"
    );
    assert!(settings_path.exists());
    assert_eq!(bridge.export_verbatim_apps_txt(), "obsidian\ncom.termux\n");

    // Reopen from disk confirms persistence
    let reopened = pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
        .expect("reopen");
    assert_eq!(
        reopened.export_verbatim_apps_txt(),
        "obsidian\ncom.termux\n"
    );

    // Oversized (>64 KiB) raw_txt is rejected with InvalidInput
    let oversized =
        "a".repeat((pellin_core::target_app::MAX_VERBATIM_APPS_IMPORT_BYTES as usize) + 1);
    let err = bridge
        .import_verbatim_apps_txt(&oversized)
        .expect_err("oversized import must fail");
    assert_eq!(err.kind(), std::io::ErrorKind::InvalidInput);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn android_take_bridge_workspace_diagnostics_json_matches_schema_order() {
    let dir = temp_dir("android_workspace_diagnostics");
    let models_dir = dir.join("models");
    let takes_dir = dir.join("takes");
    let settings_path = dir.join("settings.json");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    let takes =
        pellin_android_ffi::take_bridge::AndroidTakeBridge::open(&takes_dir).expect("open takes");
    let mut settings =
        pellin_android_ffi::engine_bridge::AndroidSettingsBridge::open(&settings_path)
            .expect("open settings");
    let mut dict = pellin_android_ffi::dictionary_bridge::AndroidDictionaryBridge::open(&dict_path)
        .expect("open dict");
    let mut snips = pellin_android_ffi::snippets_bridge::AndroidSnippetsBridge::open(&snip_path)
        .expect("open snips");

    assert!(settings
        .add_verbatim_app("md.obsidian")
        .expect("add verbatim app"));
    let word_id = dict
        .stage_candidate("pell in", "Pellin")
        .expect("stage word");
    dict.approve_staged(&word_id).expect("approve word");
    snips
        .add_snippet("my repo", "https://github.com/joenayer/pellin")
        .expect("add snippet");

    let json = takes
        .workspace_diagnostics_json(&models_dir, &settings, &dict, &snips)
        .expect("workspace_diagnostics_json");
    assert_eq!(
        json,
        "{\"ready_to_dictate\":false,\"selected_engine\":\"parakeet-v2\",\"selected_engine_installed\":false,\"installed_engines\":0,\"total_engines\":3,\"cleanup_opt_in\":false,\"verbatim_first\":true,\"attached_numbers_only\":true,\"builtin_verbatim_rules\":48,\"custom_verbatim_apps\":1,\"total_word_entries\":1,\"active_word_rules\":1,\"staged_word_suggestions\":0,\"total_snippets\":1,\"active_snippet_patterns\":1,\"total_takes\":0,\"orphaned_takes\":0,\"failed_takes\":0,\"total_take_bytes\":0}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}
