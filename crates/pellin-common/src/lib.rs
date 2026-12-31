//! Shared file formats between the Pellin engine and companion.
//!
//! The two processes never call each other (companion doctrine,
//! design study §4A). They meet only in files inside the app folder:
//!
//! - `pellin-app.json` — the config (companion edits, engine reads).
//! - `state.json` — engine state, published fire-and-forget by the
//!   engine, read by the companion whenever it renders.
//! - `takes/` — the take store: `takes.jsonl` index + one WAV per
//!   take. The engine writes; the companion reads.
//! - `commands/` — one small JSON file per companion→engine command.
//! - `commands-ui/` — one small JSON file per test/script→companion
//!   command (the companion's own surface, scriptable for tests).
//! - `corrections.txt` — the dictionary (companion edits, engine
//!   compiles into recognizer biasing between takes).

pub mod capturewatch;
pub mod failkeys;
pub mod framegate;
pub mod handsfree;
pub mod initqueue;
pub mod instanceguard;
pub mod job_object;
pub mod priority;
pub mod silence;
pub mod supervisor;
pub mod surfacewait;
pub mod take_lifecycle;
pub mod tones;
pub mod watchdog;
pub mod worker_ipc;

use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

pub fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Write `contents` to `path` atomically (temp file + rename), so a
/// reader never sees a half-written file.
pub fn write_atomic(path: &Path, contents: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_extension("tmp");
    std::fs::write(&tmp, contents)?;
    match std::fs::rename(&tmp, path) {
        Ok(()) => Ok(()),
        Err(e) => {
            // Windows rename does not replace an existing file via
            // std::fs::rename on all targets; fall back to remove+rename.
            let _ = std::fs::remove_file(path);
            std::fs::rename(&tmp, path).map_err(|_| e)
        }
    }
}

// ---------------------------------------------------------------- config

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    /// Model pack root, relative to the app folder or absolute.
    pub models_dir: String,
    /// Offline ASR engine: `"parakeet-v2"` (default), `"parakeet-v3"`, or `"cohere-2-nano"`.
    pub engine: String,
    /// Transcript mode for engines that support verbatim vs clean output (ADR-004 default: `"verbatim"`).
    pub cohere_transcript_mode: String,
    /// Decoder threads; `None` until measured on-device at first run.
    pub threads: Option<u32>,
    /// "paste" | "type" | "clipboard".
    pub delivery: String,
    /// Push-to-talk chord, e.g. "Alt+S".
    pub hotkey: String,
    /// Hands-free (toggle) chord, e.g. "Alt+D" (Job 2's altd
    /// design). Written by the Settings sheet's second letter
    /// picker; the engine half (a second chord in the hook) is
    /// Job 2 phase 2's engine batch — until that lands the
    /// engine does not consume this field. Defaulted (struct
    /// `#[serde(default)]` + `Default` below), so every existing
    /// pellin-app.json stays valid and gains the field on its
    /// next save.
    pub handsfree_hotkey: String,
    /// Hands-free silence auto-stop (Job 2 phase 2, F3; the old
    /// app's setting was on at 15 s): a hands-free take ends
    /// itself after this many seconds of continuous silence.
    /// Zero or negative disables it. Hold takes never auto-stop.
    pub handsfree_silence_stop_s: f64,
    /// AI/tech vocabulary pack (Job 3): when true and
    /// `pack-ai-tech-2026.txt` sits beside the engine, its lines
    /// join the dictionary biasing at recognizer load (Job 2
    /// phase 2, F1). Default ON — the pack is an add-on Joel can
    /// switch off; with it off, the generated hotwords are
    /// byte-identical to the personal list alone.
    pub ai_pack_enabled: bool,
    /// Sound feedback (earcons) on take start / stop / delivered
    /// / failed (Job 2 phase 2, F5). The old app had them on.
    pub earcons: bool,
    /// Earcon volume on the old app's 0..=100 scale. Joel raised
    /// his from 50 to 100; 100 is the default here too.
    pub earcon_volume: u32,
    /// Entry A legibility font (Atkinson Hyperlegible) on the
    /// sheet surfaces. Default OFF: Segoe UI stands until the
    /// font question is ruled. Companion-only presentation;
    /// the engine ignores it.
    pub legibility_font: bool,
    /// Capture device name; `None` = system default.
    pub mic_name: Option<String>,
    /// D8: default on.
    pub start_at_login: bool,
    /// D5: audio retention in days; negative = keep forever.
    /// Transcripts outlive the audio. Default 3.
    pub retention_days: f64,
    /// D7: "light" | "follow" | "dark".
    pub theme: String,
    /// D6: capsule position (top-left), remembered across restarts.
    pub capsule_x: Option<i32>,
    pub capsule_y: Option<i32>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            models_dir: "models".to_string(),
            engine: "parakeet-v2".to_string(),
            cohere_transcript_mode: "verbatim".to_string(),
            threads: None,
            delivery: "paste".to_string(),
            hotkey: "Alt+S".to_string(),
            handsfree_hotkey: "Alt+D".to_string(),
            handsfree_silence_stop_s: 15.0,
            ai_pack_enabled: true,
            earcons: true,
            earcon_volume: 100,
            legibility_font: false,
            mic_name: None,
            start_at_login: true,
            retention_days: 30.0,
            theme: "light".to_string(),
            capsule_x: None,
            capsule_y: None,
        }
    }
}

