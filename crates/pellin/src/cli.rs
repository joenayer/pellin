//! Single-binary CLI subcommands (`--list-engines`, `--take-stats`, `--list-takes`,
//! `--search-takes`, `--export-takes`, `--delete-take`, `--prune-takes`, `--clear-takes`, `--show-settings`,
//! `--update-settings`, `--reset-settings`, `--clear-verbatim-apps`, `--list-verbatim-apps`, `--export-verbatim-apps`, `--import-verbatim-apps`, `--check-target-app`, `--word-stats`, `--list-words`, `--search-words`, `--export-words`, `--import-words`, `--add-word`, `--update-word`,
//! `--approve-word`, `--approve-all-words`, `--reject-word`, `--reject-all-words`, `--record-edit`, `--enable-word`, `--disable-word`, `--enable-all-words`, `--disable-all-words`, `--remove-word`, `--clear-words`,
//! `--postprocess`, `--trace-postprocess`, `--doctor`).

use std::env;
use std::fs;
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::process;

use pellin_common::take_lifecycle::{
    format_takes_export, has_valid_wav, PruneReport, TakeExportFormat, TakeRecord,
    TakeRetentionPolicy, TakeStatus, TakeStorageStats, TakeStore,
};
use pellin_core::decode::list_engine_availability;
use pellin_core::diagnostics::{
    build_workspace_diagnostics, TakeDiagnosticsSummary, WorkspaceDiagnostics,
    WorkspaceDiagnosticsInput,
};
use pellin_core::dictionary::{
    CompiledDictionary, DictionaryEntry, DictionaryStats, DictionaryStore, EditSuggestion,
    EntrySource, EntryStatus, LiveDictionary, MAX_DICTIONARY_BYTES,
};
use pellin_core::postprocess::{
    postprocess_transcript_with_snippets, trace_postprocess_with_snippets, PostprocessOptions,
    PostprocessTrace,
};
use pellin_core::snippets::LiveSnippets;
use pellin_core::target_app::{
    evaluate_target_app_policy, normalize_app_id_token, TargetAppContext,
    TargetAppPolicyEvaluation, VerbatimAppsImportReport, VerbatimAppsInventory,
    MAX_VERBATIM_APPS_IMPORT_BYTES,
};
use pellin_ui::sheets::{AsrEngineChoice, SettingsModel};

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
            if let Err(err) = write_stdout(&format!("{}\n", format_engines_json(&models_dir))) {
                eprintln!("pellin --list-engines failed: {err}");
                process::exit(1);
            }
            true
        }
        "--doctor" => {
            match parse_doctor_cli_args(&args[1..])
                .and_then(|doctor_args| run_doctor(&doctor_args))
                .and_then(|diag| {
                    write_stdout(&format!("{}\n", format_workspace_diagnostics_json(&diag)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --doctor failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--take-stats" => {
            match parse_take_cli_args(&args[1..], false)
                .and_then(|(takes_dir, _)| run_take_stats(&takes_dir))
                .and_then(|stats| write_stdout(&format!("{}\n", format_take_stats_json(&stats))))
            {
                Ok(()) => {}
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
                .and_then(|records| {
                    write_stdout(&format!("{}\n", format_takes_list_json(&records)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --list-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--search-takes" => {
            match parse_search_takes_cli_args(&args[1..])
                .and_then(|spec| run_search_takes(&spec))
                .and_then(|records| {
                    write_stdout(&format!("{}\n", format_takes_list_json(&records)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --search-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--export-takes" => {
            match parse_export_takes_cli_args(&args[1..])
                .and_then(|spec| run_export_takes(&spec))
                .and_then(|exported| write_stdout(&exported))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --export-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--delete-take" => {
            match parse_delete_take_cli_args(&args[1..]).and_then(|(take_id, takes_dir)| {
                let reclaimed = run_delete_take(&takes_dir, &take_id)?;
                write_stdout(&format!(
                    "{}\n",
                    format_delete_take_json(&take_id, reclaimed)
                ))
            }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --delete-take failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--prune-takes" => {
            match parse_take_cli_args(&args[1..], true)
                .and_then(|(takes_dir, settings_path)| {
                    run_prune_takes(&takes_dir, settings_path.as_deref())
                })
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_prune_report_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --prune-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--clear-takes" => {
            match parse_clear_takes_cli_args(&args[1..])
                .and_then(|spec| run_clear_takes(&spec))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_prune_report_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --clear-takes failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--show-settings" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_show_settings(settings_path.as_deref()))
                .and_then(|settings| {
                    write_stdout(&format!("{}\n", format_settings_json(&settings)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --show-settings failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--update-settings" => {
            match parse_update_settings_cli_args(&args[1..])
                .and_then(|(settings_path, update)| run_update_settings(&settings_path, update))
                .and_then(|settings| {
                    write_stdout(&format!("{}\n", format_settings_json(&settings)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --update-settings failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--reset-settings" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_reset_settings(settings_path.as_deref()))
                .and_then(|(reset, settings)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_reset_settings_json(reset, &settings)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --reset-settings failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--clear-verbatim-apps" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_clear_verbatim_apps(settings_path.as_deref()))
                .and_then(|(removed, settings)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_clear_verbatim_apps_json(&removed, &settings)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --clear-verbatim-apps failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--list-verbatim-apps" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_list_verbatim_apps(settings_path.as_deref()))
                .and_then(|inventory| {
                    write_stdout(&format!(
                        "{}\n",
                        format_verbatim_apps_inventory_json(&inventory)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --list-verbatim-apps failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--export-verbatim-apps" => {
            match parse_single_path_flag(&args[1..], "--settings")
                .and_then(|settings_path| run_export_verbatim_apps(settings_path.as_deref()))
                .and_then(|txt| write_stdout(&txt))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --export-verbatim-apps failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--import-verbatim-apps" => {
            match parse_import_verbatim_apps_args(&args[1..])
                .and_then(|(input_path, settings_path)| {
                    run_import_verbatim_apps(&input_path, settings_path.as_deref())
                })
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_import_verbatim_apps_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --import-verbatim-apps failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--check-target-app" => {
            match parse_check_target_app_args(&args[1..])
                .and_then(|check_args| run_check_target_app(&check_args))
                .and_then(|(eval, settings)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_target_app_policy_json(&eval, &settings)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --check-target-app failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--word-stats" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_word_stats(dict_path.as_deref()))
                .and_then(|stats| write_stdout(&format!("{}\n", format_word_stats_json(&stats))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --word-stats failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--list-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_list_words(dict_path.as_deref()))
                .and_then(|store| {
                    write_stdout(&format!("{}\n", format_words_list_json(store.entries())))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --list-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--search-words" => {
            match parse_search_words_cli_args(&args[1..])
                .and_then(run_search_words)
                .and_then(|entries| {
                    write_stdout(&format!("{}\n", format_words_list_json(&entries)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --search-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--export-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_list_words(dict_path.as_deref()))
                .and_then(|store| write_stdout(&store.export_corrections_txt()))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --export-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--import-words" => {
            match parse_import_words_cli_args(&args[1..]).and_then(
                |(input_path, dict_path, status)| {
                    let (imported, total) = run_import_words(&input_path, &dict_path, status)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_import_words_json(imported, total, status)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --import-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--add-word" => {
            match parse_add_word_cli_args(&args[1..]).and_then(|spec| {
                let (entry, total) = run_add_word(spec)?;
                write_stdout(&format!("{}\n", format_add_word_json(&entry, total)))
            }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --add-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--update-word" => {
            match parse_update_word_cli_args(&args[1..])
                .and_then(run_update_word)
                .and_then(|(entry, active_rules)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_update_word_json(&entry, active_rules)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --update-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--approve-word" => {
            match parse_word_id_cli_args(&args[1..], "--approve-word").and_then(
                |(id, dict_path)| {
                    let total = run_approve_word(&id, &dict_path)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_word_review_json("approved_id", &id, total)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --approve-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--reject-word" => {
            match parse_word_id_cli_args(&args[1..], "--reject-word").and_then(|(id, dict_path)| {
                let total = run_reject_word(&id, &dict_path)?;
                write_stdout(&format!(
                    "{}\n",
                    format_word_review_json("rejected_id", &id, total)
                ))
            }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --reject-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--approve-all-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_approve_all_words(dict_path.as_deref()))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_approve_words_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --approve-all-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--reject-all-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_reject_all_words(dict_path.as_deref()))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_reject_words_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --reject-all-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--record-edit" => {
            match parse_record_edit_cli_args(&args[1..])
                .and_then(run_record_edit)
                .and_then(|report| write_stdout(&format!("{}\n", format_record_edit_json(&report))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --record-edit failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--enable-word" => {
            match parse_word_id_cli_args(&args[1..], "--enable-word").and_then(|(id, dict_path)| {
                let total = run_set_word_enabled(&id, &dict_path, true)?;
                write_stdout(&format!(
                    "{}\n",
                    format_word_toggle_json("enabled_id", &id, true, total)
                ))
            }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --enable-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--disable-word" => {
            match parse_word_id_cli_args(&args[1..], "--disable-word").and_then(
                |(id, dict_path)| {
                    let total = run_set_word_enabled(&id, &dict_path, false)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_word_toggle_json("disabled_id", &id, false, total)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --disable-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--enable-all-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_set_all_words_enabled(dict_path.as_deref(), true))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_toggle_words_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --enable-all-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--disable-all-words" => {
            match parse_single_path_flag(&args[1..], "--dictionary")
                .and_then(|dict_path| run_set_all_words_enabled(dict_path.as_deref(), false))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_toggle_words_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --disable-all-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--remove-word" => {
            match parse_word_id_cli_args(&args[1..], "--remove-word").and_then(|(id, dict_path)| {
                let total = run_remove_word(&id, &dict_path)?;
                write_stdout(&format!(
                    "{}\n",
                    format_word_review_json("removed_id", &id, total)
                ))
            }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --remove-word failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--clear-words" => {
            match parse_clear_words_cli_args(&args[1..])
                .and_then(|parsed| run_clear_words(&parsed))
                .and_then(|report| write_stdout(&format!("{}\n", format_clear_words_json(&report))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --clear-words failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--postprocess" => {
            match parse_postprocess_cli_args_for(&args[1..], "--postprocess")
                .and_then(run_postprocess)
                .and_then(|report| write_stdout(&format!("{}\n", format_postprocess_json(&report))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --postprocess failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        "--trace-postprocess" => {
            match parse_postprocess_cli_args_for(&args[1..], "--trace-postprocess")
                .and_then(run_trace_postprocess)
                .and_then(|trace| {
                    write_stdout(&format!("{}\n", format_postprocess_trace_json(&trace)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --trace-postprocess failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        _ => crate::cli_snippets::try_handle_snippet_command(args),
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

pub(crate) fn default_path_from_env_or_exe(env_key: &str, filename: &str) -> PathBuf {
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

pub(crate) fn assign_unique_path(
    slot: &mut Option<PathBuf>,
    flag: &str,
    val: &str,
    kind: &str,
) -> io::Result<()> {
    if slot.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("duplicate `{flag}` flag"),
        ));
    }
    if val.trim().is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{flag} requires a non-empty {kind} path"),
        ));
    }
    if val.trim_start().starts_with('-') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}`"),
        ));
    }
    *slot = Some(PathBuf::from(val));
    Ok(())
}

pub(crate) fn next_flag_path<'a>(
    args: &'a [String],
    i: usize,
    flag: &str,
    kind: &str,
) -> io::Result<&'a str> {
    args.get(i + 1).map(String::as_str).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{flag} requires a non-empty {kind} path"),
        )
    })
}

pub(crate) fn parse_single_path_flag(args: &[String], flag: &str) -> io::Result<Option<PathBuf>> {
    let prefix = format!("{flag}=");
    let mut path: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == flag {
            let val = next_flag_path(args, i, flag, "file")?;
            assign_unique_path(&mut path, flag, val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix(&prefix) {
            assign_unique_path(&mut path, flag, val, "file")?;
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
            let val = next_flag_path(args, i, "--takes-dir", "directory")?;
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 1;
        } else if arg == "--settings" {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            if !allow_settings {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--settings is only supported with --prune-takes",
                ));
            }
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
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
            let val = next_flag_path(args, i, "--takes-dir", "directory")?;
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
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

struct SearchTakesSpec {
    query: String,
    status_filter: Option<TakeStatus>,
    limit: Option<usize>,
    takes_dir: PathBuf,
}

fn parse_status_filter_flag(slot: &mut Option<TakeStatus>, val: &str) -> io::Result<()> {
    if slot.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "duplicate `--status` flag",
        ));
    }
    let parsed = TakeStatus::parse_str(val).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!(
                "invalid `--status` value {val:?} (expected delivered, orphaned, failed, recording, or pending_decode)"
            ),
        )
    })?;
    *slot = Some(parsed);
    Ok(())
}

pub(crate) fn parse_limit_flag(slot: &mut Option<usize>, val: &str) -> io::Result<()> {
    if slot.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "duplicate `--limit` flag",
        ));
    }
    let parsed = val.trim().parse::<usize>().map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid `--limit` value {val:?} (expected non-negative integer)"),
        )
    })?;
    *slot = Some(parsed);
    Ok(())
}

fn parse_search_takes_cli_args(args: &[String]) -> io::Result<SearchTakesSpec> {
    let mut query: Option<String> = None;
    let mut status_filter: Option<TakeStatus> = None;
    let mut limit: Option<usize> = None;
    let mut takes_dir: Option<PathBuf> = None;
    let mut after_terminator = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_terminator && arg == "--" {
            after_terminator = true;
            i += 1;
            continue;
        }
        if !after_terminator && arg == "--takes-dir" {
            let val = next_flag_path(args, i, "--takes-dir", "directory")?;
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 2;
        } else if !after_terminator && arg.starts_with("--takes-dir=") {
            let val = &arg["--takes-dir=".len()..];
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 1;
        } else if !after_terminator && arg == "--status" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--status requires a take status value",
                )
            })?;
            parse_status_filter_flag(&mut status_filter, val)?;
            i += 2;
        } else if !after_terminator && arg.starts_with("--status=") {
            let val = &arg["--status=".len()..];
            parse_status_filter_flag(&mut status_filter, val)?;
            i += 1;
        } else if !after_terminator && arg == "--limit" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--limit requires a non-negative integer",
                )
            })?;
            parse_limit_flag(&mut limit, val)?;
            i += 2;
        } else if !after_terminator && arg.starts_with("--limit=") {
            let val = &arg["--limit=".len()..];
            parse_limit_flag(&mut limit, val)?;
            i += 1;
        } else if !after_terminator && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if query.is_none() {
            query = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    Ok(SearchTakesSpec {
        query: query.unwrap_or_default(),
        status_filter,
        limit,
        takes_dir: takes_dir.unwrap_or_else(default_takes_dir),
    })
}

fn run_search_takes(spec: &SearchTakesSpec) -> io::Result<Vec<TakeRecord>> {
    if !takes_dir_exists(&spec.takes_dir)? {
        return Ok(Vec::new());
    }
    TakeStore::new(&spec.takes_dir)?.search_takes(&spec.query, spec.status_filter, spec.limit)
}

struct ExportTakesSpec {
    search: SearchTakesSpec,
    format: TakeExportFormat,
}

fn parse_export_format_flag(slot: &mut Option<TakeExportFormat>, val: &str) -> io::Result<()> {
    if slot.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "duplicate `--format` flag",
        ));
    }
    let parsed = TakeExportFormat::parse_str(val).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid `--format` value {val:?} (expected txt/text or md/markdown)"),
        )
    })?;
    *slot = Some(parsed);
    Ok(())
}

fn parse_export_takes_cli_args(args: &[String]) -> io::Result<ExportTakesSpec> {
    let mut format: Option<TakeExportFormat> = None;
    let mut forwarded: Vec<String> = Vec::with_capacity(args.len());
    let mut after_terminator = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_terminator && arg == "--" {
            after_terminator = true;
            forwarded.push(args[i].clone());
            i += 1;
            continue;
        }
        if !after_terminator && matches!(arg, "--takes-dir" | "--status" | "--limit") {
            // Preserve the flag and its immediate value token untouched so values like
            // `--status --format` or `--takes-dir --format` are validated by the search parser.
            forwarded.push(args[i].clone());
            if let Some(val) = args.get(i + 1) {
                forwarded.push(val.clone());
                i += 2;
            } else {
                i += 1;
            }
            continue;
        }
        if !after_terminator && arg == "--format" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--format requires a format value (txt/text or md/markdown)",
                )
            })?;
            parse_export_format_flag(&mut format, val)?;
            i += 2;
        } else if !after_terminator {
            if let Some(val) = arg.strip_prefix("--format=") {
                parse_export_format_flag(&mut format, val)?;
                i += 1;
            } else {
                forwarded.push(args[i].clone());
                i += 1;
            }
        } else {
            forwarded.push(args[i].clone());
            i += 1;
        }
    }

    let search = parse_search_takes_cli_args(&forwarded)?;
    Ok(ExportTakesSpec {
        search,
        format: format.unwrap_or(TakeExportFormat::Txt),
    })
}

fn run_export_takes(spec: &ExportTakesSpec) -> io::Result<String> {
    if !takes_dir_exists(&spec.search.takes_dir)? {
        return Ok(format_takes_export(&[], spec.format));
    }
    TakeStore::new(&spec.search.takes_dir)?.export_takes(
        &spec.search.query,
        spec.search.status_filter,
        spec.search.limit,
        spec.format,
    )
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

#[derive(Debug, Clone, PartialEq, Eq)]
struct ClearTakesSpec {
    takes_dir: PathBuf,
    status_filter: Option<TakeStatus>,
    include_orphaned: bool,
}

fn parse_clear_takes_cli_args(args: &[String]) -> io::Result<ClearTakesSpec> {
    let mut takes_dir: Option<PathBuf> = None;
    let mut status_filter: Option<TakeStatus> = None;
    let mut include_orphaned = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--takes-dir" {
            let val = next_flag_path(args, i, "--takes-dir", "directory")?;
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            assign_unique_path(&mut takes_dir, "--takes-dir", val, "directory")?;
            i += 1;
        } else if arg == "--status" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--status requires a take status value (delivered|failed|orphaned)",
                )
            })?;
            parse_status_filter_flag(&mut status_filter, val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--status=") {
            parse_status_filter_flag(&mut status_filter, val)?;
            i += 1;
        } else if arg == "--include-orphaned" {
            if include_orphaned {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "duplicate `--include-orphaned` flag",
                ));
            }
            include_orphaned = true;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected positional argument `{arg}` for `--clear-takes`"),
            ));
        }
    }

    if matches!(
        status_filter,
        Some(TakeStatus::Recording | TakeStatus::PendingDecode)
    ) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "refusing to clear active in-flight takes (`recording` or `pending_decode`)",
        ));
    }

    Ok(ClearTakesSpec {
        takes_dir: takes_dir.unwrap_or_else(default_takes_dir),
        status_filter,
        include_orphaned,
    })
}

fn run_clear_takes(spec: &ClearTakesSpec) -> io::Result<PruneReport> {
    if !takes_dir_exists(&spec.takes_dir)? {
        return Ok(PruneReport::default());
    }
    TakeStore::new(&spec.takes_dir)?.clear_takes(spec.status_filter, spec.include_orphaned)
}

fn run_show_settings(settings_path: Option<&Path>) -> io::Result<SettingsModel> {
    match settings_path {
        Some(path) => SettingsModel::load_existing(path),
        None => SettingsModel::load_or_default(default_settings_path()),
    }
}

fn write_stdout_with<W: Write>(writer: &mut W, text: &str) -> io::Result<()> {
    match writer.write_all(text.as_bytes()) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == io::ErrorKind::BrokenPipe => Ok(()),
        Err(err) => Err(err),
    }
}

pub(crate) fn write_stdout(text: &str) -> io::Result<()> {
    let mut stdout = io::stdout().lock();
    write_stdout_with(&mut stdout, text)
}

fn parse_import_words_cli_args(args: &[String]) -> io::Result<(PathBuf, PathBuf, EntryStatus)> {
    let mut input_path: Option<PathBuf> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut staged = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg == "--staged" {
            if staged {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "duplicate `--staged` flag",
                ));
            }
            staged = true;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if input_path.is_none() {
            if arg.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "input file path for `--import-words` must be non-empty",
                ));
            }
            input_path = Some(PathBuf::from(arg));
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let input = input_path.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing input file path for `--import-words`",
        )
    })?;
    let status = if staged {
        EntryStatus::Staged
    } else {
        EntryStatus::Active
    };
    Ok((
        input,
        dict_path.unwrap_or_else(default_dictionary_path),
        status,
    ))
}

pub(crate) fn read_bounded_regular_text(path: &Path, max_bytes: u64) -> io::Result<String> {
    let meta = fs::symlink_metadata(path)?;
    if meta.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("input file must not be a symlink: {}", path.display()),
        ));
    }
    if !meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("input path is not a regular file: {}", path.display()),
        ));
    }
    if meta.len() > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "input file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    let file = fs::File::open(path)?;
    let open_meta = file.metadata()?;
    if !open_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("input path is not a regular file: {}", path.display()),
        ));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if (meta.dev(), meta.ino()) != (open_meta.dev(), open_meta.ino()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("input file changed during open: {}", path.display()),
            ));
        }
    }
    if open_meta.len() > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "input file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    let mut bytes = Vec::new();
    file.take(max_bytes.saturating_add(1))
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!(
                "input file exceeds maximum size ({max_bytes} bytes): {}",
                path.display()
            ),
        ));
    }
    String::from_utf8(bytes).map_err(|err| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            format!("input file is not valid UTF-8: {err}"),
        )
    })
}

fn run_import_words(
    input_path: &Path,
    dict_path: &Path,
    status: EntryStatus,
) -> io::Result<(usize, usize)> {
    let txt = read_bounded_regular_text(input_path, MAX_DICTIONARY_BYTES)?;
    let mut store = match DictionaryStore::load_json(dict_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let imported = store.import_corrections_txt(&txt, status);
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(dict_path)?;
    Ok((imported, store.entries().len()))
}

fn format_import_words_json(imported: usize, total_entries: usize, status: EntryStatus) -> String {
    format!(
        "{{\"imported\":{imported},\"total_entries\":{total_entries},\"status\":\"{}\"}}",
        entry_status_str(status)
    )
}

struct AddWordArgs {
    written: String,
    spoken: Vec<String>,
    id: Option<String>,
    dict_path: PathBuf,
    status: EntryStatus,
    case_sensitive: bool,
    whole_word: bool,
    enabled: bool,
}

pub(crate) fn assign_unique_flag(slot: &mut bool, flag: &str) -> io::Result<()> {
    if *slot {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("duplicate `{flag}` flag"),
        ));
    }
    *slot = true;
    Ok(())
}

fn push_spoken_variant(spoken: &mut Vec<String>, raw: &str) -> io::Result<()> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "spoken variant must not be empty",
        ));
    }
    if trimmed.starts_with('-') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{raw}` for `--spoken`"),
        ));
    }
    if trimmed.chars().any(char::is_control) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "spoken variant must not contain control characters",
        ));
    }
    spoken.push(trimmed.to_string());
    Ok(())
}

fn parse_explicit_word_id(val: &str) -> io::Result<String> {
    if val.is_empty()
        || val != val.trim()
        || val.starts_with('-')
        || val.chars().any(char::is_control)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "word ID must not be empty, start with `-`, or contain control characters or surrounding whitespace",
        ));
    }
    Ok(val.to_string())
}

fn parse_add_word_cli_args(args: &[String]) -> io::Result<AddWordArgs> {
    let mut written: Option<String> = None;
    let mut spoken: Vec<String> = Vec::new();
    let mut id: Option<String> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut staged = false;
    let mut case_sensitive = false;
    let mut substring = false;
    let mut disabled = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg == "--spoken" {
            let val = next_flag_value(args, i, "--spoken")?;
            push_spoken_variant(&mut spoken, val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--spoken=") {
            push_spoken_variant(&mut spoken, val)?;
            i += 1;
        } else if arg == "--id" {
            let val = next_flag_value(args, i, "--id")?;
            assign_unique_value(&mut id, "--id", parse_explicit_word_id(val)?)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--id=") {
            assign_unique_value(&mut id, "--id", parse_explicit_word_id(val)?)?;
            i += 1;
        } else if arg == "--staged" {
            assign_unique_flag(&mut staged, "--staged")?;
            i += 1;
        } else if arg == "--case-sensitive" {
            assign_unique_flag(&mut case_sensitive, "--case-sensitive")?;
            i += 1;
        } else if arg == "--substring" {
            assign_unique_flag(&mut substring, "--substring")?;
            i += 1;
        } else if arg == "--disabled" {
            assign_unique_flag(&mut disabled, "--disabled")?;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if written.is_none() {
            let trimmed = arg.trim();
            if trimmed.is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "written word must not be empty",
                ));
            }
            if trimmed.chars().any(char::is_control) {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "written word must not contain control characters",
                ));
            }
            written = Some(trimmed.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let written = written.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing written word for `--add-word`",
        )
    })?;
    let mut deduped_spoken: Vec<String> = Vec::with_capacity(spoken.len().max(1));
    for variant in spoken {
        let duplicate = if case_sensitive {
            deduped_spoken.iter().any(|existing| existing == &variant)
        } else {
            deduped_spoken
                .iter()
                .any(|existing| existing.eq_ignore_ascii_case(&variant))
        };
        if !duplicate {
            deduped_spoken.push(variant);
        }
    }
    if deduped_spoken.is_empty() {
        deduped_spoken.push(written.clone());
    }
    let status = if staged {
        EntryStatus::Staged
    } else {
        EntryStatus::Active
    };
    Ok(AddWordArgs {
        written,
        spoken: deduped_spoken,
        id,
        dict_path: dict_path.unwrap_or_else(default_dictionary_path),
        status,
        case_sensitive,
        whole_word: !substring,
        enabled: !disabled,
    })
}

fn next_unique_entry_id(entries: &[DictionaryEntry], written: &str) -> io::Result<String> {
    let slug: String = written
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(16)
        .map(|c| c.to_ascii_lowercase())
        .collect();
    let prefix = if slug.is_empty() { "entry" } else { &slug };
    let mut seq = 1u64;
    loop {
        let candidate = format!("{prefix}-{seq}");
        if !entries.iter().any(|entry| entry.id == candidate) {
            return Ok(candidate);
        }
        seq = seq.checked_add(1).ok_or_else(|| {
            io::Error::other(format!(
                "exhausted dictionary entry IDs for prefix `{prefix}`"
            ))
        })?;
    }
}

fn run_add_word(spec: AddWordArgs) -> io::Result<(DictionaryEntry, usize)> {
    let mut store = match DictionaryStore::load_json(&spec.dict_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let id = match spec.id {
        Some(explicit_id) => {
            if store.entries().iter().any(|entry| entry.id == explicit_id) {
                return Err(io::Error::new(
                    io::ErrorKind::AlreadyExists,
                    format!("dictionary entry with id `{explicit_id}` already exists"),
                ));
            }
            explicit_id
        }
        None => next_unique_entry_id(store.entries(), &spec.written)?,
    };
    let source = if spec.status == EntryStatus::Staged {
        EntrySource::Suggested
    } else {
        EntrySource::Manual
    };
    let entry = DictionaryEntry {
        id,
        spoken: spec.spoken,
        written: spec.written,
        case_sensitive: spec.case_sensitive,
        whole_word: spec.whole_word,
        enabled: spec.enabled,
        status: spec.status,
        source,
    };
    store.add_entry(entry.clone());
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(&spec.dict_path)?;
    Ok((entry, store.entries().len()))
}

fn format_add_word_json(entry: &DictionaryEntry, total_entries: usize) -> String {
    format!(
        "{{\"added_id\":\"{}\",\"written\":\"{}\",\"status\":\"{}\",\"enabled\":{},\"total_entries\":{total_entries}}}",
        escape_json(&entry.id),
        escape_json(&entry.written),
        entry_status_str(entry.status),
        entry.enabled,
    )
}

fn format_update_word_json(entry: &DictionaryEntry, active_rules: usize) -> String {
    format!(
        "{{\"entry\":{},\"active_rules\":{active_rules}}}",
        format_word_entry_json(entry)
    )
}

struct UpdateWordArgs {
    id: String,
    written: Option<String>,
    spoken: Vec<String>,
    case_sensitive: Option<bool>,
    whole_word: Option<bool>,
    dict_path: PathBuf,
}

fn parse_update_word_cli_args(args: &[String]) -> io::Result<UpdateWordArgs> {
    let mut word_id: Option<String> = None;
    let mut written: Option<String> = None;
    let mut spoken: Vec<String> = Vec::new();
    let mut case_sensitive: Option<bool> = None;
    let mut whole_word: Option<bool> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
            i += 1;
        } else if !after_double_dash && arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--dictionary="))
            .flatten()
        {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if !after_double_dash && arg == "--written" {
            let val = next_flag_value(args, i, "--written")?;
            assign_unique_value(&mut written, "--written", val.to_string())?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--written="))
            .flatten()
        {
            assign_unique_value(&mut written, "--written", val.to_string())?;
            i += 1;
        } else if !after_double_dash && arg == "--spoken" {
            let val = next_flag_value(args, i, "--spoken")?;
            push_spoken_variant(&mut spoken, val)?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--spoken="))
            .flatten()
        {
            push_spoken_variant(&mut spoken, val)?;
            i += 1;
        } else if !after_double_dash && arg == "--case-sensitive" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--case-sensitive requires a boolean value (true or false)",
                )
            })?;
            parse_bool_filter_flag(&mut case_sensitive, "--case-sensitive", val)?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--case-sensitive="))
            .flatten()
        {
            parse_bool_filter_flag(&mut case_sensitive, "--case-sensitive", val)?;
            i += 1;
        } else if !after_double_dash && arg == "--whole-word" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--whole-word requires a boolean value (true or false)",
                )
            })?;
            parse_bool_filter_flag(&mut whole_word, "--whole-word", val)?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--whole-word="))
            .flatten()
        {
            parse_bool_filter_flag(&mut whole_word, "--whole-word", val)?;
            i += 1;
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if word_id.is_none() {
            if arg.is_empty() || arg != arg.trim() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "word ID must not be empty or have surrounding whitespace",
                ));
            }
            word_id = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let id = word_id.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing word ID for `--update-word`",
        )
    })?;
    if written.is_none() && spoken.is_empty() && case_sensitive.is_none() && whole_word.is_none() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "`--update-word` requires at least one of `--written`, `--spoken`, `--case-sensitive`, or `--whole-word`",
        ));
    }

    Ok(UpdateWordArgs {
        id,
        written,
        spoken,
        case_sensitive,
        whole_word,
        dict_path: dict_path.unwrap_or_else(default_dictionary_path),
    })
}

fn run_update_word(spec: UpdateWordArgs) -> io::Result<(DictionaryEntry, usize)> {
    let mut store = DictionaryStore::load_json(&spec.dict_path)?;
    let existing = store
        .entries()
        .iter()
        .find(|e| e.id == spec.id)
        .cloned()
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                format!("dictionary entry not found: {}", spec.id),
            )
        })?;
    let next_written = spec.written.unwrap_or(existing.written);
    let next_spoken = if spec.spoken.is_empty() {
        existing.spoken
    } else {
        spec.spoken
    };
    let next_case_sensitive = spec.case_sensitive.unwrap_or(existing.case_sensitive);
    let next_whole_word = spec.whole_word.unwrap_or(existing.whole_word);

    let updated = store.update_entry(
        &spec.id,
        next_spoken,
        next_written,
        next_case_sensitive,
        next_whole_word,
    )?;
    let compiled = CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(&spec.dict_path)?;
    Ok((updated, compiled.rule_count()))
}

fn parse_word_id_cli_args(args: &[String], cmd_name: &str) -> io::Result<(String, PathBuf)> {
    let mut word_id: Option<String> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if word_id.is_none() {
            if arg.is_empty() || arg != arg.trim() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "word ID must not be empty or have surrounding whitespace",
                ));
            }
            word_id = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }
    let id = word_id.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("missing word ID for `{cmd_name}`"),
        )
    })?;
    Ok((id, dict_path.unwrap_or_else(default_dictionary_path)))
}

fn run_approve_word(id: &str, dict_path: &Path) -> io::Result<usize> {
    let mut store = DictionaryStore::load_json(dict_path)?;
    if !store.approve(id) {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("no staged dictionary entry with id `{id}`"),
        ));
    }
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(dict_path)?;
    Ok(store.entries().len())
}

fn run_reject_word(id: &str, dict_path: &Path) -> io::Result<usize> {
    let mut store = DictionaryStore::load_json(dict_path)?;
    if !store.reject(id) {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("no staged dictionary entry with id `{id}`"),
        ));
    }
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(dict_path)?;
    Ok(store.entries().len())
}

fn run_set_word_enabled(id: &str, dict_path: &Path, enabled: bool) -> io::Result<usize> {
    let mut store = DictionaryStore::load_json(dict_path)?;
    if !store.set_enabled(id, enabled) {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("no dictionary entry with id `{id}`"),
        ));
    }
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(dict_path)?;
    Ok(store.entries().len())
}

fn format_word_toggle_json(
    id_field: &str,
    id: &str,
    enabled: bool,
    total_entries: usize,
) -> String {
    format!(
        "{{\"{id_field}\":\"{}\",\"enabled\":{enabled},\"total_entries\":{total_entries}}}",
        escape_json(id)
    )
}

fn run_remove_word(id: &str, dict_path: &Path) -> io::Result<usize> {
    let mut store = DictionaryStore::load_json(dict_path)?;
    if !store.remove(id) {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            format!("no dictionary entry with id `{id}`"),
        ));
    }
    CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    store.save_atomic_json(dict_path)?;
    Ok(store.entries().len())
}

fn format_word_review_json(id_field: &str, id: &str, total_entries: usize) -> String {
    format!(
        "{{\"{id_field}\":\"{}\",\"total_entries\":{total_entries}}}",
        escape_json(id)
    )
}

struct BatchApproveWordsReport {
    approved_ids: Vec<String>,
    active_count: usize,
    staged_count: usize,
    active_rules: usize,
}

struct BatchRejectWordsReport {
    rejected_ids: Vec<String>,
    active_count: usize,
    staged_count: usize,
}

fn run_approve_all_words(dict_path: Option<&Path>) -> io::Result<BatchApproveWordsReport> {
    let path = dict_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_dictionary_path);
    let mut store = DictionaryStore::load_json(&path)?;
    let approved_ids = store.approve_all_staged();
    let compiled = CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    if !approved_ids.is_empty() {
        store.save_atomic_json(&path)?;
    }
    let active_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .count();
    let staged_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Staged)
        .count();
    Ok(BatchApproveWordsReport {
        approved_ids,
        active_count,
        staged_count,
        active_rules: compiled.rule_count(),
    })
}

fn run_reject_all_words(dict_path: Option<&Path>) -> io::Result<BatchRejectWordsReport> {
    let path = dict_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_dictionary_path);
    let mut store = DictionaryStore::load_json(&path)?;
    let rejected_ids = store.reject_all_staged();
    if !rejected_ids.is_empty() {
        store.save_atomic_json(&path)?;
    }
    let active_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .count();
    let staged_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Staged)
        .count();
    Ok(BatchRejectWordsReport {
        rejected_ids,
        active_count,
        staged_count,
    })
}

struct BatchToggleWordsReport {
    updated_ids: Vec<String>,
    enabled: bool,
    active_count: usize,
    staged_count: usize,
    active_rules: usize,
}

fn run_set_all_words_enabled(
    dict_path: Option<&Path>,
    enabled: bool,
) -> io::Result<BatchToggleWordsReport> {
    let path = dict_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_dictionary_path);
    let mut store = match DictionaryStore::load_json(&path) {
        Ok(loaded) => loaded,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let updated_ids = store.set_all_active_enabled(enabled);
    let compiled = CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    if !updated_ids.is_empty() {
        store.save_atomic_json(&path)?;
    }
    let active_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .count();
    let staged_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Staged)
        .count();
    Ok(BatchToggleWordsReport {
        updated_ids,
        enabled,
        active_count,
        staged_count,
        active_rules: compiled.rule_count(),
    })
}

fn format_batch_toggle_words_json(report: &BatchToggleWordsReport) -> String {
    format!(
        "{{\"updated_ids\":{},\"updated_count\":{},\"enabled\":{},\"active_count\":{},\"staged_count\":{},\"active_rules\":{}}}",
        format_json_string_array(&report.updated_ids),
        report.updated_ids.len(),
        report.enabled,
        report.active_count,
        report.staged_count,
        report.active_rules
    )
}

struct ClearWordsArgs {
    status: Option<EntryStatus>,
    enabled: Option<bool>,
    dict_path: PathBuf,
}

struct ClearWordsReport {
    removed_ids: Vec<String>,
    active_count: usize,
    staged_count: usize,
    remaining_count: usize,
    active_rules: usize,
}

fn parse_clear_words_cli_args(args: &[String]) -> io::Result<ClearWordsArgs> {
    let mut status: Option<EntryStatus> = None;
    let mut enabled: Option<bool> = None;
    let mut dict_path: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--status" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--status requires a value (active or staged)",
                )
            })?;
            parse_word_status_flag(&mut status, val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--status=") {
            parse_word_status_flag(&mut status, val)?;
            i += 1;
        } else if arg == "--enabled" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--enabled requires a boolean value (true or false)",
                )
            })?;
            parse_bool_filter_flag(&mut enabled, "--enabled", val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--enabled=") {
            parse_bool_filter_flag(&mut enabled, "--enabled", val)?;
            i += 1;
        } else if arg == "--dictionary" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--dictionary requires a path value",
                )
            })?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown flag `{arg}` for `--clear-words`"),
            ));
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected positional argument `{arg}` for `--clear-words`"),
            ));
        }
    }

    Ok(ClearWordsArgs {
        status,
        enabled,
        dict_path: dict_path.unwrap_or_else(default_dictionary_path),
    })
}

