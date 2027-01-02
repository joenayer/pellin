#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "==> [1/5] Checking Rust formatting..."
cargo fmt --all -- --check

echo "==> [2/5] Running Clippy on Linux-buildable core crates (-D warnings)..."
cargo clippy -p pellin-common --all-targets -- -D warnings
cargo clippy -p pellin-core --test dictionary_unit --test wav_and_availability_unit --test postprocess_unit --test target_app_unit --test snippets_unit --bin dict_corpus_check -- -D warnings
cargo clippy -p pellin-ui --all-targets -- -D warnings
cargo clippy -p pellin-android-ffi --all-targets -- -D warnings
cargo clippy -p pellin --all-targets -- -D warnings

echo "==> [3/5] Running unit & integration tests (pellin-common + pellin-core + pellin-ui + pellin-android-ffi + pellin)..."
cargo test -p pellin-common
cargo test -p pellin-core --lib
cargo test -p pellin-core --test dictionary_unit
cargo test -p pellin-core --test wav_and_availability_unit
cargo test -p pellin-core --test postprocess_unit
cargo test -p pellin-core --test target_app_unit
cargo test -p pellin-core --test snippets_unit
cargo test -p pellin-ui
cargo test -p pellin-android-ffi
cargo test -p pellin

echo "==> [4/5] Floor guard (no #[allow(...)], no #[ignore], no todo!/unimplemented! in src/ or tests/)..."
if grep -rnE '#\[allow\(' crates/*/src/ crates/*/tests/ >/dev/null 2>&1; then
  echo "ERROR: Found #[allow(...)] suppression:"
  grep -rnE '#\[allow\(' crates/*/src/ crates/*/tests/
  exit 1
fi
if grep -rnE '#\[ignore' crates/*/src/ crates/*/tests/ >/dev/null 2>&1; then
  echo "ERROR: Found #[ignore] skipped test:"
  grep -rnE '#\[ignore' crates/*/src/ crates/*/tests/
  exit 1
fi
if grep -rnE '\b(todo|unimplemented)!\(' crates/*/src/ crates/*/tests/ >/dev/null 2>&1; then
  echo "ERROR: Found todo!/unimplemented! stub:"
  grep -rnE '\b(todo|unimplemented)!\(' crates/*/src/ crates/*/tests/
  exit 1
fi

echo "==> [5/5] Product & repo hygiene checks..."
for req in README.md CONSTRAINTS.md AGENTS.md CHANGELOG.md LICENSE; do
  if [[ ! -f "$req" ]]; then
    echo "ERROR: Missing required root file: $req"
    exit 1
  fi
done
python3 - << 'PY'
import glob, re, xml.etree.ElementTree as ET
files = sorted(glob.glob('android/app/src/**/*.xml', recursive=True))
assert files, 'No Android XML files found under android/app/src/'
for f in files:
    ET.parse(f)
with open('crates/pellin-ui/src/vocab.rs', encoding='utf-8') as fh:
    vocab = fh.read()
assert re.search(r'pub\s+const\s+CAPSULE_HAS_LOGO\s*:\s*bool\s*=\s*false\s*;', vocab), 'CAPSULE_HAS_LOGO must stay false'
matches = list(re.finditer(r'(?:pub(?:\([^)]*\))?\s+)?const\s+[A-Z0-9_]+\s*:\s*&(?:\'static\s+)?str\s*=\s*"((?:\\.|[^"\\])*)"\s*;', vocab))
assert len(matches) >= 1, 'Expected at least one string constant in crates/pellin-ui/src/vocab.rs'
for m in matches:
    assert 'deliver' not in m.group(1).lower(), f'Forbidden Deliver label in vocab.rs: {m.group(0)}'
with open('crates/pellin-core/src/snippets.rs', encoding='utf-8') as fh:
    snip = fh.read()
for token in ('MAX_SNIPPETS_BYTES', 'symlink_metadata', 'MatchKind::LeftmostLongest', 'ArcSwap', 'swap_compiled'):
    assert token in snip, f'Missing required snippets invariant token: {token}'
