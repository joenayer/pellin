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

use std::env;
use std::fs;
use std::io::{self, BufReader};
use std::path::{Path, PathBuf};
use std::process;
use std::time::Instant;

use pellin_common::supervisor::WorkerHandle;
use pellin_common::take_lifecycle::{
    has_valid_wav, PruneReport, TakeRecord, TakeRetentionPolicy, TakeStatus, TakeStorageStats,
    TakeStore,
};
use pellin_common::worker_ipc::{
    read_frame, write_frame, WorkerRequest, WorkerResponse, PROTOCOL_VERSION, WORKER_FLAG,
};
use pellin_core::decode::{
    list_engine_availability, Engine, Recognizer, DEFAULT_NUM_THREADS, SAMPLE_RATE,
};
use pellin_core::prep;
use pellin_core::wav;
use pellin_ui::sheets::SettingsModel;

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

    if args.first().map(String::as_str) == Some("--list-engines") {
        let models_dir = resolve_models_dir(&args[1..]);
        println!("{}", format_engines_json(&models_dir));
        return;
    }

    if args.first().map(String::as_str) == Some("--take-stats") {
        match parse_take_cli_args(&args[1..], false)
            .and_then(|(takes_dir, _)| run_take_stats(&takes_dir))
        {
            Ok(stats) => {
                println!("{}", format_take_stats_json(&stats));
                return;
            }
            Err(err) => {
                eprintln!("pellin --take-stats failed: {err}");
                process::exit(1);
            }
        }
    }

    if args.first().map(String::as_str) == Some("--list-takes") {
        match parse_take_cli_args(&args[1..], false)
            .and_then(|(takes_dir, _)| run_list_takes(&takes_dir))
        {
            Ok(records) => {
                println!("{}", format_takes_list_json(&records));
                return;
            }
            Err(err) => {
                eprintln!("pellin --list-takes failed: {err}");
                process::exit(1);
            }
        }
    }

    if args.first().map(String::as_str) == Some("--delete-take") {
        match parse_delete_take_cli_args(&args[1..]).and_then(|(take_id, takes_dir)| {
            let reclaimed = run_delete_take(&takes_dir, &take_id)?;
            Ok((take_id, reclaimed))
        }) {
            Ok((take_id, reclaimed_bytes)) => {
                println!("{}", format_delete_take_json(&take_id, reclaimed_bytes));
                return;
            }
            Err(err) => {
                eprintln!("pellin --delete-take failed: {err}");
                process::exit(1);
            }
        }
    }

    if args.first().map(String::as_str) == Some("--prune-takes") {
        match parse_take_cli_args(&args[1..], true).and_then(|(takes_dir, settings_path)| {
            run_prune_takes(&takes_dir, settings_path.as_deref())
        }) {
            Ok(report) => {
                println!("{}", format_prune_report_json(&report));
                return;
            }
            Err(err) => {
                eprintln!("pellin --prune-takes failed: {err}");
                process::exit(1);
            }
        }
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

fn resolve_models_dir(args: &[String]) -> PathBuf {
    if let Some(dir) = flag_value(args, "--models-dir") {
        return PathBuf::from(dir);
    }
    if let Ok(dir) = env::var("PELLIN_MODELS_DIR") {
        if !dir.trim().is_empty() {
            return PathBuf::from(dir);
        }
    }
    env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|parent| parent.join("models")))
        .unwrap_or_else(|| PathBuf::from("models"))
}

fn parse_take_cli_args(
    args: &[String],
    allow_settings: bool,
) -> io::Result<(PathBuf, Option<PathBuf>)> {
    let mut takes_dir: Option<PathBuf> = None;
    let mut settings_path: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--takes-dir" {
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 1;
        } else if arg == "--settings" {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                ));
            }
            settings_path = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                ));
            }
            settings_path = Some(PathBuf::from(val));
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        }
    }

    let resolved_dir = match takes_dir {
        Some(dir) => dir,
        None => default_takes_dir(),
    };
    Ok((resolved_dir, settings_path))
}

