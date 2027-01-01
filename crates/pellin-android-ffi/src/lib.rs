//! Shared Rust FFI core and Android 14-16 / One UI always-alive resilience policy (ADR-005).
//!
//! Exposes `pellin-core` (`Aho-Corasick` zero-latency dictionary + `Staged -> Active` sovereignty),
//! `pellin-common` (atomic `takes/` orphan recovery), and deterministic Android boot/revival
//! health policy so Android and desktop stay 100% in sync.

pub mod dictionary_bridge;
pub mod engine_bridge;
pub mod resilience;
pub mod snippets_bridge;
pub mod take_bridge;