for path, tok in [
    ('crates/pellin-ui/src/sheets.rs', 'SnippetsModel'),
    ('crates/pellin-ui/src/sheets.rs', 'swap_compiled'),
    ('crates/pellin-ui/src/pipeline.rs', 'postprocess_transcript_with_snippets'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'swap_compiled'),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'postprocess_transcript_with_snippets'),
    ('crates/pellin/src/cli.rs', 'postprocess_transcript_with_snippets'),
    ('crates/pellin/src/cli_snippets.rs', '--list-snippets'),
    ('crates/pellin/src/cli_snippets.rs', '--add-snippet'),
    ('crates/pellin/src/cli_snippets.rs', '--update-snippet'),
    ('crates/pellin/src/cli_snippets.rs', '--enable-snippet'),
    ('crates/pellin/src/cli_snippets.rs', '--disable-snippet'),
    ('crates/pellin/src/cli_snippets.rs', '--remove-snippet'),
    ('crates/pellin/src/cli_snippets.rs', '--import-snippets'),
    ('crates/pellin/src/cli_snippets.rs', '--export-snippets'),
    ('crates/pellin-core/src/snippets.rs', 'import_snippets_txt'),
    ('crates/pellin-core/src/snippets.rs', 'export_snippets_txt'),
    ('crates/pellin-ui/src/sheets.rs', 'import_snippets_txt'),
    ('crates/pellin-ui/src/sheets.rs', 'export_snippets_txt'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'import_snippets_txt'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'export_snippets_txt'),
    ('crates/pellin-core/src/target_app.rs', 'is_verbatim_locked_app'),
    ('crates/pellin-core/src/target_app.rs', 'normalize_app_id_token'),
    ('crates/pellin-core/src/postprocess.rs', 'for_target_app_with_verbatim_apps'),
    ('crates/pellin-ui/src/sheets.rs', 'add_verbatim_app'),
    ('crates/pellin-ui/src/sheets.rs', 'remove_verbatim_app'),
    ('crates/pellin-ui/src/pipeline.rs', 'for_target_app_with_verbatim_apps'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'add_verbatim_app'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'remove_verbatim_app'),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'for_target_app_with_verbatim_apps'),
    ('crates/pellin/src/cli.rs', '--add-verbatim-app'),
    ('crates/pellin/src/cli.rs', '--remove-verbatim-app'),
    ('crates/pellin-common/src/take_lifecycle.rs', 'search_takes'),
    ('crates/pellin-ui/src/sheets.rs', 'filter_rows'),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'search_past_dictations_json'),
    ('crates/pellin/src/cli.rs', '--search-takes'),
    ('crates/pellin-common/src/take_lifecycle.rs', 'export_takes'),
    ('crates/pellin-ui/src/sheets.rs', 'export_filtered'),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'export_past_dictations_text'),
    ('crates/pellin/src/cli.rs', '--export-takes'),
    ('crates/pellin-core/src/dictionary.rs', 'preview_suggestions_from_edit'),
    ('crates/pellin-ui/src/sheets.rs', 'preview_edit_suggestions'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'preview_user_edit_json'),
    ('crates/pellin/src/cli.rs', '--record-edit'),
    ('crates/pellin-core/src/dictionary.rs', 'search_entries'),
    ('crates/pellin-ui/src/sheets.rs', 'search_entries'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'search_entries_json'),
    ('crates/pellin/src/cli.rs', '--search-words'),
    ('crates/pellin-core/src/snippets.rs', 'search_snippets'),
    ('crates/pellin-ui/src/sheets.rs', 'search_snippets'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'search_snippets_json'),
    ('crates/pellin/src/cli_snippets.rs', '--search-snippets'),
    ('crates/pellin-core/src/dictionary.rs', 'update_entry'),
    ('crates/pellin-ui/src/sheets.rs', 'update_entry'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'update_entry_json'),
    ('crates/pellin/src/cli.rs', '--update-word'),
    ('crates/pellin-core/src/dictionary.rs', 'approve_all_staged'),
    ('crates/pellin-core/src/dictionary.rs', 'reject_all_staged'),
    ('crates/pellin-ui/src/sheets.rs', 'approve_all_staged'),
    ('crates/pellin-ui/src/sheets.rs', 'reject_all_staged'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'approve_all_staged_json'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'reject_all_staged_json'),
    ('crates/pellin/src/cli.rs', '--approve-all-words'),
    ('crates/pellin/src/cli.rs', '--reject-all-words'),
    ('crates/pellin-common/src/take_lifecycle.rs', 'clear_takes'),
    ('crates/pellin-ui/src/sheets.rs', 'clear_takes'),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'clear_takes_json'),
    ('crates/pellin/src/cli.rs', '--clear-takes'),
    ('crates/pellin-core/src/snippets.rs', 'set_all_enabled'),
    ('crates/pellin-ui/src/sheets.rs', 'set_all_enabled'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'set_all_enabled_json'),
    ('crates/pellin/src/cli_snippets.rs', '--enable-all-snippets'),
    ('crates/pellin/src/cli_snippets.rs', '--disable-all-snippets'),
    ('crates/pellin-core/src/snippets.rs', 'clear_snippets'),
    ('crates/pellin-ui/src/sheets.rs', 'clear_snippets'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'clear_snippets_json'),
    ('crates/pellin/src/cli_snippets.rs', '--clear-snippets'),
    ('crates/pellin-core/src/dictionary.rs', 'set_all_active_enabled'),
    ('crates/pellin-ui/src/sheets.rs', 'set_all_active_enabled'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'set_all_active_enabled_json'),
    ('crates/pellin/src/cli.rs', '--enable-all-words'),
    ('crates/pellin/src/cli.rs', '--disable-all-words'),
    ('crates/pellin-core/src/dictionary.rs', 'clear_entries'),
    ('crates/pellin-ui/src/sheets.rs', 'clear_entries'),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'clear_entries_json'),
    ('crates/pellin/src/cli.rs', '--clear-words'),
    ('crates/pellin-ui/src/sheets.rs', 'reset_to_defaults'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'reset_to_defaults_json'),
    ('crates/pellin/src/cli.rs', '--reset-settings'),
    ('crates/pellin-ui/src/sheets.rs', 'clear_verbatim_apps'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'clear_verbatim_apps_json'),
    ('crates/pellin/src/cli.rs', '--clear-verbatim-apps'),
    ('crates/pellin-core/src/target_app.rs', 'evaluate_target_app_policy'),
    ('crates/pellin-ui/src/sheets.rs', 'evaluate_target_app'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'evaluate_target_package_json'),
    ('crates/pellin/src/cli.rs', '--check-target-app'),
    ('crates/pellin-core/src/dictionary.rs', 'DictionaryStats'),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn stats('),
    ('crates/pellin-android-ffi/src/dictionary_bridge.rs', 'stats_json'),
    ('crates/pellin/src/cli.rs', '--word-stats'),
    ('crates/pellin-core/src/snippets.rs', 'SnippetStats'),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn stats(&self) -> SnippetStats'),
    ('crates/pellin-android-ffi/src/snippets_bridge.rs', 'stats_json'),
    ('crates/pellin/src/cli_snippets.rs', '--snippet-stats'),
    ('crates/pellin-core/src/postprocess.rs', 'PostprocessTrace'),
    ('crates/pellin-ui/src/pipeline.rs', 'pub fn trace_postprocess('),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'trace_postprocess_json'),
    ('crates/pellin/src/cli.rs', '--trace-postprocess'),
    ('crates/pellin-core/src/target_app.rs', 'VerbatimAppsInventory'),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn verbatim_apps_inventory('),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'verbatim_apps_inventory_json'),
    ('crates/pellin/src/cli.rs', '--list-verbatim-apps'),
    ('crates/pellin-core/src/target_app.rs', 'VerbatimAppsImportReport'),
    ('crates/pellin-core/src/target_app.rs', 'export_verbatim_apps_txt'),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn import_verbatim_apps_txt('),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn export_verbatim_apps_txt('),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'import_verbatim_apps_txt_json'),
    ('crates/pellin-android-ffi/src/engine_bridge.rs', 'export_verbatim_apps_txt'),
    ('crates/pellin/src/cli.rs', '--import-verbatim-apps'),
    ('crates/pellin/src/cli.rs', '--export-verbatim-apps'),
    ('crates/pellin-core/src/diagnostics.rs', 'WorkspaceDiagnostics'),
    ('crates/pellin-ui/src/sheets.rs', 'pub fn workspace_diagnostics('),
    ('crates/pellin-android-ffi/src/take_bridge.rs', 'workspace_diagnostics_json'),
    ('crates/pellin/src/cli.rs', '--doctor'),
]:
    assert tok in open(path, encoding='utf-8').read(), f'Missing Slice 32-56 parity token {tok} in {path}'
PY

echo "ALL PELLIN GATES PASSED."
