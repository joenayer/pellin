//! Supervisor process manager for the self-spawned `pellin --engine` decode worker (ADR-001).

use std::io::{self, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};

use crate::job_object::ChildTeardownGuard;
use crate::take_lifecycle::{TakeRecord, TakeStatus, TakeStore};
use crate::worker_ipc::{
    read_frame, write_frame, WorkerRequest, WorkerResponse, PROTOCOL_VERSION, WORKER_FLAG,
};

/// Live handle to an isolated `pellin --engine` child process.
#[derive(Debug)]
pub struct WorkerHandle {
    child: Child,
    _teardown_guard: ChildTeardownGuard,
    stdin: Option<ChildStdin>,
    stdout: BufReader<ChildStdout>,
    worker_pid: u32,
}

impl WorkerHandle {
    /// Spawns `exe` with `WORKER_FLAG` (plus optional `extra_args`), attaches the
    /// OS teardown guard (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` on Windows), and
    /// waits for the `WorkerResponse::Ready` handshake.
    pub fn spawn_exe(exe: &Path, extra_args: &[&str]) -> io::Result<Self> {
        let mut cmd = Command::new(exe);
        cmd.arg(WORKER_FLAG)
            .args(extra_args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit());

        let mut child = cmd.spawn()?;
        let teardown_guard = match ChildTeardownGuard::attach(&child) {
            Ok(guard) => guard,
            Err(err) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(err);
            }
        };

        let stdin = match child.stdin.take() {
            Some(s) => s,
            None => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(io::Error::other("worker stdin pipe missing"));
            }
        };
        let stdout_raw = match child.stdout.take() {
            Some(s) => s,
            None => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(io::Error::other("worker stdout pipe missing"));
            }
        };
        let mut stdout = BufReader::new(stdout_raw);

        match read_frame::<_, WorkerResponse>(&mut stdout) {
            Ok(Some(WorkerResponse::Ready {
                protocol_version,
                pid,
            })) => {
                if protocol_version != PROTOCOL_VERSION {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!(
                            "worker protocol mismatch: expected {PROTOCOL_VERSION}, got {protocol_version}"
                        ),
                    ));
                }
                Ok(Self {
                    child,
                    _teardown_guard: teardown_guard,
                    stdin: Some(stdin),
                    stdout,
                    worker_pid: pid,
                })
            }
            Ok(other) => {
                let _ = child.kill();
                let _ = child.wait();
                Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    format!("worker failed Ready handshake: {other:?}"),
                ))
            }
            Err(err) => {
                let _ = child.kill();
                let _ = child.wait();
                Err(err)
            }
        }
    }

    /// Spawns the current executable (`std::env::current_exe()`) with `--engine`.
    pub fn spawn_self() -> io::Result<Self> {
        let exe = std::env::current_exe()?;
        Self::spawn_exe(&exe, &[])
    }

    /// Returns the OS PID reported by the worker during handshake.
    #[must_use]
    pub fn pid(&self) -> u32 {
        self.worker_pid
    }

    /// Returns `true` if the child process is still running.
    pub fn is_alive(&mut self) -> bool {
        matches!(self.child.try_wait(), Ok(None))
    }

    /// Sends a `Ping` request and verifies the matching `Pong`.
    pub fn ping(&mut self, seq: u64) -> io::Result<u64> {
        self.send(&WorkerRequest::Ping { seq })?;
        match read_frame::<_, WorkerResponse>(&mut self.stdout)? {
            Some(WorkerResponse::Pong { seq: got }) if got == seq => Ok(got),
            Some(other) => Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("unexpected reply to Ping: {other:?}"),
            )),
            None => Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "worker closed stdout during Ping",
            )),
        }
    }

    /// Sends a `DecodeTake` request and validates that the response `take_id`
    /// matches the requested `take_id`.
    pub fn decode_take(
        &mut self,
        take_id: &str,
        wav_path: &Path,
        model_hint: Option<String>,
    ) -> io::Result<WorkerResponse> {
        self.send(&WorkerRequest::DecodeTake {
            take_id: take_id.to_string(),
            wav_path: wav_path.to_path_buf(),
            model_hint,
        })?;
        match read_frame::<_, WorkerResponse>(&mut self.stdout)? {
            Some(WorkerResponse::Decoded {
                take_id: got_id,
                raw_text,
                decode_ms,
            }) => {
                if got_id != take_id {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("worker take_id mismatch: expected {take_id:?}, got {got_id:?}"),
                    ));
                }
                Ok(WorkerResponse::Decoded {
                    take_id: got_id,
                    raw_text,
                    decode_ms,
                })
            }
            Some(WorkerResponse::DecodeError {
                take_id: got_id,
                message,
            }) => {
                if got_id != take_id {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!(
                            "worker error take_id mismatch: expected {take_id:?}, got {got_id:?}"
                        ),
                    ));
                }
                Ok(WorkerResponse::DecodeError {
                    take_id: got_id,
                    message,
                })
            }
            Some(other) => Ok(other),
            None => Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "worker exited mid-decode (EOF on stdout)",
            )),
        }
    }

    /// Drops the worker's `stdin` pipe without sending `Shutdown`, allowing tests
    /// to verify the worker's stdin-EOF self-termination watchdog.
    pub fn close_stdin(&mut self) {
        self.stdin.take();
    }

    /// Waits for the child process to exit and returns its exit status.
    pub fn wait_exit(&mut self) -> io::Result<std::process::ExitStatus> {
        self.child.wait()
    }

    /// Gracefully shuts down the worker and reaps the child process.
    pub fn shutdown(mut self) -> io::Result<()> {
        let _ = self.send(&WorkerRequest::Shutdown);
        self.stdin.take();
        let _ = read_frame::<_, WorkerResponse>(&mut self.stdout);
        let _ = self.child.wait();
        Ok(())
    }

    fn send(&mut self, req: &WorkerRequest) -> io::Result<()> {
        let stdin = self
            .stdin
            .as_mut()
            .ok_or_else(|| io::Error::new(io::ErrorKind::BrokenPipe, "worker stdin closed"))?;
        write_frame(stdin, req)
    }
}