fn default_takes_dir() -> PathBuf {
    if let Some(dir) = env::var_os("PELLIN_TAKES_DIR") {
        let non_empty = match dir.to_str() {
            Some(s) => !s.trim().is_empty(),
            None => !dir.is_empty(),
        };
        if non_empty {
            return PathBuf::from(dir);
        }
    }
    env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|parent| parent.join("takes")))
        .unwrap_or_else(|| PathBuf::from("takes"))
}

fn takes_dir_exists(takes_dir: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(takes_dir) {
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err),
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "takes directory must not be a symlink: {}",
                        takes_dir.display()
                    ),
                ));
            }
            if !meta.is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("takes path is not a directory: {}", takes_dir.display()),
                ));
            }
            Ok(true)
        }
    }
}

fn parse_delete_take_cli_args(args: &[String]) -> io::Result<(String, PathBuf)> {
    let take_id = args.first().map(String::as_str).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing take ID for `--delete-take`",
        )
    })?;
    if take_id.trim().is_empty() || take_id.starts_with("--") {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid take ID for `--delete-take`: `{take_id}`"),
        ));
    }
    let (takes_dir, _) = parse_take_cli_args(&args[1..], false)?;
    Ok((take_id.to_string(), takes_dir))
}

fn run_take_stats(takes_dir: &Path) -> io::Result<TakeStorageStats> {
    if !takes_dir_exists(takes_dir)? {
        return Ok(TakeStorageStats::default());
    }
    TakeStore::new(takes_dir)?.storage_stats()
}

fn run_list_takes(takes_dir: &Path) -> io::Result<Vec<TakeRecord>> {
    if !takes_dir_exists(takes_dir)? {
        return Ok(Vec::new());
    }
    TakeStore::new(takes_dir)?.list_all()
}

fn run_delete_take(takes_dir: &Path, take_id: &str) -> io::Result<u64> {
    if !takes_dir_exists(takes_dir)? {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("takes directory not found: {}", takes_dir.display()),
        ));
    }
    TakeStore::new(takes_dir)?.delete_take(take_id)
}

fn run_prune_takes(takes_dir: &Path, settings_path: Option<&Path>) -> io::Result<PruneReport> {
    let policy = match settings_path {
        Some(path) => {
            match fs::symlink_metadata(path) {
                Err(err) if err.kind() == io::ErrorKind::NotFound => {
                    return Err(io::Error::new(
                        io::ErrorKind::NotFound,
                        format!("settings file not found: {}", path.display()),
                    ));
                }
                Err(err) => return Err(err),
                Ok(_) => {}
            }
            SettingsModel::load_or_default(path)?.retention
        }
        None => TakeRetentionPolicy::default(),
    };
    if !takes_dir_exists(takes_dir)? {
        return Ok(PruneReport::default());
    }
    TakeStore::new(takes_dir)?.prune_takes(policy)
}

fn take_status_str(status: TakeStatus) -> &'static str {
    match status {
        TakeStatus::Recording => "recording",
        TakeStatus::PendingDecode => "pending_decode",
        TakeStatus::Delivered => "delivered",
        TakeStatus::Orphaned => "orphaned",
        TakeStatus::Failed => "failed",
    }
}

fn format_opt_json_str(value: Option<&str>) -> String {
    match value {
        Some(s) => format!("\"{}\"", escape_json(s)),
        None => String::from("null"),
    }
}

fn format_takes_list_json(records: &[TakeRecord]) -> String {
    let mut out = String::from("[");
    for (idx, rec) in records.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        let TakeRecord {
            take_id,
            created_unix_ms,
            wav_path,
            status,
            raw_text,
            delivered_text,
            attempts,
            last_error,
        } = rec;
        let audio_available = has_valid_wav(wav_path);
        out.push_str(&format!(
            "{{\"take_id\":\"{}\",\"status\":\"{}\",\"created_unix_ms\":{created_unix_ms},\"attempts\":{attempts},\"audio_available\":{audio_available},\"raw_text\":{},\"delivered_text\":{},\"last_error\":{}}}",
            escape_json(take_id),
            take_status_str(*status),
            format_opt_json_str(raw_text.as_deref()),
            format_opt_json_str(delivered_text.as_deref()),
            format_opt_json_str(last_error.as_deref()),
        ));
    }
    out.push(']');
    out
}