fn run_clear_words(args: &ClearWordsArgs) -> io::Result<ClearWordsReport> {
    let mut store = match DictionaryStore::load_json(&args.dict_path) {
        Ok(loaded) => loaded,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let removed_ids = store.clear_entries(args.status, args.enabled);
    let compiled = CompiledDictionary::compile(store.entries())
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    if !removed_ids.is_empty() {
        store.save_atomic_json(&args.dict_path)?;
    }
    let active_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Active)
        .count();
    let staged_count = store
        .entries()
        .iter()
        .filter(|e| e.status == EntryStatus::Staged)
        .count();
    Ok(ClearWordsReport {
        removed_ids,
        active_count,
        staged_count,
        remaining_count: store.entries().len(),
        active_rules: compiled.rule_count(),
    })
}

fn format_clear_words_json(report: &ClearWordsReport) -> String {
    format!(
        "{{\"removed_ids\":{},\"removed_count\":{},\"active_count\":{},\"staged_count\":{},\"remaining_count\":{},\"active_rules\":{}}}",
        format_json_string_array(&report.removed_ids),
        report.removed_ids.len(),
        report.active_count,
        report.staged_count,
        report.remaining_count,
        report.active_rules
    )
}

fn format_json_string_array(items: &[String]) -> String {
    let quoted: Vec<String> = items
        .iter()
        .map(|s| format!("\"{}\"", escape_json(s)))
        .collect();
    format!("[{}]", quoted.join(","))
}

