use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use pellin_common::take_lifecycle::{TakeRecord, TakeStatus, TakeStore};
use pellin_core::decode::Engine;
use pellin_core::dictionary::{DictionaryStore, LiveDictionary};
use pellin_core::wav;
use pellin_ui::app::{ActiveSheet, AppViewModel};
use pellin_ui::capsule::CapsulePhase;
use pellin_ui::pipeline::{
    CapturedAudio, DecodeExecutor, DictationOutcome, DictationPipeline, PasteSink,
};
use pellin_ui::platform::HeadlessSurfaceAdapter;
use pellin_ui::sheets::{AsrEngineChoice, DictationAction, SettingsModel, MAX_SETTINGS_BYTES};
use pellin_ui::vocab::{ACTION_PASTE, ACTION_TRY_AGAIN};

static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(prefix: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "pellin-slice10-{prefix}-{}-{}",
        std::process::id(),
        TEST_SEQ.fetch_add(1, Ordering::Relaxed)
    ));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[derive(Default)]
struct RecordingDecoder {
    seen_hints: Vec<Option<String>>,
    next_result: Option<Result<String, String>>,
    decode_calls: usize,
}

impl RecordingDecoder {
    fn succeed(text: &str) -> Self {
        Self {
            seen_hints: Vec::new(),
            next_result: Some(Ok(text.to_string())),
            decode_calls: 0,
        }
    }

    fn fail(err: &str) -> Self {
        Self {
            seen_hints: Vec::new(),
            next_result: Some(Err(err.to_string())),
            decode_calls: 0,
        }
    }
}

impl DecodeExecutor for RecordingDecoder {
    fn decode_take(
        &mut self,
        take_store: &TakeStore,
        take_id: &str,
        model_hint: Option<String>,
        post_decode: &dyn Fn(&str) -> String,
    ) -> io::Result<TakeRecord> {
        self.decode_calls += 1;
        self.seen_hints.push(model_hint);
        let rec = take_store.record_attempt(take_id)?;
        assert!(
            rec.wav_path.is_file(),
            "WAV must be durably on disk before decode"
        );
        match self
            .next_result
            .clone()
            .unwrap_or_else(|| Ok(String::new()))
        {
            Ok(raw) => {
                let delivered = post_decode(&raw);
                take_store.mark_delivered(take_id, raw, delivered)
            }
            Err(msg) => take_store.mark_failed(take_id, msg),
        }
    }
}

#[derive(Default)]
struct RecordingPaster {
    pasted: Vec<String>,
    fail_with: Option<String>,
}

impl PasteSink for RecordingPaster {
    fn paste(&mut self, text: &str) -> io::Result<()> {
        if let Some(msg) = &self.fail_with {
            return Err(io::Error::other(msg.clone()));
        }
        self.pasted.push(text.to_string());
        Ok(())
    }
}

