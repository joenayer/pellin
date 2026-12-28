#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "==> [1/5] Checking Rust formatting..."
cargo fmt --all -- --check

echo "==> [2/5] Running Clippy on Linux-buildable core crates (-D warnings)..."
cargo clippy -p pellin-common --all-targets -- -D warnings

echo "==> [3/5] Running unit tests (pellin-common + pellin-core --lib)..."
cargo test -p pellin-common
cargo test -p pellin-core --lib

echo "==> [4/5] Floor guard (no #[allow(...)], no todo!/unimplemented! in src/)..."
if rg -n '#\[allow\(' crates/*/src/ >/dev/null 2>&1; then
  echo "ERROR: Found #[allow(...)] suppression in crates/*/src/:"
  rg -n '#\[allow\(' crates/*/src/
  exit 1
fi
if rg -n '\b(todo|unimplemented)!\(' crates/*/src/ >/dev/null 2>&1; then
  echo "ERROR: Found todo!/unimplemented! stub in crates/*/src/:"
  rg -n '\b(todo|unimplemented)!\(' crates/*/src/
  exit 1
fi

echo "==> [5/5] Product & repo hygiene checks..."
for req in README.md CONSTRAINTS.md AGENTS.md CHANGELOG.md LICENSE; do
  if [[ ! -f "$req" ]]; then
    echo "ERROR: Missing required root file: $req"
    exit 1
  fi
done

echo "ALL PELLIN GATES PASSED."