fn format_batch_approve_words_json(report: &BatchApproveWordsReport) -> String {
    format!(
        "{{\"approved_ids\":{},\"approved_count\":{},\"active_count\":{},\"staged_count\":{},\"active_rules\":{}}}",
        format_json_string_array(&report.approved_ids),
        report.approved_ids.len(),
        report.active_count,
        report.staged_count,
        report.active_rules,
    )
}

fn format_batch_reject_words_json(report: &BatchRejectWordsReport) -> String {
    format!(
        "{{\"rejected_ids\":{},\"rejected_count\":{},\"active_count\":{},\"staged_count\":{}}}",
        format_json_string_array(&report.rejected_ids),
        report.rejected_ids.len(),
        report.active_count,
        report.staged_count,
    )
}

#[derive(Debug)]
struct SearchWordsArgs {
    query: String,
    status: Option<EntryStatus>,
    enabled: Option<bool>,
    limit: Option<usize>,
    dict_path: PathBuf,
}

fn parse_word_status_flag(slot: &mut Option<EntryStatus>, val: &str) -> io::Result<()> {
    let parsed = match val.trim().to_ascii_lowercase().as_str() {
        "active" => EntryStatus::Active,
        "staged" => EntryStatus::Staged,
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid `--status` value {val:?} (expected active or staged)"),
            ));
        }
    };
    assign_unique_value(slot, "--status", parsed)
}