#[test]
fn settings_atomic_save_reload_and_adr004_tamper_resistance() {
    let dir = temp_dir("settings");
    let settings_path = dir.join("settings.json");

    // Missing file returns defaults cleanly.
    let initial = SettingsModel::load_or_default(&settings_path).expect("load default");
    assert_eq!(initial.engine, AsrEngineChoice::ParakeetV2);
    assert!(initial.verbatim_first());
    assert!(initial.attached_numbers_only());
    assert!(!initial.cleanup_opt_in);

    // Save custom settings atomically and reload.
    let mut updated = initial;
    updated.set_engine(AsrEngineChoice::CohereTranscribe2Nano);
    updated.set_cleanup_opt_in(true);
    updated.shortcut_key = "Alt+Space".to_string();
    updated.save_atomic(&settings_path).expect("save atomic");

    let reloaded = SettingsModel::load_or_default(&settings_path).expect("reload");
    assert_eq!(reloaded.engine, AsrEngineChoice::CohereTranscribe2Nano);
    assert!(reloaded.cleanup_opt_in);
    assert_eq!(reloaded.shortcut_key, "Alt+Space");
    assert!(reloaded.verbatim_first());
    assert!(reloaded.attached_numbers_only());

    // Tampered JSON cannot disable ADR-004 invariants or blank out shortcuts.
    fs::write(
        &settings_path,
        r#"{
            "shortcut_key": "   ",
            "hands_free_chord": "",
            "engine": "cohere-2-nano",
            "cleanup_opt_in": false,
            "verbatim_first": false,
            "attached_numbers_only": false
        }"#,
    )
    .expect("write tampered settings");
    let hardened = SettingsModel::load_or_default(&settings_path).expect("load tampered");
    assert!(hardened.verbatim_first());
    assert!(hardened.attached_numbers_only());
    assert_eq!(hardened.shortcut_key, SettingsModel::default().shortcut_key);
    assert_eq!(
        hardened.hands_free_chord,
        SettingsModel::default().hands_free_chord
    );
    assert_eq!(hardened.engine, AsrEngineChoice::CohereTranscribe2Nano);

    // Directory path, oversized JSON, and malformed JSON are rejected cleanly.
    assert!(SettingsModel::load_or_default(&dir).is_err());

    let oversized_path = dir.join("oversized.json");
    fs::write(&oversized_path, vec![b' '; MAX_SETTINGS_BYTES + 1]).expect("write oversized");
    assert_eq!(
        SettingsModel::load_or_default(&oversized_path)
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidData
    );

    let malformed_path = dir.join("malformed.json");
    fs::write(&malformed_path, b"{not valid json").expect("write malformed");
    assert_eq!(
        SettingsModel::load_or_default(&malformed_path)
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidData
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn settings_engine_availability_reports_installed_and_missing_packs() {
    let dir = temp_dir("engine-avail");
    assert_eq!(
        AsrEngineChoice::from_core_engine(AsrEngineChoice::ParakeetV2.to_core_engine()),
        Some(AsrEngineChoice::ParakeetV2)
    );
    assert_eq!(
        AsrEngineChoice::from_core_engine(AsrEngineChoice::CohereTranscribe2Nano.to_core_engine()),
        Some(AsrEngineChoice::CohereTranscribe2Nano)
    );
    assert_eq!(AsrEngineChoice::from_core_engine(Engine::ParakeetV3), None);

    // Install Cohere pack only; leave Parakeet missing.
    let cohere_dir = dir.join(Engine::CohereTranscribe2Nano.model_dir_name());
    fs::create_dir_all(&cohere_dir).expect("mkdir cohere");
    for f in Engine::CohereTranscribe2Nano.required_model_files() {
        fs::write(cohere_dir.join(f), b"weights").expect("write stub weight");
    }

    let avail = SettingsModel::engine_availability(&dir);
    assert_eq!(avail.len(), Engine::ALL.len());
    let parakeet = avail
        .iter()
        .find(|a| a.engine == Engine::ParakeetV2)
        .expect("parakeet entry");
    let cohere = avail
        .iter()
        .find(|a| a.engine == Engine::CohereTranscribe2Nano)
        .expect("cohere entry");
    assert!(!parakeet.installed);
    assert!(cohere.installed);

    let _ = fs::remove_dir_all(&dir);
}

fn build_pipeline(dir: &Path) -> (DictationPipeline, Arc<LiveDictionary>) {
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("live dict"));
    let app = AppViewModel::new(dir.join("dictionary.json"), Arc::clone(&live)).expect("app");
    let store = TakeStore::new(dir.join("takes")).expect("take store");
    (DictationPipeline::new(app, store), live)
}

