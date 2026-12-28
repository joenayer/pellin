# Pellin

Fast, verbatim-first, on-device voice dictation in Rust. Zero cloud calls, zero subscriptions, and zero silent edits to your words.

## Architecture

Pellin is consolidating from its shipped two-process Rust pair (`Pellin.exe` + `PellinEngine.exe`) into a **single-binary, pure-Rust native** application:

- **Single binary, crash-isolated worker ([ADR-001](docs/decisions/ADR-001-single-binary-self-spawned-worker.md)):** One `pellin` executable on disk (`pellin` supervisor owns hotkey, capsule, audio capture, and atomic take store; `pellin --engine` isolates native ONNX Runtime decode so a `0xc0000374` native heap fault never kills the UI or loses a recording).
- **Pure-Rust native UI ([ADR-002](docs/decisions/ADR-002-pure-rust-native-ui.md)):** Replacing WebView2 with native `windows-sys` Direct2D/DirectComposition on Windows and `gtk4`/`gtk4-layer-shell` on Linux to eliminate ~140 MB idle Chromium RAM and slow cold wake.
- **Built-in zero-latency Dictionary ([ADR-003](docs/decisions/ADR-003-builtin-zero-latency-dictionary.md)):** Deterministic `Aho-Corasick` (`LeftmostLongest`) + lock-free `ArcSwap` post-decode dictionary built directly into `My words` with an explicit `Staged -> Active` approval queue and **0 ms decode slowdown**.
- **Verbatim-first & corpus-gated ([ADR-004](docs/decisions/ADR-004-verbatim-first-and-corpus-gating.md)):** Every speech and formatting change is gated against a real 1,552-take dictation corpus (baseline: Parakeet TDT v2 with 0 real catastrophic losses).

## Workspace Layout

| Crate | Purpose |
| :--- | :--- |
| `crates/pellin-core` | Deterministic text formatting (incl. NeMo D1–D7 attached-numbers), plausibility guard, chunking, ASR decode, and built-in dictionary engine |
| `crates/pellin-common` | Pure state machines and cross-process invariants (watchdog, frame gate, capture health, priority, init queue, earcon tones) |
| `crates/pellin-engine` | Isolated ASR decode worker (transitioning into `pellin --engine` subcommand) |
| `crates/pellin-companion` | Desktop UI shell (transitioning from WebView2 to pure-Rust native D2D/DComp + GTK4) |

## Commands

| Command | Description |
| :--- | :--- |
| `./scripts/verify_pellin.sh` | Run full local quality gate (format, clippy `-D warnings`, unit tests, floor & product guards) |
| `cargo test -p pellin-common` | Run pure state-machine & watchdog unit tests (102+ tests) |
| `cargo test -p pellin-core --lib` | Run core guard, chunking, and formatting unit tests |
| `cargo fmt --all` | Format the workspace |

## Quality Contract & Decisions

- Quality gates and ratchets: [CONSTRAINTS.md](CONSTRAINTS.md)
- Agent & contributor rules: [AGENTS.md](AGENTS.md)
- Architecture Decision Records: [docs/decisions/](docs/decisions/)
