//! Pellin core (Rust twin) — the deterministic text layer.
//!
//! A behaviour-faithful port of the Python original's pure text
//! modules (`flow/cleanup.py`, `flow/formatting/engine.py`) plus the
//! decode path (`flow/stt_parakeet*.py`, via Lane 8's spike), built
//! tests-first per the rust-port skill. This crate is a shadow side
//! project: it never ships to the user's machine and is judged by
//! parity with the Python test suite and the nightly replay corpus.

pub mod chunk;
pub mod cleanup;
pub mod decode;
pub mod diagnostics;
pub mod dictionary;
pub mod formatting;
pub mod guard;
pub mod postprocess;
pub mod prep;
pub(crate) mod pyutil;
pub mod snippets;
pub mod target_app;
pub mod wav;