pub(crate) fn parse_bool_filter_flag(
    slot: &mut Option<bool>,
    flag: &str,
    val: &str,
) -> io::Result<()> {
    let parsed = match val.trim().to_ascii_lowercase().as_str() {
        "true" => true,
        "false" => false,
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("invalid `{flag}` value {val:?} (expected true or false)"),
            ));
        }
    };
    assign_unique_value(slot, flag, parsed)
}

fn parse_search_words_cli_args(args: &[String]) -> io::Result<SearchWordsArgs> {
    let mut query: Option<String> = None;
    let mut status: Option<EntryStatus> = None;
    let mut enabled: Option<bool> = None;
    let mut limit: Option<usize> = None;
    let mut dict_path: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--query" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--query requires a search string value",
                )
            })?;
            assign_unique_value(&mut query, "--query", val.to_string())?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--query=") {
            assign_unique_value(&mut query, "--query", val.to_string())?;
            i += 1;
        } else if arg == "--status" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--status requires a value (active or staged)",
                )
            })?;
            parse_word_status_flag(&mut status, val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--status=") {
            parse_word_status_flag(&mut status, val)?;
            i += 1;
        } else if arg == "--enabled" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--enabled requires a boolean value (true or false)",
                )
            })?;
            parse_bool_filter_flag(&mut enabled, "--enabled", val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--enabled=") {
            parse_bool_filter_flag(&mut enabled, "--enabled", val)?;
            i += 1;
        } else if arg == "--limit" {
            let val = args.get(i + 1).map(String::as_str).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "--limit requires a non-negative integer",
                )
            })?;
            parse_limit_flag(&mut limit, val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--limit=") {
            parse_limit_flag(&mut limit, val)?;
            i += 1;
        } else if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected positional argument `{arg}`"),
            ));
        }
    }

    Ok(SearchWordsArgs {
        query: query.unwrap_or_default(),
        status,
        enabled,
        limit,
        dict_path: dict_path.unwrap_or_else(default_dictionary_path),
    })
}

