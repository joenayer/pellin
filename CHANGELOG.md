# Changelog

All notable changes to `pellin` are documented in this file, following [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Added
- Consolidated `pellin` Rust workspace from the verified Nov 27 shipped Rust pair (`pellin-core`, `pellin-common`, `pellin-engine`, `pellin-companion`), preserving 102 `pellin-common` and 9 `pellin-core` unit tests.
- Architecture Decision Records (`ADR-001` through `ADR-004`) locking in single-binary self-spawned worker isolation, pure-Rust native UI, built-in zero-latency dictionary, and verbatim-first corpus gating.
- Mechanical quality contract (`CONSTRAINTS.md`), guardrail runner (`scripts/verify_pellin.sh`), and GitHub Actions CI (`.github/workflows/ci.yml`).
