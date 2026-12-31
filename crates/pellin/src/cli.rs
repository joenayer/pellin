//! Single-binary CLI subcommands (`--list-engines`, `--take-stats`, `--list-takes`,
//! `--delete-take`, `--prune-takes`, `--show-settings`, `--list-words`).

use std::env;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process;

use pellin_common::take_lifecycle::{
    has_valid_wav, PruneReport, TakeRecord, TakeRetentionPolicy, TakeStatus, TakeStorageStats,
    TakeStore,
};
use pellin_core::decode::list_engine_availability;
use pellin_core::dictionary::{DictionaryEntry, DictionaryStore, EntrySource, EntryStatus};
use pellin_ui::sheets::SettingsModel;

/// Attempts to dispatch a non-worker CLI subcommand.
///
/// Returns `true` if a subcommand matched (and handled output or exited on error),
/// or `false` if `main` should continue to default supervisor behavior.
pub(crate) fn try_run_cli(args: &[String]) -> bool {
    let Some(cmd) = args.first().map(String::as_str) else {
        return false;
    };

    match cmd {
        "--list-engines" => {
            let models_dir = resolve_models_dir(&args[1..]);
            println!("{}", format_engines_json(&models_dir));
            true
        }
        "--take-stats" => {
            match parse_take_cli_args(&args[1..], false)
                .and_then(|(takes_dir, _)| run_take_stats(&takes_dir))
            {
                Ok(stats) => println!("{}", format_take_stats_json(&stats)),
                Err(err) => {
                    eprintln!("pellin --take-stats failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--list-takes" => {
            match parse_take_cli_args(&args[1..], false)
                .and_then(|(takes_dir, _)| run_list_takes(&takes_dir))
            {
                Ok(records) => println!("{}", format_takes_list_json(&records)),
                Err(err) => {
                    eprintln!("pellin --list-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--delete-take" => {
            match parse_delete_take_cli_args(&args[1..]).and_then(|(take_id, takes_dir)| {
                let reclaimed = run_delete_take(&takes_dir, &take_id)?;
                Ok((take_id, reclaimed))
            }) {
                Ok((take_id, reclaimed_bytes)) => {
                    println!("{}", format_delete_take_json(&take_id, reclaimed_bytes));
                }
                Err(err) => {
                    eprintln!("pellin --delete-take failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--prune-takes" => {
            match parse_take_cli_args(&args[1..], true).and_then(|(takes_dir, settings_path)| {
                run_prune_takes(&takes_dir, settings_path.as_deref())
            }) {
                Ok(report) => println!("{}", format_prune_report_json(&report)),
                Err(err) => {
                    eprintln!("pellin --prune-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--show-settings" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_show_settings(settings_path.as_deref()))
            {
                Ok(settings) => println!("{}", format_settings_json(&settings)),
                Err(err) => {
                    eprintln!("pellin --show-settings failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--list-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_list_words(dict_path.as_deref()))
            {
                Ok(store) => println!("{}", format_words_list_json(store.entries())),
                Err(err) => {
                    eprintln!("pellin --list-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        _ => false,
    }
}

pub(crate) fn resolve_models_dir(args: &[String]) -> PathBuf {
    if let Some(dir) = flag_value(args, "--models-dir") {
        return PathBuf::from(dir);
    }
    if let Ok(dir) = env::var("PELLIN_MODELS_DIR") {
        if !dir.trim().is_empty() {
            return PathBuf::from(dir);
        }
    }
    env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|parent| parent.join("models")))
        .unwrap_or_else(|| PathBuf::from("models"))
}

fn default_path_from_env_or_exe(env_key: &str, filename: &str) -> PathBuf {
    if let Some(raw) = env::var_os(env_key) {
        let non_empty = match raw.to_str() {
            Some(s) => !s.trim().is_empty(),
            None => !raw.is_empty(),
        };
        if non_empty {
            return PathBuf::from(raw);
        }
    }
    env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|parent| parent.join(filename)))
        .unwrap_or_else(|| PathBuf::from(filename))
}

fn default_takes_dir() -> PathBuf {
    default_path_from_env_or_exe("PELLIN_TAKES_DIR", "takes")
}

fn default_settings_path() -> PathBuf {
    default_path_from_env_or_exe("PELLIN_SETTINGS_PATH", "settings.json")
}

fn default_dictionary_path() -> PathBuf {
    default_path_from_env_or_exe("PELLIN_DICTIONARY_PATH", "dictionary.json")
}

fn parse_single_path_flag(args: &[String], flag: &str) -> io::Result<Option<PathBuf>> {
    let prefix = format!("{flag}=");
    let mut path: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == flag {
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("{flag} requires a non-empty file path"),
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("{flag} requires a non-empty file path"),
                ));
            }
            path = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix(&prefix) {
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("{flag} requires a non-empty file path"),
                ));
            }
            path = Some(PathBuf::from(val));
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        }
    }

    Ok(path)
}

fn parse_take_cli_args(
    args: &[String],
    allow_settings: bool,
) -> io::Result<(PathBuf, Option<PathBuf>)> {
    let mut takes_dir: Option<PathBuf> = None;
    let mut settings_path: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--takes-dir" {
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 1;
        } else if arg == "--settings" {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                ));
            }
            settings_path = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings requires a non-empty file path",
                ));
            }
            settings_path = Some(PathBuf::from(val));
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        }
    }

    let resolved_dir = takes_dir.unwrap_or_else(default_takes_dir);
    Ok((resolved_dir, settings_path))
}

fn parse_delete_take_cli_args(args: &[String]) -> io::Result<(String, PathBuf)> {
    let mut take_id: Option<String> = None;
    let mut takes_dir: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--takes-dir" {
            let val = args.get(i + 1).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                )
            })?;
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            if val.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--takes-dir requires a non-empty directory path",
                ));
            }
            takes_dir = Some(PathBuf::from(val));
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid argument for `--delete-take`: `{arg}`"),
            ));
        } else if take_id.is_none() {
            if arg.trim().is_empty() || arg.trim() != arg {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("invalid take ID for `--delete-take`: `{arg}`"),
                ));
            }
            take_id = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let id = take_id.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing take ID for `--delete-take`",
        )
    })?;
    Ok((id, takes_dir.unwrap_or_else(default_takes_dir)))
}