fn run_search_words(spec: SearchWordsArgs) -> io::Result<Vec<DictionaryEntry>> {
    let store = match DictionaryStore::load_json(&spec.dict_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    Ok(store
        .search_entries(&spec.query, spec.status, spec.enabled, spec.limit)
        .into_iter()
        .cloned()
        .collect())
}

#[derive(Debug)]
struct RecordEditArgs {
    dictated: String,
    edited: String,
    dict_path: PathBuf,
    dry_run: bool,
}

#[derive(Debug)]
struct RecordEditReport {
    dry_run: bool,
    staged_ids: Vec<String>,
    suggestions: Vec<EditSuggestion>,
}

fn assign_non_empty_text_flag(slot: &mut Option<String>, flag: &str, val: &str) -> io::Result<()> {
    if val.trim().is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("`{flag}` must not be empty"),
        ));
    }
    assign_unique_value(slot, flag, val.to_string())
}

fn parse_record_edit_cli_args(args: &[String]) -> io::Result<RecordEditArgs> {
    let mut dictated: Option<String> = None;
    let mut edited: Option<String> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut dry_run = false;

    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--dictated" {
            let val = next_flag_value(args, i, "--dictated")?;
            assign_non_empty_text_flag(&mut dictated, "--dictated", val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictated=") {
            assign_non_empty_text_flag(&mut dictated, "--dictated", val)?;
            i += 1;
        } else if arg == "--edited" {
            let val = next_flag_value(args, i, "--edited")?;
            assign_non_empty_text_flag(&mut edited, "--edited", val)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--edited=") {
            assign_non_empty_text_flag(&mut edited, "--edited", val)?;
            i += 1;
        } else if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg == "--dry-run" {
            if dry_run {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "duplicate `--dry-run` flag",
                ));
            }
            dry_run = true;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected positional argument `{arg}`"),
            ));
        }
    }

    let dictated = dictated.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing required `--dictated` flag for `--record-edit`",
        )
    })?;
    let edited = edited.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing required `--edited` flag for `--record-edit`",
        )
    })?;

    Ok(RecordEditArgs {
        dictated,
        edited,
        dict_path: dict_path.unwrap_or_else(default_dictionary_path),
        dry_run,
    })
}

fn run_record_edit(spec: RecordEditArgs) -> io::Result<RecordEditReport> {
    let mut store = match DictionaryStore::load_json(&spec.dict_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let suggestions = store.preview_suggestions_from_edit(&spec.dictated, &spec.edited);
    if spec.dry_run || suggestions.is_empty() {
        return Ok(RecordEditReport {
            dry_run: spec.dry_run,
            staged_ids: Vec::new(),
            suggestions,
        });
    }
    let staged_ids = store.stage_suggestions(suggestions.clone());
    if !staged_ids.is_empty() {
        CompiledDictionary::compile(store.entries())
            .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
        store.save_atomic_json(&spec.dict_path)?;
    }
    Ok(RecordEditReport {
        dry_run: false,
        staged_ids,
        suggestions,
    })
}

fn format_record_edit_json(report: &RecordEditReport) -> String {
    let mut out = String::from("{\"dry_run\":");
    out.push_str(if report.dry_run { "true" } else { "false" });
    out.push_str(",\"staged_ids\":[");
    for (idx, id) in report.staged_ids.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        out.push('"');
        out.push_str(&escape_json(id));
        out.push('"');
    }
    out.push_str("],\"suggestions\":[");
    for (idx, item) in report.suggestions.iter().enumerate() {
        if idx > 0 {
            out.push(',');
        }
        out.push_str("{\"spoken\":\"");
        out.push_str(&escape_json(&item.spoken));
        out.push_str("\",\"written\":\"");
        out.push_str(&escape_json(&item.written));
        out.push_str("\"}");
    }
    out.push_str("]}");
    out
}

#[derive(Debug, Default)]
struct SettingsUpdate {
    engine: Option<AsrEngineChoice>,
    cleanup_opt_in: Option<bool>,
    max_delivered: Option<usize>,
    max_failed: Option<usize>,
    max_total_wav_bytes: Option<Option<u64>>,
    add_verbatim_apps: Vec<String>,
    remove_verbatim_apps: Vec<String>,
}

impl SettingsUpdate {
    fn is_empty(&self) -> bool {
        self.engine.is_none()
            && self.cleanup_opt_in.is_none()
            && self.max_delivered.is_none()
            && self.max_failed.is_none()
            && self.max_total_wav_bytes.is_none()
            && self.add_verbatim_apps.is_empty()
            && self.remove_verbatim_apps.is_empty()
    }
}

fn parse_verbatim_app_flag(flag: &str, val: &str) -> io::Result<String> {
    normalize_app_id_token(val).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid app id {val:?} for `{flag}`"),
        )
    })
}

pub(crate) fn assign_unique_value<T>(slot: &mut Option<T>, flag: &str, value: T) -> io::Result<()> {
    if slot.is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("duplicate `{flag}` flag"),
        ));
    }
    *slot = Some(value);
    Ok(())
}

fn next_flag_value<'a>(args: &'a [String], i: usize, flag: &str) -> io::Result<&'a str> {
    args.get(i + 1).map(String::as_str).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("missing value for `{flag}`"),
        )
    })
}

fn parse_engine_choice(val: &str) -> io::Result<AsrEngineChoice> {
    match val {
        "parakeet-v2" => Ok(AsrEngineChoice::ParakeetV2),
        "cohere-2-nano" => Ok(AsrEngineChoice::CohereTranscribe2Nano),
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!(
                "invalid value `{val}` for `--engine` (expected `parakeet-v2` or `cohere-2-nano`)"
            ),
        )),
    }
}

