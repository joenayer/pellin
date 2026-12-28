//! Ported Lane 8 spike tests for the core decode module.
//!
//! The "original tests" for this port are Lane 8's spike artefacts on
//! joelmayer: `~/pellin-fp-rust/results/python_ref.json` (the Python
//! production decode) and `rust.json` (the spike's Rust decode), over
//! the shared clips in `~/pellin-fp-rust/clips/`, against the model
//! packs in `~/pellin-corefix-asr/models/`.
//!
//! Lane 8's verdict, encoded here as assertions:
//! - v2 is byte-identical to the Python decode in every cell.
//! - v3 matches the spike's own Rust outputs exactly; against Python
//!   it differs only in the five known near-tie cells (native-build
//!   numerics, both runtimes deterministic — see lane-8-rust.md §2.1).
//!
//! When the models or clips are absent (any machine other than
//! joelmayer), each model-backed test skips instead of failing: the
//! parity claim is only meaningful where the artefacts live.

use pellin_core::decode::{i16_to_f32, read_wav_i16, Engine, Recognizer};
use serde::Deserialize;
use std::collections::BTreeMap;
use std::path::PathBuf;

#[derive(Deserialize)]
struct RefRow {
    engine: String,
    clip: String,
    input: String,
    text: String,
}

fn home_path(env_key: &str, default_suffix: &str) -> PathBuf {
    if let Ok(v) = std::env::var(env_key) {
        return PathBuf::from(v);
    }
    let home = std::env::var("HOME").expect("HOME is set");
    PathBuf::from(home).join(default_suffix)
}

fn models_root() -> PathBuf {
    home_path("PELLIN_TWIN_MODELS", "pellin-corefix-asr/models")
}

fn clips_dir() -> PathBuf {
    home_path("PELLIN_TWIN_CLIPS", "pellin-fp-rust/clips")
}

fn results_dir() -> PathBuf {
    home_path("PELLIN_TWIN_RESULTS", "pellin-fp-rust/results")
}

fn load_refs(name: &str) -> BTreeMap<(String, String, String), String> {
    let path = results_dir().join(name);
    let raw = std::fs::read_to_string(&path).expect("read reference results");
    let rows: Vec<RefRow> = serde_json::from_str(&raw).expect("parse reference results");
    rows.into_iter()
        .filter(|r| r.clip != "__load__")
        .map(|r| ((r.engine, r.clip, r.input), r.text))
        .collect()
}

/// Python whole-take references plus the separately recorded chunked
/// cells (`python_chunked.json` — Lane 8 kept them in their own file).
fn load_python_refs() -> BTreeMap<(String, String, String), String> {
    let mut map = load_refs("python_ref.json");
    map.extend(load_refs("python_chunked.json"));
    map
}

fn artefacts_present() -> bool {
    let ok = models_root().join("parakeet-v2-int8/tokens.txt").exists()
        && clips_dir().join("s5-pausal-raw.wav").exists()
        && results_dir().join("python_ref.json").exists();
    if !ok {
        eprintln!("skipping: Lane 8 artefacts not present on this machine");
    }
    ok
}

#[test]
fn test_wav_reader_reads_spike_clips() {
    if !artefacts_present() {
        return;
    }
    // (clip file, expected sample count at 16 kHz)
    let expected = [
        ("s5-pausal-raw.wav", 80_000),
        ("s5-pausal-prepared.wav", 88_000),
        ("s5-cont-raw.wav", 80_000),
        ("m30-raw.wav", 480_080),
        ("l92-quiet-raw.wav", 1_480_000),
        ("l92-quiet-prepared.wav", 1_488_000),
    ];
    for (name, want) in expected {
        let samples = read_wav_i16(&clips_dir().join(name)).expect("read wav");
        assert_eq!(samples.len(), want, "sample count for {name}");
    }
}

#[test]
fn test_i16_scaling_matches_numpy_float32_division() {
    // Python reference: numpy int16 -> float32 via / 32768.0.
    let got = i16_to_f32(&[-32768, -16384, 0, 16384, 32767]);
    assert_eq!(got[0], -1.0);
    assert_eq!(got[1], -0.5);
    assert_eq!(got[2], 0.0);
    assert_eq!(got[3], 0.5);
    assert!((got[4] - (32767.0f32 / 32768.0)).abs() < f32::EPSILON);
}

