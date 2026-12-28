# ADR-002: Pure-Rust Native UI (Drop WebView2)

## Status
Accepted

## Date
2026-12-28

## Context
The shipped `pellin-companion` renders its capsule and sheets via WebView2 (`webview2-com` + 14 HTML assets + `webview2-udf/`). Late-2026 Windows 11 benchmarks show WebView2/Tauri single-window apps carry ~141.6 MB median idle RAM (`msedgewebview2.exe` helpers) and 561 ms AC / 1,203 ms battery cold first-paint, plus UDF folder locking and overlay right-click quirks.

Pellin has only 4 focused surfaces: a tiny logo-free floating capsule, `Past dictations`, `My words`, and `Settings`.

## Decision
Replace WebView2 with **pure-Rust native OS UI adapters** behind a narrow shared view-model seam:
- **Windows (x64 & ARM64):** `windows-sys` + Direct2D / DirectComposition (`WS_EX_NOACTIVATE`, `WS_EX_TOPMOST`, `WS_EX_LAYERED`, per-monitor DPI aware).
- **Linux (Wayland & X11):** `gtk4` + `gtk4-layer-shell` (with non-blocking status-indicator fallback on GNOME/Mutter Wayland, which does not implement `zwlr_layer_shell_v1`).

## Alternatives Considered
- **Keep WebView2 / Tauri:** Rejected due to ~140 MB idle Chromium RAM, battery cold-wake latency, and UDF locks.
- **GPUI / Iced:** Rejected because neither ships Windows UIA / Linux AT-SPI accessibility as of Dec 2026.
- **egui / eframe:** Rejected due to multi-window AccessKit failure (`egui#9342`) and lack of native `wlr-layer-shell`.
- **Slint 1.19:** Strong fallback, but adds 11–20 MB binary delta and a non-MIT attribution license.

## Consequences
- Sub-1 MB UI binary delta, zero browser helper processes, instant capsule wake, and crisp per-monitor DPI.
- Requires maintaining two thin OS adapters (Windows D2D/DComp and Linux GTK4) plus Windows UIA provider coverage for `Past dictations`, `My words`, and `Settings`.