/// The letter/digit key of an "Alt+X" chord string as a
/// virtual-key code; `fallback` when the chord carries no
/// single-character key.
fn chord_vk(chord: &str, fallback: u32) -> u32 {
    chord
        .rsplit('+')
        .next()
        .map(str::trim)
        .filter(|k| k.len() == 1)
        .map(|k| k.chars().next().unwrap().to_ascii_uppercase() as u32)
        .unwrap_or(fallback)
}

impl Config {
    pub fn load(dir: &Path) -> Config {
        let path = dir.join("pellin-app.json");
        std::fs::read_to_string(&path)
            .ok()
            .and_then(|text| serde_json::from_str(&text).ok())
            .unwrap_or_default()
    }

    pub fn save(&self, dir: &Path) -> std::io::Result<()> {
        let text = serde_json::to_string_pretty(self).unwrap_or_default();
        write_atomic(&dir.join("pellin-app.json"), text.as_bytes())
    }

    /// The letter/digit key of the hotkey chord as a virtual-key code
    /// (the modifier is read from the chord name; only Alt is used).
    #[must_use]
    pub fn hotkey_vk(&self) -> u32 {
        chord_vk(&self.hotkey, 0x53) // 'S'
    }

    /// The hands-free chord's key, parsed exactly like
    /// `hotkey_vk` (altd: the parser mirrors, so the two chords
    /// can never drift apart in what they accept).
    #[must_use]
    pub fn handsfree_vk(&self) -> u32 {
        chord_vk(&self.handsfree_hotkey, 0x44) // 'D'
    }

    pub fn models_root(&self, dir: &Path) -> PathBuf {
        let p = PathBuf::from(&self.models_dir);
        if p.is_absolute() {
            p
        } else {
            dir.join(p)
        }
    }
}

// ---------------------------------------------------------------- state

/// What the engine publishes for the companion to reflect.
/// Written on every change plus a heartbeat at least once a second.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct EngineState {
    /// loading | ready | listening | working | delivered | failed
    pub phase: String,
    /// Live mic level 0..1 while listening.
    pub level: f32,
    /// Decode progress 0..1 while working (chunks completed).
    pub progress: f32,
    /// True while a hands-free take is open.
    pub handsfree: bool,
    /// empty | guard | paste | mic | model — set when phase = failed.
    pub failure_kind: Option<String>,
    /// The one short line of words a failure is allowed (study §4).
    pub failure_line: Option<String>,
    /// The take this state belongs to, when one exists.
    pub take_id: Option<String>,
    /// Engine process id (the companion's liveness check).
    pub pid: u32,
    /// Heartbeat (unix seconds) — refreshed at least once a second.
    pub ts: i64,
}

impl Default for EngineState {
    fn default() -> Self {
        EngineState {
            phase: "loading".to_string(),
            level: 0.0,
            progress: 0.0,
            handsfree: false,
            failure_kind: None,
            failure_line: None,
            take_id: None,
            pid: 0,
            ts: 0,
        }
    }
}

