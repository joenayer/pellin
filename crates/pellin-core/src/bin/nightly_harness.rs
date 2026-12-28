//! Nightly-replay corpus runner on the core decode module.
//!
//! Two modes, selected by an optional fourth argument:
//!
//! * default (no fourth argument): decode every `*-raw.wav` in a
//!   corpus directory with the v2 recognizer, whole buffer, no
//!   prep. This is the `twin_v2_raw` shadow cell — the twin does
//!   not pretend it is the production configuration.
//! * `control`: reproduce the nightly replay's `control_v2` cell
//!   exactly — the field configuration as shipped in 2.3.28:
//!   pre-roll stripped from the sidecar (`preroll_samples`), then
//!   production decode prep (`prep::with_decode_padding`, applied
//!   inside every engine's `transcribe()`), then the engine's own
//!   `.strip()` on the returned text. Each line additionally
//!   carries the guard measure for the take: speech-active
//!   seconds of the RAW take (`guard::speech_active_seconds`, as
//!   the replay measures it), the decode's word density, and
//!   whether it clears the 0.8 w/s floor.
//!
//! Output: one JSON object per take:
//! `{"take": ..., "words": ..., "decode_s": ..., "text": ...}`
//! (plus `speech_s` / `density` / `plausible` in control mode).
//! Compare against the scoreboard's Python cells with
//! `scripts/compare_nightly.py`.

use pellin_core::decode::{i16_to_f32, read_wav_i16, Engine, Recognizer};
use pellin_core::guard::{is_plausible, speech_active_seconds, word_density};
use pellin_core::prep::with_decode_padding;
use std::path::Path;
use std::process::ExitCode;

const SAMPLE_RATE: usize = 16000;

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', " ")
}

/// `preroll_samples` from a take's sidecar JSON: an integer, or
/// null/absent (the replay's `int(meta.get("preroll_samples") or
/// 0)`). Hand-parsed — one integer field does not earn a JSON
/// dependency in the runner.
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
    let control = args.get(4).is_some_and(|a| a == "control");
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
        if control {
            let speech_s = speech_active_seconds(&raw);
            let preroll = sidecar_preroll(&path.with_file_name(format!("{take}.json")));
            let stripped: &[i16] = if preroll > 0 && preroll < raw.len() {
                &raw[preroll..]
            } else {
                &raw
            };
            let prepared = with_decode_padding(stripped, SAMPLE_RATE);
            let out = rec.decode(&i16_to_f32(&prepared));
            // Production transcribe() strips the recognizer text.
            let text = out.text.trim();
            let words = text.split_whitespace().count();
            eprintln!(
                "{take} words={words} {:.3}s density={:.3}",
                out.elapsed.as_secs_f64(),
                word_density(words, speech_s)
            );
            lines.push(format!(
                "{{\"take\":\"{}\",\"words\":{},\"decode_s\":{:.3},\"speech_s\":{:.4},\"density\":{:.3},\"plausible\":{},\"text\":\"{}\"}}",
                esc(&take),
                words,
                out.elapsed.as_secs_f64(),
                speech_s,
                word_density(words, speech_s),
                is_plausible(words, speech_s),
                esc(text)
            ));
        } else {
            let samples = i16_to_f32(&raw);
            let out = rec.decode(&samples);
            eprintln!(
                "{take} words={} {:.3}s",
                out.words(),
                out.elapsed.as_secs_f64()
            );
            lines.push(format!(
                "{{\"take\":\"{}\",\"words\":{},\"decode_s\":{:.3},\"text\":\"{}\"}}",
                esc(&take),
                out.words(),
                out.elapsed.as_secs_f64(),
                esc(&out.text)
            ));
        }
    }
    std::fs::write(out_path, lines.join("\n") + "\n")?;
    eprintln!("wrote {} takes to {}", lines.len(), out_path.display());
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("nightly-harness: {e}");
            ExitCode::FAILURE
        }
    }
}
