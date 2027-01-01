//! Unified single-binary Pellin entrypoint (ADR-001).
//!
//! - `pellin` (default): Supervisor role (hotkey, native UI, audio capture,
//!   atomic take store, and isolated decode-worker supervision).
//! - `pellin --engine`: Isolated decode worker role communicating with the
//!   supervisor via bounded NDJSON over `stdin`/`stdout`, exiting immediately
//!   on `Shutdown` or `stdin` EOF.
//! - `pellin --list-engines [--models-dir <DIR>]`: Inspects on-disk ASR model
//!   pack availability as compact JSON.
//! - `pellin --take-stats [--takes-dir <DIR>]`: Prints read-only take count and
//!   disk usage statistics as compact JSON without creating missing directories.
//! - `pellin --list-takes [--takes-dir <DIR>]`: Lists stored takes newest-first as
//!   compact JSON without creating missing directories.
//! - `pellin --delete-take <ID> [--takes-dir <DIR>]`: Deletes a single terminal take
//!   (`Delivered`, `Failed`, or `Orphaned`) and prints reclaimed bytes as compact JSON.
//! - `pellin --prune-takes [--takes-dir <DIR>] [--settings <PATH>]`: Enforces the
//!   configured `TakeRetentionPolicy` (preserving active & `Orphaned` takes) and
//!   prints the resulting `PruneReport` as compact JSON.
//! - `pellin --show-settings [--settings <PATH>]`: Prints the normalized
//!   `SettingsModel` (with ADR-004 invariants enforced) as compact JSON.
//! - `pellin --update-settings [--settings <PATH>] [--engine <parakeet-v2|cohere-2-nano>] [--cleanup <true|false>] [--max-delivered <N>] [--max-failed <N>] [--max-wav-bytes <N|none>]`:
//!   Applies partial updates to `SettingsModel` (preserving ADR-004 invariants),
//!   saves atomically, and prints the resulting settings as compact JSON.
//! - `pellin --list-words [--dictionary <PATH>]`: Lists `My words` dictionary
//!   entries (`Active` and `Staged`) as compact JSON.
//! - `pellin --export-words [--dictionary <PATH>]`: Exports active `My words`
//!   rules in `corrections.txt` format.
//! - `pellin --import-words <PATH> [--dictionary <PATH>] [--staged]`: Imports
//!   `corrections.txt` rules into `My words` (default `Active`, or `Staged` with
//!   `--staged`), validates compilation, saves atomically, and prints compact JSON.
//! - `pellin --add-word <WRITTEN> [--spoken <VARIANT>]... [--id <ID>] [--staged] [--case-sensitive] [--substring] [--disabled] [--dictionary <PATH>]`:
//!   Adds a single `My words` entry (`Active`/`Manual` by default, or `Staged`/`Suggested`
//!   with `--staged`), validates compilation, saves atomically, and prints compact JSON.
//! - `pellin --approve-word <ID> [--dictionary <PATH>]`: Promotes a single `Staged`
//!   `My words` entry to `Active`, validates compilation, saves atomically, and
//!   prints compact JSON.
//! - `pellin --reject-word <ID> [--dictionary <PATH>]`: Removes a single `Staged`
//!   `My words` entry (leaving `Active` entries untouched), validates compilation,
//!   saves atomically, and prints compact JSON.
//! - `pellin --enable-word <ID> [--dictionary <PATH>]`: Enables a `My words` entry
//!   (`Active` or `Staged`) by ID without changing its status, validates compilation,
//!   saves atomically, and prints compact JSON.
//! - `pellin --disable-word <ID> [--dictionary <PATH>]`: Disables a `My words`
//!   entry (`Active` or `Staged`) by ID without changing its status, validates
//!   compilation, saves atomically, and prints compact JSON.
//! - `pellin --remove-word <ID> [--dictionary <PATH>]`: Removes any `My words`
//!   entry (`Active` or `Staged`) by ID, validates compilation, saves atomically,
//!   and prints compact JSON.
//! - `pellin --postprocess [--dictionary <PATH>] [--settings <PATH>] [--cleanup <true|false>] [--app-id <ID>] [--window-title <TITLE>] [--] <TEXT>`:
//!   Runs Pellin's deterministic ADR-003 / ADR-004 post-decode pipeline (read-only)
//!   and prints the resulting transcript and flags as compact JSON.

mod cli;
mod cli_snippets;

use std::env;
use std::fs;
use std::io::{self, BufReader};
use std::path::{Path, PathBuf};
use std::process;
use std::time::Instant;