fn takes_dir_exists(takes_dir: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(takes_dir) {
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err),
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!(
                        "takes directory must not be a symlink: {}",
                        takes_dir.display()
                    ),
                ));
            }
            if !meta.is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("takes path is not a directory: {}", takes_dir.display()),
                ));
            }
            Ok(true)
        }
    }
}

fn run_take_stats(takes_dir: &Path) -> io::Result<TakeStorageStats> {
    if !takes_dir_exists(takes_dir)? {
        return Ok(TakeStorageStats::default());
    }
    TakeStore::new(takes_dir)?.storage_stats()
}

fn run_list_takes(takes_dir: &Path) -> io::Result<Vec<TakeRecord>> {
    if !takes_dir_exists(takes_dir)? {
        return Ok(Vec::new());
    }
    TakeStore::new(takes_dir)?.list_all()
}

fn run_delete_take(takes_dir: &Path, take_id: &str) -> io::Result<u64> {
    if !takes_dir_exists(takes_dir)? {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("takes directory not found: {}", takes_dir.display()),
        ));
    }
    TakeStore::new(takes_dir)?.delete_take(take_id)
}

fn run_prune_takes(takes_dir: &Path, settings_path: Option<&Path>) -> io::Result<PruneReport> {
    let policy = match settings_path {
        Some(path) => SettingsModel::load_existing(path)?.retention,
        None => TakeRetentionPolicy::default(),
    };
    if !takes_dir_exists(takes_dir)? {
        return Ok(PruneReport::default());
    }
    TakeStore::new(takes_dir)?.prune_takes(policy)
}

fn run_show_settings(settings_path: Option<&Path>) -> io::Result<SettingsModel> {
    match settings_path {
        Some(path) => SettingsModel::load_existing(path),
        None => SettingsModel::load_or_default(default_settings_path()),
    }
}