#[test]
fn test_lane8_v2_byte_identical_to_python() {
    if !artefacts_present() {
        return;
    }
    let python = load_python_refs();
    let rec = Recognizer::load(&models_root(), Engine::ParakeetV2, 8).expect("load v2");
    for clip in ["s5-pausal", "s5-cont", "m30", "l92-quiet"] {
        for kind in ["raw", "prepared"] {
            let path = clips_dir().join(format!("{clip}-{kind}.wav"));
            let samples = i16_to_f32(&read_wav_i16(&path).expect("read wav"));
            let out = rec.decode(&samples);
            let want = &python[&("v2".to_string(), clip.to_string(), kind.to_string())];
            assert_eq!(&out.text, want, "v2 {clip} {kind} must match Python");
            // Determinism: a second decode of the same buffer agrees.
            let again = rec.decode(&samples);
            assert_eq!(again.text, out.text, "v2 {clip} {kind} determinism");
        }
    }
    // Chunked cell (fixed 30 s boundaries, l92-quiet prepared).
    let path = clips_dir().join("l92-quiet-prepared.wav");
    let samples = i16_to_f32(&read_wav_i16(&path).expect("read wav"));
    let out = rec.decode_chunked(&samples, 30 * 16_000);
    let want = &python[&(
        "v2".to_string(),
        "l92-quiet".to_string(),
        "chunked30".to_string(),
    )];
    assert_eq!(&out.text, want, "v2 chunked30 must match Python");
}

/// The five v3 cells where the Rust native build legitimately differs
/// from the Python build (Lane 8 §2.1): near-tie tokenisation on v3's
/// TDT joint network. Any *other* v3 divergence from Python is a port
/// regression, and any divergence from the spike's own Rust outputs is
/// one too.
const V3_KNOWN_PYTHON_DIFFS: [(&str, &str); 5] = [
    ("s5-cont", "raw"),
    ("m30", "raw"),
    ("l92-quiet", "raw"),
    ("l92-quiet", "prepared"),
    ("l92-quiet", "chunked30"),
];

#[test]
fn test_lane8_v3_matches_spike_and_python_except_known_near_ties() {
    if !artefacts_present() {
        return;
    }
    let python = load_python_refs();
    let spike = load_refs("rust.json");
    let rec = Recognizer::load(&models_root(), Engine::ParakeetV3, 8).expect("load v3");
    let mut python_diffs: Vec<(String, String)> = Vec::new();
    for clip in ["s5-pausal", "s5-cont", "m30", "l92-quiet"] {
        for kind in ["raw", "prepared"] {
            let path = clips_dir().join(format!("{clip}-{kind}.wav"));
            let samples = i16_to_f32(&read_wav_i16(&path).expect("read wav"));
            let out = rec.decode(&samples);
            let spike_want = &spike[&("v3".to_string(), clip.to_string(), kind.to_string())];
            assert_eq!(&out.text, spike_want, "v3 {clip} {kind} must match spike");
            let py_want = &python[&("v3".to_string(), clip.to_string(), kind.to_string())];
            if &out.text != py_want {
                python_diffs.push((clip.to_string(), kind.to_string()));
            }
        }
    }
    let path = clips_dir().join("l92-quiet-prepared.wav");
    let samples = i16_to_f32(&read_wav_i16(&path).expect("read wav"));
    let out = rec.decode_chunked(&samples, 30 * 16_000);
    let spike_want = &spike[&(
        "v3".to_string(),
        "l92-quiet".to_string(),
        "chunked30".to_string(),
    )];
    assert_eq!(&out.text, spike_want, "v3 chunked30 must match spike");
    let py_want = &python[&(
        "v3".to_string(),
        "l92-quiet".to_string(),
        "chunked30".to_string(),
    )];
    if &out.text != py_want {
        python_diffs.push(("l92-quiet".to_string(), "chunked30".to_string()));
    }
    let mut known: Vec<(String, String)> = V3_KNOWN_PYTHON_DIFFS
        .iter()
        .map(|(c, k)| (c.to_string(), k.to_string()))
        .collect();
    python_diffs.sort();
    known.sort();
    assert_eq!(
        python_diffs, known,
        "v3 divergences from Python must be exactly the known near-tie cells"
    );
}