pub fn write_state(dir: &Path, state: &EngineState) -> std::io::Result<()> {
    let text = serde_json::to_string(state).unwrap_or_default();
    write_atomic(&dir.join("state.json"), text.as_bytes())
}

pub fn read_state(dir: &Path) -> Option<EngineState> {
    let text = std::fs::read_to_string(dir.join("state.json")).ok()?;
    serde_json::from_str(&text).ok()
}

// ---------------------------------------------------------------- takes

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct TakeRecord {
    /// Timestamp-based id, also the audio file stem.
    pub id: String,
    pub ts: i64,
    /// Audio file name inside `takes/`; empty when none was kept.
    pub audio_file: String,
    /// True once the retention sweep has deleted the audio.
    pub audio_deleted: bool,
    pub transcript: String,
    pub words: usize,
    pub speech_s: f64,
    pub density: f64,
    pub plausible: bool,
    pub rescued: bool,
    /// delivered | failed_guard | failed_empty | failed_paste | failed_mic | interrupted
    pub outcome: String,
    pub duration_s: f64,
    /// The capture device this take was recorded on: its name,
    /// and its endpoint id when it could be resolved (empty when
    /// not). A take always names its microphone.
    pub device: String,
    pub endpoint: String,
}

impl Default for TakeRecord {
    fn default() -> Self {
        TakeRecord {
            id: String::new(),
            ts: 0,
            audio_file: String::new(),
            audio_deleted: false,
            transcript: String::new(),
            words: 0,
            speech_s: 0.0,
            density: 0.0,
            plausible: false,
            rescued: false,
            outcome: String::new(),
            duration_s: 0.0,
            device: String::new(),
            endpoint: String::new(),
        }
    }
}

pub fn takes_dir(dir: &Path) -> PathBuf {
    dir.join("takes")
}

pub fn takes_index(dir: &Path) -> PathBuf {
    takes_dir(dir).join("takes.jsonl")
}

/// Append one record to the store index.
pub fn append_take(dir: &Path, rec: &TakeRecord) -> std::io::Result<()> {
    let td = takes_dir(dir);
    std::fs::create_dir_all(&td)?;
    let line = serde_json::to_string(rec).unwrap_or_default();
    use std::io::Write;
    let mut f = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(takes_index(dir))?;
    writeln!(f, "{line}")
}

/// Replace the record with the same id (retry decode updates it).
pub fn update_take(dir: &Path, rec: &TakeRecord) -> std::io::Result<()> {
    let mut all = read_takes(dir);
    if let Some(slot) = all.iter_mut().find(|r| r.id == rec.id) {
        *slot = rec.clone();
    } else {
        all.push(rec.clone());
    }
    rewrite_takes(dir, &all)
}

pub fn rewrite_takes(dir: &Path, all: &[TakeRecord]) -> std::io::Result<()> {
    std::fs::create_dir_all(takes_dir(dir))?;
    let mut text = String::new();
    for r in all {
        text.push_str(&serde_json::to_string(r).unwrap_or_default());
        text.push('\n');
    }
    write_atomic(&takes_index(dir), text.as_bytes())
}

/// All take records, oldest first. Missing store = empty.
#[must_use]
pub fn read_takes(dir: &Path) -> Vec<TakeRecord> {
    let Ok(text) = std::fs::read_to_string(takes_index(dir)) else {
        return Vec::new();
    };
    text.lines()
        .filter(|l| !l.trim().is_empty())
        .filter_map(|l| serde_json::from_str(l).ok())
        .collect()
}

/// Retention sweep (D5): delete audio older than the setting.
/// Transcripts always stay. Returns how many audio files went.
pub fn sweep_retention(dir: &Path, retention_days: f64, now: i64) -> usize {
    if retention_days < 0.0 {
        return 0; // keep forever
    }
    let cutoff = now - (retention_days * 86_400.0) as i64;
    let mut all = read_takes(dir);
    let mut deleted = 0;
    let mut changed = false;
    for rec in &mut all {
        if rec.audio_deleted || rec.audio_file.is_empty() || rec.ts >= cutoff {
            continue;
        }
        let path = takes_dir(dir).join(&rec.audio_file);
        if std::fs::remove_file(&path).is_ok() || !path.exists() {
            rec.audio_deleted = true;
            deleted += 1;
            changed = true;
        }
    }
    if changed {
        let _ = rewrite_takes(dir, &all);
    }
    deleted
}

