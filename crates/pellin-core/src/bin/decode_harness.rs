//! Lane 8 harness, re-implemented on the core decode module.
//!
//! Same interface and output shape as the spike harness
//! (`crates/decode-spike`): arguments are the models root and the
//! clips directory; stdout is one JSON array of rows covering, per
//! engine, a `__load__` row, the 8 whole-take cells and the
//! `chunked30` cell. Lane 8's comparison tooling reads it unchanged.

use pellin_core::decode::{i16_to_f32, read_wav_i16, Engine, Recognizer};
use std::path::Path;
use std::process::ExitCode;

fn esc(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', " ")
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let models = Path::new(&args[1]);
    let clips = Path::new(&args[2]);
    let mut rows: Vec<String> = Vec::new();
    for engine in [Engine::ParakeetV2, Engine::ParakeetV3] {
        let rec = Recognizer::load(models, engine, 8)?;
        eprintln!(
            "{} load {:.3}s warmup {:.3}s",
            engine.label(),
            rec.load_elapsed().as_secs_f64(),
            rec.warmup_elapsed().as_secs_f64()
        );
        rows.push(format!(
            "{{\"runtime\":\"rust-core\",\"engine\":\"{}\",\"clip\":\"__load__\",\"input\":\"-\",\"words\":0,\"decode_s\":{:.3},\"decode_s_repeat\":{:.3},\"text\":\"\"}}",
            engine.label(),
            rec.load_elapsed().as_secs_f64(),
            rec.warmup_elapsed().as_secs_f64()
        ));
        for clip in ["s5-pausal", "s5-cont", "m30", "l92-quiet"] {
            for kind in ["raw", "prepared"] {
                let path = clips.join(format!("{clip}-{kind}.wav"));
                let samples = i16_to_f32(&read_wav_i16(&path)?);
                let out = rec.decode(&samples);
                let again = rec.decode(&samples);
                assert_eq!(out.text, again.text, "nondeterministic decode");
                eprintln!(
                    "{} {} {} words={} {:.3}s",
                    engine.label(),
                    clip,
                    kind,
                    out.words(),
                    out.elapsed.as_secs_f64()
                );
                rows.push(format!(
                    "{{\"runtime\":\"rust-core\",\"engine\":\"{}\",\"clip\":\"{}\",\"input\":\"{}\",\"words\":{},\"decode_s\":{:.3},\"decode_s_repeat\":{:.3},\"text\":\"{}\"}}",
                    engine.label(),
                    clip,
                    kind,
                    out.words(),
                    out.elapsed.as_secs_f64(),
                    again.elapsed.as_secs_f64(),
                    esc(&out.text)
                ));
            }
        }
        let path = clips.join("l92-quiet-prepared.wav");
        let samples = i16_to_f32(&read_wav_i16(&path)?);
        let out = rec.decode_chunked(&samples, 30 * 16_000);
        eprintln!(
            "{} l92-quiet chunked30 words={} {:.3}s",
            engine.label(),
            out.words(),
            out.elapsed.as_secs_f64()
        );
        rows.push(format!(
            "{{\"runtime\":\"rust-core\",\"engine\":\"{}\",\"clip\":\"l92-quiet\",\"input\":\"chunked30\",\"words\":{},\"decode_s\":{:.3},\"decode_s_repeat\":{:.3},\"text\":\"{}\"}}",
            engine.label(),
            out.words(),
            out.elapsed.as_secs_f64(),
            out.elapsed.as_secs_f64(),
            esc(&out.text)
        ));
    }
    println!("[{}]", rows.join(","));
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("decode-harness: {e}");
            ExitCode::FAILURE
        }
    }
}
