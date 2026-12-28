//! Decode path: Parakeet transcription via sherpa-onnx.
//!
//! A port of the production decode calls in `flow/stt_parakeet.py` and
//! `flow/stt_parakeet_v3.py`, grown out of Lane 8's spike harness
//! (`crates/decode-spike`). The bindings express the production call
//! exactly: transducer recognizer, `greedy_search`, `nemo_transducer`,
//! cpu provider, 8 threads, 16 kHz / 80-dim features, and the
//! production `load()` warmup (one second of silence decoded once).
//!
//! Behaviour is pinned by `tests/decode_port.rs` against Lane 8's
//! Python reference results: v2 byte-identical in every cell, v3
//! identical to the spike's Rust outputs and divergent from Python
//! only in the five known near-tie cells (native-build numerics).
//!
//! Scope, deliberately: this module decodes samples it is given. The
//! policies around decode — prep, the plausibility guard, the ladder,
//! chunk *selection* — are separate layers in the first-principles
//! design and are not smuggled in here. Per constraint #0/#0b the
//! recognizer's text is returned exactly as produced: no cleanup, no
//! formatting, nothing re-written on the way out.

use sherpa_onnx::{OfflineRecognizer, OfflineRecognizerConfig, OfflineTransducerModelConfig};
use std::fmt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

/// Sample rate every production engine call uses.
pub const SAMPLE_RATE: u32 = 16_000;

/// Thread count Joel's production setting uses (`num_threads=8`).
pub const DEFAULT_NUM_THREADS: u32 = 8;

/// Which Parakeet model pack a recognizer loads.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Engine {
    /// Parakeet TDT v2 — the field primary since the Nov 4 engine flip.
    ParakeetV2,
    /// Parakeet TDT v3 — rescue rung; near-tie outputs differ by build.
    ParakeetV3,
}

impl Engine {
    /// Directory name of the model pack under the models root.
    #[must_use]
    pub fn model_dir_name(self) -> &'static str {
        match self {
            Engine::ParakeetV2 => "parakeet-v2-int8",
            Engine::ParakeetV3 => "parakeet-v3-int8",
        }
    }

    /// Short label used in harness output rows (`v2` / `v3`).
    #[must_use]
    pub fn label(self) -> &'static str {
        match self {
            Engine::ParakeetV2 => "v2",
            Engine::ParakeetV3 => "v3",
        }
    }
}

/// The outcome of one decode: the recognizer's text, untouched.
#[derive(Debug, Clone, PartialEq)]
pub struct DecodeOutput {
    /// Transcript text, trimmed exactly as the spike harness trimmed
    /// it (the Python references were recorded the same way).
    pub text: String,
    /// Wall time spent inside the decode call.
    pub elapsed: Duration,
}

impl DecodeOutput {
    /// Number of whitespace-separated words in the transcript.
    #[must_use]
    pub fn words(&self) -> usize {
        self.text.split_whitespace().count()
    }
}

/// Ways loading a recognizer or reading a WAV can fail.
///
/// Mirrors the Python path, where a missing model pack or a malformed
/// WAV raises; the port returns the failure instead of panicking (the
/// spike harness used `expect`, which is harness-only behaviour).
#[derive(Debug)]
pub enum DecodeError {
    /// A required model file does not exist under the models root.
    MissingModelFile {
        /// The file that was expected.
        path: PathBuf,
    },
    /// sherpa-onnx refused to create the recognizer.
    RecognizerCreateFailed {
        /// The engine whose recognizer failed to load.
        engine: Engine,
    },
    /// A WAV file could not be read from disk.
    WavRead {
        /// The file that could not be read.
        path: PathBuf,
        /// The underlying I/O error.
        source: std::io::Error,
    },
    /// A WAV file was read but is not the expected 16 kHz RIFF shape.
    WavFormat {
        /// The offending file.
        path: PathBuf,
        /// What was wrong with it.
        detail: String,
    },
}

impl fmt::Display for DecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DecodeError::MissingModelFile { path } => {
                write!(f, "missing model file {}", path.display())
            }
            DecodeError::RecognizerCreateFailed { engine } => {
                write!(f, "recognizer creation failed for {}", engine.label())
            }
            DecodeError::WavRead { path, source } => {
                write!(f, "could not read wav {}: {source}", path.display())
            }
            DecodeError::WavFormat { path, detail } => {
                write!(f, "bad wav {}: {detail}", path.display())
            }
        }
    }
}

impl std::error::Error for DecodeError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            DecodeError::WavRead { source, .. } => Some(source),
            _ => None,
        }
    }
}

