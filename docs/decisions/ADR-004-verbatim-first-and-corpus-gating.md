# ADR-004: Verbatim-First Law & 1,552-Take Corpus Gating

## Status
Accepted

## Date
2026-12-28

## Context
Pellin's empirical evidence base is a 1,552-take real dictation corpus replayed nightly on Linux Mini. The shipped Parakeet TDT v2 configuration holds **0 real catastrophic losses in 1,552 takes**.

## Decision
Lock Joel's standing product rules as permanent architectural invariants:
1. **Verbatim first, always:** Paste the exact words spoken. Cleanup is strictly opt-in and auto-disabled in AI apps.
2. **Attached numbers only (NeMo D1–D7):** Convert numbers attached to units/currency/dates/ordinals (`"five dollars"` -> `"$5"`); keep plain prose numbers as words unless explicitly extended by user choice.
3. **Fixed UI vocabulary & logo-free capsule:** `Paste`, `Try again`, `Paste again`, `Past dictations`, `My words`, `Shortcut key`; no logo on the floating capsule.
4. **Corpus & speed gates:** Every ASR runtime (`ort` v2 vs `sherpa-onnx`), quantization (`int8` vs 4-bit block-32 `MatMulNBits`), or model candidate (Parakeet TDT v2/v3, Fluid Speech Mini, Cohere Transcribe) must pass both the 1,552-take zero-catastrophic-loss bar and the head-to-head desktop speed bar against Handy 0.10.x.

## Consequences
- Prevents silent "helpful" rewrites that break trust during technical or AI-prompt dictation.
- Keeps every optimization grounded in measured latency and real corpus outcomes.