fn run_list_words(dict_path: Option<&Path>) -> io::Result<DictionaryStore> {
    match dict_path {
        Some(path) => DictionaryStore::load_json(path),
        None => match DictionaryStore::load_json(&default_dictionary_path()) {
            Ok(store) => Ok(store),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(DictionaryStore::new()),
            Err(err) => Err(err),
        },
    }
}

fn take_status_str(status: TakeStatus) -> &'static str {
    match status {
        TakeStatus::Recording => "recording",
        TakeStatus::PendingDecode => "pending_decode",
        TakeStatus::Delivered => "delivered",
        TakeStatus::Orphaned => "orphaned",
        TakeStatus::Failed => "failed",
    }
}

fn entry_status_str(status: EntryStatus) -> &'static str {
    match status {
        EntryStatus::Active => "active",
        EntryStatus::Staged => "staged",
    }
}

fn entry_source_str(source: EntrySource) -> &'static str {
    match source {
        EntrySource::Manual => "manual",
        EntrySource::Imported => "imported",
        EntrySource::Suggested => "suggested",
    }
}

fn format_opt_json_str(value: Option<&str>) -> String {
    match value {
        Some(s) => format!("\"{}\"", escape_json(s)),
        None => String::from("null"),
    }
}

fn format_opt_json_u64(value: Option<u64>) -> String {
    match value {
        Some(n) => n.to_string(),
        None => String::from("null"),
    }
}

fn format_settings_json(settings: &SettingsModel) -> String {
    let TakeRetentionPolicy {
        max_delivered,
        max_failed,
        max_total_wav_bytes,
    } = settings.retention;
    format!(
        "{{\"shortcut_key\":\"{}\",\"hands_free_chord\":\"{}\",\"engine\":\"{}\",\"cleanup_opt_in\":{},\"retention\":{{\"max_delivered\":{max_delivered},\"max_failed\":{max_failed},\"max_total_wav_bytes\":{}}},\"verbatim_first\":{},\"attached_numbers_only\":{}}}",
        escape_json(&settings.shortcut_key),
        escape_json(&settings.hands_free_chord),
        escape_json(settings.engine.config_id()),
        settings.cleanup_opt_in,
        format_opt_json_u64(max_total_wav_bytes),
        settings.verbatim_first(),
        settings.attached_numbers_only(),
    )
}

fn format_words_list_json(entries: &[DictionaryEntry]) -> String {
    let mut out = String::from("[");
    for (idx, entry) in entries.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        let DictionaryEntry {
            id,
            spoken,
            written,
            case_sensitive,
            whole_word,
            enabled,
            status,
            source,
        } = entry;
        let spoken_json: Vec<String> = spoken
            .iter()
            .map(|s| format!("\"{}\"", escape_json(s)))
            .collect();
        out.push_str(&format!(
            "{{\"id\":\"{}\",\"spoken\":[{}],\"written\":\"{}\",\"case_sensitive\":{case_sensitive},\"whole_word\":{whole_word},\"enabled\":{enabled},\"status\":\"{}\",\"source\":\"{}\"}}",
            escape_json(id),
            spoken_json.join(","),
            escape_json(written),
            entry_status_str(*status),
            entry_source_str(*source),
        ));
    }
    out.push(']');
    out
}

fn format_takes_list_json(records: &[TakeRecord]) -> String {
    let mut out = String::from("[");
    for (idx, rec) in records.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        let TakeRecord {
            take_id,
            created_unix_ms,
            wav_path,
            status,
            raw_text,
            delivered_text,
            attempts,
            last_error,
        } = rec;
        let audio_available = has_valid_wav(wav_path);
        out.push_str(&format!(
            "{{\"take_id\":\"{}\",\"status\":\"{}\",\"created_unix_ms\":{created_unix_ms},\"attempts\":{attempts},\"audio_available\":{audio_available},\"raw_text\":{},\"delivered_text\":{},\"last_error\":{}}}",
            escape_json(take_id),
            take_status_str(*status),
            format_opt_json_str(raw_text.as_deref()),
            format_opt_json_str(delivered_text.as_deref()),
            format_opt_json_str(last_error.as_deref()),
        ));
    }
    out.push(']');
    out
}

