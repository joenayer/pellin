//! Offline voice snippets CLI subcommands for Pellin (Phase 3 / v0.4.0 Slice 33).
//!
//! Provides `--snippet-stats`, `--list-snippets`, `--search-snippets`, `--add-snippet`, `--update-snippet`,
//! `--enable-snippet`, `--disable-snippet`, `--enable-all-snippets`, `--disable-all-snippets`,
//! `--remove-snippet`, `--clear-snippets`, `--import-snippets`, and `--export-snippets` backed by
//! `pellin-ui::sheets::SnippetsModel` (transactional compile -> atomic save -> swap) and
//! `pellin-core::snippets::SnippetStore` (symlink/size/validation guards).

use std::io;
use std::path::{Path, PathBuf};
use std::process;
use std::sync::Arc;

use pellin_core::snippets::{
    LiveSnippets, SnippetEntry, SnippetStats, SnippetStore, MAX_SNIPPETS_BYTES,
};
use pellin_ui::sheets::SnippetsModel;

use crate::cli::{
    assign_unique_flag, assign_unique_path, assign_unique_value, default_path_from_env_or_exe,
    escape_json, next_flag_path, parse_bool_filter_flag, parse_limit_flag, parse_single_path_flag,
    read_bounded_regular_text, write_stdout,
};

pub(crate) fn default_snippets_path() -> PathBuf {
    default_path_from_env_or_exe("PELLIN_SNIPPETS_PATH", "snippets.json")
}

fn run_snippet_stats(snippets_path: Option<&Path>) -> io::Result<SnippetStats> {
    let path = snippets_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_snippets_path);
    let store = match SnippetStore::load_json(&path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => SnippetStore::new(),
        Err(err) => return Err(err),
    };
    Ok(store.stats())
}

pub(crate) fn run_list_snippets(snippets_path: Option<&Path>) -> io::Result<SnippetStore> {
    match snippets_path {
        Some(path) => SnippetStore::load_json(path),
        None => match SnippetStore::load_json(&default_snippets_path()) {
            Ok(store) => Ok(store),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(SnippetStore::new()),
            Err(err) => Err(err),
        },
    }
}