/// A loaded Parakeet recognizer, ready to decode.
///
/// Mirrors production: the recognizer stays loaded between takes
/// (Joel's `idle_unload_minutes=0`), and `load` performs the same
/// one-second-of-silence warmup decode production's `load()` does.
pub struct Recognizer {
    inner: OfflineRecognizer,
    engine: Engine,
    load_elapsed: Duration,
    warmup_elapsed: Duration,
    /// True when loaded with a hotwords file (modified beam search).
    biased: bool,
}

impl Recognizer {
    /// Load an engine's recognizer from a models root.
    ///
    /// The models root holds one directory per engine (see
    /// [`Engine::model_dir_name`]) containing `encoder.int8.onnx`,
    /// `decoder.int8.onnx`, `joiner.int8.onnx` and `tokens.txt`.
    ///
    /// # Errors
    ///
    /// Returns [`DecodeError::MissingModelFile`] when a required file
    /// is absent, and [`DecodeError::RecognizerCreateFailed`] when
    /// sherpa-onnx refuses the configuration.
    pub fn load(models_root: &Path, engine: Engine, num_threads: u32) -> Result<Self, DecodeError> {
        Self::load_impl(models_root, engine, num_threads, None)
    }

    /// Load with dictionary biasing (design decision D4): a hotwords
    /// file switches decoding to `modified_beam_search` so the
    /// recognizer leans toward the user's corrected terms. Delivered
    /// text is still 100% model output — the bias teaches future
    /// decodes; it never rewrites a transcript.
    ///
    /// # Errors
    /// Same as [`Recognizer::load`].
    pub fn load_with_bias(
        models_root: &Path,
        engine: Engine,
        num_threads: u32,
        hotwords_file: &Path,
    ) -> Result<Self, DecodeError> {
        Self::load_impl(models_root, engine, num_threads, Some(hotwords_file))
    }

    fn load_impl(
        models_root: &Path,
        engine: Engine,
        num_threads: u32,
        hotwords: Option<&Path>,
    ) -> Result<Self, DecodeError> {
        let root = models_root.join(engine.model_dir_name());
        let encoder = root.join("encoder.int8.onnx");
        let decoder = root.join("decoder.int8.onnx");
        let joiner = root.join("joiner.int8.onnx");
        let tokens = root.join("tokens.txt");
        for path in [&encoder, &decoder, &joiner, &tokens] {
            if !path.exists() {
                return Err(DecodeError::MissingModelFile { path: path.clone() });
            }
        }
        let mut config = OfflineRecognizerConfig::default();
        config.model_config.transducer = OfflineTransducerModelConfig {
            encoder: Some(encoder.to_string_lossy().into_owned()),
            decoder: Some(decoder.to_string_lossy().into_owned()),
            joiner: Some(joiner.to_string_lossy().into_owned()),
        };
        config.model_config.tokens = Some(tokens.to_string_lossy().into_owned());
        config.model_config.num_threads = num_threads as i32;
        config.model_config.provider = Some("cpu".into());
        config.model_config.model_type = Some("nemo_transducer".into());
        match hotwords {
            Some(path) => {
                config.decoding_method = Some("modified_beam_search".into());
                config.max_active_paths = 4;
                config.hotwords_file = Some(path.to_string_lossy().into_owned());
                config.hotwords_score = 1.0;
            }
            None => {
                config.decoding_method = Some("greedy_search".into());
            }
        }
        let t0 = Instant::now();
        let inner = OfflineRecognizer::create(&config)
            .ok_or(DecodeError::RecognizerCreateFailed { engine })?;
        let load_elapsed = t0.elapsed();
        let rec = Recognizer {
            inner,
            engine,
            load_elapsed,
            warmup_elapsed: Duration::ZERO,
            biased: hotwords.is_some(),
        };
        // Production warmup mirror: engine load() decodes 1 s of silence.
        let warmup = rec.decode(&vec![0.0f32; SAMPLE_RATE as usize]);
        let rec = Recognizer {
            warmup_elapsed: warmup.elapsed,
            ..rec
        };
        Ok(rec)
    }

    /// The engine this recognizer was loaded for.
    #[must_use]
    pub fn engine(&self) -> Engine {
        self.engine
    }

    /// True when this recognizer decodes with the dictionary boost
    /// (modified beam search + hotwords). The pipeline picks its
    /// decode preparation by this: the boosted decoder must not be
    /// fed leading digital silence (see `prep::with_decode_padding_no_head`).
    #[must_use]
    pub fn is_biased(&self) -> bool {
        self.biased
    }