fn parse_bool_flag(flag: &str, val: &str) -> io::Result<bool> {
    match val {
        "true" => Ok(true),
        "false" => Ok(false),
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}` (expected `true` or `false`)"),
        )),
    }
}

fn parse_usize_flag(flag: &str, val: &str) -> io::Result<usize> {
    if val.is_empty() || !val.bytes().all(|b| b.is_ascii_digit()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}`"),
        ));
    }
    val.parse::<usize>().map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}`"),
        )
    })
}

fn parse_opt_u64_flag(flag: &str, val: &str) -> io::Result<Option<u64>> {
    if val == "none" {
        return Ok(None);
    }
    if val.is_empty() || !val.bytes().all(|b| b.is_ascii_digit()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}` (expected non-negative integer or `none`)"),
        ));
    }
    val.parse::<u64>().map(Some).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{val}` for `{flag}` (expected non-negative integer or `none`)"),
        )
    })
}

fn parse_update_settings_cli_args(args: &[String]) -> io::Result<(PathBuf, SettingsUpdate)> {
    let mut settings_path: Option<PathBuf> = None;
    let mut update = SettingsUpdate::default();
    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--settings" {
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 1;
        } else if arg == "--engine" {
            let val = next_flag_value(args, i, "--engine")?;
            assign_unique_value(&mut update.engine, "--engine", parse_engine_choice(val)?)?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--engine=") {
            assign_unique_value(&mut update.engine, "--engine", parse_engine_choice(val)?)?;
            i += 1;
        } else if arg == "--cleanup" {
            let val = next_flag_value(args, i, "--cleanup")?;
            assign_unique_value(
                &mut update.cleanup_opt_in,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--cleanup=") {
            assign_unique_value(
                &mut update.cleanup_opt_in,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 1;
        } else if arg == "--max-delivered" {
            let val = next_flag_value(args, i, "--max-delivered")?;
            assign_unique_value(
                &mut update.max_delivered,
                "--max-delivered",
                parse_usize_flag("--max-delivered", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--max-delivered=") {
            assign_unique_value(
                &mut update.max_delivered,
                "--max-delivered",
                parse_usize_flag("--max-delivered", val)?,
            )?;
            i += 1;
        } else if arg == "--max-failed" {
            let val = next_flag_value(args, i, "--max-failed")?;
            assign_unique_value(
                &mut update.max_failed,
                "--max-failed",
                parse_usize_flag("--max-failed", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--max-failed=") {
            assign_unique_value(
                &mut update.max_failed,
                "--max-failed",
                parse_usize_flag("--max-failed", val)?,
            )?;
            i += 1;
        } else if arg == "--max-wav-bytes" {
            let val = next_flag_value(args, i, "--max-wav-bytes")?;
            assign_unique_value(
                &mut update.max_total_wav_bytes,
                "--max-wav-bytes",
                parse_opt_u64_flag("--max-wav-bytes", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--max-wav-bytes=") {
            assign_unique_value(
                &mut update.max_total_wav_bytes,
                "--max-wav-bytes",
                parse_opt_u64_flag("--max-wav-bytes", val)?,
            )?;
            i += 1;
        } else if arg == "--add-verbatim-app" {
            let val = next_flag_value(args, i, "--add-verbatim-app")?;
            update
                .add_verbatim_apps
                .push(parse_verbatim_app_flag("--add-verbatim-app", val)?);
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--add-verbatim-app=") {
            update
                .add_verbatim_apps
                .push(parse_verbatim_app_flag("--add-verbatim-app", val)?);
            i += 1;
        } else if arg == "--remove-verbatim-app" {
            let val = next_flag_value(args, i, "--remove-verbatim-app")?;
            update
                .remove_verbatim_apps
                .push(parse_verbatim_app_flag("--remove-verbatim-app", val)?);
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--remove-verbatim-app=") {
            update
                .remove_verbatim_apps
                .push(parse_verbatim_app_flag("--remove-verbatim-app", val)?);
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected argument `{arg}`"),
            ));
        }
    }
    if update.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "--update-settings requires at least one setting flag (--engine, --cleanup, --max-delivered, --max-failed, or --max-wav-bytes)",
        ));
    }
    Ok((settings_path.unwrap_or_else(default_settings_path), update))
}

fn run_update_settings(settings_path: &Path, update: SettingsUpdate) -> io::Result<SettingsModel> {
    let mut settings = SettingsModel::load_or_default(settings_path)?;
    if let Some(engine) = update.engine {
        settings.set_engine(engine);
    }
    if let Some(cleanup) = update.cleanup_opt_in {
        settings.set_cleanup_opt_in(cleanup);
    }
    let mut retention = settings.retention;
    let mut retention_changed = false;
    if let Some(max_delivered) = update.max_delivered {
        retention.max_delivered = max_delivered;
        retention_changed = true;
    }
    if let Some(max_failed) = update.max_failed {
        retention.max_failed = max_failed;
        retention_changed = true;
    }
    if let Some(max_total_wav_bytes) = update.max_total_wav_bytes {
        retention.max_total_wav_bytes = max_total_wav_bytes;
        retention_changed = true;
    }
    if retention_changed {
        settings.set_retention(retention);
    }
    for app_id in &update.add_verbatim_apps {
        let _ = settings.add_verbatim_app(app_id);
    }
    for app_id in &update.remove_verbatim_apps {
        let _ = settings.remove_verbatim_app(app_id);
    }
    settings.save_atomic(settings_path)?;
    Ok(settings)
}

fn run_reset_settings(settings_path: Option<&Path>) -> io::Result<(bool, SettingsModel)> {
    let path = settings_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_settings_path);
    let mut settings = SettingsModel::load_or_default(&path)?;
    let reset = settings.reset_to_defaults();
    if reset {
        settings.save_atomic(&path)?;
    }
    Ok((reset, settings))
}

fn format_reset_settings_json(reset: bool, settings: &SettingsModel) -> String {
    format!(
        "{{\"reset\":{reset},\"settings\":{}}}",
        format_settings_json(settings)
    )
}

fn run_clear_verbatim_apps(
    settings_path: Option<&Path>,
) -> io::Result<(Vec<String>, SettingsModel)> {
    let path = settings_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_settings_path);
    let mut settings = SettingsModel::load_or_default(&path)?;
    let removed = settings.clear_verbatim_apps();
    if !removed.is_empty() {
        settings.save_atomic(&path)?;
    }
    Ok((removed, settings))
}

fn format_clear_verbatim_apps_json(removed: &[String], settings: &SettingsModel) -> String {
    let mut removed_json = String::from("[");
    for (idx, app) in removed.iter().enumerate() {
        if idx > 0 {
            removed_json.push(',');
        }
        removed_json.push('"');
        removed_json.push_str(&escape_json(app));
        removed_json.push('"');
    }
    removed_json.push(']');
    let removed_count = removed.len();
    let remaining_count = settings.verbatim_apps.len();
    format!(
        "{{\"removed_apps\":{removed_json},\"removed_count\":{removed_count},\"remaining_count\":{remaining_count},\"settings\":{}}}",
        format_settings_json(settings)
    )
}

fn run_list_verbatim_apps(settings_path: Option<&Path>) -> io::Result<VerbatimAppsInventory> {
    let path = match settings_path {
        Some(p) => p.to_path_buf(),
        None => default_settings_path(),
    };
    let settings = SettingsModel::load_or_default(&path)?;
    Ok(settings.verbatim_apps_inventory())
}

#[must_use]
fn format_verbatim_apps_inventory_json(inventory: &VerbatimAppsInventory) -> String {
    let VerbatimAppsInventory {
        builtin_desktop_app_ids,
        builtin_android_packages,
        builtin_title_phrases,
        builtin_title_exact_segments,
        custom_verbatim_apps,
        total_builtin_rules,
        total_custom_apps,
        max_custom_apps,
    } = inventory;
    let desktop: Vec<String> = builtin_desktop_app_ids
        .iter()
        .map(|s| (*s).to_string())
        .collect();
    let android: Vec<String> = builtin_android_packages
        .iter()
        .map(|s| (*s).to_string())
        .collect();
    let phrases: Vec<String> = builtin_title_phrases
        .iter()
        .map(|s| (*s).to_string())
        .collect();
    let exact: Vec<String> = builtin_title_exact_segments
        .iter()
        .map(|s| (*s).to_string())
        .collect();
    format!(
        "{{\"builtin_desktop_app_ids\":{},\"builtin_android_packages\":{},\"builtin_title_phrases\":{},\"builtin_title_exact_segments\":{},\"custom_verbatim_apps\":{},\"total_builtin_rules\":{},\"total_custom_apps\":{},\"max_custom_apps\":{}}}",
        format_json_string_array(&desktop),
        format_json_string_array(&android),
        format_json_string_array(&phrases),
        format_json_string_array(&exact),
        format_json_string_array(custom_verbatim_apps),
        total_builtin_rules,
        total_custom_apps,
        max_custom_apps
    )
}

fn run_export_verbatim_apps(settings_path: Option<&Path>) -> io::Result<String> {
    let path = match settings_path {
        Some(p) => p.to_path_buf(),
        None => default_settings_path(),
    };
    let settings = SettingsModel::load_or_default(&path)?;
    Ok(settings.export_verbatim_apps_txt())
}

fn parse_import_verbatim_apps_args(args: &[String]) -> io::Result<(PathBuf, Option<PathBuf>)> {
    let mut input_path: Option<PathBuf> = None;
    let mut settings_path: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--settings" {
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 1;
        } else if arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if input_path.is_none() {
            if arg.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "input file path for `--import-verbatim-apps` must be non-empty",
                ));
            }
            input_path = Some(PathBuf::from(arg));
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let input_path = input_path.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing input file path for `--import-verbatim-apps`",
        )
    })?;
    Ok((input_path, settings_path))
}

fn run_import_verbatim_apps(
    input_path: &Path,
    settings_path: Option<&Path>,
) -> io::Result<VerbatimAppsImportReport> {
    let raw_txt = read_bounded_regular_text(input_path, MAX_VERBATIM_APPS_IMPORT_BYTES)?;
    let path = match settings_path {
        Some(p) => p.to_path_buf(),
        None => default_settings_path(),
    };
    let mut settings = SettingsModel::load_or_default(&path)?;
    let report = settings.import_verbatim_apps_txt(&raw_txt);
    if report.added > 0 {
        settings.save_atomic(&path)?;
    }
    Ok(report)
}

#[must_use]
fn format_import_verbatim_apps_json(report: &VerbatimAppsImportReport) -> String {
    let VerbatimAppsImportReport {
        added,
        skipped_duplicates,
        skipped_invalid,
        skipped_over_cap,
        total_custom_apps,
        max_custom_apps,
    } = report;
    format!(
        "{{\"added\":{added},\"skipped_duplicates\":{skipped_duplicates},\"skipped_invalid\":{skipped_invalid},\"skipped_over_cap\":{skipped_over_cap},\"total_custom_apps\":{total_custom_apps},\"max_custom_apps\":{max_custom_apps}}}"
    )
}

struct DoctorCliArgs {
    models_dir: Option<PathBuf>,
    settings_path: Option<PathBuf>,
    dictionary_path: Option<PathBuf>,
    snippets_path: Option<PathBuf>,
    takes_dir: Option<PathBuf>,
}

fn parse_doctor_cli_args(args: &[String]) -> io::Result<DoctorCliArgs> {
    let mut parsed = DoctorCliArgs {
        models_dir: None,
        settings_path: None,
        dictionary_path: None,
        snippets_path: None,
        takes_dir: None,
    };
    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--models-dir" {
            let val = next_flag_path(args, i, "--models-dir", "directory")?;
            assign_unique_path(&mut parsed.models_dir, "--models-dir", val, "directory")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--models-dir=") {
            assign_unique_path(&mut parsed.models_dir, "--models-dir", val, "directory")?;
            i += 1;
        } else if arg == "--settings" {
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut parsed.settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            assign_unique_path(&mut parsed.settings_path, "--settings", val, "file")?;
            i += 1;
        } else if arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut parsed.dictionary_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--dictionary=") {
            assign_unique_path(&mut parsed.dictionary_path, "--dictionary", val, "file")?;
            i += 1;
        } else if arg == "--snippets" {
            let val = next_flag_path(args, i, "--snippets", "file")?;
            assign_unique_path(&mut parsed.snippets_path, "--snippets", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--snippets=") {
            assign_unique_path(&mut parsed.snippets_path, "--snippets", val, "file")?;
            i += 1;
        } else if arg == "--takes-dir" {
            let val = next_flag_path(args, i, "--takes-dir", "directory")?;
            assign_unique_path(&mut parsed.takes_dir, "--takes-dir", val, "directory")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--takes-dir=") {
            assign_unique_path(&mut parsed.takes_dir, "--takes-dir", val, "directory")?;
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        }
    }
    Ok(parsed)
}

fn run_doctor(args: &DoctorCliArgs) -> io::Result<WorkspaceDiagnostics> {
    let models_dir = match args.models_dir.as_deref() {
        Some(p) => p.to_path_buf(),
        None => resolve_models_dir(&[]),
    };
    let settings_path = match args.settings_path.as_deref() {
        Some(p) => p.to_path_buf(),
        None => default_settings_path(),
    };
    let dict_path = match args.dictionary_path.as_deref() {
        Some(p) => p.to_path_buf(),
        None => default_dictionary_path(),
    };
    let snippets_path = match args.snippets_path.as_deref() {
        Some(p) => p.to_path_buf(),
        None => crate::cli_snippets::default_snippets_path(),
    };
    let takes_dir = match args.takes_dir.as_deref() {
        Some(p) => p.to_path_buf(),
        None => default_takes_dir(),
    };

    let engines = list_engine_availability(&models_dir);
    let settings = SettingsModel::load_or_default(&settings_path)?;
    let verbatim_apps = settings.verbatim_apps_inventory();
    let dict_store = match DictionaryStore::load_json(&dict_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    let dict_stats = dict_store.stats();
    let snip_store = match pellin_core::snippets::SnippetStore::load_json(&snippets_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            pellin_core::snippets::SnippetStore::new()
        }
        Err(err) => return Err(err),
    };
    let snip_stats = snip_store.stats();
    let take_stats = run_take_stats(&takes_dir)?;

    Ok(build_workspace_diagnostics(&WorkspaceDiagnosticsInput {
        selected_engine: settings.engine.to_core_engine(),
        engines: &engines,
        cleanup_opt_in: settings.cleanup_opt_in,
        verbatim_first: settings.verbatim_first(),
        attached_numbers_only: settings.attached_numbers_only(),
        verbatim_apps: &verbatim_apps,
        dictionary: &dict_stats,
        snippets: &snip_stats,
        takes: TakeDiagnosticsSummary {
            total_takes: take_stats.total_takes,
            orphaned_takes: take_stats.orphaned_takes,
            failed_takes: take_stats.failed_takes,
            total_take_bytes: take_stats.total_bytes(),
        },
    }))
}

#[must_use]
fn format_workspace_diagnostics_json(diag: &WorkspaceDiagnostics) -> String {
    let WorkspaceDiagnostics {
        ready_to_dictate,
        selected_engine,
        selected_engine_installed,
        installed_engines,
        total_engines,
        cleanup_opt_in,
        verbatim_first,
        attached_numbers_only,
        builtin_verbatim_rules,
        custom_verbatim_apps,
        total_word_entries,
        active_word_rules,
        staged_word_suggestions,
        total_snippets,
        active_snippet_patterns,
        total_takes,
        orphaned_takes,
        failed_takes,
        total_take_bytes,
    } = diag;
    format!(
        "{{\"ready_to_dictate\":{ready_to_dictate},\"selected_engine\":\"{selected_engine}\",\"selected_engine_installed\":{selected_engine_installed},\"installed_engines\":{installed_engines},\"total_engines\":{total_engines},\"cleanup_opt_in\":{cleanup_opt_in},\"verbatim_first\":{verbatim_first},\"attached_numbers_only\":{attached_numbers_only},\"builtin_verbatim_rules\":{builtin_verbatim_rules},\"custom_verbatim_apps\":{custom_verbatim_apps},\"total_word_entries\":{total_word_entries},\"active_word_rules\":{active_word_rules},\"staged_word_suggestions\":{staged_word_suggestions},\"total_snippets\":{total_snippets},\"active_snippet_patterns\":{active_snippet_patterns},\"total_takes\":{total_takes},\"orphaned_takes\":{orphaned_takes},\"failed_takes\":{failed_takes},\"total_take_bytes\":{total_take_bytes}}}"
    )
}

struct CheckTargetAppArgs {
    settings_path: Option<PathBuf>,
    app_id: Option<String>,
    window_title: Option<String>,
    cleanup_override: Option<bool>,
}

fn parse_check_target_app_args(args: &[String]) -> io::Result<CheckTargetAppArgs> {
    let mut parsed = CheckTargetAppArgs {
        settings_path: None,
        app_id: None,
        window_title: None,
        cleanup_override: None,
    };
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--settings" {
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut parsed.settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--settings=") {
            assign_unique_path(&mut parsed.settings_path, "--settings", val, "file")?;
            i += 1;
        } else if arg == "--app-id" {
            let val = next_flag_value(args, i, "--app-id")?;
            assign_unique_value(
                &mut parsed.app_id,
                "--app-id",
                parse_non_empty_text_flag("--app-id", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--app-id=") {
            assign_unique_value(
                &mut parsed.app_id,
                "--app-id",
                parse_non_empty_text_flag("--app-id", val)?,
            )?;
            i += 1;
        } else if arg == "--window-title" {
            let val = next_flag_value(args, i, "--window-title")?;
            assign_unique_value(
                &mut parsed.window_title,
                "--window-title",
                parse_non_empty_text_flag("--window-title", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--window-title=") {
            assign_unique_value(
                &mut parsed.window_title,
                "--window-title",
                parse_non_empty_text_flag("--window-title", val)?,
            )?;
            i += 1;
        } else if arg == "--cleanup" {
            let val = next_flag_value(args, i, "--cleanup")?;
            assign_unique_value(
                &mut parsed.cleanup_override,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--cleanup=") {
            assign_unique_value(
                &mut parsed.cleanup_override,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}` for `--check-target-app`"),
            ));
        }
    }
    if parsed.app_id.is_none() && parsed.window_title.is_none() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "`--check-target-app` requires at least one of `--app-id` or `--window-title`",
        ));
    }
    Ok(parsed)
}