// ------------------------------------------------------- audio handoff
//
// Joel's ruling (Nov 6, 2026, 05:16 EST; study SS4A/SS11): recordings are
// the companion's work. The engine leaves raw take audio in the inbox,
// fire-and-forget, and never thinks about it again; the companion
// compresses (Opus 16 kbps), stores, and ages it off the take path.

/// Where the engine drops raw take audio for the companion.
pub fn audio_inbox_dir(dir: &Path) -> PathBuf {
    let p = dir.join("audio-inbox");
    let _ = std::fs::create_dir_all(&p);
    p
}

/// The companion's ledger of stored recordings: take id -> stored file
/// name (in the takes dir), plus the ids whose audio has aged out.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AudioMap {
    #[serde(default)]
    pub stored: std::collections::HashMap<String, String>,
    #[serde(default)]
    pub deleted: Vec<String>,
}

pub fn load_audio_map(dir: &Path) -> AudioMap {
    std::fs::read_to_string(dir.join("takes").join("audio-map.json"))
        .ok()
        .and_then(|t| serde_json::from_str(&t).ok())
        .unwrap_or_default()
}

pub fn save_audio_map(dir: &Path, map: &AudioMap) {
    let _ = std::fs::create_dir_all(dir.join("takes"));
    if let Ok(t) = serde_json::to_string_pretty(map) {
        let _ = write_atomic(&dir.join("takes").join("audio-map.json"), t.as_bytes());
    }
}

/// Companion-side retention over the COMPRESSED store (D5 revised):
/// delete stored audio older than the setting. Transcripts stay.
pub fn sweep_store(dir: &Path, retention_days: f64, now: i64) -> usize {
    if retention_days < 0.0 {
        return 0; // keep forever
    }
    let cutoff = now - (retention_days * 86_400.0) as i64;
    let mut map = load_audio_map(dir);
    let mut deleted = 0;
    for rec in read_takes(dir) {
        if rec.ts >= cutoff || rec.audio_deleted {
            continue;
        }
        if let Some(name) = map.stored.remove(&rec.id) {
            let _ = std::fs::remove_file(takes_dir(dir).join(&name));
            map.deleted.push(rec.id.clone());
            deleted += 1;
        }
    }
    if deleted > 0 {
        save_audio_map(dir, &map);
    }
    deleted
}

// ---------------------------------------------------------------- commands

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Command {
    /// repaste | retry | handsfree_start | handsfree_stop |
    /// dismiss_failure | quit            (companion → engine)
    /// open_takes | open_settings | move_capsule | quit_ui
    ///                                   (script/test → companion)
    pub kind: String,
    #[serde(default)]
    pub take_id: Option<String>,
}

/// Queue a command as a small file in `subdir` under the app folder.
pub fn push_command(dir: &Path, subdir: &str, cmd: &Command) -> std::io::Result<()> {
    let cd = dir.join(subdir);
    std::fs::create_dir_all(&cd)?;
    let name = format!("{}-{}.json", now_unix(), cmd.kind);
    let text = serde_json::to_string(cmd).unwrap_or_default();
    write_atomic(&cd.join(name), text.as_bytes())
}

/// Read and remove every queued command, oldest first.
pub fn drain_commands(dir: &Path, subdir: &str) -> Vec<Command> {
    let cd = dir.join(subdir);
    let Ok(entries) = std::fs::read_dir(&cd) else {
        return Vec::new();
    };
    let mut files: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
    files.sort();
    let mut out = Vec::new();
    for f in files {
        if f.extension().map(|e| e == "json").unwrap_or(false) {
            if let Ok(text) = std::fs::read_to_string(&f) {
                if let Ok(cmd) = serde_json::from_str::<Command>(&text) {
                    out.push(cmd);
                }
            }
            let _ = std::fs::remove_file(&f);
        }
    }
    out
}

// ---------------------------------------------------------------- dictionary

/// One correction: (what the recognizer heard, what it should be).
/// A `None` heard-side means a bare term — bias toward it only.
pub type Correction = (Option<String>, String);

