//! Deterministic verifier for `pellin_core::dictionary` across real dictation takes.
//!
//! Usage:
//!   cargo run --release -p pellin-core --bin dict_corpus_check -- <corpus_dir> <corrections_txt>

use std::env;
use std::fs;
use std::path::PathBuf;
use std::time::Instant;

use pellin_core::dictionary::{DictionaryStore, EntryStatus, LiveDictionary};
use serde::Deserialize;

#[derive(Deserialize)]
struct TakeRecord {
    #[serde(default)]
    delivered_text: String,
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() != 3 {
        eprintln!("usage: dict_corpus_check <corpus_dir> <corrections_txt>");
        std::process::exit(2);
    }
    let corpus_dir = PathBuf::from(&args[1]);
    let corrections_path = PathBuf::from(&args[2]);

    let txt = fs::read_to_string(&corrections_path).expect("read corrections_txt");
    let mut store = DictionaryStore::new();
    let imported = store.import_corrections_txt(&txt, EntryStatus::Active);
    let live = LiveDictionary::try_new(&store).expect("compile dictionary");

    let mut json_files: Vec<PathBuf> = Vec::new();
    let mut skipped = 0usize;
    for entry_res in fs::read_dir(&corpus_dir).expect("read corpus_dir") {
        match entry_res {
            Ok(entry) => {
                let path = entry.path();
                if path.extension().and_then(|s| s.to_str()) == Some("json") {
                    json_files.push(path);
                }
            }
            Err(err) => {
                eprintln!("ERROR reading corpus_dir entry: {err}");
                skipped += 1;
            }
        }
    }
    json_files.sort();

    let mut texts = Vec::with_capacity(json_files.len());
    for path in &json_files {
        match fs::read(path) {
            Ok(bytes) => match serde_json::from_slice::<TakeRecord>(&bytes) {
                Ok(rec) => {
                    texts.push((
                        path.file_name()
                            .and_then(|s| s.to_str())
                            .unwrap_or("")
                            .to_string(),
                        rec.delivered_text,
                    ));
                }
                Err(err) => {
                    eprintln!("ERROR parsing {}: {err}", path.display());
                    skipped += 1;
                }
            },
            Err(err) => {
                eprintln!("ERROR reading {}: {err}", path.display());
                skipped += 1;
            }
        }
    }

    if texts.is_empty() || skipped > 0 {
        eprintln!(
            "FATAL: corpus check aborted (loaded={}, skipped={})",
            texts.len(),
            skipped
        );
        std::process::exit(1);
    }

    let start = Instant::now();
    let mut changed_takes = 0usize;
    let mut total_replacements = 0usize;
    let mut samples: Vec<(String, String, String)> = Vec::new();

    for (name, text) in &texts {
        let (out, count) = live.apply_with_stats(text);
        if count > 0 {
            changed_takes += 1;
            total_replacements += count;
            if samples.len() < 15 {
                samples.push((name.clone(), text.clone(), out));
            }
        }
    }
    let elapsed = start.elapsed();

    println!(
        "imported_rules={} compiled_rules={} takes={} skipped={} changed_takes={} total_replacements={} total_ms={:.3} us_per_take={:.2}",
        imported,
        live.rule_count(),
        texts.len(),
        skipped,
        changed_takes,
        total_replacements,
        elapsed.as_secs_f64() * 1000.0,
        (elapsed.as_secs_f64() * 1_000_000.0) / (texts.len() as f64),
    );
    for (name, before, after) in samples {
        println!("  DIFF {name}:\n    BEFORE: {before}\n    AFTER : {after}");
    }
}