use pellin_common::supervisor::WorkerHandle;
use pellin_common::worker_ipc::{
    read_frame, write_frame, WorkerRequest, WorkerResponse, PROTOCOL_VERSION, WORKER_FLAG,
};
use pellin_core::decode::{Engine, Recognizer, DEFAULT_NUM_THREADS, SAMPLE_RATE};
use pellin_core::prep;
use pellin_core::wav;

use crate::cli::{flag_value, resolve_models_dir};

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.first().map(String::as_str) == Some(WORKER_FLAG) {
        if let Err(err) = run_worker(&args[1..]) {
            eprintln!("pellin --engine error: {err}");
            process::exit(1);
        }
        return;
    }

    if args.first().map(String::as_str) == Some("--check-worker") {
        match run_self_check() {
            Ok(pid) => {
                println!("ok worker_pid={pid}");
                return;
            }
            Err(err) => {
                eprintln!("pellin --check-worker failed: {err}");
                process::exit(1);
            }
        }
    }

    if args.first().map(String::as_str) == Some("--ui-check") {
        let backend = pellin_ui::platform::current_host_backend();
        println!(
            "ok backend={backend:?} webview={} capsule_logo={}",
            backend.uses_webview(),
            pellin_ui::vocab::CAPSULE_HAS_LOGO
        );
        return;
    }

    if cli::try_run_cli(&args) {
        return;
    }

    println!(
        "pellin {} (single-binary supervisor; pass `{WORKER_FLAG}` for isolated decode worker)",
        env!("CARGO_PKG_VERSION")
    );
}

fn run_self_check() -> io::Result<u32> {
    let mut worker = WorkerHandle::spawn_self()?;
    let pid = worker.pid();
    let pong = worker.ping(1)?;
    if pong != 1 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("unexpected ping reply: {pong}"),
        ));
    }
    worker.shutdown()?;
    Ok(pid)
}

#[derive(Debug, Default)]
struct TestHooks {
    crash_once_marker: Option<String>,
    crash_always: bool,
    mock_text: Option<String>,
}

impl TestHooks {
    #[cfg(debug_assertions)]
    fn from_args(args: &[String]) -> Self {
        Self {
            crash_once_marker: flag_value(args, "--test-crash-once-marker"),
            crash_always: args.iter().any(|a| a == "--test-crash-always"),
            mock_text: flag_value(args, "--test-mock-decode-text"),
        }
    }

    #[cfg(not(debug_assertions))]
    fn from_args(_args: &[String]) -> Self {
        Self::default()
    }
}

#[derive(Debug, Clone)]
struct WorkerConfig {
    models_dir: PathBuf,
    default_engine: Engine,
    threads: u32,
    hotwords_path: Option<PathBuf>,
}

impl WorkerConfig {
    fn from_args(args: &[String]) -> Self {
        let models_dir = resolve_models_dir(args);
        let default_engine = flag_value(args, "--engine-id")
            .or_else(|| env::var("PELLIN_ENGINE").ok())
            .map(|s| Engine::from_config_str(&s))
            .unwrap_or_default();
        let threads = flag_value(args, "--threads")
            .and_then(|s| s.parse::<u32>().ok())
            .filter(|&n| n > 0)
            .unwrap_or(DEFAULT_NUM_THREADS);
        let hotwords_path = flag_value(args, "--hotwords").map(PathBuf::from);
        Self {
            models_dir,
            default_engine,
            threads,
            hotwords_path,
        }
    }
}

struct LoadedRecognizer {
    engine: Engine,
    recognizer: Recognizer,
}

fn run_worker(args: &[String]) -> io::Result<()> {
    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut reader = BufReader::new(stdin.lock());
    let mut writer = stdout.lock();

    let hooks = TestHooks::from_args(args);
    let worker_cfg = WorkerConfig::from_args(args);
    let mut cached: Option<LoadedRecognizer> = None;

    write_frame(
        &mut writer,
        &WorkerResponse::Ready {
            protocol_version: PROTOCOL_VERSION,
            pid: process::id(),
        },
    )?;

    loop {
        let Some(req) = read_frame::<_, WorkerRequest>(&mut reader)? else {
            // Belt-and-suspenders stdin-EOF watchdog: parent closed pipe or died.
            return Ok(());
        };

        match req {
            WorkerRequest::Ping { seq } => {
                write_frame(&mut writer, &WorkerResponse::Pong { seq })?;
            }
            WorkerRequest::DecodeTake {
                take_id,
                wav_path,
                model_hint,
            } => {
                if hooks.crash_always {
                    process::exit(139);
                }
                if let Some(marker) = &hooks.crash_once_marker {
                    let marker_path = Path::new(marker);
                    if !marker_path.exists() {
                        let _ = fs::write(marker_path, b"crashed\n");
                        process::exit(139);
                    }
                }

                let start = Instant::now();
                let resp = decode_wav_request(
                    &take_id,
                    &wav_path,
                    model_hint.as_deref(),
                    &worker_cfg,
                    &mut cached,
                    hooks.mock_text.as_deref(),
                    start,
                );
                write_frame(&mut writer, &resp)?;
            }
            WorkerRequest::Shutdown => {
                let _ = write_frame(&mut writer, &WorkerResponse::ShuttingDown);
                return Ok(());
            }
        }
    }
}

