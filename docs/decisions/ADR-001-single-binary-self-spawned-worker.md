# ADR-001: Single-Binary Self-Spawned Worker Architecture

## Status
Accepted

## Date
2026-12-28

## Context
Pellin originally shipped as two separate executables (`Pellin.exe` + `PellinEngine.exe`), where `PellinEngine.exe` owned audio capture, the take store, and ONNX Runtime decode. On Nov 30, 2026, native heap corruption (`0xc0000374` / `STATUS_HEAP_CORRUPTION`) inside the engine crashed 4 times in 2 minutes and silently orphaned mid-decode takes.

On 64-bit Windows, `HeapEnableTerminationOnCorruption` is permanently enabled and cannot be disabled; neither Rust `catch_unwind` nor standard SEH/UEF can recover from `0xc0000374` or `__fastfail` (`0xC0000409`). Running C++ ONNX Runtime inside the UI process would cause any native heap fault to kill the entire app, hotkey hook, and in-flight recording.

## Decision
Ship **one executable on disk** (`pellin.exe` / `pellin`) that runs in two OS-isolated roles:
1. **Supervisor (`pellin`):** Owns the global hotkey, floating capsule UI, `cpal` audio capture, and atomic PCM take store (`takes/`).
2. **Decode Worker (`pellin --engine`):** Spawned via `std::env::current_exe()` with `--engine`; the *only* process linking/running C++ ONNX Runtime. Communicates with the supervisor over piped stdin/stdout (~3–6 µs overhead vs. 50–300 ms ASR decode).

Enforce belt-and-suspenders lifecycle teardown: a non-inherited Win32 Job Object (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`) on the supervisor plus a stdin-EOF exit watchdog inside the worker.

## Alternatives Considered
- **Two separate executables (`Pellin.exe` + `PellinEngine.exe`):** Rejected for version-skew risk, doubled SmartScreen/Authenticode signing surface, and heavier updater logic.
- **Single OS process (in-process ONNX):** Rejected because `0xc0000374` hard-terminates the entire process on Windows and loses in-flight dictation.

## Consequences
- Zero binary version skew and single-file distribution/signing.
- Mid-decode worker crashes leave the supervisor alive with the intact PCM take, enabling automatic respawn + retry or one-click `Try again` in `Past dictations`.
- Revisit trigger: collapse to a single OS process only if pure-Rust inference (`burn`/`tract`/`candle`) reaches int8/4-bit CPU RTF parity (~0.05 RTF) with C++ ORT on Parakeet TDT v2/v3 and Cohere Transcribe.
