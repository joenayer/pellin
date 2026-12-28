# Constraints

Last reviewed: 2026-12-28 by Joel Nayer / Gemini

This file is the mechanical quality bar for `pellin`. Do not weaken thresholds, skip tests, or silence linters to make a change pass.

## Floor (Always Enforced)

- No new lint or compiler suppressions (`#[allow(...)]`) without an explicit row in `Exceptions` below.
- No unimplemented stubs (`todo!()`, `unimplemented!()`) in non-test source files.
- No skipped (`#[ignore]`) or deleted tests without a reason in the commit message.
- No secrets, API keys, personal audio files, or model weights committed to git.
- This file is never weakened in the same commit as a feature change.

## Standing Product Invariants (Non-Negotiable)

1. **Verbatim first, always:** Dictation pastes the exact spoken words. Cleanup/polish is strictly opt-in and never on by default; dictation into AI apps receives zero cleanup.
2. **Speed is a hard gate:** Any feature, dictionary pass, or UI change that measurably slows decode or `Paste` is rejected.
3. **Fixed UI vocabulary:** `Paste` (never `Deliver`), `Try again`, `Paste again`, `Past dictations`, `My words`, `Shortcut key`. The floating capsule carries **no logo**.
4. **Dictionary sovereignty:** Dictionary rules never auto-mutate without explicit user approval (`Staged -> Active` queue).
5. **Corpus non-regression:** No ASR or post-processing change ships if it regresses Parakeet TDT v2's `0` real catastrophic losses across the 1,552-take real corpus.

## Enforced With Numbers

| Dimension | Rule | Checked By | Runs At |
| :--- | :--- | :--- | :--- |
| Formatting | Zero `rustfmt` diffs | `cargo fmt --all -- --check` | every task, CI |
| Lint (`pellin-common`) | Zero Clippy warnings | `cargo clippy -p pellin-common --all-targets -- -D warnings` | every task, CI |
| Unit tests (`pellin-common`) | 100% pass (102+ tests) | `cargo test -p pellin-common` | every task, CI |
| Unit tests (`pellin-core`) | 100% pass (9+ lib tests) | `cargo test -p pellin-core --lib` | every task, CI |
| Floor guard | 0 new `#[allow(`, 0 `todo!`/`unimplemented!`, 0 secrets | `./scripts/verify_pellin.sh` | every task, CI |

## Measured, Not Yet Enforced (Ratchets)

| Metric | Baseline (2026-12-28) | Direction |
| :--- | :--- | :--- |
| `crates/pellin-companion/src/main.rs` size | 7,993 lines | must shrink (decompose & replace WebView2) |
| `crates/pellin-engine/src/main.rs` size | 2,661 lines | must shrink (fold into single-binary `--engine`) |
| `crates/pellin-core/src/formatting/mod.rs` size | 3,703 lines | must shrink (split into deep submodules) |
| Windows x64 binary footprint | 22.22 MB combined (`Pellin.exe` 1.48 MB + `PellinEngine.exe` 20.74 MB) | shrink via single binary + zero WebView2 |
| Idle RAM (UI process) | ~141.6 MB WebView2 class | drop to < 15 MB pure-Rust native |

## Exceptions

| ID | Rule | Path | Reason | Owner | Expires |
| :--- | :--- | :--- | :--- | :--- | :--- |
| *(none)* | — | — | — | — | — |