impl Drop for WorkerHandle {
    fn drop(&mut self) {
        self.stdin.take();
        if matches!(self.child.try_wait(), Ok(None)) {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

/// Coordinates the durable `TakeStore` with an isolated, auto-respawning `WorkerHandle`.
#[derive(Debug)]
pub struct Supervisor {
    store: TakeStore,
    worker_exe: PathBuf,
    worker_args: Vec<String>,
    worker: Option<WorkerHandle>,
    max_retries: u32,
}

impl Supervisor {
    /// Creates a new supervisor backed by `store` and spawning `worker_exe --engine`.
    pub fn new(
        store: TakeStore,
        worker_exe: PathBuf,
        worker_args: Vec<String>,
        max_retries: u32,
    ) -> Self {
        Self {
            store,
            worker_exe,
            worker_args,
            worker: None,
            max_retries,
        }
    }

    /// Returns a reference to the underlying take store.
    #[must_use]
    pub fn store(&self) -> &TakeStore {
        &self.store
    }

    /// Ensures a live worker is running, respawning proactively if the previous
    /// worker died while idle.
    pub fn ensure_worker(&mut self) -> io::Result<u32> {
        if let Some(w) = self.worker.as_mut() {
            if w.is_alive() {
                return Ok(w.pid());
            }
            self.worker.take();
        }
        let arg_refs: Vec<&str> = self.worker_args.iter().map(String::as_str).collect();
        let handle = WorkerHandle::spawn_exe(&self.worker_exe, &arg_refs)?;
        let pid = handle.pid();
        self.worker = Some(handle);
        Ok(pid)
    }

    /// Decodes a committed take with automatic mid-decode crash recovery.
    ///
    /// - Already-`Delivered` takes are returned directly without re-decoding.
    /// - Missing WAV files are marked `Failed` immediately without burning retries.
    /// - Mid-decode worker crashes (e.g., Windows `0xc0000374` or `SIGKILL`) mark
    ///   the take `Orphaned` (preserving the WAV on disk), respawn a fresh worker,
    ///   and retry up to `max_retries` times.
    pub fn decode_with_recovery(
        &mut self,
        take_id: &str,
        model_hint: Option<String>,
        post_decode: impl Fn(&str) -> String,
    ) -> io::Result<TakeRecord> {
        let initial = self.store.load_record(take_id)?;
        if initial.status == TakeStatus::Delivered {
            return Ok(initial);
        }
        if !initial.wav_path.is_file() {
            return self.store.mark_failed(
                take_id,
                format!("wav file missing: {}", initial.wav_path.display()),
            );
        }

        let total_allowed = self.max_retries.saturating_add(1);
        for attempt in 0..total_allowed {
            let rec = self.store.record_attempt(take_id)?;
            if let Err(spawn_err) = self.ensure_worker() {
                let orphaned = self
                    .store
                    .mark_orphaned(take_id, format!("worker spawn failed: {spawn_err}"))?;
                if attempt + 1 >= total_allowed {
                    return Ok(orphaned);
                }
                continue;
            }

            let worker_res = {
                let worker = self
                    .worker
                    .as_mut()
                    .ok_or_else(|| io::Error::other("worker missing after ensure_worker"))?;
                worker.decode_take(take_id, &rec.wav_path, model_hint.clone())
            };

            match worker_res {
                Ok(WorkerResponse::Decoded { raw_text, .. }) => {
                    let delivered = post_decode(&raw_text);
                    return self.store.mark_delivered(take_id, raw_text, delivered);
                }
                Ok(WorkerResponse::DecodeError { message, .. }) => {
                    return self.store.mark_failed(take_id, message);
                }
                Ok(unexpected) => {
                    self.worker.take();
                    let orphaned = self.store.mark_orphaned(
                        take_id,
                        format!("unexpected worker response: {unexpected:?}"),
                    )?;
                    if attempt + 1 >= total_allowed {
                        return Ok(orphaned);
                    }
                }
                Err(ipc_err) => {
                    self.worker.take();
                    let orphaned = self
                        .store
                        .mark_orphaned(take_id, format!("worker crashed mid-decode: {ipc_err}"))?;
                    if attempt + 1 >= total_allowed {
                        return Ok(orphaned);
                    }
                }
            }
        }

        self.store.load_record(take_id)
    }

    /// Gracefully shuts down the active worker, if any.
    pub fn shutdown_worker(&mut self) -> io::Result<()> {
        if let Some(worker) = self.worker.take() {
            worker.shutdown()?;
        }
        Ok(())
    }
}