/// Parse `corrections.txt`. Line shapes:
///   `Junkra -> Jennifer`   (heard → correct)
///   `Tangible`             (bare term: bias toward it)
/// `#` starts a comment; blank lines are ignored.
#[must_use]
pub fn parse_corrections(text: &str) -> Vec<Correction> {
    let mut out = Vec::new();
    for line in text.lines() {
        let line = line.split('#').next().unwrap_or("").trim();
        if line.is_empty() {
            continue;
        }
        if let Some((heard, correct)) = line.split_once("->") {
            let correct = correct.trim().to_string();
            if !correct.is_empty() {
                out.push((Some(heard.trim().to_string()), correct));
            }
        } else {
            out.push((None, line.to_string()));
        }
    }
    out
}

/// The hotwords file content for the recognizer: one "correct" phrase
/// per line — the dictionary teaches future decodes (D4). It never
/// rewrites a delivered transcript.
#[must_use]
pub fn hotwords_content(corrections: &[Correction]) -> String {
    let mut out = String::new();
    for (_, correct) in corrections {
        out.push_str(correct);
        out.push('\n');
    }
    out
}

/// Parse a measured-score table (Job 2 phase 2, F1): the phrases
/// that earned a per-entry boost in the efficacy pass, one per
/// line as `phrase<TAB>score` (the sherpa annotation shape
/// `phrase :score` is also accepted). `#` starts a comment;
/// blank and unparseable lines are skipped. Scores live in this
/// sidecar — never in the user's `corrections.txt` — so editing
/// My words can neither create nor destroy a measured score.
#[must_use]
pub fn parse_hotword_scores(text: &str) -> Vec<(String, f64)> {
    let mut out = Vec::new();
    for line in text.lines() {
        let line = line.split('#').next().unwrap_or("").trim();
        if line.is_empty() {
            continue;
        }
        let split = line.rsplit_once('\t').or_else(|| line.rsplit_once(" :"));
        if let Some((phrase, score)) = split {
            let phrase = phrase.trim();
            if let Ok(score) = score.trim().parse::<f64>() {
                if !phrase.is_empty() && score > 0.0 {
                    out.push((phrase.to_string(), score));
                }
            }
        }
    }
    out
}

/// Format a measured score the way sherpa-onnx expects it after
/// the colon: `1.5`, `2`, `2.5`.
fn score_text(score: f64) -> String {
    if score.fract() == 0.0 {
        format!("{}", score as i64)
    } else {
        format!("{score}")
    }
}

/// The full hotwords content the recognizer loads (Job 2 phase 2,
/// F1): the personal dictionary first — verbatim, in order,
/// duplicates kept, exactly as [`hotwords_content`] emits it —
/// with a measured ` :score` annotation appended to any phrase
/// the efficacy pass scored; then the vocabulary pack's lines,
/// appended verbatim (their own annotations ride along),
/// deduped case-insensitively against the personal phrases and
/// against each other. With no scores and no pack lines this is
/// byte-identical to [`hotwords_content`].
#[must_use]
pub fn compose_hotwords(
    corrections: &[Correction],
    pack_lines: &[String],
    scores: &[(String, f64)],
) -> String {
    let mut out = String::new();
    let mut seen: Vec<String> = Vec::new();
    for (_, correct) in corrections {
        seen.push(correct.to_lowercase());
        match scores
            .iter()
            .find(|(phrase, _)| phrase.eq_ignore_ascii_case(correct))
        {
            Some((_, score)) => {
                out.push_str(&format!("{} :{}\n", correct, score_text(*score)));
            }
            None => {
                out.push_str(correct);
                out.push('\n');
            }
        }
    }
    for line in pack_lines {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        // A pack line's phrase is the part before any annotation.
        let phrase = line.split(" :").next().unwrap_or(line).trim();
        let key = phrase.to_lowercase();
        if seen.contains(&key) {
            continue;
        }
        seen.push(key);
        out.push_str(line);
        out.push('\n');
    }
    out
}

