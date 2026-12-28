//! Framed NDJSON IPC protocol between the Pellin supervisor (`pellin`)
//! and the isolated decode worker (`pellin --engine`, ADR-001).

use std::io::{self, BufRead, Write};
use std::path::PathBuf;

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

/// CLI flag passed to `std::env::current_exe()` to enter isolated decode worker mode.
pub const WORKER_FLAG: &str = "--engine";

/// Wire protocol version checked during the supervisor/worker `Ready` handshake.
pub const PROTOCOL_VERSION: u32 = 1;

/// Hard upper bound (1 MiB) on a single NDJSON IPC frame to prevent unbounded allocation.
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

/// Request sent from the supervisor to the isolated decode worker over `stdin`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WorkerRequest {
    /// Liveness check; worker echoes `seq` in `WorkerResponse::Pong`.
    Ping { seq: u64 },
    /// Decode a supervisor-persisted PCM WAV file on disk.
    DecodeTake {
        take_id: String,
        wav_path: PathBuf,
        model_hint: Option<String>,
    },
    /// Graceful shutdown request.
    Shutdown,
}

/// Response sent from the isolated decode worker to the supervisor over `stdout`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WorkerResponse {
    /// Initial handshake emitted by the worker on startup.
    Ready { protocol_version: u32, pid: u32 },
    /// Reply to `WorkerRequest::Ping`.
    Pong { seq: u64 },
    /// Successful verbatim decode output for a take.
    Decoded {
        take_id: String,
        raw_text: String,
        decode_ms: u64,
    },
    /// Recoverable decode failure (worker remains alive).
    DecodeError { take_id: String, message: String },
    /// Final acknowledgement before clean worker exit.
    ShuttingDown,
}

/// Writes one JSON frame terminated by `\n` and flushes the stream.
pub fn write_frame<W: Write, T: Serialize>(writer: &mut W, msg: &T) -> io::Result<()> {
    let bytes =
        serde_json::to_vec(msg).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    if bytes.len() > MAX_FRAME_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("IPC frame exceeds MAX_FRAME_BYTES ({MAX_FRAME_BYTES})"),
        ));
    }
    writer.write_all(&bytes)?;
    writer.write_all(b"\n")?;
    writer.flush()
}

/// Reads one bounded NDJSON frame from `reader`.
///
/// Returns `Ok(None)` on clean EOF at a frame boundary, `Err(UnexpectedEof)` on
/// a truncated frame without a terminating `\n`, or `Err(InvalidData)` if the
/// frame exceeds `MAX_FRAME_BYTES` or fails JSON deserialization.
pub fn read_frame<R: BufRead, T: DeserializeOwned>(reader: &mut R) -> io::Result<Option<T>> {
    let mut buf = Vec::new();
    let mut total = 0usize;

    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            if buf.is_empty() {
                return Ok(None);
            }
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "truncated IPC frame before newline",
            ));
        }

        if let Some(nl_pos) = available.iter().position(|&b| b == b'\n') {
            let chunk = &available[..nl_pos];
            if total + chunk.len() > MAX_FRAME_BYTES {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("IPC frame exceeds MAX_FRAME_BYTES ({MAX_FRAME_BYTES})"),
                ));
            }
            buf.extend_from_slice(chunk);
            reader.consume(nl_pos + 1);
            break;
        }

        let len = available.len();
        if total + len > MAX_FRAME_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("IPC frame exceeds MAX_FRAME_BYTES ({MAX_FRAME_BYTES})"),
            ));
        }
        buf.extend_from_slice(available);
        total += len;
        reader.consume(len);
    }

    if buf.ends_with(b"\r") {
        buf.pop();
    }
    if buf.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "empty IPC frame",
        ));
    }

    serde_json::from_slice(&buf)
        .map(Some)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))
}
