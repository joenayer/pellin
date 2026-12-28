//! C1 instrument for the defect-pass F3 guard change.
//!
//! Mirrors `nightly_harness` control mode exactly (pre-roll
//! stripped from the sidecar, production decode prep inside the
//! decode, the engine's `.strip()` on the text, speech measured
//! on the RAW take) and adds, per take: the acoustic features
//! (`guard::speech_features`) and both plausibility verdicts —
//! the shipped density rule and the scored rule (density plus
//! the short-take peak condition). The verdict comparison lives
//! in analysis, not here; this runner only measures.
//!
//! Usage: guard_harness <models_dir> <corpus_dir> <out.jsonl>

use pellin_core::decode::{i16_to_f32, read_wav_i16, Engine, Recognizer};
use pellin_core::guard::{is_plausible, is_plausible_scored, speech_features, word_density};
use pellin_core::prep::with_decode_padding;
use std::path::Path;
use std::process::ExitCode;

const SAMPLE_RATE: usize = 16000;

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', " ")
}

/// `preroll_samples` from a take's sidecar JSON (same hand-parse
/// as nightly_harness: one integer field earns no dependency).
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

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let models = Path::new(&args[1]);
    let corpus = Path::new(&args[2]);
    let out_path = Path::new(&args[3]);
    let rec = Recognizer::load(models, Engine::ParakeetV2, 8)?;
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
        let raw = read_wav_i16(path)?;
        let feats = speech_features(&raw);
        let preroll = sidecar_preroll(&path.with_file_name(format!("{take}.json")));
        let stripped: &[i16] = if preroll > 0 && preroll < raw.len() {
            &raw[preroll..]
        } else {
            &raw
        };
        let prepared = with_decode_padding(stripped, SAMPLE_RATE);
        let out = rec.decode(&i16_to_f32(&prepared));
        let text = out.text.trim();
        let words = text.split_whitespace().count();
        eprintln!(
            "{take} words={words} peak={:.4} shipped={} scored={}",
            feats.peak_rms,
            is_plausible(words, feats.speech_s),
            is_plausible_scored(words, feats.speech_s, feats.peak_rms)
        );
        lines.push(format!(
            "{{\"take\":\"{}\",\"words\":{},\"decode_s\":{:.3},\"speech_s\":{:.4},\"density\":{:.3},\"peak_rms\":{:.4},\"active_frames\":{},\"longest_run\":{},\"plausible_shipped\":{},\"plausible_scored\":{},\"text\":\"{}\"}}",
            esc(&take),
            words,
            out.elapsed.as_secs_f64(),
            feats.speech_s,
            word_density(words, feats.speech_s),
            feats.peak_rms,
            feats.active_frames,
            feats.longest_run_frames,
            is_plausible(words, feats.speech_s),
            is_plausible_scored(words, feats.speech_s, feats.peak_rms),
            esc(text)
        ));
    }
    std::fs::write(out_path, lines.join("\n") + "\n")?;
    eprintln!("wrote {} takes to {}", lines.len(), out_path.display());
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("guard-harness: {e}");
            ExitCode::FAILURE
        }
    }
}