fn run_check_target_app(
    args: &CheckTargetAppArgs,
) -> io::Result<(TargetAppPolicyEvaluation, SettingsModel)> {
    let path = args
        .settings_path
        .clone()
        .unwrap_or_else(default_settings_path);
    let settings = SettingsModel::load_or_default(&path)?;
    let cleanup_opt_in = args.cleanup_override.unwrap_or(settings.cleanup_opt_in);
    let target = TargetAppContext::desktop(args.app_id.as_deref(), args.window_title.as_deref());
    let eval = evaluate_target_app_policy(&target, &settings.verbatim_apps, cleanup_opt_in);
    Ok((eval, settings))
}

fn format_optional_json_str(value: Option<&str>) -> String {
    match value {
        Some(raw) => format!("\"{}\"", escape_json(raw)),
        None => "null".to_string(),
    }
}

fn format_target_app_policy_json(
    eval: &TargetAppPolicyEvaluation,
    settings: &SettingsModel,
) -> String {
    let normalized = format_optional_json_str(eval.normalized_app_id.as_deref());
    let matched_custom = format_optional_json_str(eval.matched_custom_verbatim_app.as_deref());
    format!(
        "{{\"app_class\":\"{}\",\"normalized_app_id\":{normalized},\"is_builtin_ai_app\":{},\"matched_custom_verbatim_app\":{matched_custom},\"verbatim_locked\":{},\"cleanup_opt_in\":{},\"effective_cleanup\":{},\"verbatim_first\":{},\"attached_numbers_only\":{}}}",
        eval.app_class.as_str(),
        eval.is_builtin_ai_app,
        eval.verbatim_locked,
        eval.cleanup_opt_in,
        eval.effective_cleanup,
        settings.verbatim_first(),
        settings.attached_numbers_only()
    )
}

struct PostprocessArgs {
    text: String,
    dict_path: Option<PathBuf>,
    snippets_path: Option<PathBuf>,
    settings_path: Option<PathBuf>,
    cleanup_override: Option<bool>,
    app_id: Option<String>,
    window_title: Option<String>,
}

struct PostprocessCliReport {
    text: String,
    cleanup_opt_in: bool,
    target_is_ai_app: bool,
    cleanup_applied: bool,
    active_rules: usize,
    active_snippets: Option<usize>,
}

fn parse_non_empty_text_flag(flag: &str, raw: &str) -> io::Result<String> {
    if raw.chars().any(char::is_control) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("`{flag}` must not contain control characters"),
        ));
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("`{flag}` must not be empty"),
        ));
    }
    if trimmed.starts_with('-') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid value `{raw}` for `{flag}`"),
        ));
    }
    Ok(trimmed.to_string())
}