pub(crate) fn try_handle_snippet_command(args: &[String]) -> bool {
    match args.first().map(String::as_str) {
        Some("--snippet-stats") => {
            match parse_single_path_flag(&args[1..], "--snippets")
                .and_then(|path| run_snippet_stats(path.as_deref()))
                .and_then(|stats| write_stdout(&format!("{}\n", format_snippet_stats_json(&stats))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --snippet-stats failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--list-snippets") => {
            match parse_single_path_flag(&args[1..], "--snippets")
                .and_then(|path| run_list_snippets(path.as_deref()))
                .and_then(|store| write_stdout(&format!("{}\n", format_snippets_json(&store))))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --list-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--search-snippets") => {
            match parse_search_snippets_cli_args(&args[1..])
                .and_then(run_search_snippets)
                .and_then(|entries| {
                    write_stdout(&format!("{}\n", format_snippet_entries_json(&entries)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --search-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--add-snippet") => {
            match parse_add_snippet_cli_args(&args[1..])
                .and_then(run_add_snippet)
                .and_then(|(entry, active_patterns)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_snippet_mutation_json(&entry, active_patterns)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --add-snippet failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--update-snippet") => {
            match parse_update_snippet_cli_args(&args[1..])
                .and_then(run_update_snippet)
                .and_then(|(entry, active_patterns)| {
                    write_stdout(&format!(
                        "{}\n",
                        format_snippet_mutation_json(&entry, active_patterns)
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --update-snippet failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--enable-snippet") => {
            match parse_snippet_id_cli_args(&args[1..], "--enable-snippet").and_then(
                |(id, snip_path)| {
                    let active = run_set_snippet_enabled(&id, &snip_path, true)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_snippet_id_action_json("enabled_id", &id, active)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --enable-snippet failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--disable-snippet") => {
            match parse_snippet_id_cli_args(&args[1..], "--disable-snippet").and_then(
                |(id, snip_path)| {
                    let active = run_set_snippet_enabled(&id, &snip_path, false)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_snippet_id_action_json("disabled_id", &id, active)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --disable-snippet failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--enable-all-snippets") => {
            match parse_single_path_flag(&args[1..], "--snippets")
                .and_then(|path| run_set_all_snippets_enabled(path.as_deref(), true))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_toggle_snippets_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --enable-all-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--disable-all-snippets") => {
            match parse_single_path_flag(&args[1..], "--snippets")
                .and_then(|path| run_set_all_snippets_enabled(path.as_deref(), false))
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_batch_toggle_snippets_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --disable-all-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--remove-snippet") => {
            match parse_snippet_id_cli_args(&args[1..], "--remove-snippet").and_then(
                |(id, snip_path)| {
                    let active = run_remove_snippet(&id, &snip_path)?;
                    write_stdout(&format!(
                        "{}\n",
                        format_snippet_id_action_json("removed_id", &id, active)
                    ))
                },
            ) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --remove-snippet failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--clear-snippets") => {
            match parse_clear_snippets_cli_args(&args[1..])
                .and_then(run_clear_snippets)
                .and_then(|report| {
                    write_stdout(&format!("{}\n", format_clear_snippets_json(&report)))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --clear-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--export-snippets") => {
            match parse_single_path_flag(&args[1..], "--snippets")
                .and_then(|path| run_list_snippets(path.as_deref()))
                .and_then(|store| write_stdout(&store.export_snippets_txt()))
            {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --export-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        Some("--import-snippets") => {
            match parse_import_snippets_cli_args(&args[1..])
                .and_then(run_import_snippets)
                .and_then(|(imported, active_patterns)| {
                    write_stdout(&format!(
                        "{{\"imported\":{imported},\"active_patterns\":{active_patterns}}}\n"
                    ))
                }) {
                Ok(()) => {}
                Err(err) => {
                    eprintln!("pellin --import-snippets failed: {err}");
                    process::exit(1);
                }
            }
            true
        }
        _ => false,
    }
}

struct AddSnippetArgs {
    trigger: String,
    expansion: String,
    snippets_path: PathBuf,
    disabled: bool,
}

struct UpdateSnippetArgs {
    id: String,
    trigger: String,
    expansion: String,
    snippets_path: PathBuf,
}

fn parse_add_snippet_cli_args(args: &[String]) -> io::Result<AddSnippetArgs> {
    let mut snippets_path: Option<PathBuf> = None;
    let mut disabled = false;
    let mut positional: Vec<String> = Vec::new();
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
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
        } else if !after_double_dash && arg == "--disabled" {
            assign_unique_flag(&mut disabled, "--disabled")?;
            i += 1;
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if positional.len() < 2 {
            positional.push(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    if positional.len() < 2 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "`--add-snippet` requires `<trigger>` and `<expansion>`",
        ));
    }

    let expansion = positional.pop().unwrap_or_default();
    let trigger = positional.pop().unwrap_or_default();
    Ok(AddSnippetArgs {
        trigger,
        expansion,
        snippets_path: snippets_path.unwrap_or_else(default_snippets_path),
        disabled,
    })
}

fn parse_update_snippet_cli_args(args: &[String]) -> io::Result<UpdateSnippetArgs> {
    let mut snippets_path: Option<PathBuf> = None;
    let mut positional: Vec<String> = Vec::new();
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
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
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if positional.len() < 3 {
            positional.push(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    if positional.len() < 3 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "`--update-snippet` requires `<id>`, `<trigger>`, and `<expansion>`",
        ));
    }

    let expansion = positional.pop().unwrap_or_default();
    let trigger = positional.pop().unwrap_or_default();
    let id = positional.pop().unwrap_or_default();
    if id.trim().is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "`--update-snippet` requires a non-empty snippet ID",
        ));
    }

    Ok(UpdateSnippetArgs {
        id,
        trigger,
        expansion,
        snippets_path: snippets_path.unwrap_or_else(default_snippets_path),
    })
}

fn parse_snippet_id_cli_args(args: &[String], command: &str) -> io::Result<(String, PathBuf)> {
    let mut id: Option<String> = None;
    let mut snippets_path: Option<PathBuf> = None;
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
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
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if id.is_none() {
            if arg.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("{command} requires a non-empty snippet ID"),
                ));
            }
            id = Some(arg.to_string());
            i += 1;
        } else {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unexpected extra argument `{arg}`"),
            ));
        }
    }

    let id = id.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{command} requires a snippet ID"),
        )
    })?;
    Ok((id, snippets_path.unwrap_or_else(default_snippets_path)))
}

fn run_add_snippet(spec: AddSnippetArgs) -> io::Result<(SnippetEntry, usize)> {
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&spec.snippets_path, live)?;
    let entry = model.add_snippet_with_enabled(&spec.trigger, &spec.expansion, !spec.disabled)?;
    Ok((entry, model.active_pattern_count()))
}

fn run_update_snippet(spec: UpdateSnippetArgs) -> io::Result<(SnippetEntry, usize)> {
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&spec.snippets_path, live)?;
    let entry = model.update_snippet(&spec.id, &spec.trigger, &spec.expansion)?;
    Ok((entry, model.active_pattern_count()))
}

fn run_set_snippet_enabled(id: &str, snippets_path: &Path, enabled: bool) -> io::Result<usize> {
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(snippets_path, live)?;
    model.set_enabled(id, enabled)?;
    Ok(model.active_pattern_count())
}

struct BatchToggleSnippetsReport {
    updated_ids: Vec<String>,
    enabled: bool,
    total_count: usize,
    active_patterns: usize,
}

fn run_set_all_snippets_enabled(
    snippets_path: Option<&Path>,
    enabled: bool,
) -> io::Result<BatchToggleSnippetsReport> {
    let path = snippets_path
        .map(Path::to_path_buf)
        .unwrap_or_else(default_snippets_path);
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&path, live)?;
    let updated_ids = model.set_all_enabled(enabled)?;
    Ok(BatchToggleSnippetsReport {
        updated_ids,
        enabled,
        total_count: model.entries().len(),
        active_patterns: model.active_pattern_count(),
    })
}

fn run_remove_snippet(id: &str, snippets_path: &Path) -> io::Result<usize> {
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(snippets_path, live)?;
    model.remove_snippet(id)?;
    Ok(model.active_pattern_count())
}

struct ClearSnippetsArgs {
    enabled: Option<bool>,
    snippets_path: PathBuf,
}

struct ClearSnippetsReport {
    removed_ids: Vec<String>,
    remaining_count: usize,
    active_patterns: usize,
}

fn parse_clear_snippets_cli_args(args: &[String]) -> io::Result<ClearSnippetsArgs> {
    let mut enabled: Option<bool> = None;
    let mut snippets_path: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        let arg = args[i].as_str();
        if arg == "--enabled" {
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
        } else if arg == "--snippets" {
            let val = next_flag_path(args, i, "--snippets", "file")?;
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--snippets=") {
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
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

    Ok(ClearSnippetsArgs {
        enabled,
        snippets_path: snippets_path.unwrap_or_else(default_snippets_path),
    })
}

fn run_clear_snippets(spec: ClearSnippetsArgs) -> io::Result<ClearSnippetsReport> {
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&spec.snippets_path, live)?;
    let removed_ids = model.clear_snippets(spec.enabled)?;
    Ok(ClearSnippetsReport {
        removed_ids,
        remaining_count: model.entries().len(),
        active_patterns: model.active_pattern_count(),
    })
}

fn format_clear_snippets_json(report: &ClearSnippetsReport) -> String {
    let ids: Vec<String> = report
        .removed_ids
        .iter()
        .map(|id| format!("\"{}\"", escape_json(id)))
        .collect();
    format!(
        "{{\"removed_ids\":[{}],\"removed_count\":{},\"remaining_count\":{},\"active_patterns\":{}}}",
        ids.join(","),
        report.removed_ids.len(),
        report.remaining_count,
        report.active_patterns
    )
}

fn format_snippet_entry_json(entry: &SnippetEntry) -> String {
    format!(
        "{{\"id\":\"{}\",\"trigger\":\"{}\",\"expansion\":\"{}\",\"enabled\":{}}}",
        escape_json(&entry.id),
        escape_json(&entry.trigger),
        escape_json(&entry.expansion),
        entry.enabled
    )
}

fn format_snippet_entries_json(entries: &[SnippetEntry]) -> String {
    let items: Vec<String> = entries.iter().map(format_snippet_entry_json).collect();
    format!("[{}]", items.join(","))
}

fn format_snippet_stats_json(stats: &SnippetStats) -> String {
    let SnippetStats {
        total_snippets,
        enabled_snippets,
        disabled_snippets,
        active_patterns,
        multiline_snippets,
        total_expansion_bytes,
    } = *stats;
    format!(
        "{{\"total_snippets\":{total_snippets},\"enabled_snippets\":{enabled_snippets},\"disabled_snippets\":{disabled_snippets},\"active_patterns\":{active_patterns},\"multiline_snippets\":{multiline_snippets},\"total_expansion_bytes\":{total_expansion_bytes}}}"
    )
}

fn format_snippets_json(store: &SnippetStore) -> String {
    format_snippet_entries_json(store.entries())
}

fn format_snippet_mutation_json(entry: &SnippetEntry, active_patterns: usize) -> String {
    format!(
        "{{\"snippet\":{},\"active_patterns\":{active_patterns}}}",
        format_snippet_entry_json(entry)
    )
}

fn format_snippet_id_action_json(key: &str, id: &str, active_patterns: usize) -> String {
    format!(
        "{{\"{key}\":\"{}\",\"active_patterns\":{active_patterns}}}",
        escape_json(id)
    )
}

fn format_batch_toggle_snippets_json(report: &BatchToggleSnippetsReport) -> String {
    let ids: Vec<String> = report
        .updated_ids
        .iter()
        .map(|id| format!("\"{}\"", escape_json(id)))
        .collect();
    format!(
        "{{\"updated_ids\":[{}],\"updated_count\":{},\"enabled\":{},\"total_count\":{},\"active_patterns\":{}}}",
        ids.join(","),
        report.updated_ids.len(),
        report.enabled,
        report.total_count,
        report.active_patterns
    )
}

struct ImportSnippetsArgs {
    input_path: PathBuf,
    snippets_path: PathBuf,
    disabled: bool,
}

fn parse_import_snippets_cli_args(args: &[String]) -> io::Result<ImportSnippetsArgs> {
    let mut input_path: Option<PathBuf> = None;
    let mut snippets_path: Option<PathBuf> = None;
    let mut disabled = false;
    let mut after_double_dash = false;
    let mut i = 0;

    while i < args.len() {
        let arg = args[i].as_str();
        if !after_double_dash && arg == "--" {
            after_double_dash = true;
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
        } else if !after_double_dash && arg == "--disabled" {
            assign_unique_flag(&mut disabled, "--disabled")?;
            i += 1;
        } else if !after_double_dash && arg.starts_with('-') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("unknown argument `{arg}`"),
            ));
        } else if input_path.is_none() {
            if arg.trim().is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "`--import-snippets` requires a non-empty file path",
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
            "`--import-snippets` requires an input file path",
        )
    })?;
    Ok(ImportSnippetsArgs {
        input_path,
        snippets_path: snippets_path.unwrap_or_else(default_snippets_path),
        disabled,
    })
}

