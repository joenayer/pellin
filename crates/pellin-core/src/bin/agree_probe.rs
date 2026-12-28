//! Guard recalibration study instrument (Nov 8, 2026).
//!
//! Decodes every corpus take with BOTH Parakeet v2 and Parakeet v3
//! (greedy, production prep, pre-roll stripped from the sidecar —
//! the same discipline as `guard_harness`) and reports the two
//! texts plus a word-agreement score. Question it answers: for
//! takes the scored guard refuses, does an independent decoder
//! produce the SAME words (genuine quiet speech) or different /
//! no words (noise hallucination)?
//!
//! Usage: agree_probe <models_dir> <corpus_dir> <out.jsonl>

use pellin_core::decode::{i16_to_f32, read_wav_i16, Engine, Recognizer};
use pellin_core::guard::{is_plausible_scored, speech_features};
use pellin_core::prep::with_decode_padding;
use std::path::Path;
use std::process::ExitCode;

const SAMPLE_RATE: usize = 16000;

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

fn tokens(s: &str) -> Vec<String> {
    s.to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .filter(|t| !t.is_empty())
        .map(|t| t.to_string())
        .collect()
}

/// Multiset-overlap agreement: 2*|intersection| / (|a| + |b|).
/// Both empty counts as full agreement (both heard nothing).
fn agreement(a: &str, b: &str) -> f64 {
    let ta = tokens(a);
    let tb = tokens(b);
    if ta.is_empty() && tb.is_empty() {
        return 1.0;
    }
    if ta.is_empty() || tb.is_empty() {
        return 0.0;
    }
    let mut rest = tb.clone();
    let mut hits = 0usize;
    for t in &ta {
        if let Some(pos) = rest.iter().position(|x| x == t) {
            rest.remove(pos);
            hits += 1;
        }
    }
    2.0 * hits as f64 / (ta.len() + tb.len()) as f64
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let models = Path::new(&args[1]);
    let corpus = Path::new(&args[2]);
    let out_path = Path::new(&args[3]);
    let rec2 = Recognizer::load(models, Engine::ParakeetV2, 8)?;
    let rec3 = Recognizer::load(models, Engine::ParakeetV3, 8)?;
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
        let samples = i16_to_f32(&prepared);
        let t2 = rec2.decode(&samples).text.trim().to_string();
        let t3 = rec3.decode(&samples).text.trim().to_string();
        let w2 = t2.split_whitespace().count();
        let agree = agreement(&t2, &t3);
        let scored = is_plausible_scored(w2, feats.speech_s, feats.peak_rms);
        eprintln!(
            "{take} peak={:.4} scored={scored} agree={agree:.2} v2={t2:?} v3={t3:?}",
            feats.peak_rms
        );
        lines.push(format!(
            "{{\"take\":\"{}\",\"peak_rms\":{:.4},\"speech_s\":{:.4},\"scored\":{},\"agree\":{:.3},\"v2\":\"{}\",\"v3\":\"{}\"}}",
            esc(&take), feats.peak_rms, feats.speech_s, scored, agree, esc(&t2), esc(&t3)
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
            eprintln!("agree-probe: {e}");
            ExitCode::FAILURE
        }
    }
}
