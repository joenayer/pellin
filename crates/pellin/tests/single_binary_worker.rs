use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use pellin_common::supervisor::{Supervisor, WorkerHandle};
use pellin_common::take_lifecycle::{TakeStatus, TakeStore};
use pellin_core::dictionary::{DictionaryStore, EntryStatus, LiveDictionary};

static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

fn unique_temp_dir(label: &str) -> PathBuf {
    let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "pellin-bin-s2-{label}-{}-{seq}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn pellin_bin() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_pellin"))
}

#[test]
fn single_binary_self_spawns_worker_and_exits_cleanly_on_stdin_eof() {
    let mut worker = WorkerHandle::spawn_exe(&pellin_bin(), &[]).unwrap();
    assert_ne!(worker.pid(), std::process::id());
    assert_eq!(worker.ping(42).unwrap(), 42);

    // Dropping stdin without Shutdown must trigger clean stdin-EOF exit.
    worker.close_stdin();
    let status = worker.wait_exit().unwrap();
    assert!(
        status.success(),
        "worker must exit cleanly on stdin EOF, got: {status}"
    );
}

#[test]
fn mid_decode_worker_crash_preserves_audio_respawns_and_delivers_with_dictionary() {
    let dir = unique_temp_dir("crash-recover");
    let takes_dir = dir.join("takes");
    let crash_marker = dir.join("crashed_once.flag");

    let store = TakeStore::new(&takes_dir).unwrap();
    store.begin_recording("take-crash-1").unwrap();
    let wav_bytes = b"RIFF\x24\x00\x00\x00WAVEfmt mock-pcm-audio";
    let committed = store.commit_audio("take-crash-1", wav_bytes).unwrap();
    assert_eq!(committed.status, TakeStatus::PendingDecode);

    let mut dict_store = DictionaryStore::new();
    dict_store.import_corrections_txt("Shopify\nCPG\n", EntryStatus::Active);
    let live_dict = LiveDictionary::try_new(&dict_store).unwrap();

    let mut sup = Supervisor::new(
        store,
        pellin_bin(),
        vec![
            "--test-crash-once-marker".to_string(),
            crash_marker.to_string_lossy().to_string(),
            "--test-mock-decode-text".to_string(),
            "check shopify and cpg".to_string(),
        ],
        1,
    );

    let first_pid = sup.ensure_worker().unwrap();
    let result = sup
        .decode_with_recovery("take-crash-1", None, |raw| live_dict.apply(raw))
        .unwrap();

    assert!(crash_marker.exists(), "first worker must have crashed once");
    assert_eq!(result.status, TakeStatus::Delivered);
    assert_eq!(result.attempts, 2);
    assert_eq!(result.raw_text.as_deref(), Some("check shopify and cpg"));
    assert_eq!(
        result.delivered_text.as_deref(),
        Some("check Shopify and CPG")
    );
    assert_eq!(std::fs::read(&result.wav_path).unwrap(), wav_bytes);

    let second_pid = sup.ensure_worker().unwrap();
    assert_ne!(
        first_pid, second_pid,
        "supervisor must respawn a fresh worker PID after mid-decode crash"
    );

    sup.shutdown_worker().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn exhausted_retries_leave_take_orphaned_with_intact_audio_for_try_again() {
    let dir = unique_temp_dir("orphan-surface");
    let takes_dir = dir.join("takes");

    let store = TakeStore::new(&takes_dir).unwrap();
    store.begin_recording("take-orphan-1").unwrap();
    let wav_bytes = b"RIFF\x24\x00\x00\x00WAVEfmt intact-audio";
    store.commit_audio("take-orphan-1", wav_bytes).unwrap();

    let mut sup = Supervisor::new(
        store,
        pellin_bin(),
        vec!["--test-crash-always".to_string()],
        1,
    );

    let result = sup
        .decode_with_recovery("take-orphan-1", None, |raw| raw.to_string())
        .unwrap();
    assert_eq!(result.status, TakeStatus::Orphaned);
    assert_eq!(result.attempts, 2);
    assert!(result.last_error.is_some());
    assert_eq!(std::fs::read(&result.wav_path).unwrap(), wav_bytes);

    let orphaned = sup.store().list_orphaned().unwrap();
    assert_eq!(orphaned.len(), 1);
    assert_eq!(orphaned[0].take_id, "take-orphan-1");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn list_engines_cli_reports_installed_and_missing_packs() {
    let dir = unique_temp_dir("list-engines");
    let special = dir.join("models with spaces");
    let cohere_dir = special.join("cohere-transcribe-2.0-nano-int8");
    std::fs::create_dir_all(&cohere_dir).unwrap();
    std::fs::write(cohere_dir.join("cohere-encoder.int8.onnx"), b"enc").unwrap();
    std::fs::write(cohere_dir.join("cohere-decoder.int8.onnx"), b"dec").unwrap();
    std::fs::write(cohere_dir.join("tokens.txt"), b"<unk> 0\n").unwrap();

    let models_eq = format!("--models-dir={}", special.display());
    let out = std::process::Command::new(pellin_bin())
        .args(["--list-engines", &models_eq])
        .output()
        .expect("run pellin --list-engines");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let stdout = String::from_utf8(out.stdout).unwrap();
    let trimmed = stdout.trim();
    assert!(
        trimmed.starts_with('[') && trimmed.ends_with(']'),
        "stdout: {trimmed}"
    );
    assert!(
        trimmed.contains("\"engine\":\"cohere-2-nano\""),
        "stdout: {trimmed}"
    );
    assert!(trimmed.contains("\"installed\":true"), "stdout: {trimmed}");
    assert!(
        trimmed.contains("\"engine\":\"parakeet-v2\""),
        "stdout: {trimmed}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn real_worker_validates_wav_and_reports_missing_model_files_while_staying_alive() {
    let dir = unique_temp_dir("real-worker");
    let models_dir = dir.join("models");
    std::fs::create_dir_all(&models_dir).unwrap();

    let valid_wav = dir.join("valid_16k.wav");
    let pcm_bytes = pellin_core::wav::encode_pcm16_mono_wav(16_000, &[0i16; 1600]);
    std::fs::write(&valid_wav, &pcm_bytes).unwrap();

    let wrong_rate_wav = dir.join("rate_44100.wav");
    let bad_rate_bytes = pellin_core::wav::encode_pcm16_mono_wav(44_100, &[0i16; 1600]);
    std::fs::write(&wrong_rate_wav, &bad_rate_bytes).unwrap();

    let models_arg = models_dir.to_string_lossy().to_string();
    let mut worker =
        WorkerHandle::spawn_exe(&pellin_bin(), &["--models-dir", &models_arg]).unwrap();

    // Wrong sample rate rejected before model load; worker stays alive.
    let resp_rate = worker
        .decode_take("t-rate", &wrong_rate_wav, Some("cohere-2-nano".into()))
        .unwrap();
    match resp_rate {
        pellin_common::worker_ipc::WorkerResponse::DecodeError { take_id, message } => {
            assert_eq!(take_id, "t-rate");
            assert!(
                message.contains("16000"),
                "expected 16000 Hz requirement in: {message}"
            );
        }
        other => panic!("expected DecodeError for 44100 Hz wav, got {other:?}"),
    }

    // Valid 16 kHz WAV with missing Cohere model files reports exact missing file name.
    let resp_missing = worker
        .decode_take("t-missing", &valid_wav, Some("cohere-2-nano".into()))
        .unwrap();
    match resp_missing {
        pellin_common::worker_ipc::WorkerResponse::DecodeError { take_id, message } => {
            assert_eq!(take_id, "t-missing");
            assert!(
                message.contains("cohere-encoder.int8.onnx"),
                "expected missing cohere model filename in: {message}"
            );
        }
        other => panic!("expected DecodeError for missing model, got {other:?}"),
    }

    // Worker must still be healthy and answer Ping + Shutdown.
    assert_eq!(worker.ping(99).unwrap(), 99);
    worker.shutdown().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}