fn parse_postprocess_cli_args_for(args: &[String], cmd: &str) -> io::Result<PostprocessArgs> {
    let mut text: Option<String> = None;
    let mut dict_path: Option<PathBuf> = None;
    let mut snippets_path: Option<PathBuf> = None;
    let mut settings_path: Option<PathBuf> = None;
    let mut cleanup_override: Option<bool> = None;
    let mut app_id: Option<String> = None;
    let mut window_title: Option<String> = None;
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
            i += 1;
        } else if !after_double_dash && arg == "--dictionary" {
            let val = next_flag_path(args, i, "--dictionary", "file")?;
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--dictionary="))
            .flatten()
        {
            assign_unique_path(&mut dict_path, "--dictionary", val, "file")?;
            i += 1;
        } else if !after_double_dash && arg == "--snippets" {
            let val = next_flag_path(args, i, "--snippets", "file")?;
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--snippets="))
            .flatten()
        {
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
            i += 1;
        } else if !after_double_dash && arg == "--settings" {
            let val = next_flag_path(args, i, "--settings", "file")?;
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--settings="))
            .flatten()
        {
            assign_unique_path(&mut settings_path, "--settings", val, "file")?;
            i += 1;
        } else if !after_double_dash && arg == "--cleanup" {
            let val = next_flag_value(args, i, "--cleanup")?;
            assign_unique_value(
                &mut cleanup_override,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--cleanup="))
            .flatten()
        {
            assign_unique_value(
                &mut cleanup_override,
                "--cleanup",
                parse_bool_flag("--cleanup", val)?,
            )?;
            i += 1;
        } else if !after_double_dash && arg == "--app-id" {
            let val = next_flag_value(args, i, "--app-id")?;
            assign_unique_value(
                &mut app_id,
                "--app-id",
                parse_non_empty_text_flag("--app-id", val)?,
            )?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--app-id="))
            .flatten()
        {
            assign_unique_value(
                &mut app_id,
                "--app-id",
                parse_non_empty_text_flag("--app-id", val)?,
            )?;
            i += 1;
        } else if !after_double_dash && arg == "--window-title" {
            let val = next_flag_value(args, i, "--window-title")?;
            assign_unique_value(
                &mut window_title,
                "--window-title",
                parse_non_empty_text_flag("--window-title", val)?,
            )?;
            i += 2;
        } else if let Some(val) = (!after_double_dash)
            .then(|| arg.strip_prefix("--window-title="))
            .flatten()
        {
            assign_unique_value(
                &mut window_title,
                "--window-title",
                parse_non_empty_text_flag("--window-title", val)?,
            )?;
            i += 1;
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if text.is_none() {
            // Empty, multiline, and (after `--`) leading-dash transcripts are valid input;
            // `format_postprocess_json` escapes all JSON control chars on output.
            text = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let text = text.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("missing input text for `{cmd}`"),
        )
    })?;
    Ok(PostprocessArgs {
        text,
        dict_path,
        snippets_path,
        settings_path,
        cleanup_override,
        app_id,
        window_title,
    })
}

fn run_postprocess(spec: PostprocessArgs) -> io::Result<PostprocessCliReport> {
    let store = run_list_words(spec.dict_path.as_deref())?;
    let live_dict = LiveDictionary::try_new(&store)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    let snippets_explicit = spec.snippets_path.is_some();
    let snippet_store = crate::cli_snippets::run_list_snippets(spec.snippets_path.as_deref())?;
    let live_snippets = LiveSnippets::try_new(&snippet_store)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    let settings = match spec.settings_path.as_deref() {
        Some(path) => Some(run_show_settings(Some(path))?),
        None if spec.cleanup_override.is_some() => run_show_settings(None).ok(),
        None => Some(run_show_settings(None)?),
    };
    let base_cleanup = settings.as_ref().map(|s| s.cleanup_opt_in).unwrap_or(false);
    let cleanup_opt_in = spec.cleanup_override.unwrap_or(base_cleanup);
    let verbatim_apps = settings.map(|s| s.verbatim_apps).unwrap_or_default();
    let target = TargetAppContext::desktop(spec.app_id.as_deref(), spec.window_title.as_deref());
    let opts = PostprocessOptions::for_target_app_with_verbatim_apps(
        cleanup_opt_in,
        &target,
        &verbatim_apps,
    );
    let output = postprocess_transcript_with_snippets(&spec.text, &live_dict, &live_snippets, opts);
    let snippet_count = live_snippets.pattern_count();
    Ok(PostprocessCliReport {
        text: output.text,
        cleanup_opt_in: opts.cleanup_opt_in,
        target_is_ai_app: opts.target_is_ai_app,
        cleanup_applied: output.cleanup_applied,
        active_rules: live_dict.rule_count(),
        active_snippets: (snippets_explicit || snippet_count > 0).then_some(snippet_count),
    })
}

fn format_postprocess_json(report: &PostprocessCliReport) -> String {
    let PostprocessCliReport {
        text,
        cleanup_opt_in,
        target_is_ai_app,
        cleanup_applied,
        active_rules,
        active_snippets,
    } = report;
    match active_snippets {
        Some(count) => format!(
            "{{\"text\":\"{}\",\"cleanup_opt_in\":{cleanup_opt_in},\"target_is_ai_app\":{target_is_ai_app},\"cleanup_applied\":{cleanup_applied},\"active_rules\":{active_rules},\"active_snippets\":{count}}}",
            escape_json(text)
        ),
        None => format!(
            "{{\"text\":\"{}\",\"cleanup_opt_in\":{cleanup_opt_in},\"target_is_ai_app\":{target_is_ai_app},\"cleanup_applied\":{cleanup_applied},\"active_rules\":{active_rules}}}",
            escape_json(text)
        ),
    }
}

fn run_trace_postprocess(spec: PostprocessArgs) -> io::Result<PostprocessTrace> {
    let store = run_list_words(spec.dict_path.as_deref())?;
    let live_dict = LiveDictionary::try_new(&store)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    let snippet_store = crate::cli_snippets::run_list_snippets(spec.snippets_path.as_deref())?;
    let live_snippets = LiveSnippets::try_new(&snippet_store)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err.to_string()))?;
    let settings = match spec.settings_path.as_deref() {
        Some(path) => Some(run_show_settings(Some(path))?),
        None if spec.cleanup_override.is_some() => run_show_settings(None).ok(),
        None => Some(run_show_settings(None)?),
    };
    let base_cleanup = settings.as_ref().map(|s| s.cleanup_opt_in).unwrap_or(false);
    let cleanup_opt_in = spec.cleanup_override.unwrap_or(base_cleanup);
    let verbatim_apps = settings.map(|s| s.verbatim_apps).unwrap_or_default();
    let target = TargetAppContext::desktop(spec.app_id.as_deref(), spec.window_title.as_deref());
    Ok(trace_postprocess_with_snippets(
        &spec.text,
        &live_dict,
        &live_snippets,
        cleanup_opt_in,
        &target,
        &verbatim_apps,
    ))
}

fn format_postprocess_trace_json(trace: &PostprocessTrace) -> String {
    let PostprocessTrace {
        raw,
        after_cleanup,
        after_dictionary,
        text,
        cleanup_applied,
        cleanup_changed,
        dictionary_changed,
        snippets_expanded,
        active_rules,
        active_snippets,
        policy:
            TargetAppPolicyEvaluation {
                app_class,
                normalized_app_id,
                is_builtin_ai_app,
                matched_custom_verbatim_app,
                verbatim_locked,
                cleanup_opt_in,
                effective_cleanup,
            },
    } = trace;
    let norm_json = match normalized_app_id {
        Some(id) => format!("\"{}\"", escape_json(id)),
        None => "null".to_string(),
    };
    let matched_json = match matched_custom_verbatim_app {
        Some(app) => format!("\"{}\"", escape_json(app)),
        None => "null".to_string(),
    };
    format!(
        "{{\"raw\":\"{}\",\"after_cleanup\":\"{}\",\"after_dictionary\":\"{}\",\"text\":\"{}\",\"cleanup_applied\":{cleanup_applied},\"cleanup_changed\":{cleanup_changed},\"dictionary_changed\":{dictionary_changed},\"snippets_expanded\":{snippets_expanded},\"active_rules\":{active_rules},\"active_snippets\":{active_snippets},\"policy\":{{\"app_class\":\"{}\",\"normalized_app_id\":{norm_json},\"is_builtin_ai_app\":{is_builtin_ai_app},\"matched_custom_verbatim_app\":{matched_json},\"verbatim_locked\":{verbatim_locked},\"cleanup_opt_in\":{cleanup_opt_in},\"effective_cleanup\":{effective_cleanup}}}}}",
        escape_json(raw),
        escape_json(after_cleanup),
        escape_json(after_dictionary),
        escape_json(text),
        app_class.as_str(),
    )
}

fn run_word_stats(dict_path: Option<&Path>) -> io::Result<DictionaryStats> {
    let path = dict_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_dictionary_path);
    let store = match DictionaryStore::load_json(&path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => DictionaryStore::new(),
        Err(err) => return Err(err),
    };
    Ok(store.stats())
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
    let mut verbatim_apps_json = String::from("[");
    for (idx, app) in settings.verbatim_apps.iter().enumerate() {
        if idx > 0 {
            verbatim_apps_json.push(',');
        }
        verbatim_apps_json.push('"');
        verbatim_apps_json.push_str(&escape_json(app));
        verbatim_apps_json.push('"');
    }
    verbatim_apps_json.push(']');
    format!(
        "{{\"shortcut_key\":\"{}\",\"hands_free_chord\":\"{}\",\"engine\":\"{}\",\"cleanup_opt_in\":{},\"retention\":{{\"max_delivered\":{max_delivered},\"max_failed\":{max_failed},\"max_total_wav_bytes\":{}}},\"verbatim_first\":{},\"attached_numbers_only\":{},\"verbatim_apps\":{verbatim_apps_json}}}",
        escape_json(&settings.shortcut_key),
        escape_json(&settings.hands_free_chord),
        escape_json(settings.engine.config_id()),
        settings.cleanup_opt_in,
        format_opt_json_u64(max_total_wav_bytes),
        settings.verbatim_first(),
        settings.attached_numbers_only(),
    )
}

fn format_word_entry_json(entry: &DictionaryEntry) -> String {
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
    format!(
        "{{\"id\":\"{}\",\"spoken\":[{}],\"written\":\"{}\",\"case_sensitive\":{case_sensitive},\"whole_word\":{whole_word},\"enabled\":{enabled},\"status\":\"{}\",\"source\":\"{}\"}}",
        escape_json(id),
        spoken_json.join(","),
        escape_json(written),
        entry_status_str(*status),
        entry_source_str(*source),
    )
}

fn format_words_list_json(entries: &[DictionaryEntry]) -> String {
    let items: Vec<String> = entries.iter().map(format_word_entry_json).collect();
    format!("[{}]", items.join(","))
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

fn format_word_stats_json(stats: &DictionaryStats) -> String {
    let DictionaryStats {
        total_entries,
        active_entries,
        active_enabled_entries,
        active_disabled_entries,
        staged_entries,
        manual_entries,
        imported_entries,
        suggested_entries,
        active_rules,
    } = *stats;
    format!(
        "{{\"total_entries\":{total_entries},\"active_entries\":{active_entries},\"active_enabled_entries\":{active_enabled_entries},\"active_disabled_entries\":{active_disabled_entries},\"staged_entries\":{staged_entries},\"manual_entries\":{manual_entries},\"imported_entries\":{imported_entries},\"suggested_entries\":{suggested_entries},\"active_rules\":{active_rules}}}"
    )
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
/// and `--flag=value`. Rejects empty/whitespace-only values and rejects a
/// leading-dash token being mistaken for a value.
pub(crate) fn flag_value(args: &[String], flag: &str) -> Option<String> {
    let prefix = format!("{flag}=");
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if let Some(val) = arg.strip_prefix(&prefix) {
            if !val.trim().is_empty() && !val.trim_start().starts_with('-') {
                return Some(val.to_string());
            }
            return None;
        }
        if arg == flag {
            return args
                .get(i + 1)
                .filter(|v| !v.trim().is_empty() && !v.trim_start().starts_with('-'))
                .cloned();
        }
        i += 1;
    }
    None
}

#[cfg(test)]
mod cli_tests {
    use std::io;

    use super::{escape_json, flag_value, write_stdout_with};

    struct FailWriter(io::ErrorKind);

    impl io::Write for FailWriter {
        fn write(&mut self, _buf: &[u8]) -> io::Result<usize> {
            Err(io::Error::new(self.0, "simulated write error"))
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    fn vec_s(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| (*s).to_string()).collect()
    }

    #[test]
    fn write_stdout_with_ignores_broken_pipe_and_propagates_other_errors() {
        let mut broken = FailWriter(io::ErrorKind::BrokenPipe);
        write_stdout_with(&mut broken, "Veeqo\n").expect("BrokenPipe should exit cleanly");

        let mut other = FailWriter(io::ErrorKind::PermissionDenied);
        let err = write_stdout_with(&mut other, "Veeqo\n")
            .expect_err("non-BrokenPipe write error must propagate");
        assert_eq!(err.kind(), io::ErrorKind::PermissionDenied);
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
            flag_value(&vec_s(&["--models-dir", "-x"]), "--models-dir"),
            None
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir= -x"]), "--models-dir"),
            None
        );
        assert_eq!(
            flag_value(&vec_s(&["--models-dir", "   "]), "--models-dir"),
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