fn format_delete_take_json(take_id: &str, reclaimed_bytes: u64) -> String {
    format!(
        "{{\"deleted_take_id\":\"{}\",\"reclaimed_bytes\":{reclaimed_bytes}}}",
        escape_json(take_id)
    )
}

fn format_take_stats_json(stats: &TakeStorageStats) -> String {
    let total_bytes = stats.total_bytes();
    let TakeStorageStats {
        total_takes,
        delivered_takes,
        orphaned_takes,
        failed_takes,
        active_takes,
        total_wav_bytes,
        total_meta_bytes,
    } = *stats;
    format!(
        "{{\"total_takes\":{total_takes},\"delivered_takes\":{delivered_takes},\"orphaned_takes\":{orphaned_takes},\"failed_takes\":{failed_takes},\"active_takes\":{active_takes},\"total_wav_bytes\":{total_wav_bytes},\"total_meta_bytes\":{total_meta_bytes},\"total_bytes\":{total_bytes}}}"
    )
}

fn format_prune_report_json(report: &PruneReport) -> String {
    let PruneReport {
        deleted_take_ids,
        reclaimed_bytes,
        preserved_orphaned,
        preserved_active,
    } = report;
    let ids: Vec<String> = deleted_take_ids
        .iter()
        .map(|id| format!("\"{}\"", escape_json(id)))
        .collect();
    format!(
        "{{\"deleted_take_ids\":[{}],\"reclaimed_bytes\":{reclaimed_bytes},\"preserved_orphaned\":{preserved_orphaned},\"preserved_active\":{preserved_active}}}",
        ids.join(",")
    )
}

fn format_engines_json(models_dir: &Path) -> String {
    let entries = list_engine_availability(models_dir);
    let mut out = String::from("[");
    for (idx, item) in entries.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        let missing: Vec<String> = item
            .missing_files
            .iter()
            .map(|name| format!("\"{}\"", escape_json(name)))
            .collect();
        out.push_str(&format!(
            "{{\"engine\":\"{}\",\"dir\":\"{}\",\"installed\":{},\"supports_hotwords\":{},\"missing_files\":[{}]}}",
            escape_json(item.engine.config_id()),
            escape_json(&item.dir.to_string_lossy()),
            item.installed,
            item.engine.supports_hotwords(),
            missing.join(",")
        ));
    }
    out.push(']');
    out
}

pub(crate) fn escape_json(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

/// Extracts the non-empty value for a CLI option supporting both `--flag value`
/// and `--flag=value`. Rejects empty values and rejects a subsequent `--flag`
/// token being mistaken for a value.
pub(crate) fn flag_value(args: &[String], flag: &str) -> Option<String> {
    let prefix = format!("{flag}=");
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if let Some(val) = arg.strip_prefix(&prefix) {
            if !val.is_empty() && !val.starts_with("--") {
                return Some(val.to_string());
            }
            return None;
        }
        if arg == flag {
            return args
                .get(i + 1)
                .filter(|v| !v.is_empty() && !v.starts_with("--"))
                .cloned();
        }
        i += 1;
    }
    None
}

#[cfg(test)]
mod cli_tests {
    use super::{escape_json, flag_value};

    fn vec_s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_string()).collect()
    }

    #[test]
    fn flag_value_handles_equals_and_rejects_empty_or_next_flag() {
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", "/tmp/m"]), "--models-dir").as_deref(),
            Some("/tmp/m")
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir=/tmp/m"]), "--models-dir").as_deref(),
            Some("/tmp/m")
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", "--other-flag"]), "--models-dir"),
            None
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", ""]), "--models-dir"),
            None
        );
        assert_eq!(flag_value(&vec_s(&["--models-dir="]), "--models-dir"), None);
        assert_eq!(flag_value(&vec_s(&["--models-dir"]), "--models-dir"), None);
    }

    #[test]
    fn escape_json_escapes_quotes_backslashes_and_controls() {
        assert_eq!(
            escape_json("C:\\models\\\"cohere\"\n\t\x07"),
            "C:\\\\models\\\\\\\"cohere\\\"\\n\\t\\u0007"
        );
    }
}
