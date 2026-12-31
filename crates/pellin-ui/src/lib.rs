//! Pure-Rust native UI view-model, fixed-vocabulary sheets, and thin OS surface adapters (ADR-002).
//!
//! Zero WebView2, zero HTML/JS assets, logo-free floating capsule, and strict adherence
//! to Pellin's fixed UI vocabulary (`Paste`, `Try again`, `Paste again`, `Past dictations`,
//! `My words`, `Shortcut key`).

pub mod app;
pub mod capsule;
pub mod pipeline;
pub mod platform;
pub mod sheets;
pub mod vocab;
