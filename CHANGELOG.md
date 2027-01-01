# Changelog

All notable changes to `pellin` are documented in this file, following [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [0.3.0] - 2027-01-01

### Added
- **Zero-latency offline custom dictionary ("My words"):** Shared `Aho-Corasick` post-decode dictionary (`pellin-core`) with lock-free hot-reload, explicit `Staged -> Active` user approval sovereignty, multi-variant spoken aliases, enable/disable toggles, `corrections.txt` import/export, and edit-derived candidate suggestions across Desktop UI and Android FFI (ADR-003).
- **Never-lose-a-dictation reliability:** Single-binary supervisor/worker isolation (`pellin`) with durable WAV-before-decode persistence (`TakeStore`), automatic startup orphan recovery, one-tap **Try again** / **Paste again**, and bounded storage retention policies that unconditionally protect active and orphaned takes (ADR-001).
- **Selectable offline ASR engines:** Wired **Cohere Transcribe 2 Nano (INT8)** alongside **Parakeet TDT v2** with live engine hot-swap and on-disk model-pack availability checks.
- **Verbatim-first post-processing & AI-app awareness:** Shared deterministic post-decode pipeline across Desktop and Android keeping prose numbers as words, formatting attached numbers only, and automatically blocking optional cleanup inside AI apps (Claude, ChatGPT, Gemini, etc.) (ADR-004).
- **Pure-Rust native UI & Android FFI parity:** Logo-free floating capsule and fixed-vocabulary native sheets (`Past dictations`, `My words`, `Settings`) in `pellin-ui` (ADR-002), plus shared Rust Android FFI bridge (`pellin-android-ffi`), Android 14–16 / Samsung One UI battery-health resilience, and Quick Settings Tile revival (ADR-005).
- **Complete CLI toolkit:** Scriptable human- and JSON-output commands for `--list-engines`, `--take-stats`, `--list-takes`, `--delete-take`, `--prune-takes`, `--show-settings`, `--update-settings`, `--list-words`, `--add-word`, `--approve-word`, `--reject-word`, `--enable-word`, `--disable-word`, `--remove-word`, `--import-words`, `--export-words`, and `--postprocess`.

### Security
- Hardened `dictionary.json`, `settings.json`, and take metadata loads against symlinks (including dangling symlinks), directories, oversized files, and Unix `(dev, ino)` open-time TOCTOU swaps.
- Enforced atomic crash-safe writes (exclusive temp file + `sync_all` + rename) and single-compile infallible `ArcSwap` dictionary reloads so disk and live memory never diverge.

### Changed
- Consolidated `pellin` Rust workspace from the verified Nov 27 shipped Rust pair (`pellin-core`, `pellin-common`, `pellin-engine`, `pellin-companion`) with mechanical quality gates (`CONSTRAINTS.md`, `scripts/verify_pellin.sh`, and 5-job GitHub Actions CI covering Linux + Windows targets).
