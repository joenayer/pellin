# ADR-003: Built-In Zero-Latency Application Dictionary

## Status
Accepted

## Date
2026-12-28

## Context
In November 2026, decoder-time dictionary activation globally degraded decode latency and was rolled back under Pellin's speed hard gate. Primary-source late-2026 evidence also shows `sherpa-onnx` `modified_beam_search` + hotwords carries global beam overhead and historical NeMo transducer regressions, while Handy's Soundex+Levenshtein post-matcher caused 2,170 false replacements across 1,500 clean dictations (`cjpais/Handy#2436`).

Users need dictionary management built directly into `pellin` (`My words`) rather than editing raw text files externally, while never auto-mutating active rules without explicit approval.

## Decision
Implement Dictionary as a first-class deep module in `pellin-core::dictionary`:
- **0 ms decode penalty:** Keep `greedy_search` untouched. Compile active rules into an immutable `aho-corasick` (`MatchKind::LeftmostLongest`) automaton stored in a lock-free `ArcSwap<CompiledDictionary>` for nanosecond reads and instant hot-reload.
- **Verbatim-safe matching:** Enforce Unicode whole-word/phrase boundaries by default, support multi-variant spoken aliases (`["eleven labs", "elevan labs"] -> "ElevenLabs"`), exact written casing, and per-entry `enabled` toggles. No Soundex/fuzzy matching enabled by default.
- **Built-in staging queue:** Every entry has `status: Active | Staged`. Suggested candidates (e.g., from low-confidence Parakeet TDT tokens `< 0.6`) land in `Staged` and require explicit user approval in `My words`.
- **Atomic storage & migration:** Persist canonically to atomic `dictionary.json` (temp file + `fsync` + rename) with built-in import/export for legacy `corrections.txt` and CSV.

## Consequences
- Sub-millisecond post-decode execution regardless of ASR backend (Parakeet TDT v2/v3, Cohere Transcribe, future models).
- Every dictionary change can be regression-tested deterministically across all 1,552 real transcripts in milliseconds.
