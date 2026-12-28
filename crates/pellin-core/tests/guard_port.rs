//! Parity tests for the plausibility-guard port.
//!
//! The measure is production's own, as copied into the nightly
//! replay (`~/pellin-nightly/replay.py`, "production guard
//! measure (copied verbatim from Lane 3 bakeoff/flowd)"):
//! `speech_active_seconds` — 30 ms frames (480 samples), a frame
//! is speech when its normalised RMS >= 0.004, with a
//! whole-duration fallback when no frame qualifies — and the
//! density floor of 0.8 words per speech-active second.
//!
//! Fixtures: the measure run by Python over the 62 Night 1 corpus
//! RAW wavs plus synthetic shapes (tests/fixtures/prep/cases.json,
//! guard_cases). The rescue semantics mirror the replay's own
//! selection logic: a thin primary is rescued by the densest
//! *acceptable* (floor-clearing) candidate; if none clears the
//! floor the primary stands, flagged.

use std::path::PathBuf;

use pellin_core::guard::{
    guard_rescue, is_plausible, speech_active_seconds, word_density, DENSITY_FLOOR,
};
use serde::Deserialize;

#[derive(Deserialize)]
struct GuardCase {
    name: String,
    speech_s: f64,
    n: usize,
}

#[derive(Deserialize)]
struct Fixtures {
    guard_cases: Vec<GuardCase>,
}

fn guard_cases() -> Vec<GuardCase> {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/prep/cases.json");
    let raw = std::fs::read_to_string(path).expect("fixtures present");
    serde_json::from_str::<Fixtures>(&raw).unwrap().guard_cases
}

fn corpus_samples(base: &str) -> Vec<i16> {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../pellin-nightly/corpus")
        .join(format!("{base}-raw.wav"));
    let bytes = std::fs::read(&path).unwrap_or_else(|e| panic!("read {path:?}: {e}"));
    // The twin's decode module already pins the wav reader; here
    // a minimal RIFF scan suffices (fixture corpus is PCM16).
    let data_at = bytes
        .windows(4)
        .position(|w| w == b"data")
        .expect("data chunk")
        + 8;
    bytes[data_at..]
        .as_chunks::<2>()
        .0
        .iter()
        .map(|c| i16::from_le_bytes(*c))
        .collect()
}

/// speech_active_seconds reproduces the production measure on
/// every Night 1 take (corpus cases) and the synthetic shapes
/// (checked against hand-computed values below).
#[test]
fn speech_active_seconds_matches_production_on_corpus() {
    let mut checked = 0;
    for c in guard_cases() {
        if c.name.starts_with("synth_") {
            continue;
        }
        let s = corpus_samples(&c.name);
        assert_eq!(s.len(), c.n, "{}: sample count", c.name);
        let got = speech_active_seconds(&s);
        assert!(
            (got - c.speech_s).abs() <= 1e-6,
            "{}: got {got}, production {}",
            c.name,
            c.speech_s
        );
        checked += 1;
    }
    assert_eq!(checked, 62, "all Night 1 takes checked");
}

#[test]
fn speech_active_seconds_edge_cases() {
    // Empty take: 0.
    assert_eq!(speech_active_seconds(&[]), 0.0);
    // Fewer samples than one frame: whole-duration fallback.
    let tiny = vec![8000i16; 100];
    assert!((speech_active_seconds(&tiny) - 100.0 / 16000.0).abs() < 1e-12);
    // Pure silence ≥ one frame: no active frame → fallback.
    let silence = vec![0i16; 16000];
    assert!((speech_active_seconds(&silence) - 1.0).abs() < 1e-12);
    // Loud constant signal: every full frame active.
    // 16000 samples = 33 frames → 33 * 480 / 16000 = 0.99 s.
    let loud = vec![8000i16; 16000];
    assert!((speech_active_seconds(&loud) - 0.99).abs() < 1e-12);
}

#[test]
fn density_floor_semantics() {
    assert_eq!(DENSITY_FLOOR, 0.8);
    // Exactly at the floor is plausible (replay flags only `<`).
    assert!(is_plausible(8, 10.0));
    assert!(!is_plausible(7, 10.0));
    // No measurable speech: density is 0 by definition (replay).
    assert_eq!(word_density(5, 0.0), 0.0);
    assert!(!is_plausible(5, 0.0));
    // A silent take with no words is not "rescued" by its density.
    assert!(!is_plausible(0, 10.0));
}

#[test]
fn rescue_keeps_a_plausible_primary() {
    let out = guard_rescue("one two three four five six seven eight", &["x"], 10.0);
    assert_eq!(out.text, "one two three four five six seven eight");
    assert!(!out.rescued);
    assert!(out.plausible);
}

#[test]
fn rescue_replaces_a_thin_primary_with_the_densest_acceptable() {
    // Primary 2 words in 10 speech-seconds (0.2 w/s: implausible).
    // Alternatives: one thin (3), one acceptable (9), one longer
    // but still below the floor is impossible at fixed speech_s,
    // so "densest acceptable" == most words among the acceptable.
    let out = guard_rescue(
        "thin primary",
        &[
            "three word alt",
            "nine words here makes this one acceptable yes indeed",
        ],
        10.0,
    );
    assert_eq!(
        out.text,
        "nine words here makes this one acceptable yes indeed"
    );
    assert!(out.rescued);
    assert!(out.plausible);
}

#[test]
fn rescue_with_no_acceptable_candidate_keeps_primary_flagged() {
    let out = guard_rescue("thin primary", &["also thin", "thin too"], 10.0);
    assert_eq!(out.text, "thin primary");
    assert!(!out.rescued);
    assert!(!out.plausible);
}
