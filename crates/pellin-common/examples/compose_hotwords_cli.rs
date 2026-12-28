//! compose_hotwords_cli — produce the composed hotwords file
//! exactly as the engine's load_recognizer does, from the three
//! inputs on disk. Used by the Job 2 phase 2 gate runs (and by
//! any later fleet refresh of the measured scores) so the gated
//! file can never drift from the shipped composition code.
//!
//! Usage: compose_hotwords_cli <corrections.txt|-> <pack.txt|->
//!        <scores.tsv|-> <out.txt>
//! "-" means the input is absent/empty.

use std::process::ExitCode;

fn read_or_empty(path: &str) -> String {
    if path == "-" {
        String::new()
    } else {
        std::fs::read_to_string(path).unwrap_or_default()
    }
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 5 {
        eprintln!(
            "usage: {} <corrections|-> <pack|-> <scores|-> <out>",
            args[0]
        );
        return ExitCode::from(2);
    }
    let corrections = pellin_common::parse_corrections(&read_or_empty(&args[1]));
    let pack_text = read_or_empty(&args[2]);
    let pack: Vec<String> = pack_text.lines().map(str::to_string).collect();
    let scores = pellin_common::parse_hotword_scores(&read_or_empty(&args[3]));
    let content = pellin_common::compose_hotwords(&corrections, &pack, &scores);
    if std::fs::write(&args[4], &content).is_err() {
        eprintln!("could not write {}", args[4]);
        return ExitCode::from(1);
    }
    println!(
        "composed {} lines ({} personal, {} pack, {} scored)",
        content.lines().count(),
        corrections.len(),
        pack.len(),
        scores.len()
    );
    ExitCode::SUCCESS
}
