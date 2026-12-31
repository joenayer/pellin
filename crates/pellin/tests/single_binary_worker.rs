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

struct VecPasteSink(Vec<String>);

impl pellin_ui::pipeline::PasteSink for VecPasteSink {
    fn paste(&mut self, text: &str) -> std::io::Result<()> {
        self.0.push(text.to_string());
        Ok(())
    }
}

#[test]
fn dictation_pipeline_end_to_end_with_real_self_spawned_worker() {
    use std::sync::Arc;

    use pellin_ui::app::AppViewModel;
    use pellin_ui::pipeline::{
        CapturedAudio, DictationOutcome, DictationPipeline, SupervisorDecodeExecutor,
    };
    use pellin_ui::platform::HeadlessSurfaceAdapter;
    use pellin_ui::sheets::{AsrEngineChoice, SettingsModel};

    let dir = unique_temp_dir("pipeline-e2e");
    let takes_dir = dir.join("takes");
    let dict_path = dir.join("dictionary.json");
    let settings_path = dir.join("settings.json");

    let live_dict = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).unwrap());
    let mut app = AppViewModel::new(&dict_path, Arc::clone(&live_dict)).unwrap();
    let staged_id = app
        .my_words_mut()
        .stage_candidate("pellin", "Pellin", false, true)
        .unwrap();
    app.my_words_mut().approve_staged(&staged_id).unwrap();

    // Persist and reload settings with Cohere engine selected.
    app.settings_mut()
        .set_engine(AsrEngineChoice::CohereTranscribe2Nano);
    app.settings().save_atomic(&settings_path).unwrap();
    let reloaded_settings = SettingsModel::load_or_default(&settings_path).unwrap();
    assert_eq!(
        reloaded_settings.engine,
        AsrEngineChoice::CohereTranscribe2Nano
    );
    assert!(reloaded_settings.verbatim_first());

    let crash_marker = dir.join("pipeline_crash_once.flag");
    let store_for_pipeline = TakeStore::new(&takes_dir).unwrap();
    // Use an equivalent non-canonical path (with `..`) to verify canonicalized dir matching.
    let non_canonical_takes = takes_dir.join("..").join("takes");
    let store_for_supervisor = TakeStore::new(&non_canonical_takes).unwrap();

    let mut sup = Supervisor::new(
        store_for_supervisor,
        pellin_bin(),
        vec![
            "--test-crash-once-marker".to_string(),
            crash_marker.to_string_lossy().to_string(),
            "--test-mock-decode-text".to_string(),
            "hello pellin desktop".to_string(),
        ],
        1,
    );

    let mut pipeline = DictationPipeline::new(app, store_for_pipeline);
    let mut adapter = HeadlessSurfaceAdapter::default();
    let mut paster = VecPasteSink(Vec::new());
    let mut decoder = SupervisorDecodeExecutor::new(&mut sup);

    let samples = vec![800_i16; 320];
    let outcome = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "e2e-take-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder,
            &mut paster,
            &mut adapter,
        )
        .unwrap();

    assert!(
        crash_marker.exists(),
        "real worker must have crashed once and auto-recovered"
    );
    assert_eq!(
        outcome,
        DictationOutcome::Pasted {
            take_id: "e2e-take-1".to_string(),
            raw_text: "hello pellin desktop".to_string(),
            delivered_text: "hello Pellin desktop".to_string(),
            cleanup_eligible: false,
        }
    );
    assert_eq!(paster.0, vec!["hello Pellin desktop".to_string()]);
    assert_eq!(pipeline.app().past_dictations().rows().len(), 1);

    // Distinct TakeStore directory is rejected cleanly and resets capsule from Working.
    let other_takes = TakeStore::new(dir.join("other-takes")).unwrap();
    let mut mismatched_sup = Supervisor::new(other_takes, pellin_bin(), vec![], 0);
    let mut mismatched_decoder = SupervisorDecodeExecutor::new(&mut mismatched_sup);
    let mismatch_err = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "e2e-mismatch",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut mismatched_decoder,
            &mut paster,
            &mut adapter,
        )
        .unwrap_err();
    assert_eq!(mismatch_err.kind(), std::io::ErrorKind::InvalidInput);
    assert!(matches!(
        pipeline.app().capsule().phase(),
        pellin_ui::capsule::CapsulePhase::RecoverableFailure { take_id, .. }
            if take_id == "e2e-mismatch"
    ));

    sup.shutdown_worker().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}