fn format_delete_take_json(take_id: &str, reclaimed_bytes: u64) -> String {
    format!(
        "{{\"deleted_take_id\":\"{}\",\"reclaimed_bytes\":{reclaimed_bytes}}}",
        escape_json(take_id)
    )
}

fn format_take_stats_json(stats: &TakeStorageStats) -> String {
    let total_bytes = stats.total_bytes();
    let TakeStorageStats {
        total_takes,
        delivered_takes,
        orphaned_takes,
        failed_takes,
        active_takes,
        total_wav_bytes,
        total_meta_bytes,
    } = *stats;
    format!(
        "{{\"total_takes\":{total_takes},\"delivered_takes\":{delivered_takes},\"orphaned_takes\":{orphaned_takes},\"failed_takes\":{failed_takes},\"active_takes\":{active_takes},\"total_wav_bytes\":{total_wav_bytes},\"total_meta_bytes\":{total_meta_bytes},\"total_bytes\":{total_bytes}}}"
    )
}

fn format_prune_report_json(report: &PruneReport) -> String {
    let PruneReport {
        deleted_take_ids,
        reclaimed_bytes,
        preserved_orphaned,
        preserved_active,
    } = report;
    let ids: Vec<String> = deleted_take_ids
        .iter()
        .map(|id| format!("\"{}\"", escape_json(id)))
        .collect();
    format!(
        "{{\"deleted_take_ids\":[{}],\"reclaimed_bytes\":{reclaimed_bytes},\"preserved_orphaned\":{preserved_orphaned},\"preserved_active\":{preserved_active}}}",
        ids.join(",")
    )
}

fn format_engines_json(models_dir: &Path) -> String {
    let entries = list_engine_availability(models_dir);
    let mut out = String::from("[");
    for (idx, item) in entries.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        let missing: Vec<String> = item
            .missing_files
            .iter()
            .map(|name| format!("\"{}\"", escape_json(name)))
            .collect();
        out.push_str(&format!(
            "{{\"engine\":\"{}\",\"dir\":\"{}\",\"installed\":{},\"supports_hotwords\":{},\"missing_files\":[{}]}}",
            escape_json(item.engine.config_id()),
            escape_json(&item.dir.to_string_lossy()),
            item.installed,
            item.engine.supports_hotwords(),
            missing.join(",")
        ));
    }
    out.push(']');
    out
}

fn escape_json(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

/// Extracts the non-empty value for a CLI option supporting both `--flag value`
/// and `--flag=value`. Rejects empty values and rejects a subsequent `--flag`
/// token being mistaken for a value.
fn flag_value(args: &[String], flag: &str) -> Option<String> {
    let prefix = format!("{flag}=");
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if let Some(val) = arg.strip_prefix(&prefix) {
            if !val.is_empty() && !val.starts_with("--") {
                return Some(val.to_string());
            }
            return None;
        }
        if arg == flag {
            return args
                .get(i + 1)
                .filter(|v| !v.is_empty() && !v.starts_with("--"))
                .cloned();
        }
        i += 1;
    }
    None
}

#[cfg(test)]
mod cli_tests {
    use super::{escape_json, flag_value};

    fn vec_s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_string()).collect()
    }

    #[test]
    fn flag_value_handles_equals_and_rejects_empty_or_next_flag() {
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", "/tmp/m"]), "--models-dir").as_deref(),
            Some("/tmp/m")
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir=/tmp/m"]), "--models-dir").as_deref(),
            Some("/tmp/m")
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", "--other-flag"]), "--models-dir"),
            None
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", ""]), "--models-dir"),
            None
        );
        assert_eq!(flag_value(&vec_s(&["--models-dir="]), "--models-dir"), None);
        assert_eq!(flag_value(&vec_s(&["--models-dir"]), "--models-dir"), None);
    }

    #[test]
    fn escape_json_escapes_quotes_backslashes_and_controls() {
        assert_eq!(
            escape_json("C:\\models\\\"cohere\"\n\t\x07"),
            "C:\\\\models\\\\\\\"cohere\\\"\\n\\t\\u0007"
        );
    }
}
