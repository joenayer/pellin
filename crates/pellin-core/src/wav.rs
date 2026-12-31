//! Bounded, zero-dependency 16-bit mono PCM RIFF/WAVE reader and writer.
//!
//! Used by the isolated `pellin --engine` decode worker (ADR-001) to read
//! supervisor-persisted take WAV files safely without panicking on corrupt,
//! truncated, oversized, or non-44-byte RIFF headers (e.g. `JUNK` / `LIST`
//! metadata chunks).

use std::fmt;
use std::fs;
use std::path::Path;

/// Hard upper bound (64 MiB, ~35 minutes of 16 kHz mono PCM16) on a single WAV file.
pub const MAX_WAV_BYTES: usize = 64 * 1024 * 1024;

/// Decoded 16-bit signed linear PCM mono waveform.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PcmWav {
    pub sample_rate: u32,
    pub samples: Vec<i16>,
}

/// Ways reading or parsing a PCM16 mono WAV file can fail.
#[derive(Debug)]
pub enum WavError {
    Io(std::io::Error),
    TooLarge { size_bytes: u64, max_bytes: usize },
    InvalidHeader(String),
    UnsupportedFormat(String),
    Truncated(String),
    EmptyAudio,
}

impl fmt::Display for WavError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            WavError::Io(err) => write!(f, "wav io error: {err}"),
            WavError::TooLarge {
                size_bytes,
                max_bytes,
            } => write!(f, "wav exceeds {max_bytes} byte cap ({size_bytes} bytes)"),
            WavError::InvalidHeader(msg) => write!(f, "invalid wav header: {msg}"),
            WavError::UnsupportedFormat(msg) => write!(f, "unsupported wav format: {msg}"),
            WavError::Truncated(msg) => write!(f, "truncated wav: {msg}"),
            WavError::EmptyAudio => write!(f, "wav contains zero audio samples"),
        }
    }
}

impl std::error::Error for WavError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            WavError::Io(err) => Some(err),
            _ => None,
        }
    }
}

impl From<std::io::Error> for WavError {
    fn from(err: std::io::Error) -> Self {
        WavError::Io(err)
    }
}

/// Reads and parses a 16-bit mono PCM WAV file from disk with a 64 MiB size cap.
pub fn read_pcm16_mono_wav(path: &Path) -> Result<PcmWav, WavError> {
    let meta = fs::metadata(path)?;
    if meta.len() > MAX_WAV_BYTES as u64 {
        return Err(WavError::TooLarge {
            size_bytes: meta.len(),
            max_bytes: MAX_WAV_BYTES,
        });
    }
    let bytes = fs::read(path)?;
    parse_pcm16_mono_wav(&bytes)
}

/// Parses a 16-bit signed linear PCM mono RIFF/WAVE buffer.
///
/// Tolerates arbitrary RIFF chunks (`JUNK`, `LIST`, `INFO`, etc.) in any order
/// and handles RIFF even-byte chunk padding without panicking or overflowing.
pub fn parse_pcm16_mono_wav(bytes: &[u8]) -> Result<PcmWav, WavError> {
    if bytes.len() > MAX_WAV_BYTES {
        return Err(WavError::TooLarge {
            size_bytes: bytes.len() as u64,
            max_bytes: MAX_WAV_BYTES,
        });
    }
    if bytes.len() < 12 || &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WAVE" {
        return Err(WavError::InvalidHeader(
            "missing RIFF/WAVE magic header".to_string(),
        ));
    }

    let mut sample_rate: Option<u32> = None;
    let mut data_slice: Option<&[u8]> = None;

    let mut pos: usize = 12;
    while pos.checked_add(8).is_some_and(|end| end <= bytes.len()) {
        let chunk_id = &bytes[pos..pos + 4];
        let chunk_len = u32::from_le_bytes([
            bytes[pos + 4],
            bytes[pos + 5],
            bytes[pos + 6],
            bytes[pos + 7],
        ]) as usize;
        let data_start = pos + 8;
        let Some(data_end) = data_start.checked_add(chunk_len) else {
            return Err(WavError::Truncated("chunk length overflow".to_string()));
        };
        if data_end > bytes.len() {
            return Err(WavError::Truncated(format!(
                "chunk {:?} claims {chunk_len} bytes past EOF",
                String::from_utf8_lossy(chunk_id)
            )));
        }

        let payload = &bytes[data_start..data_end];
        if chunk_id == b"fmt " {
            if payload.len() < 16 {
                return Err(WavError::InvalidHeader(
                    "fmt chunk shorter than 16 bytes".to_string(),
                ));
            }
            let audio_format = u16::from_le_bytes([payload[0], payload[1]]);
            let channels = u16::from_le_bytes([payload[2], payload[3]]);
            let rate = u32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]);
            let bits_per_sample = u16::from_le_bytes([payload[14], payload[15]]);

            if audio_format != 1 {
                return Err(WavError::UnsupportedFormat(format!(
                    "expected PCM (format 1), got format {audio_format}"
                )));
            }
            if channels != 1 {
                return Err(WavError::UnsupportedFormat(format!(
                    "expected mono (1 channel), got {channels} channels"
                )));
            }
            if bits_per_sample != 16 {
                return Err(WavError::UnsupportedFormat(format!(
                    "expected 16-bit PCM, got {bits_per_sample}-bit"
                )));
            }
            if rate == 0 {
                return Err(WavError::InvalidHeader(
                    "sample rate must be non-zero".to_string(),
                ));
            }
            sample_rate = Some(rate);
        } else if chunk_id == b"data" {
            data_slice = Some(payload);
        }

        // RIFF chunks are word-aligned (2-byte boundary).
        pos = data_end.saturating_add(chunk_len & 1);
    }

    let rate =
        sample_rate.ok_or_else(|| WavError::InvalidHeader("missing fmt chunk".to_string()))?;
    let raw =
        data_slice.ok_or_else(|| WavError::InvalidHeader("missing data chunk".to_string()))?;

    if raw.is_empty() {
        return Err(WavError::EmptyAudio);
    }
    if !raw.len().is_multiple_of(2) {
        return Err(WavError::Truncated(
            "odd byte count in 16-bit PCM data chunk".to_string(),
        ));
    }

    let samples: Vec<i16> = raw
        .as_chunks::<2>()
        .0
        .iter()
        .map(|&b| i16::from_le_bytes(b))
        .collect();

    Ok(PcmWav {
        sample_rate: rate,
        samples,
    })
}

/// Encodes 16-bit mono PCM samples into a canonical 44-byte-header RIFF/WAVE buffer.
#[must_use]
pub fn encode_pcm16_mono_wav(sample_rate: u32, samples: &[i16]) -> Vec<u8> {
    let data_len = u32::try_from(samples.len().saturating_mul(2)).unwrap_or(u32::MAX - 36);
    let riff_len = 36u32.saturating_add(data_len);
    let byte_rate = sample_rate.saturating_mul(2);

    let mut out = Vec::with_capacity(44 + data_len as usize);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&riff_len.to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes()); // PCM fmt chunk size
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM format
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&byte_rate.to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes()); // block align
    out.extend_from_slice(&16u16.to_le_bytes()); // bits per sample
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for &s in samples {
        out.extend_from_slice(&s.to_le_bytes());
    }
    out
}