#[test]
fn pipeline_captures_persists_wav_decodes_applies_dictionary_and_pastes() {
    let dir = temp_dir("capture-ok");
    let (mut pipeline, _live) = build_pipeline(&dir);
    let mut adapter = HeadlessSurfaceAdapter::default();

    // Approve a dictionary entry via My words.
    let id = pipeline
        .app_mut()
        .my_words_mut()
        .stage_candidate("eleven labs", "ElevenLabs", false, true)
        .expect("stage");
    pipeline
        .app_mut()
        .my_words_mut()
        .approve_staged(&id)
        .expect("approve");

    // Select Cohere Transcribe 2 Nano and opt-in cleanup.
    pipeline
        .app_mut()
        .settings_mut()
        .set_engine(AsrEngineChoice::CohereTranscribe2Nano);
    pipeline.app_mut().settings_mut().set_cleanup_opt_in(true);

    let samples = vec![1200_i16; 320];
    let mut decoder = RecordingDecoder::succeed("hello from eleven labs");
    let mut paster = RecordingPaster::default();

    // Target is an AI app -> ADR-004 forces cleanup_eligible = false.
    let outcome = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-100",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: true,
            },
            &mut decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("process audio");

    assert_eq!(
        outcome,
        DictationOutcome::Pasted {
            take_id: "take-100".to_string(),
            raw_text: "hello from eleven labs".to_string(),
            delivered_text: "hello from ElevenLabs".to_string(),
            cleanup_eligible: false,
        }
    );
    assert_eq!(decoder.seen_hints, vec![Some("cohere-2-nano".to_string())]);
    assert_eq!(paster.pasted, vec!["hello from ElevenLabs".to_string()]);

    let spec = pipeline.app().capsule().render_spec();
    assert!(!spec.has_logo);
    assert_eq!(spec.primary_label, ACTION_PASTE);
    assert_eq!(pipeline.app().past_dictations().rows().len(), 1);
    assert_eq!(
        pipeline.app().past_dictations().rows()[0].primary_action,
        Some(DictationAction::PasteAgain)
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_startup_recovery_and_try_again_hot_swaps_engine() {
    let dir = temp_dir("recover-retry");
    let (mut pipeline, _live) = build_pipeline(&dir);
    let mut adapter = HeadlessSurfaceAdapter::default();

    // Simulate an interrupted mid-decode take with valid WAV audio on disk.
    pipeline
        .take_store()
        .begin_recording("take-orphan")
        .expect("begin");
    let wav_bytes = wav::encode_pcm16_mono_wav(16_000, &[500_i16; 160]);
    pipeline
        .take_store()
        .commit_audio("take-orphan", &wav_bytes)
        .expect("commit");

    let recovered = pipeline
        .startup_recover(&mut adapter)
        .expect("startup recover");
    assert_eq!(recovered.len(), 1);
    assert_eq!(pipeline.app().past_dictations().orphaned_count(), 1);
    assert_eq!(pipeline.app().active_sheet(), ActiveSheet::None);
    let spec = pipeline.app().capsule().render_spec();
    assert_eq!(spec.primary_label, ACTION_TRY_AGAIN);

    // Hot-swap engine to Cohere and retry the orphaned take.
    pipeline
        .app_mut()
        .settings_mut()
        .set_engine(AsrEngineChoice::CohereTranscribe2Nano);
    let mut decoder = RecordingDecoder::succeed("recovered dictation");
    let mut paster = RecordingPaster::default();
    let outcome = pipeline
        .retry_take(
            "take-orphan",
            false,
            &mut decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("retry take");
    assert_eq!(
        outcome,
        DictationOutcome::Pasted {
            take_id: "take-orphan".to_string(),
            raw_text: "recovered dictation".to_string(),
            delivered_text: "recovered dictation".to_string(),
            cleanup_eligible: false,
        }
    );
    assert_eq!(decoder.seen_hints, vec![Some("cohere-2-nano".to_string())]);
    assert_eq!(decoder.decode_calls, 1);

    // Paste again uses stored text without re-decoding.
    let again = pipeline
        .paste_again("take-orphan", &mut paster, &mut adapter)
        .expect("paste again");
    assert_eq!(
        again,
        DictationOutcome::Pasted {
            take_id: "take-orphan".to_string(),
            raw_text: "recovered dictation".to_string(),
            delivered_text: "recovered dictation".to_string(),
            cleanup_eligible: false,
        }
    );
    assert_eq!(decoder.decode_calls, 1);
    assert_eq!(paster.pasted.len(), 2);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_handles_decode_failure_and_paste_failure_without_losing_audio() {
    let dir = temp_dir("failures");
    let (mut pipeline, _live) = build_pipeline(&dir);
    let mut adapter = HeadlessSurfaceAdapter::default();
    let samples = vec![300_i16; 160];

    // 1. Decode failure preserves WAV on disk and surfaces Try again on capsule.
    let mut bad_decoder = RecordingDecoder::fail("model weights missing");
    let mut paster = RecordingPaster::default();
    let outcome = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-dec-fail",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut bad_decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("decode failure handled");
    assert_eq!(
        outcome,
        DictationOutcome::DecodeFailed {
            take_id: "take-dec-fail".to_string(),
            status: TakeStatus::Failed,
            error: "model weights missing".to_string(),
        }
    );
    assert!(matches!(
        pipeline.app().capsule().phase(),
        CapsulePhase::RecoverableFailure { take_id, .. } if take_id == "take-dec-fail"
    ));
    let rec = pipeline
        .take_store()
        .load_record("take-dec-fail")
        .expect("load record");
    assert!(rec.wav_path.is_file());

    // 2. Paste failure preserves Delivered record so Paste again works.
    let mut ok_decoder = RecordingDecoder::succeed("saved text");
    let mut failing_paster = RecordingPaster {
        pasted: Vec::new(),
        fail_with: Some("clipboard busy".to_string()),
    };
    let paste_fail = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-paste-fail",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut ok_decoder,
            &mut failing_paster,
            &mut adapter,
        )
        .expect("paste failure handled");
    assert_eq!(
        paste_fail,
        DictationOutcome::PasteFailed {
            take_id: "take-paste-fail".to_string(),
            delivered_text: "saved text".to_string(),
            error: "clipboard busy".to_string(),
        }
    );
    let saved = pipeline
        .take_store()
        .load_record("take-paste-fail")
        .expect("load delivered");
    assert_eq!(saved.status, TakeStatus::Delivered);
    assert_eq!(saved.delivered_text.as_deref(), Some("saved text"));

    // Invalid sample rate / empty audio rejected before touching disk.
    assert!(pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-bad-rate",
                samples_i16: &samples,
                sample_rate_hz: 44_100,
                target_is_ai_app: false,
            },
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .is_err());
    assert!(pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-empty",
                samples_i16: &[],
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .is_err());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_rejects_duplicate_take_id_blank_decode_and_active_retry_states() {
    let dir = temp_dir("edge-guards");
    let (mut pipeline, _live) = build_pipeline(&dir);
    let mut adapter = HeadlessSurfaceAdapter::default();
    let samples = vec![400_i16; 160];

    // Zero orphans on startup keeps capsule Hidden.
    let initial_orphans = pipeline.startup_recover(&mut adapter).expect("recover 0");
    assert!(initial_orphans.is_empty());
    assert_eq!(pipeline.app().capsule().phase(), &CapsulePhase::Hidden);

    // First capture succeeds.
    let mut ok_decoder = RecordingDecoder::succeed("first capture");
    let mut paster = RecordingPaster::default();
    let first = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "dup-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("first capture");
    assert!(matches!(first, DictationOutcome::Pasted { .. }));

    // Reusing the same take_id fails with AlreadyExists and preserves prior record.
    let dup_err = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "dup-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .unwrap_err();
    assert_eq!(dup_err.kind(), io::ErrorKind::AlreadyExists);
    assert_eq!(
        pipeline
            .take_store()
            .load_record("dup-1")
            .unwrap()
            .delivered_text
            .as_deref(),
        Some("first capture")
    );

    // retry_take on Delivered delegates to paste_again without re-decoding.
    let calls_before = ok_decoder.decode_calls;
    let repasted = pipeline
        .retry_take("dup-1", false, &mut ok_decoder, &mut paster, &mut adapter)
        .expect("retry delivered");
    assert!(matches!(repasted, DictationOutcome::Pasted { .. }));
    assert_eq!(ok_decoder.decode_calls, calls_before);

    // Blank/whitespace-only decode returns DecodeFailed and never invokes paster.
    let pastes_before = paster.pasted.len();
    let mut blank_decoder = RecordingDecoder::succeed("   \n\t  ");
    let blank_out = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "blank-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut blank_decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("blank decode handled");
    assert_eq!(
        blank_out,
        DictationOutcome::DecodeFailed {
            take_id: "blank-1".to_string(),
            status: TakeStatus::Orphaned,
            error: "asr returned blank transcript; audio preserved for Try again".to_string(),
        }
    );
    assert_eq!(paster.pasted.len(), pastes_before);

    // retry_take rejects active Recording and PendingDecode takes with InvalidInput.
    pipeline.take_store().begin_recording("active-rec").unwrap();
    let rec_err = pipeline
        .retry_take(
            "active-rec",
            false,
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .unwrap_err();
    assert_eq!(rec_err.kind(), io::ErrorKind::InvalidInput);

    pipeline
        .take_store()
        .begin_recording("active-pending")
        .unwrap();
    let wav_bytes = wav::encode_pcm16_mono_wav(16_000, &samples);
    pipeline
        .take_store()
        .commit_audio("active-pending", &wav_bytes)
        .unwrap();
    let pend_err = pipeline
        .retry_take(
            "active-pending",
            false,
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .unwrap_err();
    assert_eq!(pend_err.kind(), io::ErrorKind::InvalidInput);

    // Truncated (< MIN_WAV_BYTES) WAV on an Orphaned take fails retry_take cleanly.
    pipeline
        .take_store()
        .begin_recording("trunc-orphan")
        .unwrap();
    pipeline
        .take_store()
        .commit_audio("trunc-orphan", b"short")
        .unwrap();
    pipeline
        .take_store()
        .mark_orphaned("trunc-orphan", "interrupted".to_string())
        .unwrap();
    let trunc_out = pipeline
        .retry_take(
            "trunc-orphan",
            false,
            &mut ok_decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("truncated wav handled");
    assert!(matches!(
        trunc_out,
        DictationOutcome::DecodeFailed {
            status: TakeStatus::Failed,
            ..
        }
    ));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_runs_cleanup_opt_in_for_non_ai_app_and_blocks_in_ai_app() {
    let dir = temp_dir("postprocess_parity");
    let takes_dir = dir.join("takes");
    let dict_path = dir.join("dictionary.json");
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let app = AppViewModel::new(&dict_path, live).expect("open app");
    let store = TakeStore::new(&takes_dir).expect("open store");
    let mut pipeline = DictationPipeline::new(app, store);

    let id = pipeline
        .app_mut()
        .my_words_mut()
        .stage_candidate("pell in", "Pellin", false, true)
        .expect("stage");
    pipeline
        .app_mut()
        .my_words_mut()
        .approve_staged(&id)
        .expect("approve");
    pipeline.app_mut().settings_mut().set_cleanup_opt_in(true);

    let samples = vec![800_i16; 320];
    let mut adapter = HeadlessSurfaceAdapter::default();

    // Non-AI app with cleanup_opt_in=true cleans fillers/duplicates and applies dictionary.
    let mut decoder_clean = RecordingDecoder::succeed("um ship ship pell in");
    let mut paster_clean = RecordingPaster::default();
    let outcome_clean = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-clean-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder_clean,
            &mut paster_clean,
            &mut adapter,
        )
        .expect("process clean take");
    assert_eq!(
        outcome_clean,
        DictationOutcome::Pasted {
            take_id: "take-clean-1".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "Ship Pellin.".to_string(),
            cleanup_eligible: true,
        }
    );

    // AI app with cleanup_opt_in=true blocks cleanup and stays verbatim + dictionary.
    let mut decoder_ai = RecordingDecoder::succeed("um ship ship pell in");
    let mut paster_ai = RecordingPaster::default();
    let outcome_ai = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-ai-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: true,
            },
            &mut decoder_ai,
            &mut paster_ai,
            &mut adapter,
        )
        .expect("process ai take");
    assert_eq!(
        outcome_ai,
        DictationOutcome::Pasted {
            take_id: "take-ai-1".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "um ship ship Pellin".to_string(),
            cleanup_eligible: false,
        }
    );

    // All-filler input with cleanup_opt_in=true and intact WAV transitions to Orphaned
    // (preserving audio for one-tap Try again, matching Android take_bridge parity).
    let mut decoder_fillers = RecordingDecoder::succeed("um uh er");
    let mut paster_fillers = RecordingPaster::default();
    let outcome_fillers = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-fillers-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder_fillers,
            &mut paster_fillers,
            &mut adapter,
        )
        .expect("process all-filler take");
    assert_eq!(
        outcome_fillers,
        DictationOutcome::DecodeFailed {
            take_id: "take-fillers-1".to_string(),
            status: TakeStatus::Orphaned,
            error: "asr returned blank transcript; audio preserved for Try again".to_string(),
        }
    );
    assert!(paster_fillers.pasted.is_empty());

    // All-filler input when WAV disappears before completion transitions to Failed.
    struct DeletingBlankDecoder;
    impl DecodeExecutor for DeletingBlankDecoder {
        fn decode_take(
            &mut self,
            take_store: &TakeStore,
            take_id: &str,
            _model_hint: Option<String>,
            post_decode: &dyn Fn(&str) -> String,
        ) -> io::Result<TakeRecord> {
            let rec = take_store.load_record(take_id)?;
            let _ = fs::remove_file(&rec.wav_path);
            let raw = "um uh er".to_string();
            let delivered = post_decode(&raw);
            take_store.mark_delivered(take_id, raw, delivered)
        }
    }
    let mut deleting_decoder = DeletingBlankDecoder;
    let outcome_missing_wav = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-fillers-no-wav",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut deleting_decoder,
            &mut paster_fillers,
            &mut adapter,
        )
        .expect("process missing-wav all-filler take");
    assert_eq!(
        outcome_missing_wav,
        DictationOutcome::DecodeFailed {
            take_id: "take-fillers-no-wav".to_string(),
            status: TakeStatus::Failed,
            error: "asr returned blank transcript and WAV audio is missing".to_string(),
        }
    );
    // Missing-WAV failure must render NonRecoverableFailure with generic label and Dismiss (never TryAgain).
    let missing_spec = pipeline.app().capsule().render_spec();
    assert_eq!(missing_spec.primary_label, "Couldn't complete");
    assert_eq!(
        missing_spec.secondary_action,
        Some(pellin_ui::capsule::CapsuleAction::Dismiss)
    );

    // retry_take_for_target_app classifies AI vs standard targets automatically on retry.
    let mut decoder_retry_ai = RecordingDecoder::succeed("um ship ship pell in");
    let mut paster_retry_ai = RecordingPaster::default();
    let retry_ai_target =
        pellin_core::target_app::TargetAppContext::desktop(Some("/Applications/Claude.app"), None);
    let retry_ai_out = pipeline
        .retry_take_for_target_app(
            "take-fillers-1",
            &retry_ai_target,
            &mut decoder_retry_ai,
            &mut paster_retry_ai,
            &mut adapter,
        )
        .expect("retry take into AI app");
    assert_eq!(
        retry_ai_out,
        DictationOutcome::Pasted {
            take_id: "take-fillers-1".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "um ship ship Pellin".to_string(),
            cleanup_eligible: false,
        }
    );

    // Paired standard-app retry_take_for_target_app enables cleanup symmetrically.
    let mut decoder_orph_std = RecordingDecoder::fail("transient worker crash");
    let mut paster_orph_std = RecordingPaster::default();
    let _ = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-retry-std-1",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder_orph_std,
            &mut paster_orph_std,
            &mut adapter,
        )
        .expect("orphan take for standard retry");
    let mut decoder_retry_std = RecordingDecoder::succeed("um ship ship pell in");
    let retry_std_target = pellin_core::target_app::TargetAppContext::desktop(
        Some(r"C:\Windows\System32\notepad.exe"),
        Some("notes.txt - Notepad"),
    );
    let retry_std_out = pipeline
        .retry_take_for_target_app(
            "take-retry-std-1",
            &retry_std_target,
            &mut decoder_retry_std,
            &mut paster_orph_std,
            &mut adapter,
        )
        .expect("retry take into standard app");
    assert_eq!(
        retry_std_out,
        DictationOutcome::Pasted {
            take_id: "take-retry-std-1".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "Ship Pellin.".to_string(),
            cleanup_eligible: true,
        }
    );

    // Direct retry_take missing-WAV branch must render NonRecoverableFailure ("Couldn't complete" + Dismiss).
    let mut decoder_orph_missing = RecordingDecoder::fail("transient crash before wav loss");
    let _ = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-retry-missing-wav",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder_orph_missing,
            &mut paster_orph_std,
            &mut adapter,
        )
        .expect("orphan take before removing wav");
    fs::remove_file(dir.join("takes").join("take-retry-missing-wav.wav"))
        .expect("remove wav for direct retry_take test");
    let retry_missing_out = pipeline
        .retry_take(
            "take-retry-missing-wav",
            false,
            &mut decoder_retry_std,
            &mut paster_orph_std,
            &mut adapter,
        )
        .expect("retry_take with missing wav");
    assert!(matches!(
        retry_missing_out,
        DictationOutcome::DecodeFailed {
            ref take_id,
            status: TakeStatus::Failed,
            ..
        } if take_id == "take-retry-missing-wav"
    ));
    let retry_missing_spec = pipeline.app().capsule().render_spec();
    assert_eq!(retry_missing_spec.primary_label, "Couldn't complete");
    assert_eq!(
        retry_missing_spec.secondary_action,
        Some(pellin_ui::capsule::CapsuleAction::Dismiss)
    );

    // TargetAppContext desktop classification blocks cleanup for browser AI tab and cleans Notepad.
    let ai_target = pellin_core::target_app::TargetAppContext::desktop(
        Some("chrome.exe"),
        Some("Claude - Google Chrome"),
    );
    let mut decoder_target_ai = RecordingDecoder::succeed("um ship ship pell in");
    let mut paster_target_ai = RecordingPaster::default();
    let outcome_target_ai = pipeline
        .process_captured_audio(
            CapturedAudio::for_target_app("take-target-ai", &samples, 16_000, &ai_target),
            &mut decoder_target_ai,
            &mut paster_target_ai,
            &mut adapter,
        )
        .expect("process desktop ai target");
    assert_eq!(
        outcome_target_ai,
        DictationOutcome::Pasted {
            take_id: "take-target-ai".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "um ship ship Pellin".to_string(),
            cleanup_eligible: false,
        }
    );

    let std_target = pellin_core::target_app::TargetAppContext::desktop(
        Some(r"C:\Windows\System32\notepad.exe"),
        Some("notes.txt - Notepad"),
    );
    let mut decoder_target_std = RecordingDecoder::succeed("um ship ship pell in");
    let mut paster_target_std = RecordingPaster::default();
    let outcome_target_std = pipeline
        .process_captured_audio(
            CapturedAudio::for_target_app("take-target-std", &samples, 16_000, &std_target),
            &mut decoder_target_std,
            &mut paster_target_std,
            &mut adapter,
        )
        .expect("process desktop standard target");
    assert_eq!(
        outcome_target_std,
        DictationOutcome::Pasted {
            take_id: "take-target-std".to_string(),
            raw_text: "um ship ship pell in".to_string(),
            delivered_text: "Ship Pellin.".to_string(),
            cleanup_eligible: true,
        }
    );

    // Desktop retention: prune_takes & delete_take refresh Past dictations cleanly.
    let pre_prune_count = pipeline.app().past_dictations().rows().len();
    let prune_report = pipeline
        .prune_takes(
            pellin_common::take_lifecycle::TakeRetentionPolicy {
                max_delivered: 2,
                max_failed: 1,
                max_total_wav_bytes: None,
            },
            &mut adapter,
        )
        .expect("prune takes");
    assert!(!prune_report.deleted_take_ids.is_empty());
    assert!(pipeline.app().past_dictations().rows().len() < pre_prune_count);

    let deleted_bytes = pipeline
        .delete_take("take-target-std", &mut adapter)
        .expect("delete delivered take");
    assert!(deleted_bytes > 0);
    assert!(pipeline
        .app()
        .past_dictations()
        .rows()
        .iter()
        .all(|r| r.take_id != "take-target-std"));

    // Deleting an orphaned take currently displayed in CapsulePhase::RecoverableFailure
    // must dismiss the capsule back to Hidden so no dead TryAgain action remains.
    let mut decoder_fail_del = RecordingDecoder::fail("transient crash before delete");
    let _ = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-delete-while-capsule-open",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: false,
            },
            &mut decoder_fail_del,
            &mut paster_target_std,
            &mut adapter,
        )
        .expect("create orphaned take in capsule");
    assert!(matches!(
        pipeline.app().capsule().phase(),
        pellin_ui::capsule::CapsulePhase::RecoverableFailure { take_id, .. }
            if take_id == "take-delete-while-capsule-open"
    ));
    let _ = pipeline
        .delete_take("take-delete-while-capsule-open", &mut adapter)
        .expect("delete orphaned take shown in capsule");
    assert_eq!(
        pipeline.app().capsule().phase(),
        &pellin_ui::capsule::CapsulePhase::Hidden
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn settings_retention_persists_atomically_and_pipeline_prunes_with_settings_and_reports_stats() {
    let dir = temp_dir("retention_settings_stats");
    let settings_path = dir.join("settings.json");

    // 1) Legacy settings.json without a `retention` field loads cleanly with default policy.
    fs::write(
        &settings_path,
        r#"{"shortcut_key":"Ctrl+Windows","hands_free_chord":"Ctrl+Windows+Space","engine":"parakeet-v2","cleanup_opt_in":false}"#,
    )
    .expect("write legacy settings");
    let loaded_legacy = SettingsModel::load_or_default(&settings_path).expect("load legacy");
    assert_eq!(
        loaded_legacy.retention,
        pellin_common::take_lifecycle::TakeRetentionPolicy::default()
    );
    assert!(loaded_legacy.verbatim_first());
    assert!(loaded_legacy.attached_numbers_only());

    // 2) Mutate retention, save atomically, and verify round-trip persistence.
    let mut updated = loaded_legacy;
    let custom_policy = pellin_common::take_lifecycle::TakeRetentionPolicy {
        max_delivered: 1,
        max_failed: 2,
        max_total_wav_bytes: Some(1_048_576),
    };
    updated.set_retention(custom_policy);
    updated
        .save_atomic(&settings_path)
        .expect("save updated settings");
    let reloaded = SettingsModel::load_or_default(&settings_path).expect("reload settings");
    assert_eq!(reloaded.retention, custom_policy);
    assert!(reloaded.verbatim_first());
    assert!(reloaded.attached_numbers_only());

    // 3) Pipeline storage_stats + prune_with_settings apply the configured policy cleanly.
    let live = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut app = AppViewModel::new(dir.join("dictionary.json"), live).expect("init app");
    app.settings_mut().set_retention(custom_policy);
    let take_store = TakeStore::new(dir.join("takes")).expect("init take store");
    let mut pipeline = DictationPipeline::new(app, take_store);
    let mut adapter = HeadlessSurfaceAdapter::default();
    let samples = vec![500_i16; 320];

    for id in ["take-r1", "take-r2", "take-r3"] {
        let mut decoder = RecordingDecoder::succeed("hello world");
        let mut paster = RecordingPaster::default();
        let _ = pipeline
            .process_captured_audio(
                CapturedAudio {
                    take_id: id,
                    samples_i16: &samples,
                    sample_rate_hz: 16_000,
                    target_is_ai_app: false,
                },
                &mut decoder,
                &mut paster,
                &mut adapter,
            )
            .expect("process take");
    }

    let before = pipeline.storage_stats().expect("stats before prune");
    assert_eq!(before.total_takes, 3);
    assert_eq!(before.delivered_takes, 3);
    assert!(before.total_wav_bytes > 0);
    assert!(before.total_meta_bytes > 0);

    let report = pipeline
        .prune_with_settings(&mut adapter)
        .expect("prune with settings");
    assert_eq!(report.deleted_take_ids.len(), 2);

    let after = pipeline.storage_stats().expect("stats after prune");
    assert_eq!(after.total_takes, 1);
    assert_eq!(after.delivered_takes, 1);
    assert!(after.total_wav_bytes < before.total_wav_bytes);
    assert_eq!(pipeline.app().past_dictations().rows().len(), 1);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_with_snippets_expands_after_dictionary_even_in_ai_apps() {
    use pellin_core::snippets::LiveSnippets;
    use pellin_ui::sheets::SnippetsModel;

    let dir = temp_dir("pipeline_snippets");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    let live_dict = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut app = AppViewModel::new(&dict_path, live_dict).expect("init app");
    let word_id = app
        .my_words_mut()
        .stage_candidate("pell in", "Pellin", false, true)
        .expect("stage word");
    app.my_words_mut()
        .approve_staged(&word_id)
        .expect("approve word");
    app.settings_mut().cleanup_opt_in = true;

    let live_snippets = Arc::new(LiveSnippets::empty());
    let mut snippets_model =
        SnippetsModel::load_or_new(&snip_path, Arc::clone(&live_snippets)).expect("init snippets");
    snippets_model
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add repo snippet");
    snippets_model
        .add_snippet("sign off", "Best,\nJoel")
        .expect("add sign off");

    let take_store = TakeStore::new(dir.join("takes")).expect("init take store");
    let mut pipeline = DictationPipeline::with_snippets(app, take_store, live_snippets);
    let mut decoder = RecordingDecoder::succeed("um open pell in repo please sign off");
    let mut paster = RecordingPaster::default();
    let mut adapter = HeadlessSurfaceAdapter::default();
    let samples = vec![400_i16; 320];

    let outcome = pipeline
        .process_captured_audio(
            CapturedAudio {
                take_id: "take-snip-ai",
                samples_i16: &samples,
                sample_rate_hz: 16_000,
                target_is_ai_app: true,
            },
            &mut decoder,
            &mut paster,
            &mut adapter,
        )
        .expect("process with snippets");

    match outcome {
        DictationOutcome::Pasted {
            delivered_text,
            cleanup_eligible,
            ..
        } => {
            assert!(!cleanup_eligible, "AI app must block cleanup");
            assert_eq!(
                delivered_text,
                "um open https://github.com/joenayer/pellin please Best,\nJoel"
            );
        }
        other => panic!("expected Pasted, got {other:?}"),
    }
    assert_eq!(
        paster.pasted,
        vec!["um open https://github.com/joenayer/pellin please Best,\nJoel".to_string()]
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn pipeline_trace_postprocess_reports_stages_and_respects_custom_verbatim_and_ai_apps() {
    use pellin_core::snippets::LiveSnippets;
    use pellin_core::target_app::{TargetAppClass, TargetAppContext};
    use pellin_ui::sheets::SnippetsModel;

    let dir = temp_dir("pipeline_trace_postprocess");
    let dict_path = dir.join("dictionary.json");
    let snip_path = dir.join("snippets.json");

    let live_dict = Arc::new(LiveDictionary::try_new(&DictionaryStore::new()).expect("empty live"));
    let mut app = AppViewModel::new(&dict_path, live_dict).expect("init app");
    let word_id = app
        .my_words_mut()
        .stage_candidate("pell in", "Pellin", false, true)
        .expect("stage word");
    app.my_words_mut()
        .approve_staged(&word_id)
        .expect("approve word");
    app.settings_mut().cleanup_opt_in = true;
    app.settings_mut()
        .verbatim_apps
        .push("obsidian.exe".to_string());

    let live_snippets = Arc::new(LiveSnippets::empty());
    let mut snippets_model =
        SnippetsModel::load_or_new(&snip_path, Arc::clone(&live_snippets)).expect("init snippets");
    snippets_model
        .add_snippet("pellin repo", "https://github.com/joenayer/pellin")
        .expect("add repo snippet");

    let take_store = TakeStore::new(dir.join("takes")).expect("init take store");
    let pipeline = DictationPipeline::with_snippets(app, take_store, live_snippets);

    // 1. Standard app runs cleanup + dictionary + snippet
    let std_trace = pipeline.trace_postprocess(
        "um open pell in repo",
        &TargetAppContext::desktop(Some("slack.exe"), None),
    );
    assert!(std_trace.cleanup_applied);
    assert!(std_trace.cleanup_changed);
    assert!(std_trace.dictionary_changed);
    assert_eq!(std_trace.after_cleanup, "Open pell in repo.");
    assert_eq!(std_trace.after_dictionary, "Open Pellin repo.");
    assert_eq!(std_trace.text, "Open https://github.com/joenayer/pellin.");
    assert_eq!(std_trace.snippets_expanded, 1);
    assert_eq!(std_trace.active_rules, 1);
    assert_eq!(std_trace.active_snippets, 1);
    assert_eq!(std_trace.policy.app_class, TargetAppClass::Standard);
    assert!(!std_trace.policy.verbatim_locked);

    // 2. Custom verbatim app blocks cleanup while preserving dictionary + snippet
    let verbatim_trace = pipeline.trace_postprocess(
        "um open pell in repo",
        &TargetAppContext::desktop(Some("Obsidian.exe"), None),
    );
    assert!(!verbatim_trace.cleanup_applied);
    assert!(!verbatim_trace.cleanup_changed);
    assert!(verbatim_trace.dictionary_changed);
    assert_eq!(verbatim_trace.after_cleanup, "um open pell in repo");
    assert_eq!(verbatim_trace.after_dictionary, "um open Pellin repo");
    assert_eq!(
        verbatim_trace.text,
        "um open https://github.com/joenayer/pellin"
    );
    assert_eq!(
        verbatim_trace.policy.matched_custom_verbatim_app.as_deref(),
        Some("obsidian")
    );

    // 3. Read-only: zero takes created
    assert_eq!(pipeline.app().past_dictations().rows().len(), 0);

    let _ = fs::remove_dir_all(&dir);
}
