//! Unified single-binary Pellin entrypoint (ADR-001).
//!
//! - `pellin` (default): Supervisor role (hotkey, native UI, audio capture,
//!   atomic take store, and isolated decode-worker supervision).
//! - `pellin --engine`: Isolated decode worker role communicating with the
//!   supervisor via bounded NDJSON over `stdin`/`stdout`, exiting immediately
//!   on `Shutdown` or `stdin` EOF.

use std::env;
use std::fs;
use std::io::{self, BufReader};
use std::path::Path;
use std::process;
use std::time::Instant;

use pellin_common::supervisor::WorkerHandle;
use pellin_common::worker_ipc::{
    read_frame, write_frame, WorkerRequest, WorkerResponse, PROTOCOL_VERSION, WORKER_FLAG,
};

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

fn run_worker(args: &[String]) -> io::Result<()> {
    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut reader = BufReader::new(stdin.lock());
    let mut writer = stdout.lock();

    let hooks = TestHooks::from_args(args);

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
                take_id, wav_path, ..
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
                let resp =
                    decode_wav_request(&take_id, &wav_path, hooks.mock_text.as_deref(), start);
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
    mock_text: Option<&str>,
    start: Instant,
) -> WorkerResponse {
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

    let raw_text = match mock_text {
        Some(text) => text.to_string(),
        None => {
            return WorkerResponse::DecodeError {
                take_id: take_id.to_string(),
                message: "no ASR model loaded in headless worker".to_string(),
            };
        }
    };

    let decode_ms = u64::try_from(start.elapsed().as_millis()).unwrap_or(0);
    WorkerResponse::Decoded {
        take_id: take_id.to_string(),
        raw_text,
        decode_ms,
    }
}

#[cfg(debug_assertions)]
fn flag_value(args: &[String], flag: &str) -> Option<String> {
    args.windows(2).find(|w| w[0] == flag).map(|w| w[1].clone())
}
