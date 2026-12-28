# Agent Instructions — Pellin

Read [CONSTRAINTS.md](CONSTRAINTS.md) before writing code. Do not weaken it to make a change pass.

## Engineering Discipline (Inverted Pyramid of Constraints)

1. **Code & types first:** Make invalid states unrepresentable (e.g., `Staged` vs `Active` dictionary entries, atomic take states `Recording -> PendingDecode -> Delivered | Orphaned`).
2. **Mechanical gates second:** Run `./scripts/verify_pellin.sh` before every commit. Fix lints and tests—never add `#[allow(...)]` or `#[ignore]`.
3. **Architecture decisions:** Check [docs/decisions/](docs/decisions/) before proposing architectural changes; record new major decisions as an ADR.
4. **Deep modules:** Keep interfaces narrow and implementations testable; decompose monoliths (`pellin-companion/src/main.rs`, `pellin-engine/src/main.rs`, `pellin-core/src/formatting/mod.rs`) rather than adding to them.
5. **CI placement:** Never run heavy test or build suites on Windows desktops; run CI on Linux Mini and GitHub Actions.
6. **Commit hygiene:** Small atomic commits (`feat:`, `fix:`, `refactor:`, `test:`, `docs:`, `chore:`), identifying model and harness in commit trailers or PR descriptions.