    /// Time spent creating the recognizer (excluding warmup).
    #[must_use]
    pub fn load_elapsed(&self) -> Duration {
        self.load_elapsed
    }

    /// Time spent on the warmup silence decode during [`Recognizer::load`].
    #[must_use]
    pub fn warmup_elapsed(&self) -> Duration {
        self.warmup_elapsed
    }

    /// Decode float samples (16 kHz, scaled like [`i16_to_f32`]).
    ///
    /// The text is the recognizer's own output, trimmed — nothing is
    /// cleaned up or formatted (constraint #0/#0b).
    #[must_use]
    pub fn decode(&self, samples: &[f32]) -> DecodeOutput {
        let t0 = Instant::now();
        let stream = self.inner.create_stream();
        stream.accept_waveform(SAMPLE_RATE as i32, samples);
        self.inner.decode(&stream);
        let elapsed = t0.elapsed();
        let text = stream
            .get_result()
            .map(|r| r.text.trim().to_string())
            .unwrap_or_default();
        DecodeOutput { text, elapsed }
    }

    /// Decode int16 samples, scaled exactly as the Python reference
    /// scales them (numpy float32 division by 32768.0).
    #[must_use]
    pub fn decode_i16(&self, samples: &[i16]) -> DecodeOutput {
        self.decode(&i16_to_f32(samples))
    }

    /// Decode in fixed-size chunks and join the non-empty parts.
    ///
    /// This reproduces Lane 8's `chunked30` expressiveness check
    /// (fixed 30 s boundaries, no overlap). It is *not* the design's
    /// pause-gap chunking policy — that comparison logic is a separate
    /// layer and lands separately, tests first.
    #[must_use]
    pub fn decode_chunked(&self, samples: &[f32], chunk_samples: usize) -> DecodeOutput {
        let t0 = Instant::now();
        let mut parts: Vec<String> = Vec::new();
        for chunk in samples.chunks(chunk_samples.max(1)) {
            let out = self.decode(chunk);
            if !out.text.is_empty() {
                parts.push(out.text);
            }
        }
        DecodeOutput {
            text: parts.join(" "),
            elapsed: t0.elapsed(),
        }
    }
}

/// Scale int16 samples to float exactly as the Python path does
/// (numpy float32 `/ 32768.0`), so both runtimes feed the recognizer
/// byte-identical floats.
#[must_use]
pub fn i16_to_f32(samples: &[i16]) -> Vec<f32> {
    samples.iter().map(|&s| s as f32 / 32768.0).collect()
}

/// Read a 16 kHz int16 WAV file into samples.
///
/// A minimal RIFF reader, ported from the spike harness: it walks the
/// chunks, verifies the format chunk's sample rate, and returns the
/// `data` chunk as little-endian int16 samples.
///
/// # Errors
///
/// Returns [`DecodeError::WavRead`] on I/O failure and
/// [`DecodeError::WavFormat`] when the file is not a 16 kHz RIFF WAV
/// or has no data chunk.
pub fn read_wav_i16(path: &Path) -> Result<Vec<i16>, DecodeError> {
    let data = std::fs::read(path).map_err(|source| DecodeError::WavRead {
        path: path.to_path_buf(),
        source,
    })?;
    let bad = |detail: &str| DecodeError::WavFormat {
        path: path.to_path_buf(),
        detail: detail.to_string(),
    };
    if data.len() < 12 || &data[0..4] != b"RIFF" {
        return Err(bad("missing RIFF header"));
    }
    let mut i = 12usize;
    while i + 8 <= data.len() {
        let id = &data[i..i + 4];
        let size = u32::from_le_bytes(data[i + 4..i + 8].try_into().unwrap()) as usize;
        if i + 8 + size > data.len() {
            return Err(bad("chunk extends past end of file"));
        }
        if id == b"fmt " {
            if size < 8 {
                return Err(bad("fmt chunk too small"));
            }
            let rate = u32::from_le_bytes(data[i + 12..i + 16].try_into().unwrap());
            if rate != SAMPLE_RATE {
                return Err(bad("sample rate is not 16000"));
            }
        }
        if id == b"data" {
            let bytes = &data[i + 8..i + 8 + size];
            return Ok(bytes
                .as_chunks::<2>()
                .0
                .iter()
                .map(|c| i16::from_le_bytes(*c))
                .collect());
        }
        i += 8 + size + (size % 2);
    }
    Err(bad("no data chunk"))
}
