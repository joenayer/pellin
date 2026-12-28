//! Phase-2 gate instrument: `biasfix_harness` plus per-take timing.
//!
//! Mirrors the engine's `run_pipeline` faithfully — same preparation
//! choice (`prep_for`: no head pad for the boosted recognizer), same
//! chunked decode, same scored guard and rescue — and loads the
//! recognizer WITH bias from a caller-supplied hotwords file, over
//! the whole nightly corpus. The only additions over
//! `biasfix_harness` are the `decode_s` (sum of the recognizer's own
//! decode times across the take's chunks, rescue included) and
//! `overhead_s` (wall time for the take minus `decode_s`) fields —
//! the same delta Job 3's gateprobe carried.
//!
//! Usage: p2gate <models_dir> <corpus_dir> <hotwords_file> <out.jsonl>

use pellin_core::chunk;
use pellin_core::decode::{read_wav_i16, Engine, Recognizer};
use pellin_core::guard::{guard_rescue_scored, is_plausible_scored, speech_features, word_density};
use pellin_core::prep::{with_decode_padding, with_decode_padding_no_head};
use std::path::Path;
use std::process::ExitCode;
use std::time::{Duration, Instant};

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', " ")
}

fn sidecar_preroll(sidecar: &Path) -> usize {
    let Ok(text) = std::fs::read_to_string(sidecar) else {
        return 0;
    };
    let Some(at) = text.find("\"preroll_samples\"") else {
        return 0;
    };
    let rest = text[at + "\"preroll_samples\"".len()..]
        .trim_start_matches(|c: char| c == ':' || c.is_whitespace());
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().unwrap_or(0)
}

fn decode_prepared(rec: &Recognizer, prepped: &[i16]) -> (String, Duration) {
    let spans = chunk::spans(prepped);
    let mut texts: Vec<String> = Vec::new();
    let mut total = Duration::ZERO;
    for &(a, b) in spans.iter() {
        let out = rec.decode_i16(&prepped[a..b]);
        total += out.elapsed;
        let t = out.text.trim().to_string();
        if !t.is_empty() {
            texts.push(t);
        }
    }
    (texts.join(" "), total)
}

fn pad_only(samples: &[i16]) -> Vec<i16> {
    let mut out = Vec::with_capacity(samples.len() + 3200 + 4800);
    out.extend(std::iter::repeat_n(0i16, 3200));
    out.extend_from_slice(samples);
    out.extend(std::iter::repeat_n(0i16, 4800));
    out
}

fn pad_only_no_head(samples: &[i16]) -> Vec<i16> {
    let mut out = Vec::with_capacity(samples.len() + 4800);
    out.extend_from_slice(samples);
    out.extend(std::iter::repeat_n(0i16, 4800));
    out
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let models = Path::new(&args[1]);
    let corpus = Path::new(&args[2]);
    let hotwords = Path::new(&args[3]);
    let out_path = Path::new(&args[4]);
    let rec = Recognizer::load_with_bias(models, Engine::ParakeetV2, 8, hotwords)?;
    assert!(rec.is_biased());
    let mut files: Vec<_> = std::fs::read_dir(corpus)?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.to_string_lossy().ends_with("-raw.wav"))
        .collect();
    files.sort();
    let mut lines: Vec<String> = Vec::new();
    for path in &files {
        let name = path.file_name().unwrap().to_string_lossy().into_owned();
        let take = name.strip_suffix("-raw.wav").unwrap().to_string();
        let wall = Instant::now();
        let raw = read_wav_i16(path)?;
        let feats = speech_features(&raw);
        let preroll = sidecar_preroll(&path.with_file_name(format!("{take}.json")));
        let stripped: &[i16] = if preroll > 0 && preroll < raw.len() {
            &raw[preroll..]
        } else {
            &raw
        };
        // The fixed pipeline, exactly as the engine now runs it.
        let prepped = if rec.is_biased() {
            with_decode_padding_no_head(stripped, 16_000)
        } else {
            with_decode_padding(stripped, 16_000)
        };
        let (primary, d1) = decode_prepared(&rec, &prepped);
        let words = primary.split_whitespace().count();
        let (text, plausible, rescued, decode_s) =
            if is_plausible_scored(words, feats.speech_s, feats.peak_rms) {
                (primary, true, false, d1)
            } else {
                let alt_buf = if rec.is_biased() {
                    pad_only_no_head(stripped)
                } else {
                    pad_only(stripped)
                };
                let (alt_text, d2) = decode_prepared(&rec, &alt_buf);
                let outcome =
                    guard_rescue_scored(&primary, &[&alt_text], feats.speech_s, feats.peak_rms);
                (
                    outcome.text.to_string(),
                    outcome.plausible,
                    outcome.rescued,
                    d1 + d2,
                )
            };
        let overhead_s = (wall.elapsed().as_secs_f64() - decode_s.as_secs_f64()).max(0.0);
        let words = text.split_whitespace().count();
        eprintln!("{take} words={words} plausible={plausible} rescued={rescued}");
        lines.push(format!(
            "{{\"take\":\"{}\",\"words\":{},\"density\":{:.3},\"plausible\":{},\"rescued\":{},\"decode_s\":{:.3},\"overhead_s\":{:.3},\"text\":\"{}\"}}",
            esc(&take),
            words,
            word_density(words, feats.speech_s),
            plausible,
            rescued,
            decode_s.as_secs_f64(),
            overhead_s,
            esc(&text)
        ));
    }
    std::fs::write(out_path, lines.join("\n") + "\n")?;
    eprintln!("wrote {} takes", lines.len());
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("p2gate: {e}");
            ExitCode::FAILURE
        }
    }
}