fn run_import_snippets(spec: ImportSnippetsArgs) -> io::Result<(usize, usize)> {
    let txt = read_bounded_regular_text(&spec.input_path, MAX_SNIPPETS_BYTES)?;
    let live = Arc::new(LiveSnippets::empty());
    let mut model = SnippetsModel::load_or_new(&spec.snippets_path, live)?;
    let imported = model.import_snippets_txt(&txt, !spec.disabled)?;
    Ok((imported, model.active_pattern_count()))
}

struct SearchSnippetsArgs {
    query: String,
    enabled: Option<bool>,
    limit: Option<usize>,
    snippets_path: PathBuf,
}

fn parse_search_snippets_cli_args(args: &[String]) -> io::Result<SearchSnippetsArgs> {
    let mut query: Option<String> = None;
    let mut enabled: Option<bool> = None;
    let mut limit: Option<usize> = None;
    let mut snippets_path: Option<PathBuf> = None;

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
        } else if arg == "--snippets" {
            let val = next_flag_path(args, i, "--snippets", "file")?;
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
            i += 2;
        } else if let Some(val) = arg.strip_prefix("--snippets=") {
            assign_unique_path(&mut snippets_path, "--snippets", val, "file")?;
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

    Ok(SearchSnippetsArgs {
        query: query.unwrap_or_default(),
        enabled,
        limit,
        snippets_path: snippets_path.unwrap_or_else(default_snippets_path),
    })
}

fn run_search_snippets(spec: SearchSnippetsArgs) -> io::Result<Vec<SnippetEntry>> {
    let store = match SnippetStore::load_json(&spec.snippets_path) {
        Ok(store) => store,
        Err(err) if err.kind() == io::ErrorKind::NotFound => SnippetStore::new(),
        Err(err) => return Err(err),
    };
    Ok(store
        .search_snippets(&spec.query, spec.enabled, spec.limit)
        .into_iter()
        .cloned()
        .collect())
}