fn decode_wav_request(
    take_id: &str,
    wav_path: &Path,
    model_hint: Option<&str>,
    worker_cfg: &WorkerConfig,
    cached: &mut Option<LoadedRecognizer>,
    mock_text: Option<&str>,
    start: Instant,
) -> WorkerResponse {
    if let Some(text) = mock_text {
        let meta = match fs::metadata(wav_path) {
            Ok(m) => m,
            Err(err) => {
                return WorkerResponse::DecodeError {
                    take_id: take_id.to_string(),
                    message: format!("cannot read wav {}: {err}", wav_path.display()),
                };
            }
        };
        if meta.len() == 0 {
            return WorkerResponse::DecodeError {
                take_id: take_id.to_string(),
                message: "wav file is empty".to_string(),
            };
        }
        let decode_ms = u64::try_from(start.elapsed().as_millis()).unwrap_or(0);
        return WorkerResponse::Decoded {
            take_id: take_id.to_string(),
            raw_text: text.to_string(),
            decode_ms,
        };
    }

    let pcm = match wav::read_pcm16_mono_wav(wav_path) {
        Ok(wav_data) => wav_data,
        Err(err) => {
            return WorkerResponse::DecodeError {
                take_id: take_id.to_string(),
                message: err.to_string(),
            };
        }
    };

    if pcm.sample_rate != SAMPLE_RATE {
        return WorkerResponse::DecodeError {
            take_id: take_id.to_string(),
            message: format!(
                "unsupported wav sample rate {} Hz (expected {SAMPLE_RATE} Hz)",
                pcm.sample_rate
            ),
        };
    }

    let target_engine = model_hint
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(Engine::from_config_str)
        .unwrap_or(worker_cfg.default_engine);

    let needs_load = cached
        .as_ref()
        .is_none_or(|loaded| loaded.engine != target_engine);

    if needs_load {
        // Drop the previous recognizer first to avoid holding two ONNX sessions in RAM.
        *cached = None;
        let load_res = match (&worker_cfg.hotwords_path, target_engine.supports_hotwords()) {
            (Some(hw), true) if hw.is_file() => Recognizer::load_with_bias(
                &worker_cfg.models_dir,
                target_engine,
                worker_cfg.threads,
                hw,
            ),
            (Some(hw), true) => {
                eprintln!(
                    "pellin --engine warning: hotwords file {} not found; falling back to greedy decode",
                    hw.display()
                );
                Recognizer::load(&worker_cfg.models_dir, target_engine, worker_cfg.threads)
            }
            _ => Recognizer::load(&worker_cfg.models_dir, target_engine, worker_cfg.threads),
        };
        match load_res {
            Ok(recognizer) => {
                *cached = Some(LoadedRecognizer {
                    engine: target_engine,
                    recognizer,
                });
            }
            Err(err) => {
                return WorkerResponse::DecodeError {
                    take_id: take_id.to_string(),
                    message: format!("failed to load {}: {err}", target_engine.config_id()),
                };
            }
        }
    }

    let Some(loaded) = cached.as_ref() else {
        return WorkerResponse::DecodeError {
            take_id: take_id.to_string(),
            message: "recognizer cache unexpectedly empty".to_string(),
        };
    };

    let prepared = if loaded.recognizer.is_biased() {
        prep::with_decode_padding_no_head(&pcm.samples, SAMPLE_RATE as usize)
    } else {
        prep::with_decode_padding(&pcm.samples, SAMPLE_RATE as usize)
    };
    let output = loaded.recognizer.decode_i16(&prepared);
    let decode_ms = u64::try_from(start.elapsed().as_millis()).unwrap_or(0);

    WorkerResponse::Decoded {
        take_id: take_id.to_string(),
        raw_text: output.text,
        decode_ms,
    }
}