/// The most recent delivered take in the store, if any — the
/// target of Paste-again (Alt+V) and Copy-last (Alt+C). The
/// selection the engine's repaste has always made, lifted here
/// so both acts share it and it is testable off Windows.
#[must_use]
pub fn last_delivered(takes: &[TakeRecord]) -> Option<&TakeRecord> {
    takes.iter().rev().find(|r| r.outcome == "delivered")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn corrections_parse_both_shapes() {
        let v = parse_corrections(
            "# note\nJunkra -> Jennifer\nTangible\n\n draw profile -> job profile \n",
        );
        assert_eq!(v.len(), 3);
        assert_eq!(v[0], (Some("Junkra".into()), "Jennifer".into()));
        assert_eq!(v[1], (None, "Tangible".into()));
        assert_eq!(v[2], (Some("draw profile".into()), "job profile".into()));
        assert_eq!(hotwords_content(&v), "Jennifer\nTangible\njob profile\n");
    }

    #[test]
    fn config_defaults_are_the_decided_ones() {
        let c = Config::default();
        assert_eq!(c.hotkey_vk(), 0x53);
        assert_eq!(c.retention_days, 30.0);
        assert_eq!(c.theme, "light");
        assert!(c.start_at_login);
        // Job 2 phase 2 defaults: Alt+D parsed like Alt+S, the
        // 15 s silence stop, the pack on, earcons on at 100.
        assert_eq!(c.handsfree_vk(), 0x44);
        assert_eq!(c.handsfree_silence_stop_s, 15.0);
        assert!(c.ai_pack_enabled);
        assert!(c.earcons);
        assert_eq!(c.earcon_volume, 100);
    }

    #[test]
    fn scores_parse_both_shapes() {
        let v = parse_hotword_scores(
            "# measured 2026-11-18\nQLoRA\t1.5\nPaper Love :2.5\n\njunk line\nZero\t0\nNeg\t-1\n",
        );
        assert_eq!(v, vec![("QLoRA".into(), 1.5), ("Paper Love".into(), 2.5)]);
    }

    #[test]
    fn compose_without_scores_or_pack_is_the_plain_dictionary() {
        let corr = parse_corrections("Junkra -> Jennifer\nTangible\nJennifer\n");
        assert_eq!(compose_hotwords(&corr, &[], &[]), hotwords_content(&corr));
    }

    #[test]
    fn compose_annotates_scores_and_appends_the_pack() {
        let corr = parse_corrections("qlora\nTangible\n");
        let pack = vec![
            "QLoRA :1.5".to_string(), // dup of a personal phrase: dropped
            "New Term :2".to_string(),
            "new term".to_string(), // dup within the pack: dropped
            "# comment".to_string(),
            String::new(),
        ];
        let scores = vec![("QLoRA".to_string(), 1.5)];
        assert_eq!(
            compose_hotwords(&corr, &pack, &scores),
            "qlora :1.5\nTangible\nNew Term :2\n"
        );
    }

    #[test]
    fn last_delivered_picks_the_newest_delivered() {
        let mk = |id: &str, outcome: &str| TakeRecord {
            id: id.into(),
            outcome: outcome.into(),
            transcript: "words".into(),
            ..Default::default()
        };
        let takes = vec![
            mk("a", "delivered"),
            mk("b", "failed_guard"),
            mk("c", "delivered"),
        ];
        assert_eq!(last_delivered(&takes).map(|r| r.id.as_str()), Some("c"));
        let none = vec![mk("a", "failed_guard")];
        assert!(last_delivered(&none).is_none());
        assert!(last_delivered(&[]).is_none());
    }
}

#[cfg(test)]
mod engine_config_tests {
    use super::Config;

    #[test]
    fn config_defaults_and_legacy_json_keep_parakeet_v2_and_verbatim() {
        let def = Config::default();
        assert_eq!(def.engine, "parakeet-v2");
        assert_eq!(def.cohere_transcript_mode, "verbatim");

        let legacy: Config = serde_json::from_str(r#"{"models_dir":"models","hotkey":"Alt+S"}"#)
            .expect("legacy config json");
        assert_eq!(legacy.engine, "parakeet-v2");
        assert_eq!(legacy.cohere_transcript_mode, "verbatim");

        let cohere: Config =
            serde_json::from_str(r#"{"engine":"cohere-2-nano","cohere_transcript_mode":"clean"}"#)
                .expect("cohere config json");
        assert_eq!(cohere.engine, "cohere-2-nano");
        assert_eq!(cohere.cohere_transcript_mode, "clean");
    }
}
