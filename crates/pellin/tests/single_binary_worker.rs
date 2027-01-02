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

#[test]
fn cli_take_stats_and_prune_takes_json_respect_settings_and_missing_dir() {
    let dir = unique_temp_dir("cli_take_retention");
    let missing_takes = dir.join("does-not-exist-takes");

    // 1) --take-stats on a non-existent directory succeeds with zeroed stats and does NOT create it.
    let out_missing = std::process::Command::new(pellin_bin())
        .args(["--take-stats", "--takes-dir"])
        .arg(&missing_takes)
        .output()
        .expect("run --take-stats on missing dir");
    assert!(
        out_missing.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_missing.stderr)
    );
    let missing_stdout = String::from_utf8_lossy(&out_missing.stdout);
    assert!(missing_stdout.contains(r#""total_takes":0"#));
    assert!(missing_stdout.contains(r#""total_bytes":0"#));
    assert!(
        !missing_takes.exists(),
        "--take-stats must not create missing takes directory"
    );

    // 1b) --prune-takes on a non-existent directory succeeds with an empty report and does NOT create it.
    let out_prune_missing = std::process::Command::new(pellin_bin())
        .args(["--prune-takes", "--takes-dir"])
        .arg(&missing_takes)
        .output()
        .expect("run --prune-takes on missing dir");
    assert!(
        out_prune_missing.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_prune_missing.stderr)
    );
    let prune_missing_stdout = String::from_utf8_lossy(&out_prune_missing.stdout);
    assert!(prune_missing_stdout.contains(r#""deleted_take_ids":[]"#));
    assert!(prune_missing_stdout.contains(r#""reclaimed_bytes":0"#));
    assert!(prune_missing_stdout.contains(r#""preserved_orphaned":0"#));
    assert!(prune_missing_stdout.contains(r#""preserved_active":0"#));
    assert!(
        !missing_takes.exists(),
        "--prune-takes must not create missing takes directory"
    );

    // 2) Populate 3 delivered takes + 1 orphaned take and a custom settings.json (max_delivered = 1).
    let takes_dir = dir.join("takes");
    let store = TakeStore::new(&takes_dir).unwrap();
    let mut wav = vec![0u8; 200];
    wav[0..4].copy_from_slice(b"RIFF");
    wav[8..12].copy_from_slice(b"WAVE");

    for id in ["cli-d1", "cli-d2", "cli-d3"] {
        store.begin_recording(id).unwrap();
        store.commit_audio(id, &wav).unwrap();
        store.mark_delivered(id, "hi".into(), "Hi.".into()).unwrap();
    }
    store.begin_recording("cli-orphan").unwrap();
    store.commit_audio("cli-orphan", &wav).unwrap();
    store
        .mark_orphaned("cli-orphan", "worker crash".into())
        .unwrap();

    // 2b) PELLIN_TAKES_DIR env fallback works when --takes-dir is omitted.
    let out_env = std::process::Command::new(pellin_bin())
        .arg("--take-stats")
        .env("PELLIN_TAKES_DIR", &takes_dir)
        .output()
        .expect("run --take-stats via PELLIN_TAKES_DIR");
    assert!(out_env.status.success());
    let env_stdout = String::from_utf8_lossy(&out_env.stdout);
    assert!(env_stdout.contains(r#""total_takes":4"#));
    assert!(env_stdout.contains(r#""total_wav_bytes":800"#));

    let out_before = std::process::Command::new(pellin_bin())
        .args(["--take-stats", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --take-stats");
    assert!(out_before.status.success());
    let before_stdout = String::from_utf8_lossy(&out_before.stdout);
    assert!(before_stdout.contains(r#""total_takes":4"#));
    assert!(before_stdout.contains(r#""delivered_takes":3"#));
    assert!(before_stdout.contains(r#""orphaned_takes":1"#));
    assert!(before_stdout.contains(r#""total_wav_bytes":800"#));

    let settings_path = dir.join("settings.json");
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    settings.set_retention(pellin_common::take_lifecycle::TakeRetentionPolicy {
        max_delivered: 1,
        max_failed: 5,
        max_total_wav_bytes: None,
    });
    settings.save_atomic(&settings_path).unwrap();

    // 2c) Fail-fast checks: missing flag values, unknown flags, --settings on --take-stats,
    // missing --settings file, corrupt --settings file, and non-directory --takes-dir.
    let missing_settings = dir.join("does-not-exist-settings.json");
    let corrupt_settings = dir.join("corrupt-settings.json");
    std::fs::write(&corrupt_settings, b"{not valid json").unwrap();
    let regular_file = dir.join("not-a-dir");
    std::fs::write(&regular_file, b"hello").unwrap();

    let failing_invocations: Vec<Vec<std::ffi::OsString>> = vec![
        vec!["--prune-takes".into(), "--takes-dir".into()],
        vec!["--prune-takes".into(), "--takes-dir=".into()],
        vec!["--prune-takes".into(), "--settings".into()],
        vec!["--take-stats".into(), "--unknown-flag".into()],
        vec![
            "--take-stats".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
            "--settings".into(),
            settings_path.as_os_str().to_os_string(),
        ],
        vec![
            "--prune-takes".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
            "--settings".into(),
            missing_settings.as_os_str().to_os_string(),
        ],
        vec![
            "--prune-takes".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
            "--settings".into(),
            corrupt_settings.as_os_str().to_os_string(),
        ],
        vec![
            "--take-stats".into(),
            "--takes-dir".into(),
            regular_file.as_os_str().to_os_string(),
        ],
        vec![
            "--prune-takes".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
            "--settings".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
    ];
    #[cfg(unix)]
    let failing_invocations = {
        let mut list = failing_invocations;
        let takes_symlink = dir.join("takes-symlink");
        std::os::unix::fs::symlink(&takes_dir, &takes_symlink).expect("create takes symlink");
        let settings_symlink = dir.join("settings-symlink.json");
        std::os::unix::fs::symlink(&settings_path, &settings_symlink)
            .expect("create settings symlink");
        list.push(vec![
            "--take-stats".into(),
            "--takes-dir".into(),
            takes_symlink.as_os_str().to_os_string(),
        ]);
        list.push(vec![
            "--prune-takes".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
            "--settings".into(),
            settings_symlink.as_os_str().to_os_string(),
        ]);
        list
    };
    for args in failing_invocations {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing CLI invocation");
        assert!(
            !out.status.success(),
            "expected non-zero exit for args={args:?}, stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        assert!(
            !out.stderr.is_empty(),
            "expected non-empty stderr for args={args:?}"
        );
    }

    // 3) --prune-takes with --settings evicts 2 delivered takes while preserving the orphan.
    let out_prune = std::process::Command::new(pellin_bin())
        .args(["--prune-takes", "--takes-dir"])
        .arg(&takes_dir)
        .arg("--settings")
        .arg(&settings_path)
        .output()
        .expect("run --prune-takes");
    assert!(
        out_prune.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_prune.stderr)
    );
    let prune_stdout = String::from_utf8_lossy(&out_prune.stdout);
    assert!(prune_stdout.contains(r#""preserved_orphaned":1"#));
    assert!(prune_stdout.contains(r#""preserved_active":0"#));
    assert!(
        !prune_stdout.contains("cli-orphan"),
        "orphan must not appear in deleted_take_ids: {prune_stdout}"
    );
    let deleted_start = prune_stdout
        .find(r#""deleted_take_ids":["#)
        .expect("deleted_take_ids key")
        + r#""deleted_take_ids":["#.len();
    let deleted_end = prune_stdout[deleted_start..]
        .find(']')
        .expect("closing bracket")
        + deleted_start;
    let deleted_slice = &prune_stdout[deleted_start..deleted_end];
    let deleted_count = deleted_slice.split(',').filter(|s| !s.is_empty()).count();
    assert_eq!(
        deleted_count, 2,
        "expected exactly 2 evicted delivered takes, got: {deleted_slice}"
    );
    let reclaimed_start = prune_stdout
        .find(r#""reclaimed_bytes":"#)
        .expect("reclaimed_bytes key")
        + r#""reclaimed_bytes":"#.len();
    let reclaimed_end = prune_stdout[reclaimed_start..]
        .find(',')
        .expect("comma after reclaimed_bytes")
        + reclaimed_start;
    let reclaimed: u64 = prune_stdout[reclaimed_start..reclaimed_end]
        .parse()
        .expect("parse reclaimed_bytes");
    assert!(
        reclaimed >= 400,
        "expected >= 400 reclaimed bytes for 2x200B WAV + metadata, got {reclaimed}"
    );

    let out_after = std::process::Command::new(pellin_bin())
        .args(["--take-stats", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --take-stats after prune");
    assert!(out_after.status.success());
    let after_stdout = String::from_utf8_lossy(&out_after.stdout);
    assert!(after_stdout.contains(r#""total_takes":2"#));
    assert!(after_stdout.contains(r#""delivered_takes":1"#));
    assert!(after_stdout.contains(r#""orphaned_takes":1"#));
    assert!(after_stdout.contains(r#""total_wav_bytes":400"#));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_list_takes_and_delete_take_json_and_error_guards() {
    let dir = unique_temp_dir("cli_list_delete_takes");
    let missing_takes = dir.join("missing-takes");

    // 1) --list-takes on a missing directory returns [] without creating it.
    let out_missing = std::process::Command::new(pellin_bin())
        .args(["--list-takes", "--takes-dir"])
        .arg(&missing_takes)
        .output()
        .expect("run --list-takes on missing dir");
    assert!(
        out_missing.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_missing.stderr)
    );
    assert_eq!(String::from_utf8_lossy(&out_missing.stdout).trim(), "[]");
    assert!(
        !missing_takes.exists(),
        "--list-takes must not create missing takes directory"
    );

    // 2) Populate delivered, orphaned, and active takes.
    let takes_dir = dir.join("takes");
    let store = TakeStore::new(&takes_dir).unwrap();
    let mut wav = vec![0u8; 200];
    wav[0..4].copy_from_slice(b"RIFF");
    wav[8..12].copy_from_slice(b"WAVE");

    store.begin_recording("list-deliv").unwrap();
    store.commit_audio("list-deliv", &wav).unwrap();
    store
        .mark_delivered(
            "list-deliv",
            "raw \"hi\"\\n".into(),
            "Hi \"there\"\n\\ok".into(),
        )
        .unwrap();

    store.begin_recording("list-orphan").unwrap();
    store.commit_audio("list-orphan", &wav).unwrap();
    store
        .mark_orphaned("list-orphan", "worker crashed".into())
        .unwrap();

    store.begin_recording("list-active").unwrap();

    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-takes", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --list-takes");
    assert!(
        out_list.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_list.stderr)
    );
    let list_stdout = String::from_utf8_lossy(&out_list.stdout);
    assert!(list_stdout.contains(r#""take_id":"list-deliv""#));
    assert!(list_stdout.contains(r#""status":"delivered""#));
    assert!(list_stdout.contains(r#""delivered_text":"Hi \"there\"\n\\ok""#));
    assert!(list_stdout.contains(r#""take_id":"list-orphan""#));
    assert!(list_stdout.contains(r#""status":"orphaned""#));
    assert!(list_stdout.contains(r#""audio_available":true"#));
    assert!(list_stdout.contains(r#""take_id":"list-active""#));

    // 3) --delete-take deletes a terminal take and prints JSON with numeric reclaimed_bytes >= 200.
    let out_del = std::process::Command::new(pellin_bin())
        .args(["--delete-take", "list-deliv", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --delete-take");
    assert!(
        out_del.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_del.stderr)
    );
    let del_stdout = String::from_utf8_lossy(&out_del.stdout);
    assert!(del_stdout.contains(r#""deleted_take_id":"list-deliv""#));
    let reclaimed_str = del_stdout
        .split(r#""reclaimed_bytes":"#)
        .nth(1)
        .and_then(|rest| rest.trim().strip_suffix('}'))
        .expect("reclaimed_bytes field in JSON");
    let reclaimed_bytes: u64 = reclaimed_str.parse().expect("numeric reclaimed_bytes");
    assert!(
        reclaimed_bytes >= 200,
        "expected reclaimed_bytes >= 200, got {reclaimed_bytes}"
    );

    // 3b) --delete-take also accepts `--takes-dir <DIR> <ID>` ordering and deletes Orphaned takes.
    let out_del_orphan = std::process::Command::new(pellin_bin())
        .args(["--delete-take", "--takes-dir"])
        .arg(&takes_dir)
        .arg("list-orphan")
        .output()
        .expect("run --delete-take with --takes-dir before ID on orphaned take");
    assert!(
        out_del_orphan.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_del_orphan.stderr)
    );
    let orphan_stdout = String::from_utf8_lossy(&out_del_orphan.stdout);
    assert!(orphan_stdout.contains(r#""deleted_take_id":"list-orphan""#));

    // Deleted takes are gone from --list-takes; only list-active remains.
    let out_after = std::process::Command::new(pellin_bin())
        .args(["--list-takes", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --list-takes after delete");
    assert!(out_after.status.success());
    let after_stdout = String::from_utf8_lossy(&out_after.stdout);
    assert!(!after_stdout.contains(r#""take_id":"list-deliv""#));
    assert!(!after_stdout.contains(r#""take_id":"list-orphan""#));
    assert!(after_stdout.contains(r#""take_id":"list-active""#));

    // 4) Error guards: active take, missing take, single-dash / untrimmed ID, missing ID, unknown flag, missing takes-dir on delete, symlink.
    let mut failing_cases: Vec<Vec<std::ffi::OsString>> = vec![
        vec![
            "--delete-take".into(),
            "list-active".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
        vec![
            "--delete-take".into(),
            "does-not-exist".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
        vec![
            "--delete-take".into(),
            "-x".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
        vec![
            "--delete-take".into(),
            " list-active ".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
        vec![
            "--delete-take".into(),
            "list-orphan".into(),
            "--takes-dir".into(),
            missing_takes.as_os_str().to_os_string(),
        ],
        vec!["--delete-take".into()],
        vec![
            "--delete-take".into(),
            "--takes-dir".into(),
            takes_dir.as_os_str().to_os_string(),
        ],
        vec!["--list-takes".into(), "--unknown-flag".into()],
    ];
    #[cfg(unix)]
    {
        let takes_symlink = dir.join("takes-link");
        std::os::unix::fs::symlink(&takes_dir, &takes_symlink).expect("create takes symlink");
        failing_cases.push(vec![
            "--list-takes".into(),
            "--takes-dir".into(),
            takes_symlink.as_os_str().to_os_string(),
        ]);
        failing_cases.push(vec![
            "--delete-take".into(),
            "list-active".into(),
            "--takes-dir".into(),
            takes_symlink.as_os_str().to_os_string(),
        ]);
    }
    for args in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --list-takes/--delete-take invocation");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_show_settings_and_list_words_json_and_security_guards() {
    let dir = unique_temp_dir("cli_settings_words");
    let missing_settings = dir.join("missing-settings.json");
    let missing_dict = dir.join("missing-dict.json");

    // 1) Default paths via env return defaults / [] without creating missing files.
    let out_default_settings = std::process::Command::new(pellin_bin())
        .arg("--show-settings")
        .env("PELLIN_SETTINGS_PATH", &missing_settings)
        .output()
        .expect("run --show-settings default");
    assert!(
        out_default_settings.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_default_settings.stderr)
    );
    let default_settings_stdout = String::from_utf8_lossy(&out_default_settings.stdout);
    assert!(default_settings_stdout.contains(r#""verbatim_first":true"#));
    assert!(default_settings_stdout.contains(r#""attached_numbers_only":true"#));
    assert!(default_settings_stdout.contains(r#""cleanup_opt_in":false"#));
    assert!(!missing_settings.exists());

    let out_default_words = std::process::Command::new(pellin_bin())
        .arg("--list-words")
        .env("PELLIN_DICTIONARY_PATH", &missing_dict)
        .output()
        .expect("run --list-words default");
    assert!(
        out_default_words.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_default_words.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_default_words.stdout).trim(),
        "[]"
    );
    assert!(!missing_dict.exists());

    // 2) Explicit --settings normalizes tampered ADR-004 flags back to true.
    let settings_path = dir.join("settings.json");
    std::fs::write(
        &settings_path,
        r#"{"shortcut_key":"  ","hands_free_chord":"Ctrl+Alt+H","engine":"cohere-2-nano","cleanup_opt_in":true,"retention":{"max_delivered":12,"max_failed":3,"max_total_wav_bytes":1048576},"verbatim_first":false,"attached_numbers_only":false}"#,
    )
    .unwrap();
    let out_settings = std::process::Command::new(pellin_bin())
        .args(["--show-settings", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --show-settings --settings");
    assert!(
        out_settings.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_settings.stderr)
    );
    let settings_stdout = String::from_utf8_lossy(&out_settings.stdout);
    assert!(settings_stdout.contains(r#""shortcut_key":"Ctrl+Windows""#));
    assert!(settings_stdout.contains(r#""hands_free_chord":"Ctrl+Alt+H""#));
    assert!(settings_stdout.contains(r#""engine":"cohere-2-nano""#));
    assert!(settings_stdout.contains(r#""cleanup_opt_in":true"#));
    assert!(settings_stdout.contains(r#""max_delivered":12"#));
    assert!(settings_stdout.contains(r#""max_failed":3"#));
    assert!(settings_stdout.contains(r#""max_total_wav_bytes":1048576"#));
    assert!(settings_stdout.contains(r#""verbatim_first":true"#));
    assert!(settings_stdout.contains(r#""attached_numbers_only":true"#));

    // 3) Explicit --dictionary lists Active and Staged entries with JSON escaping.
    let dict_path = dir.join("dictionary.json");
    let mut dict = pellin_core::dictionary::DictionaryStore::new();
    dict.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "w-1".into(),
        spoken: vec!["veeqo".into(), "vico".into()],
        written: "Veeqo \"Pro\"".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    dict.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "w-2".into(),
        spoken: vec!["kling".into()],
        written: "Kling".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    dict.save_atomic_json(&dict_path).unwrap();

    let out_words = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words --dictionary");
    assert!(
        out_words.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_words.stderr)
    );
    let words_stdout = String::from_utf8_lossy(&out_words.stdout);
    assert!(words_stdout.contains(r#""id":"w-1""#));
    assert!(words_stdout.contains(r#""spoken":["veeqo","vico"]"#));
    assert!(words_stdout.contains(r#""written":"Veeqo \"Pro\"""#));
    assert!(words_stdout.contains(r#""status":"active""#));
    assert!(words_stdout.contains(r#""source":"manual""#));
    assert!(words_stdout.contains(r#""id":"w-2""#));
    assert!(words_stdout.contains(r#""status":"staged""#));
    assert!(words_stdout.contains(r#""source":"suggested""#));

    // 4) Error guards: explicit missing path, directory, unknown flag, and Unix symlink.
    let mut failing_cases: Vec<Vec<std::ffi::OsString>> = vec![
        vec![
            "--show-settings".into(),
            "--settings".into(),
            missing_settings.as_os_str().to_os_string(),
        ],
        vec![
            "--show-settings".into(),
            "--settings".into(),
            dir.as_os_str().to_os_string(),
        ],
        vec!["--show-settings".into(), "--unknown".into()],
        vec![
            "--list-words".into(),
            "--dictionary".into(),
            missing_dict.as_os_str().to_os_string(),
        ],
        vec![
            "--list-words".into(),
            "--dictionary".into(),
            dir.as_os_str().to_os_string(),
        ],
        vec!["--list-words".into(), "--unknown".into()],
    ];
    #[cfg(unix)]
    {
        let settings_link = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &settings_link).expect("settings symlink");
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        failing_cases.push(vec![
            "--show-settings".into(),
            "--settings".into(),
            settings_link.as_os_str().to_os_string(),
        ]);
        failing_cases.push(vec![
            "--list-words".into(),
            "--dictionary".into(),
            dict_link.as_os_str().to_os_string(),
        ]);
    }
    for args in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --show-settings/--list-words invocation");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_rejects_duplicate_path_flags_and_exports_words_corrections_txt() {
    let dir = unique_temp_dir("cli_dup_flags_and_export");
    std::fs::create_dir_all(&dir).unwrap();
    let takes_a = dir.join("takes_a");
    let takes_b = dir.join("takes_b");
    std::fs::create_dir_all(&takes_a).unwrap();
    std::fs::create_dir_all(&takes_b).unwrap();
    let settings_a = dir.join("settings_a.json");
    let settings_b = dir.join("settings_b.json");
    pellin_ui::sheets::SettingsModel::default()
        .save_atomic(&settings_a)
        .unwrap();
    pellin_ui::sheets::SettingsModel::default()
        .save_atomic(&settings_b)
        .unwrap();

    let dict_path = dir.join("dictionary.json");
    let mut dict = pellin_core::dictionary::DictionaryStore::new();
    dict.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "w-1".into(),
        spoken: vec!["Veeqo".into()],
        written: "Veeqo".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    dict.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "w-2".into(),
        spoken: vec!["c sharp".into()],
        written: "C#".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    dict.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "w-3".into(),
        spoken: vec!["staged term".into()],
        written: "Staged Term".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    dict.save_atomic_json(&dict_path).unwrap();

    // 1) --export-words exports active rules in corrections.txt format (excluding Staged).
    let out_export = std::process::Command::new(pellin_bin())
        .args(["--export-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --export-words --dictionary");
    assert!(
        out_export.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_export.stderr)
    );
    let exported = String::from_utf8_lossy(&out_export.stdout);
    assert_eq!(exported, "Veeqo\nc sharp -> C#\n");

    // 2) --export-words with missing default PELLIN_DICTIONARY_PATH prints empty output without creating file.
    let missing_dict = dir.join("missing-export-dict.json");
    let out_default_export = std::process::Command::new(pellin_bin())
        .arg("--export-words")
        .env("PELLIN_DICTIONARY_PATH", &missing_dict)
        .output()
        .expect("run --export-words default");
    assert!(
        out_default_export.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_default_export.stderr)
    );
    assert!(String::from_utf8_lossy(&out_default_export.stdout).is_empty());
    assert!(!missing_dict.exists());

    // 3) Duplicate path flags are rejected across all CLI subcommands (including mixed --flag / --flag=).
    let dup_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec![
                "--take-stats".into(),
                "--takes-dir".into(),
                takes_a.as_os_str().to_os_string(),
                "--takes-dir".into(),
                takes_b.as_os_str().to_os_string(),
            ],
            "duplicate `--takes-dir` flag",
        ),
        (
            vec![
                "--list-takes".into(),
                format!("--takes-dir={}", takes_a.display()).into(),
                "--takes-dir".into(),
                takes_b.as_os_str().to_os_string(),
            ],
            "duplicate `--takes-dir` flag",
        ),
        (
            vec![
                "--delete-take".into(),
                "take-1".into(),
                "--takes-dir".into(),
                takes_a.as_os_str().to_os_string(),
                format!("--takes-dir={}", takes_b.display()).into(),
            ],
            "duplicate `--takes-dir` flag",
        ),
        (
            vec![
                "--prune-takes".into(),
                "--takes-dir".into(),
                takes_a.as_os_str().to_os_string(),
                "--settings".into(),
                settings_a.as_os_str().to_os_string(),
                "--settings".into(),
                settings_b.as_os_str().to_os_string(),
            ],
            "duplicate `--settings` flag",
        ),
        (
            vec![
                "--show-settings".into(),
                "--settings".into(),
                settings_a.as_os_str().to_os_string(),
                format!("--settings={}", settings_b.display()).into(),
            ],
            "duplicate `--settings` flag",
        ),
        (
            vec![
                "--list-words".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "duplicate `--dictionary` flag",
        ),
        (
            vec![
                "--export-words".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
                format!("--dictionary={}", dict_path.display()).into(),
            ],
            "duplicate `--dictionary` flag",
        ),
        (
            vec![
                "--export-words".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "pellin --export-words failed:",
        ),
        (
            vec![
                "--list-words".into(),
                "--dictionary".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
    ];
    for (args, expected_err) in dup_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run duplicate/failing CLI case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_import_words_imports_active_and_staged_and_enforces_guards() {
    let dir = unique_temp_dir("cli_import_words");
    std::fs::create_dir_all(&dir).unwrap();
    let dict_path = dir.join("dictionary.json");
    let corrections_active = dir.join("active.txt");
    let corrections_staged = dir.join("staged.txt");
    std::fs::write(
        &corrections_active,
        "# Header comment\nVeeqo\nc sharp -> C#\n",
    )
    .unwrap();
    std::fs::write(&corrections_staged, "kling -> Kling\n").unwrap();

    // 1) Import Active rules into a new dictionary.json and verify roundtrip with --export-words.
    let out_active = std::process::Command::new(pellin_bin())
        .args(["--import-words"])
        .arg(&corrections_active)
        .args(["--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --import-words active");
    assert!(
        out_active.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_active.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_active.stdout).trim(),
        r#"{"imported":2,"total_entries":2,"status":"active"}"#
    );

    // 2) Re-importing the same file is idempotent (0 newly imported).
    let out_repeat = std::process::Command::new(pellin_bin())
        .args(["--import-words"])
        .arg(&corrections_active)
        .arg(format!("--dictionary={}", dict_path.display()))
        .output()
        .expect("run --import-words repeat");
    assert!(
        out_repeat.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_repeat.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_repeat.stdout).trim(),
        r#"{"imported":0,"total_entries":2,"status":"active"}"#
    );

    // 3) Import Staged rules with --staged; they appear in --list-words but NOT --export-words.
    let out_staged = std::process::Command::new(pellin_bin())
        .args(["--import-words"])
        .arg(&corrections_staged)
        .args(["--staged", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --import-words --staged");
    assert!(
        out_staged.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_staged.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_staged.stdout).trim(),
        r#"{"imported":1,"total_entries":3,"status":"staged"}"#
    );

    let out_export = std::process::Command::new(pellin_bin())
        .args(["--export-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --export-words after import");
    assert!(out_export.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out_export.stdout),
        "Veeqo\nc sharp -> C#\n"
    );

    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words after import");
    assert!(out_list.status.success());
    let list_stdout = String::from_utf8_lossy(&out_list.stdout);
    assert!(list_stdout.contains(r#""written":"Kling""#));
    assert!(list_stdout.contains(r#""status":"staged""#));

    // 4) Error guards: missing input, directory input, oversized input, invalid UTF-8, duplicate flags, unknown flag, Unix live & dangling symlinks.
    let missing_txt = dir.join("missing.txt");
    let invalid_utf8_txt = dir.join("invalid-utf8.txt");
    std::fs::write(&invalid_utf8_txt, [0xff_u8, 0xfe]).unwrap();
    let oversized_txt = dir.join("oversized.txt");
    std::fs::write(
        &oversized_txt,
        vec![b'a'; pellin_core::dictionary::MAX_DICTIONARY_BYTES as usize + 1],
    )
    .unwrap();
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--import-words".into()],
            "missing input file path for `--import-words`",
        ),
        (
            vec![
                "--import-words".into(),
                missing_txt.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "pellin --import-words failed:",
        ),
        (
            vec![
                "--import-words".into(),
                dir.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "not a regular file",
        ),
        (
            vec![
                "--import-words".into(),
                invalid_utf8_txt.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "not valid UTF-8",
        ),
        (
            vec![
                "--import-words".into(),
                oversized_txt.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "exceeds maximum size",
        ),
        (
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--staged".into(),
                "--staged".into(),
            ],
            "duplicate `--staged` flag",
        ),
        (
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "duplicate `--dictionary` flag",
        ),
        (
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--dictionary".into(),
                "--staged".into(),
            ],
            "invalid value `--staged` for `--dictionary`",
        ),
        (
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--unknown".into(),
            ],
            "unknown argument `--unknown`",
        ),
    ];
    #[cfg(unix)]
    {
        let txt_link = dir.join("txt-link.txt");
        std::os::unix::fs::symlink(&corrections_active, &txt_link).expect("txt symlink");
        let dangling_txt_link = dir.join("dangling-txt-link.txt");
        std::os::unix::fs::symlink(&missing_txt, &dangling_txt_link).expect("dangling txt symlink");
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let dangling_dict_link = dir.join("dangling-dict-link.json");
        std::os::unix::fs::symlink(dir.join("missing-dict.json"), &dangling_dict_link)
            .expect("dangling dict symlink");
        failing_cases.push((
            vec![
                "--import-words".into(),
                txt_link.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--import-words".into(),
                dangling_txt_link.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--import-words".into(),
                corrections_active.as_os_str().to_os_string(),
                "--dictionary".into(),
                dangling_dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --import-words case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_approve_and_reject_word_enforce_staged_sovereignty_and_guards() {
    let dir = unique_temp_dir("cli_word_review");
    std::fs::create_dir_all(&dir).unwrap();
    let dict_path = dir.join("dictionary.json");
    let missing_dict = dir.join("missing-dict.json");

    let mut store = pellin_core::dictionary::DictionaryStore::new();
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "active-1".into(),
        spoken: vec!["veeqo".into()],
        written: "Veeqo".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "staged-approve".into(),
        spoken: vec!["kling".into()],
        written: "Kling".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "staged-reject".into(),
        spoken: vec!["bogus".into()],
        written: "Bogus".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    store.save_atomic_json(&dict_path).unwrap();

    // 1) --approve-word promotes staged entry to Active and makes it appear in --export-words.
    let out_approve = std::process::Command::new(pellin_bin())
        .args(["--approve-word", "staged-approve", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --approve-word");
    assert!(
        out_approve.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_approve.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_approve.stdout).trim(),
        r#"{"approved_id":"staged-approve","total_entries":3}"#
    );

    // 2) --reject-word removes staged entry (also supports --dictionary=<PATH> before <ID>).
    let out_reject = std::process::Command::new(pellin_bin())
        .arg("--reject-word")
        .arg(format!("--dictionary={}", dict_path.display()))
        .arg("staged-reject")
        .output()
        .expect("run --reject-word");
    assert!(
        out_reject.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_reject.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_reject.stdout).trim(),
        r#"{"rejected_id":"staged-reject","total_entries":2}"#
    );

    // Verify exported active words contain Veeqo + Kling, and Bogus is gone from --list-words.
    let out_export = std::process::Command::new(pellin_bin())
        .args(["--export-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --export-words after review");
    assert!(out_export.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out_export.stdout),
        "veeqo -> Veeqo\nkling -> Kling\n"
    );

    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words after review");
    assert!(out_list.status.success());
    let list_stdout = String::from_utf8_lossy(&out_list.stdout);
    assert!(!list_stdout.contains("staged-reject"));

    // 3) Guard cases: active ID cannot be rejected or re-approved, missing ID, missing dict, untrimmed/dash/duplicate/unknown args, Unix symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--approve-word".into()],
            "missing word ID for `--approve-word`",
        ),
        (
            vec!["--reject-word".into()],
            "missing word ID for `--reject-word`",
        ),
        (
            vec![
                "--approve-word".into(),
                "active-1".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no staged dictionary entry with id `active-1`",
        ),
        (
            vec![
                "--reject-word".into(),
                "active-1".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no staged dictionary entry with id `active-1`",
        ),
        (
            vec![
                "--approve-word".into(),
                "staged-approve".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no staged dictionary entry with id `staged-approve`",
        ),
        (
            vec![
                "--reject-word".into(),
                "does-not-exist".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no staged dictionary entry with id `does-not-exist`",
        ),
        (
            vec![
                "--approve-word".into(),
                " staged-approve ".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "word ID must not be empty or have surrounding whitespace",
        ),
        (
            vec![
                "--reject-word".into(),
                "-x".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "unknown argument `-x`",
        ),
        (
            vec![
                "--approve-word".into(),
                "a".into(),
                "b".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "unexpected extra argument `b`",
        ),
        (
            vec![
                "--approve-word".into(),
                "a".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "duplicate `--dictionary` flag",
        ),
        (
            vec![
                "--approve-word".into(),
                "a".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "pellin --approve-word failed:",
        ),
    ];
    #[cfg(unix)]
    {
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let dangling_link = dir.join("dangling-link.json");
        std::os::unix::fs::symlink(&missing_dict, &dangling_link).expect("dangling symlink");
        failing_cases.push((
            vec![
                "--approve-word".into(),
                "active-1".into(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--reject-word".into(),
                "active-1".into(),
                "--dictionary".into(),
                dangling_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --approve-word/--reject-word case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_dict.exists(),
        "--approve-word must not create missing dictionary file"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_remove_word_deletes_active_or_staged_entry_and_enforces_guards() {
    let dir = unique_temp_dir("cli_remove_word");
    std::fs::create_dir_all(&dir).unwrap();
    let dict_path = dir.join("dictionary.json");
    let missing_dict = dir.join("missing-dict.json");

    let mut store = pellin_core::dictionary::DictionaryStore::new();
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "active-del".into(),
        spoken: vec!["veeqo".into()],
        written: "Veeqo".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "staged-del".into(),
        spoken: vec!["kling".into()],
        written: "Kling".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    store.save_atomic_json(&dict_path).unwrap();

    // 1) Remove an Active entry (`<ID> --dictionary <PATH>`).
    let out_active = std::process::Command::new(pellin_bin())
        .args(["--remove-word", "active-del", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --remove-word active");
    assert!(
        out_active.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_active.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_active.stdout).trim(),
        r#"{"removed_id":"active-del","total_entries":1}"#
    );

    // 2) Remove a Staged entry (`--dictionary=<PATH> <ID>`).
    let out_staged = std::process::Command::new(pellin_bin())
        .arg("--remove-word")
        .arg(format!("--dictionary={}", dict_path.display()))
        .arg("staged-del")
        .output()
        .expect("run --remove-word staged");
    assert!(
        out_staged.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_staged.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_staged.stdout).trim(),
        r#"{"removed_id":"staged-del","total_entries":0}"#
    );

    // Verify dictionary is now empty via --list-words.
    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words after remove");
    assert!(out_list.status.success());
    assert_eq!(String::from_utf8_lossy(&out_list.stdout).trim(), "[]");

    // 3) Guard cases: missing entry, missing ID, missing dict, duplicate/invalid args, Unix live & dangling symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--remove-word".into()],
            "missing word ID for `--remove-word`",
        ),
        (
            vec![
                "--remove-word".into(),
                "active-del".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no dictionary entry with id `active-del`",
        ),
        (
            vec![
                "--remove-word".into(),
                "a".into(),
                "--dictionary".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
        (
            vec![
                "--remove-word".into(),
                "a".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "pellin --remove-word failed:",
        ),
    ];
    #[cfg(unix)]
    {
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let dangling_link = dir.join("dangling-link.json");
        std::os::unix::fs::symlink(&missing_dict, &dangling_link).expect("dangling symlink");
        failing_cases.push((
            vec![
                "--remove-word".into(),
                "active-del".into(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--remove-word".into(),
                "active-del".into(),
                "--dictionary".into(),
                dangling_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --remove-word case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_dict.exists(),
        "--remove-word must not create missing dictionary file"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_enable_and_disable_word_toggles_entry_and_enforces_guards() {
    let dir = unique_temp_dir("cli_toggle_word");
    let dict_path = dir.join("dictionary.json");
    let missing_dict = dir.join("missing-dict.json");

    let mut store = pellin_core::dictionary::DictionaryStore::new();
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "active-toggle".into(),
        spoken: vec!["veeqo".into()],
        written: "Veeqo".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "staged-toggle".into(),
        spoken: vec!["kling".into()],
        written: "Kling".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: false,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    store.save_atomic_json(&dict_path).unwrap();

    // 1) Disable an Active entry (`<ID> --dictionary <PATH>`).
    let out_disable = std::process::Command::new(pellin_bin())
        .args(["--disable-word", "active-toggle", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --disable-word");
    assert!(
        out_disable.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_disable.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_disable.stdout).trim(),
        r#"{"disabled_id":"active-toggle","enabled":false,"total_entries":2}"#
    );

    // Disabled active entry is excluded from --export-words.
    let out_export_disabled = std::process::Command::new(pellin_bin())
        .args(["--export-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --export-words after disable");
    assert!(out_export_disabled.status.success());
    assert!(
        !String::from_utf8_lossy(&out_export_disabled.stdout).contains("Veeqo"),
        "disabled entry must not be exported"
    );

    // 2) Re-enable the Active entry (`--dictionary=<PATH> <ID>`).
    let out_enable = std::process::Command::new(pellin_bin())
        .arg("--enable-word")
        .arg(format!("--dictionary={}", dict_path.display()))
        .arg("active-toggle")
        .output()
        .expect("run --enable-word active");
    assert!(
        out_enable.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_enable.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_enable.stdout).trim(),
        r#"{"enabled_id":"active-toggle","enabled":true,"total_entries":2}"#
    );

    let out_export_enabled = std::process::Command::new(pellin_bin())
        .args(["--export-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --export-words after enable");
    assert!(out_export_enabled.status.success());
    assert!(
        String::from_utf8_lossy(&out_export_enabled.stdout).contains("Veeqo"),
        "re-enabled active entry must be exported"
    );

    // 3) Enable a Staged entry: flips enabled=true without promoting status to active.
    let out_staged = std::process::Command::new(pellin_bin())
        .args(["--enable-word", "staged-toggle", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --enable-word staged");
    assert!(
        out_staged.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_staged.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_staged.stdout).trim(),
        r#"{"enabled_id":"staged-toggle","enabled":true,"total_entries":2}"#
    );
    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words after toggle");
    assert!(out_list.status.success());
    let list_json = String::from_utf8_lossy(&out_list.stdout);
    assert!(
        list_json.contains(r#""id":"staged-toggle""#)
            && list_json.contains(r#""enabled":true,"status":"staged""#),
        "staged entry must remain staged with enabled=true: {list_json}"
    );

    // 4) Guard cases: missing ID, unknown ID, leading-dash both space and `=` forms, missing dict, Unix symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--enable-word".into()],
            "missing word ID for `--enable-word`",
        ),
        (
            vec!["--disable-word".into()],
            "missing word ID for `--disable-word`",
        ),
        (
            vec![
                "--enable-word".into(),
                "missing-id".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no dictionary entry with id `missing-id`",
        ),
        (
            vec![
                "--disable-word".into(),
                "missing-id".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "no dictionary entry with id `missing-id`",
        ),
        (
            vec![
                "--enable-word".into(),
                "active-toggle".into(),
                "--dictionary".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
        (
            vec![
                "--disable-word".into(),
                "active-toggle".into(),
                "--dictionary=--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
        (
            vec!["--list-words".into(), "--dictionary=--staged".into()],
            "invalid value `--staged` for `--dictionary`",
        ),
        (
            vec!["--list-words".into(), "--dictionary= --staged".into()],
            "invalid value ` --staged` for `--dictionary`",
        ),
        (
            vec![
                "--disable-word".into(),
                "active-toggle".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "pellin --disable-word failed:",
        ),
    ];
    #[cfg(unix)]
    {
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let dangling_link = dir.join("dangling-link.json");
        std::os::unix::fs::symlink(&missing_dict, &dangling_link).expect("dangling symlink");
        failing_cases.push((
            vec![
                "--enable-word".into(),
                "active-toggle".into(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--disable-word".into(),
                "active-toggle".into(),
                "--dictionary".into(),
                dangling_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing toggle/flag case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_dict.exists(),
        "--enable-word/--disable-word must not create missing dictionary file"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_update_settings_persists_partial_updates_and_enforces_guards() {
    let dir = unique_temp_dir("cli_update_settings");
    let settings_path = dir.join("settings.json");
    let missing_settings = dir.join("missing-settings.json");

    // 1) Initial creation from defaults with all supported flags.
    let out_create = std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args([
            "--engine",
            "cohere-2-nano",
            "--cleanup",
            "true",
            "--max-delivered",
            "12",
            "--max-failed",
            "3",
            "--max-wav-bytes",
            "1048576",
        ])
        .output()
        .expect("run --update-settings create");
    assert!(
        out_create.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_create.stderr)
    );
    let created_json = String::from_utf8_lossy(&out_create.stdout)
        .trim()
        .to_string();
    assert!(
        created_json.contains(r#""engine":"cohere-2-nano""#)
            && created_json.contains(r#""cleanup_opt_in":true"#)
            && created_json.contains(
                r#""retention":{"max_delivered":12,"max_failed":3,"max_total_wav_bytes":1048576}"#
            )
            && created_json.contains(r#""verbatim_first":true,"attached_numbers_only":true"#),
        "unexpected create json: {created_json}"
    );

    // --show-settings agrees verbatim with --update-settings output.
    let out_show = std::process::Command::new(pellin_bin())
        .args(["--show-settings", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --show-settings");
    assert!(out_show.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out_show.stdout).trim(),
        created_json
    );

    // 2) Partial update via `--flag=value` syntax preserves untouched fields and clears byte cap with `none`.
    let out_partial = std::process::Command::new(pellin_bin())
        .arg("--update-settings")
        .arg(format!("--settings={}", settings_path.display()))
        .args(["--cleanup=false", "--max-wav-bytes=none"])
        .output()
        .expect("run --update-settings partial");
    assert!(
        out_partial.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_partial.stderr)
    );
    let partial_json = String::from_utf8_lossy(&out_partial.stdout)
        .trim()
        .to_string();
    assert!(
        partial_json.contains(r#""engine":"cohere-2-nano""#)
            && partial_json.contains(r#""cleanup_opt_in":false"#)
            && partial_json.contains(
                r#""retention":{"max_delivered":12,"max_failed":3,"max_total_wav_bytes":null}"#
            )
            && partial_json.contains(r#""verbatim_first":true,"attached_numbers_only":true"#),
        "unexpected partial json: {partial_json}"
    );

    // 2b) PELLIN_SETTINGS_PATH env fallback when --settings is omitted.
    let env_settings_path = dir.join("env-settings.json");
    let out_env = std::process::Command::new(pellin_bin())
        .env("PELLIN_SETTINGS_PATH", &env_settings_path)
        .args(["--update-settings", "--engine=cohere-2-nano"])
        .output()
        .expect("run --update-settings via PELLIN_SETTINGS_PATH");
    assert!(
        out_env.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_env.stderr)
    );
    assert!(
        String::from_utf8_lossy(&out_env.stdout).contains(r#""engine":"cohere-2-nano""#),
        "env fallback must persist updated engine"
    );
    assert!(
        env_settings_path.exists(),
        "PELLIN_SETTINGS_PATH target must be created"
    );

    let before_bytes = std::fs::read(&settings_path).expect("read existing settings bytes");

    // 3) Guard cases: no-op, invalid values (including leading `+`), missing values, duplicates, unknown/positional args, leading-dash, Unix symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                settings_path.as_os_str().to_os_string(),
                "--max-delivered".into(),
                "+5".into(),
            ],
            "invalid value `+5` for `--max-delivered`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--max-wav-bytes".into(),
                "+100".into(),
            ],
            "invalid value `+100` for `--max-wav-bytes`",
        ),
        (
            vec!["--update-settings".into(), "--engine".into()],
            "missing value for `--engine`",
        ),
        (
            vec!["--update-settings".into(), "--settings".into()],
            "--settings requires a non-empty file path",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
            ],
            "at least one setting flag",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--engine".into(),
                "whisper-large".into(),
            ],
            "invalid value `whisper-large` for `--engine`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--cleanup".into(),
                "yes".into(),
            ],
            "invalid value `yes` for `--cleanup`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--max-delivered".into(),
                "abc".into(),
            ],
            "invalid value `abc` for `--max-delivered`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--max-failed".into(),
                "-1".into(),
            ],
            "invalid value `-1` for `--max-failed`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--max-wav-bytes".into(),
                "unlimited".into(),
            ],
            "invalid value `unlimited` for `--max-wav-bytes`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--engine".into(),
                "parakeet-v2".into(),
                "--engine=cohere-2-nano".into(),
            ],
            "duplicate `--engine` flag",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--cleanup".into(),
                "true".into(),
                "--cleanup=false".into(),
            ],
            "duplicate `--cleanup` flag",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings".into(),
                "--bogus".into(),
                "--cleanup".into(),
                "true".into(),
            ],
            "invalid value `--bogus` for `--settings`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--settings= --bogus".into(),
                "--cleanup".into(),
                "true".into(),
            ],
            "invalid value ` --bogus` for `--settings`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--cleanup".into(),
                "true".into(),
                "--unknown".into(),
            ],
            "unknown argument `--unknown`",
        ),
        (
            vec![
                "--update-settings".into(),
                "--cleanup".into(),
                "true".into(),
                "extra".into(),
            ],
            "unexpected argument `extra`",
        ),
    ];
    #[cfg(unix)]
    {
        let settings_link = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &settings_link).expect("settings symlink");
        let dangling_link = dir.join("dangling-settings.json");
        std::os::unix::fs::symlink(&missing_settings, &dangling_link).expect("dangling symlink");
        failing_cases.push((
            vec![
                "--update-settings".into(),
                "--settings".into(),
                settings_link.as_os_str().to_os_string(),
                "--cleanup".into(),
                "true".into(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--update-settings".into(),
                "--settings".into(),
                dangling_link.as_os_str().to_os_string(),
                "--cleanup".into(),
                "true".into(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --update-settings case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_settings.exists(),
        "failing --update-settings calls must not create missing settings file"
    );
    assert_eq!(
        std::fs::read(&settings_path).expect("re-read existing settings bytes"),
        before_bytes,
        "failing --update-settings call must leave existing settings.json byte-for-byte unmodified"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_add_word_creates_active_or_staged_entry_and_enforces_guards() {
    let dir = unique_temp_dir("cli_add_word");
    let dict_path = dir.join("dictionary.json");
    let missing_dict = dir.join("missing-dict.json");

    // 1) Add Active entry with custom spoken variants, --case-sensitive, and --substring.
    let out_active = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Veeqo",
            "--spoken",
            "veeqo",
            "--spoken=vico",
            "--spoken",
            "veeqo",
            "--case-sensitive",
            "--substring",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --add-word active");
    assert!(
        out_active.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_active.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_active.stdout).trim(),
        r#"{"added_id":"veeqo-1","written":"Veeqo","status":"active","enabled":true,"total_entries":1}"#
    );

    // 2) Second process adding same written term gets collision-free ID (`veeqo-2`).
    let out_second = std::process::Command::new(pellin_bin())
        .arg("--add-word")
        .arg(format!("--dictionary={}", dict_path.display()))
        .arg("Veeqo")
        .output()
        .expect("run --add-word second");
    assert!(
        out_second.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_second.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_second.stdout).trim(),
        r#"{"added_id":"veeqo-2","written":"Veeqo","status":"active","enabled":true,"total_entries":2}"#
    );

    // 3) Add Staged + disabled entry with explicit --id and default spoken (`[written]`).
    let out_staged = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Kling",
            "--id",
            "custom-kling",
            "--staged",
            "--disabled",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --add-word staged");
    assert!(
        out_staged.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_staged.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_staged.stdout).trim(),
        r#"{"added_id":"custom-kling","written":"Kling","status":"staged","enabled":false,"total_entries":3}"#
    );

    // 3b) Non-ASCII/punctuation written word falls back to `entry-1` auto-ID, uses
    // PELLIN_DICTIONARY_PATH when --dictionary is omitted, and deduplicates --spoken case-insensitively.
    let out_env = std::process::Command::new(pellin_bin())
        .env("PELLIN_DICTIONARY_PATH", &dict_path)
        .args(["--add-word", "!!!", "--spoken", "bang", "--spoken", "BANG"])
        .output()
        .expect("run --add-word via PELLIN_DICTIONARY_PATH");
    assert!(
        out_env.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_env.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_env.stdout).trim(),
        r#"{"added_id":"entry-1","written":"!!!","status":"active","enabled":true,"total_entries":4}"#
    );

    // Verify stored fields via --list-words.
    let out_list = std::process::Command::new(pellin_bin())
        .args(["--list-words", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --list-words after --add-word");
    assert!(out_list.status.success());
    let list_json = String::from_utf8_lossy(&out_list.stdout);
    assert!(
        list_json.contains(r#""id":"veeqo-1","spoken":["veeqo","vico"],"written":"Veeqo","case_sensitive":true,"whole_word":false,"enabled":true,"status":"active","source":"manual""#),
        "unexpected veeqo-1 entry: {list_json}"
    );
    assert!(
        list_json.contains(r#""id":"custom-kling","spoken":["Kling"],"written":"Kling","case_sensitive":false,"whole_word":true,"enabled":false,"status":"staged","source":"suggested""#),
        "unexpected custom-kling entry: {list_json}"
    );
    assert!(
        list_json.contains(r#""id":"entry-1","spoken":["bang"],"written":"!!!","case_sensitive":false,"whole_word":true,"enabled":true,"status":"active","source":"manual""#),
        "unexpected entry-1 entry: {list_json}"
    );

    let before_bytes = std::fs::read(&dict_path).expect("read dict bytes");

    // 4) Guard cases: missing/blank written, empty spoken, duplicate ID, duplicate flags, leading-dash dict, unknown/extra args, Unix symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--add-word".into()],
            "missing written word for `--add-word`",
        ),
        (
            vec![
                "--add-word".into(),
                "   ".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "written word must not be empty",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--spoken".into(),
                "  ".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "spoken variant must not be empty",
        ),
        (
            vec![
                "--add-word".into(),
                "Kling2".into(),
                "--id".into(),
                "custom-kling".into(),
                "--dictionary".into(),
                dict_path.as_os_str().to_os_string(),
            ],
            "dictionary entry with id `custom-kling` already exists",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--staged".into(),
                "--staged".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "duplicate `--staged` flag",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--dictionary".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--dictionary= --bogus".into(),
            ],
            "invalid value ` --bogus` for `--dictionary`",
        ),
        (
            vec!["--add-word".into(), "Alpha".into(), "--unknown".into()],
            "unknown argument `--unknown`",
        ),
        (
            vec!["--add-word".into(), "Alpha".into(), "Extra".into()],
            "unexpected extra argument `Extra`",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--spoken".into(),
                "--staged".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "invalid value `--staged` for `--spoken`",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--spoken= --staged".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "invalid value ` --staged` for `--spoken`",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha\nBeta".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "written word must not contain control characters",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--spoken".into(),
                "alpha\tbeta".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "spoken variant must not contain control characters",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--id".into(),
                "bad\nid".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "word ID must not be empty, start with `-`, or contain control characters",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--id".into(),
                " ".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "word ID must not be empty, start with `-`, or contain control characters",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--id".into(),
                "--bad".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "word ID must not be empty, start with `-`, or contain control characters",
        ),
        (
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--id".into(),
                "id-1".into(),
                "--id".into(),
                "id-2".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "duplicate `--id` flag",
        ),
    ];
    #[cfg(unix)]
    {
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let dangling_link = dir.join("dangling-link.json");
        std::os::unix::fs::symlink(&missing_dict, &dangling_link).expect("dangling symlink");
        failing_cases.push((
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--add-word".into(),
                "Alpha".into(),
                "--dictionary".into(),
                dangling_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --add-word case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_dict.exists(),
        "failing --add-word calls must not create missing dictionary file"
    );
    assert_eq!(
        std::fs::read(&dict_path).expect("re-read dict bytes"),
        before_bytes,
        "failing --add-word call must leave existing dictionary.json unmodified"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_postprocess_applies_dictionary_cleanup_and_ai_app_block_with_guards() {
    let dir = unique_temp_dir("cli_postprocess");
    let dict_path = dir.join("dictionary.json");
    let settings_path = dir.join("settings.json");
    let missing_dict = dir.join("missing-dict.json");
    let missing_settings = dir.join("missing-settings.json");

    // Seed 1 active enabled rule (`veeqo` -> `Veeqo`), 1 active disabled rule
    // (`shipero` -> `ShipHero`), and 1 staged rule (`kling` -> `Kling`).
    let mut store = pellin_core::dictionary::DictionaryStore::new();
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "veeqo-1".into(),
        spoken: vec!["veeqo".into()],
        written: "Veeqo".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "shiphero-disabled".into(),
        spoken: vec!["shipero".into()],
        written: "ShipHero".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: false,
        status: pellin_core::dictionary::EntryStatus::Active,
        source: pellin_core::dictionary::EntrySource::Manual,
    });
    store.add_entry(pellin_core::dictionary::DictionaryEntry {
        id: "kling-staged".into(),
        spoken: vec!["kling".into()],
        written: "Kling".into(),
        case_sensitive: false,
        whole_word: true,
        enabled: true,
        status: pellin_core::dictionary::EntryStatus::Staged,
        source: pellin_core::dictionary::EntrySource::Suggested,
    });
    store.save_atomic_json(&dict_path).expect("save dict");

    // Save settings with cleanup_opt_in = true.
    let mut settings = pellin_ui::sheets::SettingsModel::default();
    settings.set_cleanup_opt_in(true);
    settings.save_atomic(&settings_path).expect("save settings");

    // 1) Verbatim default (no settings file, no --cleanup): preserves fillers, applies active enabled rule only.
    let out_verbatim = std::process::Command::new(pellin_bin())
        .env("PELLIN_SETTINGS_PATH", &missing_settings)
        .args([
            "--postprocess",
            "um open veeqo and kling and shipero",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --postprocess verbatim");
    assert!(
        out_verbatim.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_verbatim.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_verbatim.stdout).trim(),
        r#"{"text":"um open Veeqo and kling and shipero","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    // 2) Cleanup enabled via --settings in a standard app removes fillers + capitalizes + applies dictionary.
    let out_clean = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "um open veeqo", "--dictionary"])
        .arg(&dict_path)
        .arg("--settings")
        .arg(&settings_path)
        .args(["--app-id", "notepad.exe", "--window-title", "Notes"])
        .output()
        .expect("run --postprocess cleanup");
    assert!(
        out_clean.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_clean.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_clean.stdout).trim(),
        r#"{"text":"Open Veeqo.","cleanup_opt_in":true,"target_is_ai_app":false,"cleanup_applied":true,"active_rules":1}"#
    );

    // 3) ADR-004: AI apps (desktop ID, browser tab title, Android package) ALWAYS block cleanup.
    for (app_id, title) in [
        ("cursor", "main.rs"),
        ("chrome.exe", "Gemini - Google Chrome"),
        ("com.openai.chatgpt", "Chat"),
    ] {
        let out_ai = std::process::Command::new(pellin_bin())
            .args(["--postprocess", "um open veeqo", "--dictionary"])
            .arg(&dict_path)
            .args([
                "--cleanup=true",
                &format!("--app-id={app_id}"),
                &format!("--window-title={title}"),
            ])
            .output()
            .expect("run --postprocess ai app");
        assert!(
            out_ai.status.success(),
            "stderr={}",
            String::from_utf8_lossy(&out_ai.stderr)
        );
        assert_eq!(
            String::from_utf8_lossy(&out_ai.stdout).trim(),
            r#"{"text":"um open Veeqo","cleanup_opt_in":true,"target_is_ai_app":true,"cleanup_applied":false,"active_rules":1}"#,
            "AI app ({app_id}, {title}) must block cleanup"
        );
    }

    // 4) --cleanup false overrides --settings (cleanup_opt_in=true), and env fallbacks work when flags omitted.
    let out_override = std::process::Command::new(pellin_bin())
        .env("PELLIN_DICTIONARY_PATH", &dict_path)
        .env("PELLIN_SETTINGS_PATH", &settings_path)
        .args(["--postprocess", "um open veeqo", "--cleanup", "false"])
        .output()
        .expect("run --postprocess override");
    assert!(
        out_override.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_override.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_override.stdout).trim(),
        r#"{"text":"um open Veeqo","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    let out_env_clean = std::process::Command::new(pellin_bin())
        .env("PELLIN_DICTIONARY_PATH", &dict_path)
        .env("PELLIN_SETTINGS_PATH", &settings_path)
        .args(["--postprocess", "um open veeqo"])
        .output()
        .expect("run --postprocess env fallback");
    assert!(
        out_env_clean.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_env_clean.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_env_clean.stdout).trim(),
        r#"{"text":"Open Veeqo.","cleanup_opt_in":true,"target_is_ai_app":false,"cleanup_applied":true,"active_rules":1}"#
    );

    // 4b) `--` end-of-options separator allows leading-dash transcripts, plus empty & JSON-escaped multiline text.
    let out_dash = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "--dictionary"])
        .arg(&dict_path)
        .args(["--cleanup=false", "--", "-5 degrees"])
        .output()
        .expect("run --postprocess leading-dash");
    assert!(
        out_dash.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_dash.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_dash.stdout).trim(),
        r#"{"text":"-5 degrees","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    let out_empty = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "", "--dictionary"])
        .arg(&dict_path)
        .args(["--cleanup=false"])
        .output()
        .expect("run --postprocess empty text");
    assert!(
        out_empty.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_empty.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_empty.stdout).trim(),
        r#"{"text":"","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    let out_escaped = std::process::Command::new(pellin_bin())
        .args([
            "--postprocess",
            "say \"hi\"\npath\\to\\veeqo",
            "--dictionary",
        ])
        .arg(&dict_path)
        .args(["--cleanup=false"])
        .output()
        .expect("run --postprocess json escaping");
    assert!(
        out_escaped.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_escaped.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_escaped.stdout).trim(),
        r#"{"text":"say \"hi\"\npath\\to\\Veeqo","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    // 5) Guard cases: missing text, missing explicit files, invalid/duplicate/leading-dash/control-char flags, symlinks.
    let mut failing_cases: Vec<(Vec<std::ffi::OsString>, &str)> = vec![
        (
            vec!["--postprocess".into()],
            "missing input text for `--postprocess`",
        ),
        (
            vec!["--postprocess".into(), "--".into()],
            "missing input text for `--postprocess`",
        ),
        (
            vec!["--postprocess".into(), "hello".into(), "--cleanup".into()],
            "missing value for `--cleanup`",
        ),
        (
            vec!["--postprocess".into(), "hello".into(), "--settings".into()],
            "--settings requires a non-empty file path",
        ),
        (
            vec![
                "--postprocess".into(),
                "--".into(),
                "-5".into(),
                "extra".into(),
            ],
            "unexpected extra argument `extra`",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--dictionary".into(),
                missing_dict.as_os_str().to_os_string(),
            ],
            "failed:",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
            ],
            "failed:",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--settings".into(),
                missing_settings.as_os_str().to_os_string(),
                "--cleanup".into(),
                "false".into(),
            ],
            "failed:",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--cleanup".into(),
                "maybe".into(),
            ],
            "invalid value `maybe` for `--cleanup`",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--cleanup".into(),
                "true".into(),
                "--cleanup".into(),
                "false".into(),
            ],
            "duplicate `--cleanup` flag",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--app-id".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--app-id`",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--app-id".into(),
                "  ".into(),
            ],
            "`--app-id` must not be empty",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--app-id".into(),
                "bad\nid".into(),
            ],
            "`--app-id` must not contain control characters",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--window-title".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--window-title`",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--window-title".into(),
                "bad\ttitle".into(),
            ],
            "`--window-title` must not contain control characters",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--dictionary".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--dictionary`",
        ),
        (
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--settings".into(),
                "--bogus".into(),
            ],
            "invalid value `--bogus` for `--settings`",
        ),
        (
            vec!["--postprocess".into(), "hello".into(), "--unknown".into()],
            "unknown argument `--unknown`",
        ),
        (
            vec!["--postprocess".into(), "hello".into(), "extra".into()],
            "unexpected extra argument `extra`",
        ),
    ];
    #[cfg(unix)]
    {
        let dict_link = dir.join("dict-link.json");
        std::os::unix::fs::symlink(&dict_path, &dict_link).expect("dict symlink");
        let settings_link = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &settings_link).expect("settings symlink");
        failing_cases.push((
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--dictionary".into(),
                dict_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
        failing_cases.push((
            vec![
                "--postprocess".into(),
                "hello".into(),
                "--settings".into(),
                settings_link.as_os_str().to_os_string(),
            ],
            "must not be a symlink",
        ));
    }
    for (args, expected_err) in failing_cases {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("run failing --postprocess case");
        assert!(
            !out.status.success(),
            "expected failure for args={args:?}, got stdout={}",
            String::from_utf8_lossy(&out.stdout)
        );
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert!(
            stderr.contains(expected_err),
            "expected stderr containing `{expected_err}` for args={args:?}, got stderr={stderr}"
        );
    }
    assert!(
        !missing_dict.exists(),
        "--postprocess must not create missing dictionary file"
    );
    assert!(
        !missing_settings.exists(),
        "--postprocess must not create missing settings file"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

fn extract_json_string_field(json: &str, key: &str) -> String {
    let needle = format!("\"{key}\":\"");
    let start = json
        .find(&needle)
        .unwrap_or_else(|| panic!("missing JSON field `{key}` in `{json}`"))
        + needle.len();
    let rest = &json[start..];
    let end = rest
        .find('"')
        .unwrap_or_else(|| panic!("unterminated JSON string `{key}` in `{json}`"));
    rest[..end].to_string()
}

#[test]
fn cli_snippets_crud_persistence_and_security_guards() {
    let dir = unique_temp_dir("cli_snippets_crud");
    let snip_path = dir.join("snippets.json");

    // 1. Default --list-snippets with missing PELLIN_SNIPPETS_PATH returns [] without creating file
    let out = std::process::Command::new(pellin_bin())
        .arg("--list-snippets")
        .env("PELLIN_SNIPPETS_PATH", &snip_path)
        .output()
        .expect("run --list-snippets default");
    assert!(
        out.status.success(),
        "default --list-snippets failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(String::from_utf8_lossy(&out.stdout).trim(), "[]");
    assert!(
        !snip_path.exists(),
        "--list-snippets must not create missing snippets file"
    );

    // 2. Explicit --list-snippets --snippets <missing> fails cleanly
    let out = std::process::Command::new(pellin_bin())
        .args(["--list-snippets", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --list-snippets explicit missing");
    assert!(!out.status.success());

    // 3. --add-snippet adds enabled snippet and persists atomically
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "my calendly",
            "https://cal.com/joel",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run --add-snippet");
    assert!(
        out.status.success(),
        "--add-snippet failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let added = String::from_utf8_lossy(&out.stdout).trim().to_string();
    let first_id = extract_json_string_field(&added, "id");
    assert!(added.contains(r#""trigger":"my calendly""#), "got {added}");
    assert!(
        added.contains(r#""expansion":"https://cal.com/joel""#),
        "got {added}"
    );
    assert!(added.contains(r#""enabled":true"#), "got {added}");
    assert!(added.contains(r#""active_patterns":1"#), "got {added}");

    // 4. --add-snippet with --disabled stores disabled snippet (active_patterns stays 1)
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "sign off",
            "Best,\nJoel",
            "--disabled",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run --add-snippet --disabled");
    assert!(
        out.status.success(),
        "--add-snippet --disabled failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let second = String::from_utf8_lossy(&out.stdout).trim().to_string();
    let second_id = extract_json_string_field(&second, "id");
    assert!(second.contains(r#""enabled":false"#), "got {second}");
    assert!(second.contains(r#""active_patterns":1"#), "got {second}");

    // 5. Duplicate trigger (case-insensitive) fails cleanly
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "MY CALENDLY",
            "https://other",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run duplicate --add-snippet");
    assert!(!out.status.success());

    // 6. --update-snippet updates trigger & expansion
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--update-snippet",
            &first_id,
            "my calendly",
            "https://cal.com/pellin",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run --update-snippet");
    assert!(
        out.status.success(),
        "--update-snippet failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let updated = String::from_utf8_lossy(&out.stdout).trim().to_string();
    assert!(
        updated.contains(r#""expansion":"https://cal.com/pellin""#),
        "got {updated}"
    );
    assert!(updated.contains(r#""active_patterns":1"#), "got {updated}");

    // 7. --enable-snippet and --disable-snippet toggle active_patterns
    let out = std::process::Command::new(pellin_bin())
        .args(["--enable-snippet", &second_id, "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --enable-snippet");
    assert!(out.status.success());
    let enabled = String::from_utf8_lossy(&out.stdout).trim().to_string();
    assert_eq!(
        enabled,
        format!(r#"{{"enabled_id":"{second_id}","active_patterns":2}}"#)
    );

    let out = std::process::Command::new(pellin_bin())
        .args(["--disable-snippet", &first_id, "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --disable-snippet");
    assert!(out.status.success());
    let disabled = String::from_utf8_lossy(&out.stdout).trim().to_string();
    assert_eq!(
        disabled,
        format!(r#"{{"disabled_id":"{first_id}","active_patterns":1}}"#)
    );

    // 8. --list-snippets returns both entries
    let out = std::process::Command::new(pellin_bin())
        .args(["--list-snippets", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --list-snippets populated");
    assert!(out.status.success());
    let listed = String::from_utf8_lossy(&out.stdout).trim().to_string();
    assert!(listed.starts_with('[') && listed.ends_with(']'));
    assert!(listed.contains(&first_id) && listed.contains(&second_id));
    assert!(listed.contains(r#"Best,\nJoel"#), "got {listed}");

    // 9. --remove-snippet removes entry and missing ID fails
    let out = std::process::Command::new(pellin_bin())
        .args(["--remove-snippet", &first_id, "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --remove-snippet");
    assert!(out.status.success());
    let removed = String::from_utf8_lossy(&out.stdout).trim().to_string();
    assert_eq!(
        removed,
        format!(r#"{{"removed_id":"{first_id}","active_patterns":1}}"#)
    );

    let out = std::process::Command::new(pellin_bin())
        .args(["--remove-snippet", "missing-id", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run missing --remove-snippet");
    assert!(!out.status.success());

    // 10. Reject directory path & empty trigger
    let out = std::process::Command::new(pellin_bin())
        .args(["--list-snippets", "--snippets"])
        .arg(&dir)
        .output()
        .expect("run --list-snippets dir");
    assert!(!out.status.success());

    let out = std::process::Command::new(pellin_bin())
        .args(["--add-snippet", "   ", "val", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run empty trigger --add-snippet");
    assert!(!out.status.success());

    // 11. `--` terminator allows leading-dash trigger/expansion and ID commands
    let eq_flag = format!("--snippets={}", snip_path.display());
    let out = std::process::Command::new(pellin_bin())
        .args(["--add-snippet", &eq_flag, "--", "-dash", "-expanded"])
        .output()
        .expect("run --add-snippet with -- and --snippets=");
    assert!(
        out.status.success(),
        "--add-snippet with -- failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let dash_id = extract_json_string_field(&String::from_utf8_lossy(&out.stdout), "id");

    let out = std::process::Command::new(pellin_bin())
        .args(["--disable-snippet", &eq_flag, "--", &dash_id])
        .output()
        .expect("run --disable-snippet with --");
    assert!(
        out.status.success(),
        "--disable-snippet with -- failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );

    // 12. Duplicate --snippets flag is rejected
    let out = std::process::Command::new(pellin_bin())
        .args(["--list-snippets", &eq_flag, "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run duplicate --snippets");
    assert!(!out.status.success());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_postprocess_applies_snippets_after_dictionary_even_in_ai_apps() {
    let dir = unique_temp_dir("cli_postprocess_snippets");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    // Seed dictionary rule "pell in" -> "Pellin"
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Pellin",
            "--spoken",
            "pell in",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("seed dictionary");
    assert!(out.status.success());

    // Seed snippets "pellin repo" -> URL and "sign off" -> multiline
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "pellin repo",
            "https://github.com/joenayer/pellin",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("seed repo snippet");
    assert!(out.status.success());

    let out = std::process::Command::new(pellin_bin())
        .args(["--add-snippet", "sign off", "Best,\nJoel", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("seed sign off snippet");
    assert!(out.status.success());

    // 1. Inside an AI app (Claude): cleanup blocked, dictionary + snippets still expand!
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--postprocess",
            "um check pell in repo please sign off",
            "--dictionary",
        ])
        .arg(&dict_path)
        .arg("--snippets")
        .arg(&snip_path)
        .args(["--cleanup=true", "--app-id", "claude"])
        .output()
        .expect("run --postprocess AI app with snippets");
    assert!(
        out.status.success(),
        "--postprocess AI app failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"text":"um check https://github.com/joenayer/pellin please Best,\nJoel","cleanup_opt_in":true,"target_is_ai_app":true,"cleanup_applied":false,"active_rules":1,"active_snippets":2}"#
    );

    // 2. Standard non-AI app (notepad): cleanup + dictionary + snippets all apply!
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--postprocess",
            "um check pell in repo please sign off",
            "--dictionary",
        ])
        .arg(&dict_path)
        .arg("--snippets")
        .arg(&snip_path)
        .args(["--cleanup=true", "--app-id", "notepad.exe"])
        .output()
        .expect("run --postprocess standard app with snippets");
    assert!(
        out.status.success(),
        "--postprocess standard app failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"text":"Check https://github.com/joenayer/pellin please Best,\nJoel.","cleanup_opt_in":true,"target_is_ai_app":false,"cleanup_applied":true,"active_rules":1,"active_snippets":2}"#
    );

    // 3. Explicit --snippets=<empty> emits active_snippets:0, while omitted --snippets keeps 5-field JSON
    let empty_snip = dir.join("empty_snippets.json");
    std::fs::write(&empty_snip, r#"{"schema_version":1,"entries":[]}"#)
        .expect("write empty snippets file");
    let out = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "hello world", "--dictionary"])
        .arg(&dict_path)
        .arg(format!("--snippets={}", empty_snip.display()))
        .output()
        .expect("run --postprocess with explicit empty --snippets=");
    assert!(out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"text":"hello world","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1,"active_snippets":0}"#
    );

    let out = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "hello world", "--dictionary"])
        .arg(&dict_path)
        .env(
            "PELLIN_SNIPPETS_PATH",
            dir.join("nonexistent_snippets.json"),
        )
        .output()
        .expect("run --postprocess without --snippets");
    assert!(out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"text":"hello world","cleanup_opt_in":false,"target_is_ai_app":false,"cleanup_applied":false,"active_rules":1}"#
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_import_and_export_snippets_txt_roundtrip_and_guards() {
    let dir = unique_temp_dir("cli_snippets_io");
    let snip_path = dir.join("snippets.json");
    let txt_path = dir.join("snippets.txt");

    // 1. Default --export-snippets with missing PELLIN_SNIPPETS_PATH outputs empty without creating file
    let out = std::process::Command::new(pellin_bin())
        .arg("--export-snippets")
        .env("PELLIN_SNIPPETS_PATH", &snip_path)
        .output()
        .expect("run --export-snippets default");
    assert!(out.status.success());
    assert_eq!(String::from_utf8_lossy(&out.stdout), "");
    assert!(!snip_path.exists());

    // 2. Explicit --export-snippets --snippets <missing> fails cleanly
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-snippets", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --export-snippets explicit missing");
    assert!(!out.status.success());

    // 3. --import-snippets imports active snippets from snippets.txt
    std::fs::write(
        &txt_path,
        "# voice snippets\nmy calendly -> https://cal.com/joel\nsign off -> Best,\\nJoel\n",
    )
    .expect("write snippets.txt");

    let out = std::process::Command::new(pellin_bin())
        .args(["--import-snippets"])
        .arg(&txt_path)
        .arg("--snippets")
        .arg(&snip_path)
        .output()
        .expect("run --import-snippets");
    assert!(
        out.status.success(),
        "--import-snippets failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"imported":2,"active_patterns":2}"#
    );

    // 4. --import-snippets --disabled adds disabled snippet without increasing active_patterns
    let disabled_txt = dir.join("disabled.txt");
    std::fs::write(&disabled_txt, "hidden -> secret\n").expect("write disabled.txt");
    let out = std::process::Command::new(pellin_bin())
        .args(["--import-snippets", "--disabled", "--snippets"])
        .arg(&snip_path)
        .arg("--")
        .arg(&disabled_txt)
        .output()
        .expect("run --import-snippets --disabled");
    assert!(
        out.status.success(),
        "--import-snippets --disabled failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).trim(),
        r#"{"imported":1,"active_patterns":2}"#
    );

    // 5. --export-snippets exports only enabled snippets with escaped newlines
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-snippets", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --export-snippets populated");
    assert!(out.status.success());
    let exported = String::from_utf8_lossy(&out.stdout);
    assert!(
        exported.contains("my calendly -> https://cal.com/joel\n"),
        "got {exported}"
    );
    assert!(
        exported.contains("sign off -> Best,\\nJoel\n"),
        "got {exported}"
    );
    assert!(!exported.contains("hidden"));

    // 6. Reject directory as input file
    let out = std::process::Command::new(pellin_bin())
        .args(["--import-snippets"])
        .arg(&dir)
        .arg("--snippets")
        .arg(&snip_path)
        .output()
        .expect("run --import-snippets dir");
    assert!(!out.status.success());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_update_settings_and_postprocess_custom_verbatim_apps_parity() {
    let dir = unique_temp_dir("cli_verbatim_apps");
    let settings_path = dir.join("settings.json");
    let dict_path = dir.join("dict.json");
    let snip_path = dir.join("snippets.json");
    std::fs::write(&dict_path, r#"{"schema_version":1,"entries":[]}"#).expect("seed dict");

    // 1. Add custom verbatim app + enable cleanup atomically
    let out = std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args([
            "--cleanup",
            "true",
            "--add-verbatim-app",
            "WezTerm.exe",
            "--add-verbatim-app=com.termux",
        ])
        .output()
        .expect("run --update-settings add verbatim app");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let updated_json = String::from_utf8_lossy(&out.stdout);
    assert!(
        updated_json.contains(r#""verbatim_apps":["wezterm","com.termux"]"#),
        "got {updated_json}"
    );

    // 2. --postprocess into custom verbatim app blocks cleanup (verbatim-locked)
    let out = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "um ship ship now", "--settings"])
        .arg(&settings_path)
        .arg("--dictionary")
        .arg(&dict_path)
        .arg("--app-id")
        .arg("wezterm")
        .env("PELLIN_SNIPPETS_PATH", &snip_path)
        .output()
        .expect("run --postprocess custom verbatim app");
    assert!(out.status.success());
    let pp_locked = String::from_utf8_lossy(&out.stdout);
    assert!(
        pp_locked.contains(r#""text":"um ship ship now""#)
            && pp_locked.contains(r#""target_is_ai_app":true"#)
            && pp_locked.contains(r#""cleanup_applied":false"#),
        "got {pp_locked}"
    );

    // 3. Remove custom verbatim app and verify cleanup resumes for wezterm
    let out = std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args(["--remove-verbatim-app", "wezterm"])
        .output()
        .expect("run --update-settings remove verbatim app");
    assert!(out.status.success());
    assert!(String::from_utf8_lossy(&out.stdout).contains(r#""verbatim_apps":["com.termux"]"#));

    let out = std::process::Command::new(pellin_bin())
        .args(["--postprocess", "um ship ship now", "--settings"])
        .arg(&settings_path)
        .arg("--dictionary")
        .arg(&dict_path)
        .arg("--app-id")
        .arg("wezterm")
        .env("PELLIN_SNIPPETS_PATH", &snip_path)
        .output()
        .expect("run --postprocess unlocked");
    assert!(out.status.success());
    let pp_unlocked = String::from_utf8_lossy(&out.stdout);
    assert!(
        pp_unlocked.contains(r#""text":"Ship now.""#)
            && pp_unlocked.contains(r#""target_is_ai_app":false"#)
            && pp_unlocked.contains(r#""cleanup_applied":true"#),
        "got {pp_unlocked}"
    );

    // 4. Reject invalid empty verbatim app ID
    let out = std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args(["--add-verbatim-app", "   "])
        .output()
        .expect("run --update-settings invalid verbatim app");
    assert!(!out.status.success());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_search_takes_filters_by_query_status_limit_and_dash_terminator() {
    let dir = unique_temp_dir("cli_search_takes");
    let takes_dir = dir.join("takes");
    let store = pellin_common::take_lifecycle::TakeStore::new(&takes_dir).expect("new store");
    let wav = vec![0u8; pellin_common::take_lifecycle::MIN_WAV_BYTES];

    store.begin_recording("take_1").unwrap();
    store.commit_audio("take_1", &wav).unwrap();
    store
        .mark_delivered(
            "take_1",
            "run cargo --release now".to_string(),
            "Run cargo --release now.".to_string(),
        )
        .unwrap();

    store.begin_recording("take_2").unwrap();
    store.commit_audio("take_2", &wav).unwrap();
    store
        .mark_orphaned("take_2", "cargo decode interrupted".to_string())
        .unwrap();

    // 1. Search by query + --status delivered
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--search-takes",
            "CARGO",
            "--status",
            "delivered",
            "--takes-dir",
        ])
        .arg(&takes_dir)
        .output()
        .expect("run --search-takes");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("take_1"), "got {stdout}");
    assert!(!stdout.contains("take_2"), "got {stdout}");

    // 2. Search with -- terminator for dash-prefixed query ("--release")
    let out = std::process::Command::new(pellin_bin())
        .args(["--search-takes", "--takes-dir"])
        .arg(&takes_dir)
        .args(["--", "--release"])
        .output()
        .expect("run --search-takes -- --release");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("take_1"), "got {stdout}");
    assert!(!stdout.contains("take_2"), "got {stdout}");

    // 3. Status-only + --limit=1
    let out = std::process::Command::new(pellin_bin())
        .args(["--search-takes", "--limit=1", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --search-takes --limit=1");
    assert!(out.status.success());
    let stdout = String::from_utf8_lossy(&out.stdout);
    let count = stdout.matches("\"take_id\"").count();
    assert_eq!(count, 1, "expected 1 take, got {stdout}");

    // 4. Reject invalid --status
    let out = std::process::Command::new(pellin_bin())
        .args(["--search-takes", "--status", "bogus", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --search-takes invalid status");
    assert!(!out.status.success());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_export_takes_supports_txt_markdown_filters_and_dash_terminator() {
    let dir = unique_temp_dir("cli_export_takes");
    let takes_dir = dir.join("takes");
    let store = pellin_common::take_lifecycle::TakeStore::new(&takes_dir).expect("new store");
    let wav = vec![0u8; pellin_common::take_lifecycle::MIN_WAV_BYTES];

    store.begin_recording("take_cli_1").unwrap();
    store.commit_audio("take_cli_1", &wav).unwrap();
    store
        .mark_delivered(
            "take_cli_1",
            "ship --prod build".to_string(),
            "Ship --prod build.".to_string(),
        )
        .unwrap();

    store.begin_recording("take_cli_2").unwrap();
    store.commit_audio("take_cli_2", &wav).unwrap();
    store
        .mark_orphaned("take_cli_2", "interrupted during build".to_string())
        .unwrap();

    // 1. Default txt export with --status delivered
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-takes", "--status", "delivered", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --export-takes txt");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let txt = String::from_utf8_lossy(&out.stdout);
    assert!(txt.contains("[take_cli_1 | saved |"), "got {txt}");
    assert!(txt.contains("Ship --prod build."), "got {txt}");
    assert!(!txt.contains("take_cli_2"), "got {txt}");

    // 2. Markdown export with -- terminator for dash-prefixed query
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-takes", "--format=md", "--takes-dir"])
        .arg(&takes_dir)
        .args(["--", "--prod"])
        .output()
        .expect("run --export-takes md");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let md = String::from_utf8_lossy(&out.stdout);
    assert!(md.starts_with("# Past dictations\n"), "got {md}");
    assert!(md.contains("## take_cli_1"), "got {md}");
    assert!(!md.contains("take_cli_2"), "got {md}");

    // 3. Reject invalid --format
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-takes", "--format", "docx", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --export-takes invalid format");
    assert!(!out.status.success());

    // 4. Value-taking flags (--status, --limit) do not get their value token stripped as --format
    let out = std::process::Command::new(pellin_bin())
        .args(["--export-takes", "--status", "--format", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --export-takes --status --format");
    assert!(!out.status.success());
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        stderr.contains("invalid `--status`"),
        "expected invalid --status error, got: {stderr}"
    );

    let out = std::process::Command::new(pellin_bin())
        .args(["--export-takes", "--limit", "--format", "--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --export-takes --limit --format");
    assert!(!out.status.success());
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        stderr.contains("invalid `--limit`"),
        "expected invalid --limit error, got: {stderr}"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_record_edit_supports_dry_run_staging_sovereignty_and_guards() {
    let dir = unique_temp_dir("cli_record_edit");
    let dict_path = dir.join("dictionary.json");

    // 1. --dry-run previews novel suggestions without creating dictionary.json
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated",
            "ask claud about eleven labs",
            "--edited",
            "ask Claude about ElevenLabs",
            "--dry-run",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --record-edit --dry-run");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("\"dry_run\":true"), "got {stdout}");
    assert!(stdout.contains("\"staged_ids\":[]"), "got {stdout}");
    assert!(stdout.contains("\"spoken\":\"claud\""), "got {stdout}");
    assert!(
        stdout.contains("\"written\":\"ElevenLabs\""),
        "got {stdout}"
    );
    assert!(
        !dict_path.exists(),
        "--dry-run must not create dictionary file"
    );

    // 2. Real --record-edit stages entries as Staged/Suggested (never Active)
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated=ask claud about eleven labs",
            "--edited=ask Claude about ElevenLabs",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --record-edit");
    assert!(
        out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("\"dry_run\":false"), "got {stdout}");
    assert!(
        !stdout.contains("\"staged_ids\":[]"),
        "expected staged ids: {stdout}"
    );
    assert!(dict_path.exists());

    let store = pellin_core::dictionary::DictionaryStore::load_json(&dict_path).unwrap();
    assert_eq!(store.entries().len(), 2);
    assert!(store
        .entries()
        .iter()
        .all(|e| e.status == pellin_core::dictionary::EntryStatus::Staged
            && e.source == pellin_core::dictionary::EntrySource::Suggested));

    // 3. Repeat --record-edit deduplicates case-insensitively and stages 0 new entries
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated",
            "ask CLAUD about Eleven Labs",
            "--edited",
            "ask Claude about ElevenLabs",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --record-edit repeat");
    assert!(out.status.success());
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("\"staged_ids\":[]"), "got {stdout}");
    assert!(stdout.contains("\"suggestions\":[]"), "got {stdout}");

    // 4. 0-suggestion edit on a missing dictionary file must not create dictionary.json
    let empty_dict_path = dir.join("never_created.json");
    let out = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated",
            "hello world",
            "--edited",
            "hello world",
            "--dictionary",
        ])
        .arg(&empty_dict_path)
        .output()
        .expect("run --record-edit 0-suggestion");
    assert!(out.status.success());
    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(stdout.contains("\"staged_ids\":[]"), "got {stdout}");
    assert!(stdout.contains("\"suggestions\":[]"), "got {stdout}");
    assert!(
        !empty_dict_path.exists(),
        "0-suggestion --record-edit must not create missing dictionary file"
    );

    // 5. Missing required --edited, empty/whitespace values, duplicate --dry-run,
    // unknown flags, and unexpected positional args are rejected
    for bad_args in [
        vec!["--record-edit", "--dictated", "hello"],
        vec!["--record-edit", "--dictated", "   ", "--edited", "world"],
        vec!["--record-edit", "--dictated=hello", "--edited=  "],
        vec![
            "--record-edit",
            "--dictated",
            "a",
            "--edited",
            "b",
            "--dry-run",
            "--dry-run",
        ],
        vec![
            "--record-edit",
            "--dictated",
            "a",
            "--edited",
            "b",
            "--bogus",
        ],
        vec![
            "--record-edit",
            "--dictated",
            "a",
            "--edited",
            "b",
            "extra_positional",
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --record-edit");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_search_words_filters_by_query_status_enabled_limit_and_guards() {
    let dir = std::env::temp_dir().join(format!(
        "pellin_cli_search_words_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    let missing_dict = dir.join("missing_dictionary.json");

    // 1. Missing dictionary file returns [] without creating the file on disk
    let out = std::process::Command::new(pellin_bin())
        .args(["--search-words", "--query", "veeqo", "--dictionary"])
        .arg(&missing_dict)
        .output()
        .expect("run --search-words on missing dictionary");
    assert!(
        out.status.success(),
        "missing dictionary --search-words failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(String::from_utf8_lossy(&out.stdout).trim(), "[]");
    assert!(
        !missing_dict.exists(),
        "--search-words must not create missing dictionary file"
    );

    // 2. Seed active (enabled + disabled) and staged entries
    let dict_path = dir.join("dictionary.json");
    let seed_active = std::process::Command::new(pellin_bin())
        .args(["--add-word", "--spoken", "veeko", "Veeqo", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("seed active word 1");
    assert!(
        seed_active.status.success(),
        "seed active word 1 failed: {}",
        String::from_utf8_lossy(&seed_active.stderr)
    );

    let seed_disabled = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "--spoken",
            "veeco",
            "--disabled",
            "Veeqo Legacy",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("seed active word 2");
    assert!(
        seed_disabled.status.success(),
        "seed active word 2 failed: {}",
        String::from_utf8_lossy(&seed_disabled.stderr)
    );

    let seed_staged = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated",
            "deploy veeko-stage now",
            "--edited",
            "deploy Veeqo-Stage now",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("seed staged word");
    assert!(seed_staged.status.success());

    // 3. Query + status + enabled + limit filtering (supports both --flag val and --flag=val)
    let active_enabled = std::process::Command::new(pellin_bin())
        .args([
            "--search-words",
            "--query=VEEQO",
            "--status",
            "active",
            "--enabled=true",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --search-words active enabled");
    assert!(active_enabled.status.success());
    let active_json = String::from_utf8_lossy(&active_enabled.stdout);
    assert!(
        active_json.contains("\"written\":\"Veeqo\""),
        "got {active_json}"
    );
    assert!(!active_json.contains("Veeqo Legacy"), "got {active_json}");
    assert!(!active_json.contains("Veeqo-Stage"), "got {active_json}");

    let staged_only = std::process::Command::new(pellin_bin())
        .args(["--search-words", "--status=staged", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --search-words staged");
    assert!(staged_only.status.success());
    let staged_json = String::from_utf8_lossy(&staged_only.stdout);
    assert!(staged_json.contains("Veeqo-Stage"), "got {staged_json}");
    assert!(
        !staged_json.contains("\"written\":\"Veeqo\""),
        "got {staged_json}"
    );

    let limit_zero = std::process::Command::new(pellin_bin())
        .args(["--search-words", "--limit", "0", "--dictionary"])
        .arg(&dict_path)
        .output()
        .expect("run --search-words --limit 0");
    assert!(limit_zero.status.success());
    assert_eq!(String::from_utf8_lossy(&limit_zero.stdout).trim(), "[]");

    let limit_one = std::process::Command::new(pellin_bin())
        .args([
            "--search-words",
            "--query",
            "veeqo",
            "--limit=1",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --search-words --limit=1");
    assert!(limit_one.status.success());
    let limit_one_json = String::from_utf8_lossy(&limit_one.stdout);
    assert_eq!(
        limit_one_json.matches("\"id\":\"").count(),
        1,
        "got {limit_one_json}"
    );

    // 4. Invalid status, invalid enabled, invalid limit, duplicate flags, unknown flags,
    // and unexpected positional args are rejected
    for bad_args in [
        vec!["--search-words", "--status", "bogus"],
        vec!["--search-words", "--enabled", "maybe"],
        vec!["--search-words", "--limit", "abc"],
        vec!["--search-words", "--limit", "-1"],
        vec!["--search-words", "--query", "a", "--query", "b"],
        vec!["--search-words", "--status", "active", "--status=staged"],
        vec!["--search-words", "--enabled", "true", "--enabled=false"],
        vec!["--search-words", "--limit", "1", "--limit=2"],
        vec!["--search-words", "--bogus"],
        vec!["--search-words", "extra_positional"],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --search-words");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_search_snippets_filters_json_and_rejects_invalid_args() {
    let dir =
        std::env::temp_dir().join(format!("pellin-cli-search-snippets-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let snip_path = dir.join("snippets.json");

    // 1. Missing snippets file returns empty JSON array without creating file
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--search-snippets", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --search-snippets on missing file");
    assert!(
        empty_out.status.success(),
        "missing file search failed: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    assert_eq!(String::from_utf8_lossy(&empty_out.stdout).trim(), "[]");
    assert!(!snip_path.exists());

    // 2. Seed enabled + disabled snippets
    let seed_enabled = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "my calendly",
            "https://cal.com/joel",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("seed enabled snippet");
    assert!(
        seed_enabled.status.success(),
        "seed enabled failed: {}",
        String::from_utf8_lossy(&seed_enabled.stderr)
    );

    let seed_disabled = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "secret note",
            "hidden vault cal",
            "--disabled",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("seed disabled snippet");
    assert!(
        seed_disabled.status.success(),
        "seed disabled failed: {}",
        String::from_utf8_lossy(&seed_disabled.stderr)
    );

    // 3. Query + enabled + limit filtering (supports both --flag val and --flag=val)
    let enabled_only = std::process::Command::new(pellin_bin())
        .args([
            "--search-snippets",
            "--query=CAL",
            "--enabled=true",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run --search-snippets enabled");
    assert!(enabled_only.status.success());
    let enabled_json = String::from_utf8_lossy(&enabled_only.stdout);
    assert!(
        enabled_json.contains("\"trigger\":\"my calendly\""),
        "got {enabled_json}"
    );
    assert!(!enabled_json.contains("secret note"), "got {enabled_json}");

    let disabled_only = std::process::Command::new(pellin_bin())
        .args([
            "--search-snippets",
            "--enabled",
            "false",
            &format!("--snippets={}", snip_path.display()),
        ])
        .output()
        .expect("run --search-snippets disabled");
    assert!(disabled_only.status.success());
    let disabled_json = String::from_utf8_lossy(&disabled_only.stdout);
    assert!(
        disabled_json.contains("\"trigger\":\"secret note\""),
        "got {disabled_json}"
    );
    assert!(
        !disabled_json.contains("my calendly"),
        "got {disabled_json}"
    );

    let limit_zero = std::process::Command::new(pellin_bin())
        .args(["--search-snippets", "--limit", "0", "--snippets"])
        .arg(&snip_path)
        .output()
        .expect("run --search-snippets --limit 0");
    assert!(limit_zero.status.success());
    assert_eq!(String::from_utf8_lossy(&limit_zero.stdout).trim(), "[]");

    let limit_one = std::process::Command::new(pellin_bin())
        .args([
            "--search-snippets",
            "--query",
            "cal",
            "--limit=1",
            "--snippets",
        ])
        .arg(&snip_path)
        .output()
        .expect("run --search-snippets --limit=1");
    assert!(limit_one.status.success());
    let limit_one_json = String::from_utf8_lossy(&limit_one.stdout);
    assert_eq!(
        limit_one_json.matches("\"id\":\"").count(),
        1,
        "got {limit_one_json}"
    );

    // 4. Invalid/missing/duplicate/unknown/positional arguments are rejected
    let snip_str = snip_path.to_string_lossy().to_string();
    for bad_args in [
        vec!["--search-snippets", "--enabled", "maybe"],
        vec!["--search-snippets", "--limit", "abc"],
        vec!["--search-snippets", "--limit", "-1"],
        vec!["--search-snippets", "--query"],
        vec!["--search-snippets", "--enabled"],
        vec!["--search-snippets", "--limit"],
        vec!["--search-snippets", "--snippets"],
        vec!["--search-snippets", "--query", "a", "--query", "b"],
        vec!["--search-snippets", "--enabled", "true", "--enabled=false"],
        vec!["--search-snippets", "--limit", "1", "--limit=2"],
        vec![
            "--search-snippets",
            "--snippets",
            &snip_str,
            "--snippets",
            &snip_str,
        ],
        vec!["--search-snippets", "--bogus"],
        vec!["--search-snippets", "extra_positional"],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --search-snippets");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_update_word_edits_active_and_staged_in_place_and_enforces_guards() {
    let dir = std::env::temp_dir().join(format!("pellin-cli-update-word-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let dict_path = dir.join("dictionary.json");

    // 1. Seed active and staged entries
    let seed_active = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "--id",
            "w1",
            "--spoken",
            "veeqo",
            "Veeqo",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("seed active");
    assert!(seed_active.status.success());

    let seed_staged = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "--id",
            "w2",
            "--staged",
            "--spoken",
            "claud",
            "Claude",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("seed staged");
    assert!(seed_staged.status.success());

    // 2. Update active word in place
    let upd_active = std::process::Command::new(pellin_bin())
        .args([
            "--update-word",
            "w1",
            "--written",
            "Veeqo Pro",
            "--spoken",
            "veeko",
            "--spoken=VEEKO",
            "--case-sensitive=false",
            "--whole-word=true",
            "--dictionary",
        ])
        .arg(&dict_path)
        .output()
        .expect("run --update-word active");
    assert!(
        upd_active.status.success(),
        "update active failed: {}",
        String::from_utf8_lossy(&upd_active.stderr)
    );
    let upd_active_json = String::from_utf8_lossy(&upd_active.stdout);
    assert!(
        upd_active_json.contains("\"written\":\"Veeqo Pro\""),
        "got {upd_active_json}"
    );
    assert!(
        upd_active_json.contains("\"spoken\":[\"veeko\"]"),
        "got {upd_active_json}"
    );
    assert!(
        upd_active_json.contains("\"status\":\"active\""),
        "got {upd_active_json}"
    );
    assert!(
        upd_active_json.contains("\"active_rules\":1"),
        "got {upd_active_json}"
    );

    // 3. Partial update on staged word preserves spoken & staged status (ADR-003)
    let upd_staged = std::process::Command::new(pellin_bin())
        .args([
            "--update-word",
            "w2",
            "--written=Claude AI",
            &format!("--dictionary={}", dict_path.display()),
        ])
        .output()
        .expect("run --update-word staged");
    assert!(
        upd_staged.status.success(),
        "update staged failed: {}",
        String::from_utf8_lossy(&upd_staged.stderr)
    );
    let upd_staged_json = String::from_utf8_lossy(&upd_staged.stdout);
    assert!(
        upd_staged_json.contains("\"written\":\"Claude AI\""),
        "got {upd_staged_json}"
    );
    assert!(
        upd_staged_json.contains("\"spoken\":[\"claud\"]"),
        "got {upd_staged_json}"
    );
    assert!(
        upd_staged_json.contains("\"status\":\"staged\""),
        "got {upd_staged_json}"
    );
    assert!(
        upd_staged_json.contains("\"active_rules\":1"),
        "got {upd_staged_json}"
    );

    // 4. Guards: missing id, no-op update, unknown id, invalid bools, duplicates, unknown/extra args
    let dict_str = dict_path.to_string_lossy().to_string();
    for bad_args in [
        vec!["--update-word", "--dictionary", &dict_str],
        vec!["--update-word", "w1", "--dictionary", &dict_str],
        vec![
            "--update-word",
            "missing-id",
            "--written",
            "X",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--written",
            "   ",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--case-sensitive",
            "maybe",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--whole-word",
            "maybe",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--written",
            "A",
            "--written=B",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--case-sensitive",
            "true",
            "--case-sensitive=false",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--whole-word",
            "true",
            "--whole-word=false",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--update-word",
            "w1",
            "--written",
            "A",
            "--dictionary",
            &dict_str,
            "--dictionary",
            &dict_str,
        ],
        vec!["--update-word", "w1", "--bogus", "--dictionary", &dict_str],
        vec![
            "--update-word",
            "w1",
            "extra_pos",
            "--written",
            "A",
            "--dictionary",
            &dict_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --update-word");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_approve_and_reject_all_words_batch_review_and_guards() {
    let dir = std::env::temp_dir().join(format!(
        "pellin-cli-batch-staged-words-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let dict_path = dir.join("dictionary.json");
    let dict_str = dict_path.to_string_lossy().to_string();

    // Seed 1 active + 2 staged entries
    for args in [
        vec!["--add-word", "--id", "w1", "--spoken", "veeqo", "Veeqo"],
        vec![
            "--add-word",
            "--id",
            "s1",
            "--staged",
            "--spoken",
            "claud",
            "Claude",
        ],
        vec![
            "--add-word",
            "--id",
            "s2",
            "--staged",
            "--spoken",
            "kube",
            "kubectl",
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(args)
            .args(["--dictionary", &dict_str])
            .output()
            .expect("seed word");
        assert!(out.status.success());
    }

    // Batch approve all staged words
    let app = std::process::Command::new(pellin_bin())
        .args(["--approve-all-words", "--dictionary", &dict_str])
        .output()
        .expect("run --approve-all-words");
    assert!(
        app.status.success(),
        "approve-all failed: {}",
        String::from_utf8_lossy(&app.stderr)
    );
    let app_json = String::from_utf8_lossy(&app.stdout);
    assert!(
        app_json.contains("\"approved_ids\":[\"s1\",\"s2\"]"),
        "got {app_json}"
    );
    assert!(app_json.contains("\"approved_count\":2"), "got {app_json}");
    assert!(app_json.contains("\"active_count\":3"), "got {app_json}");
    assert!(app_json.contains("\"staged_count\":0"), "got {app_json}");
    assert!(app_json.contains("\"active_rules\":3"), "got {app_json}");

    // Second approve-all is a clean 0-count no-op
    let app2 = std::process::Command::new(pellin_bin())
        .args(["--approve-all-words", &format!("--dictionary={dict_str}")])
        .output()
        .expect("run second --approve-all-words");
    assert!(app2.status.success());
    let app2_json = String::from_utf8_lossy(&app2.stdout);
    assert!(
        app2_json.contains("\"approved_count\":0"),
        "got {app2_json}"
    );

    // Seed 2 more staged entries and batch reject them
    for args in [
        vec![
            "--add-word",
            "--id",
            "r1",
            "--staged",
            "--spoken",
            "prome",
            "Prometheus",
        ],
        vec![
            "--add-word",
            "--id",
            "r2",
            "--staged",
            "--spoken",
            "graf",
            "Grafana",
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(args)
            .args(["--dictionary", &dict_str])
            .output()
            .expect("seed staged");
        assert!(out.status.success());
    }

    let rej = std::process::Command::new(pellin_bin())
        .args(["--reject-all-words", &format!("--dictionary={dict_str}")])
        .output()
        .expect("run --reject-all-words");
    assert!(
        rej.status.success(),
        "reject-all failed: {}",
        String::from_utf8_lossy(&rej.stderr)
    );
    let rej_json = String::from_utf8_lossy(&rej.stdout);
    assert!(
        rej_json.contains("\"rejected_ids\":[\"r1\",\"r2\"]"),
        "got {rej_json}"
    );
    assert!(rej_json.contains("\"rejected_count\":2"), "got {rej_json}");
    assert!(rej_json.contains("\"active_count\":3"), "got {rej_json}");
    assert!(rej_json.contains("\"staged_count\":0"), "got {rej_json}");

    // Verify --postprocess reflects approved words and excludes rejected words
    let pp = std::process::Command::new(pellin_bin())
        .args([
            "--postprocess",
            "ask claud and prome",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("run --postprocess");
    assert!(pp.status.success());
    let pp_json = String::from_utf8_lossy(&pp.stdout);
    assert!(
        pp_json.contains("\"text\":\"ask Claude and prome\""),
        "got {pp_json}"
    );

    // Guards: unknown flags, extra positional args, duplicate --dictionary
    for bad_args in [
        vec!["--approve-all-words", "--bogus", "--dictionary", &dict_str],
        vec!["--approve-all-words", "extra", "--dictionary", &dict_str],
        vec![
            "--approve-all-words",
            "--dictionary",
            &dict_str,
            "--dictionary",
            &dict_str,
        ],
        vec!["--reject-all-words", "--bogus", "--dictionary", &dict_str],
        vec!["--reject-all-words", "extra", "--dictionary", &dict_str],
        vec![
            "--reject-all-words",
            "--dictionary",
            &dict_str,
            "--dictionary",
            &dict_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid batch staged words");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_clear_takes_filters_status_and_protects_active_and_orphaned() {
    let dir = unique_temp_dir("cli_clear_takes");
    let missing_dir = dir.join("does_not_exist");
    let missing_str = missing_dir.to_string_lossy().to_string();

    // Non-existent takes dir returns empty PruneReport without creating the directory.
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--clear-takes", "--takes-dir", &missing_str])
        .output()
        .expect("run --clear-takes missing dir");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
    assert!(
        empty_json.contains("\"deleted_take_ids\":[]"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"reclaimed_bytes\":0"),
        "got {empty_json}"
    );
    assert!(!missing_dir.exists(), "must not create missing takes dir");

    let takes_dir = dir.join("takes");
    let takes_str = takes_dir.to_string_lossy().to_string();
    let store = pellin_common::take_lifecycle::TakeStore::new(&takes_dir).expect("store");
    let wav = vec![0x52u8; pellin_common::take_lifecycle::MIN_WAV_BYTES + 48];

    store.begin_recording("take_pending").expect("begin");
    store.commit_audio("take_pending", &wav).expect("commit");
    store.begin_recording("take_orph").expect("begin");
    store.commit_audio("take_orph", &wav).expect("commit");
    store
        .mark_orphaned("take_orph", "crash".to_string())
        .expect("orphan");
    store.begin_recording("take_fail").expect("begin");
    store.commit_audio("take_fail", &wav).expect("commit");
    store
        .mark_failed("take_fail", "empty".to_string())
        .expect("fail");
    store.begin_recording("take_del").expect("begin");
    store.commit_audio("take_del", &wav).expect("commit");
    store
        .mark_delivered("take_del", "hello".to_string(), "hello".to_string())
        .expect("deliver");

    // 1. Clear only failed takes.
    let fail_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--status",
            "failed",
        ])
        .output()
        .expect("run --clear-takes --status failed");
    assert!(
        fail_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&fail_out.stderr)
    );
    let fail_json = String::from_utf8_lossy(&fail_out.stdout);
    assert!(
        fail_json.contains("\"deleted_take_ids\":[\"take_fail\"]"),
        "got {fail_json}"
    );
    assert!(
        fail_json.contains("\"preserved_orphaned\":1"),
        "got {fail_json}"
    );
    assert!(
        fail_json.contains("\"preserved_active\":1"),
        "got {fail_json}"
    );

    // 2. Default clear removes delivered, preserves orphaned & active.
    let del_out = std::process::Command::new(pellin_bin())
        .args(["--clear-takes", &format!("--takes-dir={takes_str}")])
        .output()
        .expect("run --clear-takes default");
    assert!(
        del_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&del_out.stderr)
    );
    let del_json = String::from_utf8_lossy(&del_out.stdout);
    assert!(
        del_json.contains("\"deleted_take_ids\":[\"take_del\"]"),
        "got {del_json}"
    );
    assert!(
        del_json.contains("\"preserved_orphaned\":1"),
        "got {del_json}"
    );
    assert!(
        del_json.contains("\"preserved_active\":1"),
        "got {del_json}"
    );

    // 3. --include-orphaned clears orphaned while preserving active.
    let orph_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--include-orphaned",
        ])
        .output()
        .expect("run --clear-takes --include-orphaned");
    assert!(
        orph_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&orph_out.stderr)
    );
    let orph_json = String::from_utf8_lossy(&orph_out.stdout);
    assert!(
        orph_json.contains("\"deleted_take_ids\":[\"take_orph\"]"),
        "got {orph_json}"
    );
    assert!(
        orph_json.contains("\"preserved_orphaned\":0"),
        "got {orph_json}"
    );
    assert!(
        orph_json.contains("\"preserved_active\":1"),
        "got {orph_json}"
    );
    assert_eq!(store.list_all().expect("list").len(), 1);

    // 4. Guards: active statuses, invalid status, unknown flag, extra positional, duplicate flags.
    for bad_args in [
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--status",
            "recording",
        ],
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--status=pending_decode",
        ],
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--status",
            "bogus",
        ],
        vec!["--clear-takes", "--takes-dir", &takes_str, "--bogus"],
        vec!["--clear-takes", "--takes-dir", &takes_str, "extra"],
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--takes-dir",
            &takes_str,
        ],
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--status",
            "delivered",
            "--status",
            "failed",
        ],
        vec![
            "--clear-takes",
            "--takes-dir",
            &takes_str,
            "--include-orphaned",
            "--include-orphaned",
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --clear-takes");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_batch_toggle_snippets_parity_and_guards() {
    let dir = unique_temp_dir("cli_batch_toggle_snippets");
    let snip_path = dir.join("snippets.json");
    let snip_str = snip_path.to_string_lossy().to_string();

    // 1. Empty / missing store no-op returns zero counts without creating snippets.json
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--disable-all-snippets", "--snippets", &snip_str])
        .output()
        .expect("run empty --disable-all-snippets");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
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

    // Seed two snippets (one enabled, one disabled) via CLI
    let add1 = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "my calendly",
            "https://cal.com/joel",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet 1");
    assert!(add1.status.success());
    let add2 = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "sign off",
            "Best, Joel",
            "--disabled",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet 2");
    assert!(add2.status.success());

    // 2. --disable-all-snippets disables only the enabled snippet
    let dis_out = std::process::Command::new(pellin_bin())
        .args(["--disable-all-snippets", &format!("--snippets={snip_str}")])
        .output()
        .expect("run --disable-all-snippets");
    assert!(
        dis_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&dis_out.stderr)
    );
    let dis_json = String::from_utf8_lossy(&dis_out.stdout);
    assert!(dis_json.contains("\"updated_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"enabled\":false"), "got {dis_json}");
    assert!(dis_json.contains("\"total_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"active_patterns\":0"), "got {dis_json}");

    // 3. --enable-all-snippets enables both snippets
    let en_out = std::process::Command::new(pellin_bin())
        .args(["--enable-all-snippets", "--snippets", &snip_str])
        .output()
        .expect("run --enable-all-snippets");
    assert!(
        en_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&en_out.stderr)
    );
    let en_json = String::from_utf8_lossy(&en_out.stdout);
    assert!(en_json.contains("\"updated_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"enabled\":true"), "got {en_json}");
    assert!(en_json.contains("\"total_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"active_patterns\":2"), "got {en_json}");

    // 4. Second --enable-all-snippets is an idempotent no-op
    let noop_out = std::process::Command::new(pellin_bin())
        .args(["--enable-all-snippets", "--snippets", &snip_str])
        .output()
        .expect("run noop --enable-all-snippets");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"updated_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"updated_count\":0"), "got {noop_json}");
    assert!(
        noop_json.contains("\"active_patterns\":2"),
        "got {noop_json}"
    );

    // 5. Guards: unknown flag, extra positional, duplicate --snippets
    for bad_args in [
        vec!["--enable-all-snippets", "--bogus"],
        vec!["--disable-all-snippets", "extra"],
        vec![
            "--enable-all-snippets",
            "--snippets",
            &snip_str,
            "--snippets",
            &snip_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid batch toggle snippets");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_clear_snippets_parity_and_guards() {
    let dir = unique_temp_dir("cli_clear_snippets");
    let snip_path = dir.join("snippets.json");
    let snip_str = snip_path.to_string_lossy().to_string();

    // 1. Missing/empty store no-op returns zero counts without creating snippets.json
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--clear-snippets", "--snippets", &snip_str])
        .output()
        .expect("run empty --clear-snippets");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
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

    // Seed three snippets (two enabled, one disabled) via CLI
    for args in [
        vec![
            "--add-snippet",
            "my calendly",
            "https://cal.com/joel",
            "--snippets",
            &snip_str,
        ],
        vec![
            "--add-snippet",
            "sign off",
            "Best, Joel",
            "--disabled",
            "--snippets",
            &snip_str,
        ],
        vec![
            "--add-snippet",
            "support email",
            "help@example.com",
            "--snippets",
            &snip_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("seed snippet");
        assert!(out.status.success());
    }

    // 2. --clear-snippets --enabled=false removes only the disabled snippet
    let dis_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-snippets",
            "--enabled=false",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("run --clear-snippets --enabled=false");
    assert!(
        dis_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&dis_out.stderr)
    );
    let dis_json = String::from_utf8_lossy(&dis_out.stdout);
    assert!(dis_json.contains("\"removed_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"remaining_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"active_patterns\":2"), "got {dis_json}");

    // 3. Repeated --clear-snippets --enabled false is an idempotent no-op
    let noop_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-snippets",
            "--enabled",
            "false",
            &format!("--snippets={snip_str}"),
        ])
        .output()
        .expect("run noop --clear-snippets --enabled false");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"removed_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"removed_count\":0"), "got {noop_json}");
    assert!(
        noop_json.contains("\"remaining_count\":2"),
        "got {noop_json}"
    );
    assert!(
        noop_json.contains("\"active_patterns\":2"),
        "got {noop_json}"
    );

    // 4. --clear-snippets (unfiltered) clears the remaining 2 enabled snippets
    let all_out = std::process::Command::new(pellin_bin())
        .args(["--clear-snippets", "--snippets", &snip_str])
        .output()
        .expect("run --clear-snippets all");
    assert!(all_out.status.success());
    let all_json = String::from_utf8_lossy(&all_out.stdout);
    assert!(all_json.contains("\"removed_count\":2"), "got {all_json}");
    assert!(all_json.contains("\"remaining_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"active_patterns\":0"), "got {all_json}");

    // 5. Guards: unknown flag, extra positional, invalid/missing/duplicate --enabled, duplicate --snippets
    for bad_args in [
        vec!["--clear-snippets", "--bogus"],
        vec!["--clear-snippets", "extra"],
        vec!["--clear-snippets", "--enabled", "maybe"],
        vec!["--clear-snippets", "--enabled"],
        vec![
            "--clear-snippets",
            "--enabled",
            "true",
            "--enabled",
            "false",
        ],
        vec![
            "--clear-snippets",
            "--snippets",
            &snip_str,
            "--snippets",
            &snip_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --clear-snippets");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_batch_toggle_words_parity_sovereignty_and_guards() {
    let dir = unique_temp_dir("cli_batch_toggle_words");
    let dict_path = dir.join("dictionary.json");
    let dict_str = dict_path.to_string_lossy().to_string();

    // 1. Missing/empty store no-op returns zero counts without creating dictionary.json
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--disable-all-words", "--dictionary", &dict_str])
        .output()
        .expect("run empty --disable-all-words");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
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

    // Seed two active entries and one staged entry via CLI
    for args in [
        vec![
            "--add-word",
            "Kubernetes",
            "--spoken",
            "kuber netes",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--add-word",
            "PostgreSQL",
            "--spoken",
            "post gres",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--add-word",
            "kubectl",
            "--spoken",
            "kube ctl",
            "--staged",
            "--dictionary",
            &dict_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("seed word");
        assert!(
            out.status.success(),
            "seed failed for {args:?}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
    }

    // 2. --disable-all-words disables both active entries and leaves staged untouched
    let dis_out = std::process::Command::new(pellin_bin())
        .args(["--disable-all-words", &format!("--dictionary={dict_str}")])
        .output()
        .expect("run --disable-all-words");
    assert!(
        dis_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&dis_out.stderr)
    );
    let dis_json = String::from_utf8_lossy(&dis_out.stdout);
    assert!(dis_json.contains("\"updated_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"enabled\":false"), "got {dis_json}");
    assert!(dis_json.contains("\"active_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"staged_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"active_rules\":0"), "got {dis_json}");

    // 3. Repeated --disable-all-words is an idempotent no-op
    let noop_out = std::process::Command::new(pellin_bin())
        .args(["--disable-all-words", "--dictionary", &dict_str])
        .output()
        .expect("run noop --disable-all-words");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"updated_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"updated_count\":0"), "got {noop_json}");

    // 4. --enable-all-words re-enables both active entries; staged stays staged
    let en_out = std::process::Command::new(pellin_bin())
        .args(["--enable-all-words", "--dictionary", &dict_str])
        .output()
        .expect("run --enable-all-words");
    assert!(
        en_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&en_out.stderr)
    );
    let en_json = String::from_utf8_lossy(&en_out.stdout);
    assert!(en_json.contains("\"updated_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"enabled\":true"), "got {en_json}");
    assert!(en_json.contains("\"active_count\":2"), "got {en_json}");
    assert!(en_json.contains("\"staged_count\":1"), "got {en_json}");
    assert!(en_json.contains("\"active_rules\":2"), "got {en_json}");

    // 5. Guards: unknown flag, extra positional, duplicate --dictionary
    for bad_args in [
        vec!["--enable-all-words", "--bogus"],
        vec!["--disable-all-words", "extra"],
        vec![
            "--enable-all-words",
            "--dictionary",
            &dict_str,
            "--dictionary",
            &dict_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid batch toggle words");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_clear_words_parity_filters_and_guards() {
    let dir = unique_temp_dir("cli_clear_words");
    let dict_path = dir.join("dictionary.json");
    let dict_str = dict_path.to_string_lossy().to_string();

    // 1. Missing/empty store no-op returns zero counts without creating dictionary.json
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--clear-words", "--dictionary", &dict_str])
        .output()
        .expect("run empty --clear-words");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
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

    // Seed two active entries (one disabled) and one staged entry via CLI
    for args in [
        vec![
            "--add-word",
            "Kubernetes",
            "--spoken",
            "kuber netes",
            "--id",
            "w-a1",
            "--dictionary",
            &dict_str,
        ],
        vec![
            "--add-word",
            "PostgreSQL",
            "--spoken",
            "post gres",
            "--id",
            "w-a2",
            "--dictionary",
            &dict_str,
        ],
        vec!["--disable-word", "w-a2", "--dictionary", &dict_str],
        vec![
            "--add-word",
            "kubectl",
            "--spoken",
            "kube ctl",
            "--id",
            "w-s1",
            "--staged",
            "--dictionary",
            &dict_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&args)
            .output()
            .expect("seed word");
        assert!(
            out.status.success(),
            "seed failed for {args:?}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
    }

    // 2. --clear-words --status active --enabled false removes only w-a2
    let dis_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-words",
            "--status",
            "active",
            "--enabled=false",
            &format!("--dictionary={dict_str}"),
        ])
        .output()
        .expect("run filtered --clear-words");
    assert!(
        dis_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&dis_out.stderr)
    );
    let dis_json = String::from_utf8_lossy(&dis_out.stdout);
    assert!(
        dis_json.contains("\"removed_ids\":[\"w-a2\"]"),
        "got {dis_json}"
    );
    assert!(dis_json.contains("\"removed_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"active_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"staged_count\":1"), "got {dis_json}");
    assert!(dis_json.contains("\"remaining_count\":2"), "got {dis_json}");
    assert!(dis_json.contains("\"active_rules\":1"), "got {dis_json}");

    // 3. Repeated filtered --clear-words is an idempotent no-op preserving exact disk bytes
    let raw_before = std::fs::read(&dict_path).expect("read dictionary.json");
    let noop_out = std::process::Command::new(pellin_bin())
        .args([
            "--clear-words",
            "--status=active",
            "--enabled",
            "false",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("run noop --clear-words");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"removed_ids\":[]"), "got {noop_json}");
    assert!(noop_json.contains("\"removed_count\":0"), "got {noop_json}");
    let raw_after = std::fs::read(&dict_path).expect("re-read dictionary.json");
    assert_eq!(raw_before, raw_after);

    // 4. --clear-words (unfiltered) removes w-a1 and w-s1 in order
    let all_out = std::process::Command::new(pellin_bin())
        .args(["--clear-words", "--dictionary", &dict_str])
        .output()
        .expect("run unfiltered --clear-words");
    assert!(
        all_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&all_out.stderr)
    );
    let all_json = String::from_utf8_lossy(&all_out.stdout);
    assert!(
        all_json.contains("\"removed_ids\":[\"w-a1\",\"w-s1\"]"),
        "got {all_json}"
    );
    assert!(all_json.contains("\"removed_count\":2"), "got {all_json}");
    assert!(all_json.contains("\"active_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"staged_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"remaining_count\":0"), "got {all_json}");
    assert!(all_json.contains("\"active_rules\":0"), "got {all_json}");

    // 5. Guards: invalid --status, invalid --enabled, duplicate flags, unknown flag, positional, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec!["--clear-words", "--status", "bogus"],
        vec!["--clear-words", "--enabled", "maybe"],
        vec!["--clear-words", "--status", "active", "--status", "staged"],
        vec!["--clear-words", "--enabled", "true", "--enabled", "false"],
        vec!["--clear-words", "--bogus"],
        vec!["--clear-words", "extra"],
        vec!["--clear-words", "--dictionary", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --clear-words");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_reset_settings_parity_noop_and_guards() {
    let dir = unique_temp_dir("cli_reset_settings");
    let settings_path = dir.join("settings.json");
    let settings_str = settings_path.to_string_lossy().to_string();

    // 1. Missing settings file no-op returns reset=false without creating settings.json
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--reset-settings", "--settings", &settings_str])
        .output()
        .expect("run empty --reset-settings");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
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

    // 2. Customize settings via --update-settings
    let update_out = std::process::Command::new(pellin_bin())
        .args([
            "--update-settings",
            "--settings",
            &settings_str,
            "--engine",
            "cohere-2-nano",
            "--cleanup",
            "true",
            "--max-delivered",
            "11",
            "--max-failed",
            "4",
            "--max-wav-bytes",
            "99999",
            "--add-verbatim-app",
            "notepad.exe",
        ])
        .output()
        .expect("run --update-settings");
    assert!(
        update_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&update_out.stderr)
    );
    assert!(settings_path.exists());

    // 3. --reset-settings restores factory defaults atomically and returns reset=true
    let reset_out = std::process::Command::new(pellin_bin())
        .args(["--reset-settings", &format!("--settings={settings_str}")])
        .output()
        .expect("run --reset-settings");
    assert!(
        reset_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&reset_out.stderr)
    );
    let reset_json = String::from_utf8_lossy(&reset_out.stdout);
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
        reset_json.contains("\"shortcut_key\":\"Ctrl+Windows\""),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"hands_free_chord\":\"Ctrl+Windows+Space\""),
        "got {reset_json}"
    );
    assert!(
        reset_json.contains("\"verbatim_apps\":[]"),
        "got {reset_json}"
    );

    // 4. Repeated --reset-settings is an idempotent no-op preserving exact disk bytes
    let raw_before = std::fs::read(&settings_path).expect("read settings.json");
    let noop_out = std::process::Command::new(pellin_bin())
        .args(["--reset-settings", "--settings", &settings_str])
        .output()
        .expect("run noop --reset-settings");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"reset\":false"), "got {noop_json}");
    let raw_after = std::fs::read(&settings_path).expect("re-read settings.json");
    assert_eq!(raw_before, raw_after);

    // 5. Guards: duplicate --settings, unknown flag, unexpected positional, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec![
            "--reset-settings",
            "--settings",
            &settings_str,
            "--settings",
            &settings_str,
        ],
        vec!["--reset-settings", "--bogus"],
        vec!["--reset-settings", "extra"],
        vec!["--reset-settings", "--settings", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --reset-settings");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_clear_verbatim_apps_preserves_settings_and_is_idempotent() {
    let dir = std::env::temp_dir().join(format!(
        "pellin-cli-clear-verbatim-apps-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let settings_path = dir.join("settings.json");
    let settings_str = settings_path.to_string_lossy().to_string();

    // 1. Missing file is an idempotent no-op and does not create settings.json
    let missing_out = std::process::Command::new(pellin_bin())
        .args(["--clear-verbatim-apps", "--settings", &settings_str])
        .output()
        .expect("run --clear-verbatim-apps on missing file");
    assert!(
        missing_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&missing_out.stderr)
    );
    let missing_json = String::from_utf8_lossy(&missing_out.stdout);
    assert!(
        missing_json.contains("\"removed_apps\":[]"),
        "got {missing_json}"
    );
    assert!(
        missing_json.contains("\"removed_count\":0"),
        "got {missing_json}"
    );
    assert!(
        missing_json.contains("\"remaining_count\":0"),
        "got {missing_json}"
    );
    assert!(!settings_path.exists());

    // 2. Customize non-verbatim settings + add two custom verbatim apps
    let update_out = std::process::Command::new(pellin_bin())
        .args([
            "--update-settings",
            "--settings",
            &settings_str,
            "--engine",
            "cohere-2-nano",
            "--cleanup",
            "true",
            "--max-delivered",
            "15",
            "--max-failed",
            "6",
            "--max-wav-bytes",
            "65432",
            "--add-verbatim-app",
            "notepad.exe",
            "--add-verbatim-app",
            "obsidian.exe",
        ])
        .output()
        .expect("run --update-settings");
    assert!(
        update_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&update_out.stderr)
    );

    // 3. Clear custom verbatim apps while preserving all other settings & ADR-004 invariants
    let clear_out = std::process::Command::new(pellin_bin())
        .args(["--clear-verbatim-apps", "--settings", &settings_str])
        .output()
        .expect("run --clear-verbatim-apps");
    assert!(
        clear_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&clear_out.stderr)
    );
    let clear_json = String::from_utf8_lossy(&clear_out.stdout);
    assert!(
        clear_json.contains("\"removed_apps\":[\"notepad\",\"obsidian\"]"),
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
        clear_json.contains("\"shortcut_key\":\"Ctrl+Windows\""),
        "got {clear_json}"
    );
    assert!(
        clear_json.contains("\"hands_free_chord\":\"Ctrl+Windows+Space\""),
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
        clear_json.contains("\"max_delivered\":15"),
        "got {clear_json}"
    );
    assert!(clear_json.contains("\"max_failed\":6"), "got {clear_json}");
    assert!(
        clear_json.contains("\"max_total_wav_bytes\":65432"),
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

    // 4. Repeat clear is an idempotent no-op preserving exact disk bytes
    let raw_before = std::fs::read(&settings_path).expect("read settings.json");
    let noop_out = std::process::Command::new(pellin_bin())
        .args(["--clear-verbatim-apps", "--settings", &settings_str])
        .output()
        .expect("run noop --clear-verbatim-apps");
    assert!(noop_out.status.success());
    let noop_json = String::from_utf8_lossy(&noop_out.stdout);
    assert!(noop_json.contains("\"removed_count\":0"), "got {noop_json}");
    let raw_after = std::fs::read(&settings_path).expect("re-read settings.json");
    assert_eq!(raw_before, raw_after);

    // 5. Guards: duplicate --settings, unknown flag, unexpected positional, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec![
            "--clear-verbatim-apps",
            "--settings",
            &settings_str,
            "--settings",
            &settings_str,
        ],
        vec!["--clear-verbatim-apps", "--bogus"],
        vec!["--clear-verbatim-apps", "extra"],
        vec!["--clear-verbatim-apps", "--settings", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --clear-verbatim-apps");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_check_target_app_reports_policy_honors_settings_and_guards() {
    let dir = std::env::temp_dir().join(format!(
        "pellin-cli-check-target-app-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let settings_path = dir.join("settings.json");
    let settings_str = settings_path.to_string_lossy().to_string();

    // 1. Read-only on missing settings.json (does not create file)
    let ai_out = std::process::Command::new(pellin_bin())
        .args([
            "--check-target-app",
            "--settings",
            &settings_str,
            "--app-id",
            "chrome.exe",
            "--window-title",
            "Claude - Google Chrome",
            "--cleanup",
            "true",
        ])
        .output()
        .expect("run --check-target-app for AI window");
    assert!(
        ai_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&ai_out.stderr)
    );
    let ai_json = String::from_utf8_lossy(&ai_out.stdout);
    assert!(
        ai_json.contains("\"app_class\":\"ai_assistant\""),
        "got {ai_json}"
    );
    assert!(
        ai_json.contains("\"normalized_app_id\":\"chrome\""),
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
    assert!(!settings_path.exists());

    // 2. Configure cleanup=true + custom verbatim app notepad.exe
    let update_out = std::process::Command::new(pellin_bin())
        .args([
            "--update-settings",
            "--settings",
            &settings_str,
            "--cleanup",
            "true",
            "--add-verbatim-app",
            "notepad.exe",
        ])
        .output()
        .expect("run --update-settings");
    assert!(update_out.status.success());

    // 3. Custom verbatim app locked even with cleanup_opt_in=true
    let custom_out = std::process::Command::new(pellin_bin())
        .args([
            "--check-target-app",
            "--settings",
            &settings_str,
            "--app-id",
            "Notepad.exe",
        ])
        .output()
        .expect("run --check-target-app for custom app");
    assert!(custom_out.status.success());
    let custom_json = String::from_utf8_lossy(&custom_out.stdout);
    assert!(
        custom_json.contains("\"app_class\":\"standard\""),
        "got {custom_json}"
    );
    assert!(
        custom_json.contains("\"matched_custom_verbatim_app\":\"notepad\""),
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

    // 4. Standard unlocked app gets effective_cleanup=true from settings, or false when overridden
    let std_out = std::process::Command::new(pellin_bin())
        .args([
            "--check-target-app",
            "--settings",
            &settings_str,
            "--app-id=thunderbird.exe",
        ])
        .output()
        .expect("run --check-target-app for standard app");
    assert!(std_out.status.success());
    let std_json = String::from_utf8_lossy(&std_out.stdout);
    assert!(
        std_json.contains("\"verbatim_locked\":false"),
        "got {std_json}"
    );
    assert!(
        std_json.contains("\"effective_cleanup\":true"),
        "got {std_json}"
    );

    // 5. Guards: missing target, duplicate flags, unknown flag, unexpected positional, bad cleanup, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec!["--check-target-app"],
        vec!["--check-target-app", "--app-id", "a", "--app-id", "b"],
        vec!["--check-target-app", "--app-id", "a", "--cleanup", "maybe"],
        vec!["--check-target-app", "--app-id", "a", "--bogus"],
        vec!["--check-target-app", "--app-id", "a", "extra"],
        vec![
            "--check-target-app",
            "--app-id",
            "a",
            "--settings",
            &dir_str,
        ],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --check-target-app");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_word_stats_reports_counts_is_readonly_and_enforces_guards() {
    let dir = unique_temp_dir("cli_word_stats");
    let dict_path = dir.join("dictionary.json");
    let dict_str = dict_path.to_string_lossy().to_string();

    // 1. Missing dictionary.json returns all-zero stats without creating the file
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--word-stats", "--dictionary", &dict_str])
        .output()
        .expect("run empty --word-stats");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    let empty_json = String::from_utf8_lossy(&empty_out.stdout);
    assert!(
        empty_json.contains("\"total_entries\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_entries\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"staged_entries\":0"),
        "got {empty_json}"
    );
    assert!(
        empty_json.contains("\"active_rules\":0"),
        "got {empty_json}"
    );
    assert!(
        !dict_path.exists(),
        "--word-stats must stay read-only when dictionary.json is missing"
    );

    // 2. Seed active enabled, active disabled, imported, and staged suggested entries via CLI
    let add_active = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Kubernetes",
            "--spoken",
            "kuber netties",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("add active word");
    assert!(
        add_active.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add_active.stderr)
    );

    let add_disabled = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "PostgreSQL",
            "--spoken",
            "post gres",
            "--id",
            "pg-disabled",
            "--disabled",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("add second active word");
    assert!(
        add_disabled.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add_disabled.stderr)
    );

    let import_file = dir.join("import.txt");
    std::fs::write(&import_file, "graph ql -> GraphQL\n").expect("write import");
    let imp_out = std::process::Command::new(pellin_bin())
        .args([
            "--import-words",
            &import_file.to_string_lossy(),
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("import words");
    assert!(
        imp_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&imp_out.stderr)
    );

    let rec_out = std::process::Command::new(pellin_bin())
        .args([
            "--record-edit",
            "--dictated",
            "open claud",
            "--edited",
            "open Claude",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("record edit");
    assert!(
        rec_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&rec_out.stderr)
    );

    // 3. --word-stats --dictionary=<path> reports exact counts
    let stats_out = std::process::Command::new(pellin_bin())
        .args(["--word-stats", &format!("--dictionary={dict_str}")])
        .output()
        .expect("run --word-stats");
    assert!(
        stats_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&stats_out.stderr)
    );
    let stats_json = String::from_utf8_lossy(&stats_out.stdout);
    assert!(
        stats_json.contains("\"total_entries\":4"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"active_entries\":3"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"active_enabled_entries\":2"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"active_disabled_entries\":1"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"staged_entries\":1"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"manual_entries\":2"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"imported_entries\":1"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"suggested_entries\":1"),
        "got {stats_json}"
    );
    assert!(
        stats_json.contains("\"active_rules\":2"),
        "got {stats_json}"
    );

    // 4. Guards: duplicate --dictionary, unknown flag, positional arg, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec![
            "--word-stats",
            "--dictionary",
            &dict_str,
            "--dictionary",
            &dict_str,
        ],
        vec!["--word-stats", "--bogus"],
        vec!["--word-stats", "extra"],
        vec!["--word-stats", "--dictionary", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --word-stats");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_snippet_stats_reports_counts_is_readonly_and_enforces_guards() {
    let dir = unique_temp_dir("cli_snippet_stats");
    let snip_path = dir.join("snippets.json");
    let snip_str = snip_path.to_string_lossy().to_string();

    // 1. Missing snippets.json returns exact all-zero 6-key JSON without creating the file
    let empty_out = std::process::Command::new(pellin_bin())
        .args(["--snippet-stats", "--snippets", &snip_str])
        .output()
        .expect("run empty --snippet-stats");
    assert!(
        empty_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&empty_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&empty_out.stdout).trim(),
        "{\"total_snippets\":0,\"enabled_snippets\":0,\"disabled_snippets\":0,\"active_patterns\":0,\"multiline_snippets\":0,\"total_expansion_bytes\":0}"
    );
    assert!(
        !snip_path.exists(),
        "--snippet-stats must stay read-only when snippets.json is missing"
    );

    // 2. Seed enabled single-line, disabled multiline, and enabled multiline snippets via CLI
    let add1 = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "my calendly",
            "https://cal.com/joel",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet 1");
    assert!(
        add1.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add1.stderr)
    );

    let add2 = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "sign off",
            "Best,\nJoel",
            "--disabled",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet 2");
    assert!(
        add2.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add2.stderr)
    );

    let add3 = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "office addr",
            "123 Main St\nSuite 400",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet 3");
    assert!(
        add3.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add3.stderr)
    );

    // 3. --snippet-stats --snippets=<path> reports exact 6-key JSON
    let stats_out = std::process::Command::new(pellin_bin())
        .args(["--snippet-stats", &format!("--snippets={snip_str}")])
        .output()
        .expect("run --snippet-stats");
    assert!(
        stats_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&stats_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&stats_out.stdout).trim(),
        "{\"total_snippets\":3,\"enabled_snippets\":2,\"disabled_snippets\":1,\"active_patterns\":2,\"multiline_snippets\":2,\"total_expansion_bytes\":51}"
    );

    // 4. Guards: duplicate --snippets, unknown flag, positional arg, directory path
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec![
            "--snippet-stats",
            "--snippets",
            &snip_str,
            "--snippets",
            &snip_str,
        ],
        vec!["--snippet-stats", "--bogus"],
        vec!["--snippet-stats", "extra"],
        vec!["--snippet-stats", "--snippets", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --snippet-stats");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    #[cfg(unix)]
    {
        let link_path = dir.join("snippets-link.json");
        std::os::unix::fs::symlink(&snip_path, &link_path).expect("create symlink");
        let link_out = std::process::Command::new(pellin_bin())
            .args(["--snippet-stats", "--snippets"])
            .arg(&link_path)
            .output()
            .expect("run symlink --snippet-stats");
        assert!(
            !link_out.status.success(),
            "--snippet-stats must reject symlink paths"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_trace_postprocess_reports_stages_is_readonly_and_enforces_guards() {
    let dir = unique_temp_dir("cli_trace_postprocess");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");
    let settings_path = dir.join("settings.json");

    // 1. Default missing env paths: read-only, creates zero files, returns clean verbatim trace
    let missing_out = std::process::Command::new(pellin_bin())
        .args(["--trace-postprocess", "um hello world"])
        .env("PELLIN_DICTIONARY_PATH", &dict_path)
        .env("PELLIN_SNIPPETS_PATH", &snip_path)
        .env("PELLIN_SETTINGS_PATH", &settings_path)
        .output()
        .expect("run --trace-postprocess on missing env paths");
    assert!(
        missing_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&missing_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&missing_out.stdout).trim(),
        "{\"raw\":\"um hello world\",\"after_cleanup\":\"um hello world\",\"after_dictionary\":\"um hello world\",\"text\":\"um hello world\",\"cleanup_applied\":false,\"cleanup_changed\":false,\"dictionary_changed\":false,\"snippets_expanded\":0,\"active_rules\":0,\"active_snippets\":0,\"policy\":{\"app_class\":\"standard\",\"normalized_app_id\":null,\"is_builtin_ai_app\":false,\"matched_custom_verbatim_app\":null,\"verbatim_locked\":false,\"cleanup_opt_in\":false,\"effective_cleanup\":false}}"
    );
    assert!(!dict_path.exists());
    assert!(!snip_path.exists());
    assert!(!settings_path.exists());

    // 2. Seed dictionary, snippet, and settings (cleanup_opt_in=true, verbatim_apps=[obsidian.exe])
    let dict_str = dict_path.to_string_lossy().to_string();
    let snip_str = snip_path.to_string_lossy().to_string();
    let settings_str = settings_path.to_string_lossy().to_string();

    let add_w = std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Pellin",
            "--spoken",
            "pell in",
            "--dictionary",
            &dict_str,
        ])
        .output()
        .expect("add word");
    assert!(
        add_w.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&add_w.stderr)
    );
    let approve_w = std::process::Command::new(pellin_bin())
        .args(["--approve-all-words", "--dictionary", &dict_str])
        .output()
        .expect("approve word");
    assert!(
        approve_w.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&approve_w.stderr)
    );

    let add_s = std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "pellin repo",
            "https://github.com/joenayer/pellin",
            "--snippets",
            &snip_str,
        ])
        .output()
        .expect("add snippet");
    assert!(add_s.status.success());

    let upd_cfg = std::process::Command::new(pellin_bin())
        .args([
            "--update-settings",
            "--cleanup",
            "true",
            "--add-verbatim-app",
            "obsidian.exe",
            "--settings",
            &settings_str,
        ])
        .output()
        .expect("update settings");
    assert!(upd_cfg.status.success());

    // 3. Standard app runs cleanup + dictionary + snippet with exact JSON parity
    let std_out = std::process::Command::new(pellin_bin())
        .args([
            "--trace-postprocess",
            "um open pell in repo",
            "--dictionary",
            &dict_str,
            "--snippets",
            &snip_str,
            "--settings",
            &settings_str,
            "--app-id",
            "slack.exe",
        ])
        .output()
        .expect("run --trace-postprocess standard");
    assert!(
        std_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&std_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&std_out.stdout).trim(),
        "{\"raw\":\"um open pell in repo\",\"after_cleanup\":\"Open pell in repo.\",\"after_dictionary\":\"Open Pellin repo.\",\"text\":\"Open https://github.com/joenayer/pellin.\",\"cleanup_applied\":true,\"cleanup_changed\":true,\"dictionary_changed\":true,\"snippets_expanded\":1,\"active_rules\":1,\"active_snippets\":1,\"policy\":{\"app_class\":\"standard\",\"normalized_app_id\":\"slack\",\"is_builtin_ai_app\":false,\"matched_custom_verbatim_app\":null,\"verbatim_locked\":false,\"cleanup_opt_in\":true,\"effective_cleanup\":true}}"
    );

    // 4. Custom verbatim app blocks cleanup while dictionary + snippets still expand
    let custom_out = std::process::Command::new(pellin_bin())
        .args([
            "--trace-postprocess",
            "um open pell in repo",
            "--dictionary",
            &dict_str,
            "--snippets",
            &snip_str,
            "--settings",
            &settings_str,
            "--app-id=Obsidian.exe",
        ])
        .output()
        .expect("run --trace-postprocess custom verbatim");
    assert!(
        custom_out.status.success(),
        "stderr: {}",
        String::from_utf8_lossy(&custom_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&custom_out.stdout).trim(),
        "{\"raw\":\"um open pell in repo\",\"after_cleanup\":\"um open pell in repo\",\"after_dictionary\":\"um open Pellin repo\",\"text\":\"um open https://github.com/joenayer/pellin\",\"cleanup_applied\":false,\"cleanup_changed\":false,\"dictionary_changed\":true,\"snippets_expanded\":1,\"active_rules\":1,\"active_snippets\":1,\"policy\":{\"app_class\":\"standard\",\"normalized_app_id\":\"obsidian\",\"is_builtin_ai_app\":false,\"matched_custom_verbatim_app\":\"obsidian\",\"verbatim_locked\":true,\"cleanup_opt_in\":true,\"effective_cleanup\":false}}"
    );

    // 5. Guards: missing text, unknown flag, directory path, and Unix symlink rejection
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec!["--trace-postprocess"],
        vec!["--trace-postprocess", "hello", "--bogus"],
        vec!["--trace-postprocess", "hello", "--settings", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --trace-postprocess");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    #[cfg(unix)]
    {
        let link_path = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &link_path).expect("create symlink");
        let link_out = std::process::Command::new(pellin_bin())
            .args(["--trace-postprocess", "hello", "--settings"])
            .arg(&link_path)
            .output()
            .expect("run symlink --trace-postprocess");
        assert!(
            !link_out.status.success(),
            "--trace-postprocess must reject symlink paths"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_list_verbatim_apps_reports_builtin_and_custom_inventory_and_guards_paths() {
    let dir = unique_temp_dir("cli_list_verbatim_apps");
    let settings_path = dir.join("settings.json");

    // 1. Missing settings file: read-only defaults without creating the file
    let out_empty = std::process::Command::new(pellin_bin())
        .args(["--list-verbatim-apps", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --list-verbatim-apps on missing file");
    assert!(
        out_empty.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_empty.stderr)
    );
    assert!(
        !settings_path.exists(),
        "--list-verbatim-apps must not create missing settings file"
    );
    let empty_json = String::from_utf8_lossy(&out_empty.stdout)
        .trim()
        .to_string();
    assert!(empty_json.contains("\"custom_verbatim_apps\":[]"));
    assert!(empty_json.contains("\"total_builtin_rules\":48"));
    assert!(empty_json.contains("\"total_custom_apps\":0"));
    assert!(empty_json.contains("\"max_custom_apps\":256"));

    // 2. Seed custom verbatim apps via --update-settings and verify exact 8-key order
    let seed = std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args([
            "--add-verbatim-app",
            "Obsidian.exe",
            "--add-verbatim-app",
            "com.termux",
        ])
        .output()
        .expect("seed verbatim apps");
    assert!(
        seed.status.success(),
        "seed stderr={}",
        String::from_utf8_lossy(&seed.stderr)
    );

    let out_seeded = std::process::Command::new(pellin_bin())
        .args(["--list-verbatim-apps", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --list-verbatim-apps on seeded file");
    assert!(
        out_seeded.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_seeded.stderr)
    );
    let seeded_json = String::from_utf8_lossy(&out_seeded.stdout)
        .trim()
        .to_string();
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
        let pos = seeded_json
            .find(key)
            .unwrap_or_else(|| panic!("missing key {key} in {seeded_json}"));
        assert!(pos >= last_pos, "key {key} out of order in {seeded_json}");
        last_pos = pos + key.len();
    }

    // 3. Guards: unknown flag, directory path, and Unix symlink rejection
    let dir_str = dir.to_string_lossy().to_string();
    for bad_args in [
        vec!["--list-verbatim-apps", "--bogus"],
        vec!["--list-verbatim-apps", "--settings", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --list-verbatim-apps");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    #[cfg(unix)]
    {
        let link_path = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &link_path).expect("create symlink");
        let link_out = std::process::Command::new(pellin_bin())
            .args(["--list-verbatim-apps", "--settings"])
            .arg(&link_path)
            .output()
            .expect("run symlink --list-verbatim-apps");
        assert!(
            !link_out.status.success(),
            "--list-verbatim-apps must reject symlink paths"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_export_and_import_verbatim_apps_round_trips_and_enforces_guards() {
    let dir = unique_temp_dir("cli_verbatim_apps_io");
    let settings_path = dir.join("settings.json");
    let import_path = dir.join("verbatim.txt");

    // 1. Export on missing settings file is read-only and emits empty stdout
    let empty_export = std::process::Command::new(pellin_bin())
        .args(["--export-verbatim-apps", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --export-verbatim-apps on missing settings");
    assert!(
        empty_export.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&empty_export.stderr)
    );
    assert_eq!(String::from_utf8_lossy(&empty_export.stdout), "");
    assert!(!settings_path.exists());

    // 1b. No-op import (comments/blanks only) on missing settings file must not create settings.json
    let noop_path = dir.join("noop.txt");
    std::fs::write(&noop_path, "# comment only\n\n").expect("write noop file");
    let noop_out = std::process::Command::new(pellin_bin())
        .args(["--import-verbatim-apps"])
        .arg(&noop_path)
        .args(["--settings"])
        .arg(&settings_path)
        .output()
        .expect("run no-op --import-verbatim-apps");
    assert!(noop_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&noop_out.stdout).trim(),
        "{\"added\":0,\"skipped_duplicates\":0,\"skipped_invalid\":0,\"skipped_over_cap\":0,\"total_custom_apps\":0,\"max_custom_apps\":256}"
    );
    assert!(!settings_path.exists());

    // 2. Import from .txt file persists and emits exact 6-key JSON
    std::fs::write(
        &import_path,
        "# Verbatim apps\nObsidian.exe\ncom.termux\nobsidian\nbad\x07app\n",
    )
    .expect("write import file");
    let import_out = std::process::Command::new(pellin_bin())
        .args(["--import-verbatim-apps"])
        .arg(&import_path)
        .args(["--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --import-verbatim-apps");
    assert!(
        import_out.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&import_out.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&import_out.stdout).trim(),
        "{\"added\":2,\"skipped_duplicates\":1,\"skipped_invalid\":1,\"skipped_over_cap\":0,\"total_custom_apps\":2,\"max_custom_apps\":256}"
    );
    assert!(settings_path.exists());

    // 3. Export returns normalized lines matching lossless round-trip
    let export_out = std::process::Command::new(pellin_bin())
        .args(["--export-verbatim-apps", "--settings"])
        .arg(&settings_path)
        .output()
        .expect("run --export-verbatim-apps");
    assert!(export_out.status.success());
    assert_eq!(
        String::from_utf8_lossy(&export_out.stdout),
        "obsidian\ncom.termux\n"
    );

    // 4. Guards: missing input arg, unknown flag, directory path, oversized input, Unix symlink
    let dir_str = dir.to_string_lossy().to_string();
    let import_str = import_path.to_string_lossy().to_string();
    for bad_args in [
        vec!["--export-verbatim-apps", "--bogus"],
        vec!["--export-verbatim-apps", "--settings", &dir_str],
        vec!["--import-verbatim-apps"],
        vec!["--import-verbatim-apps", &import_str, "--bogus"],
        vec!["--import-verbatim-apps", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid verbatim apps io args");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    let oversized = dir.join("oversized.txt");
    std::fs::write(&oversized, vec![b'a'; 65 * 1024]).expect("write oversized file");
    let over_out = std::process::Command::new(pellin_bin())
        .args(["--import-verbatim-apps"])
        .arg(&oversized)
        .args(["--settings"])
        .arg(&settings_path)
        .output()
        .expect("run oversized import");
    assert!(
        !over_out.status.success(),
        "--import-verbatim-apps must reject oversized files"
    );

    #[cfg(unix)]
    {
        let link_in = dir.join("import-link.txt");
        std::os::unix::fs::symlink(&import_path, &link_in).expect("create symlink");
        let link_out = std::process::Command::new(pellin_bin())
            .args(["--import-verbatim-apps"])
            .arg(&link_in)
            .args(["--settings"])
            .arg(&settings_path)
            .output()
            .expect("run symlink import");
        assert!(
            !link_out.status.success(),
            "--import-verbatim-apps must reject symlink input"
        );

        let link_settings = dir.join("settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &link_settings)
            .expect("create settings symlink");
        let link_settings_out = std::process::Command::new(pellin_bin())
            .args(["--import-verbatim-apps"])
            .arg(&import_path)
            .args(["--settings"])
            .arg(&link_settings)
            .output()
            .expect("run symlink --settings import");
        assert!(
            !link_settings_out.status.success(),
            "--import-verbatim-apps must reject symlink --settings"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn cli_doctor_reports_unified_diagnostics_is_readonly_and_guards_paths() {
    let dir = unique_temp_dir("cli_doctor");
    let models_dir = dir.join("models");
    let settings_path = dir.join("settings.json");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");
    let takes_dir = dir.join("takes");

    // 1. Missing stores: read-only defaults, zero files or directories created
    let out_empty = std::process::Command::new(pellin_bin())
        .args(["--doctor", "--models-dir"])
        .arg(&models_dir)
        .args(["--settings"])
        .arg(&settings_path)
        .args(["--dictionary"])
        .arg(&dict_path)
        .args(["--snippets"])
        .arg(&snip_path)
        .args(["--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --doctor on empty workspace");
    assert!(
        out_empty.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_empty.stderr)
    );
    assert!(!models_dir.exists());
    assert!(!settings_path.exists());
    assert!(!dict_path.exists());
    assert!(!snip_path.exists());
    assert!(!takes_dir.exists());
    assert_eq!(
        String::from_utf8_lossy(&out_empty.stdout).trim(),
        "{\"ready_to_dictate\":false,\"selected_engine\":\"parakeet-v2\",\"selected_engine_installed\":false,\"installed_engines\":0,\"total_engines\":3,\"cleanup_opt_in\":false,\"verbatim_first\":true,\"attached_numbers_only\":true,\"builtin_verbatim_rules\":48,\"custom_verbatim_apps\":0,\"total_word_entries\":0,\"active_word_rules\":0,\"staged_word_suggestions\":0,\"total_snippets\":0,\"active_snippet_patterns\":0,\"total_takes\":0,\"orphaned_takes\":0,\"failed_takes\":0,\"total_take_bytes\":0}"
    );

    // 2. Seed settings, word, and snippet and confirm live diagnostics update
    assert!(std::process::Command::new(pellin_bin())
        .args(["--update-settings", "--settings"])
        .arg(&settings_path)
        .args(["--cleanup", "true", "--add-verbatim-app", "Obsidian.exe"])
        .status()
        .expect("seed settings")
        .success());
    assert!(std::process::Command::new(pellin_bin())
        .args([
            "--add-word",
            "Pellin",
            "--spoken",
            "pell in",
            "--dictionary"
        ])
        .arg(&dict_path)
        .status()
        .expect("seed word")
        .success());
    assert!(std::process::Command::new(pellin_bin())
        .args([
            "--add-snippet",
            "my repo",
            "https://github.com/joenayer/pellin",
            "--snippets",
        ])
        .arg(&snip_path)
        .status()
        .expect("seed snippet")
        .success());

    let out_seeded = std::process::Command::new(pellin_bin())
        .args(["--doctor", "--models-dir"])
        .arg(&models_dir)
        .args(["--settings"])
        .arg(&settings_path)
        .args(["--dictionary"])
        .arg(&dict_path)
        .args(["--snippets"])
        .arg(&snip_path)
        .args(["--takes-dir"])
        .arg(&takes_dir)
        .output()
        .expect("run --doctor on seeded workspace");
    assert!(
        out_seeded.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_seeded.stderr)
    );
    assert_eq!(
        String::from_utf8_lossy(&out_seeded.stdout).trim(),
        "{\"ready_to_dictate\":false,\"selected_engine\":\"parakeet-v2\",\"selected_engine_installed\":false,\"installed_engines\":0,\"total_engines\":3,\"cleanup_opt_in\":true,\"verbatim_first\":true,\"attached_numbers_only\":true,\"builtin_verbatim_rules\":48,\"custom_verbatim_apps\":1,\"total_word_entries\":1,\"active_word_rules\":1,\"staged_word_suggestions\":0,\"total_snippets\":1,\"active_snippet_patterns\":1,\"total_takes\":0,\"orphaned_takes\":0,\"failed_takes\":0,\"total_take_bytes\":0}"
    );

    // 2b. Verify `--flag=val` syntax produces identical seeded JSON
    let out_eq = std::process::Command::new(pellin_bin())
        .arg("--doctor")
        .arg(format!("--models-dir={}", models_dir.display()))
        .arg(format!("--settings={}", settings_path.display()))
        .arg(format!("--dictionary={}", dict_path.display()))
        .arg(format!("--snippets={}", snip_path.display()))
        .arg(format!("--takes-dir={}", takes_dir.display()))
        .output()
        .expect("run --doctor with --flag=val");
    assert!(
        out_eq.status.success(),
        "stderr={}",
        String::from_utf8_lossy(&out_eq.stderr)
    );
    assert_eq!(out_eq.stdout, out_seeded.stdout);

    // 3. Guards: unknown flag, duplicate flag, missing trailing value, positional arg, dir, symlink
    let dir_str = dir.to_string_lossy().to_string();
    let settings_str = settings_path.to_string_lossy().to_string();
    for bad_args in [
        vec!["--doctor", "--bogus"],
        vec!["--doctor", "--settings"],
        vec!["--doctor", "extra-positional"],
        vec![
            "--doctor",
            "--settings",
            &settings_str,
            "--settings",
            &settings_str,
        ],
        vec!["--doctor", "--settings", &dir_str],
    ] {
        let out = std::process::Command::new(pellin_bin())
            .args(&bad_args)
            .output()
            .expect("run invalid --doctor");
        assert!(
            !out.status.success(),
            "expected failure for args {bad_args:?}"
        );
    }

    #[cfg(unix)]
    {
        let link_settings = dir.join("doctor-settings-link.json");
        std::os::unix::fs::symlink(&settings_path, &link_settings).expect("create symlink");
        let link_out = std::process::Command::new(pellin_bin())
            .args(["--doctor", "--settings"])
            .arg(&link_settings)
            .output()
            .expect("run symlink --doctor");
        assert!(
            !link_out.status.success(),
            "--doctor must reject symlink --settings"
        );
    }

    let _ = std::fs::remove_dir_all(&dir);
}
