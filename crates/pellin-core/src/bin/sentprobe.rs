//! Phase-2 sentence instrument for the dictionary efficacy pass.
//!
//! Decodes a list of WAV files with one recognizer configuration and
//! writes one JSON line per WAV: file name, decode seconds, text.
//! Preparation mirrors the engine pipeline exactly as
//! `biasfix_harness` does it (biased recognizer -> no-head-pad prep,
//! greedy -> standard prep), chunked via `chunk::spans`.
//!
//! Usage: sentprobe <models_dir> <greedy|bias> <hotwords_file|-> <list.txt> <out.jsonl>
//! In `bias` mode an existing-but-empty hotwords file gives beam
//! search with no bias (the beam0 counterfactual arm).

use pellin_core::chunk;
use pellin_core::decode::{read_wav_i16, Engine, Recognizer};
use pellin_core::prep::{with_decode_padding, with_decode_padding_no_head};
use std::path::Path;
use std::process::ExitCode;
use std::time::Duration;

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', " ")
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let models = Path::new(&args[1]);
    let mode = args[2].as_str();
    let hotwords = Path::new(&args[3]);
    let list = std::fs::read_to_string(&args[4])?;
    let out_path = Path::new(&args[5]);
    let rec = match mode {
        "greedy" => Recognizer::load(models, Engine::ParakeetV2, 8)?,
        "bias" => Recognizer::load_with_bias(models, Engine::ParakeetV2, 8, hotwords)?,
        _ => return Err(format!("unknown mode {mode}").into()),
    };
    let biased = rec.is_biased();
    let mut lines: Vec<String> = Vec::new();
    for wav in list.lines().map(str::trim).filter(|l| !l.is_empty()) {
        let path = Path::new(wav);
        let raw = read_wav_i16(path)?;
        let prepped = if biased {
            with_decode_padding_no_head(&raw, 16_000)
        } else {
            with_decode_padding(&raw, 16_000)
        };
        let spans = chunk::spans(&prepped);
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
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        lines.push(format!(
            "{{\"wav\":\"{}\",\"decode_s\":{:.3},\"text\":\"{}\"}}",
            esc(&name),
            total.as_secs_f64(),
            esc(&texts.join(" "))
        ));
    }
    std::fs::write(out_path, lines.join("\n") + "\n")?;
    eprintln!("wrote {} rows", lines.len());
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("sentprobe: {e}");
            ExitCode::FAILURE
        }
    }
}
