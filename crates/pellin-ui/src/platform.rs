//! Thin native OS surface adapter seam (ADR-002: Win32 Direct2D/DirectComposition + Linux GTK4).
//!
//! Slice 3 establishes the zero-WebView2 view-model contract, Win32 window-style definitions,
//! Linux Wayland compositor detection (with GNOME/Mutter fallback), and `NativeSurfaceAdapter`
//! trait. Concrete OS window-loop / Direct2D / GTK4 renderers plug into `NativeSurfaceAdapter`
//! in Phase 2 without changing any view-model or vocabulary invariant.

use std::io;

use serde::{Deserialize, Serialize};

use crate::app::ActiveSheet;
use crate::capsule::CapsuleRenderSpec;

/// Detected Linux desktop compositor for Wayland `wlr-layer-shell` capability routing.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxCompositor {
    /// wlroots-based compositors (Sway, Hyprland, River, LabWC) supporting `zwlr_layer_shell_v1`.
    Wlroots,
    /// KDE Plasma Wayland supporting layer-shell.
    KdePlasma,
    /// GNOME / Mutter Wayland (does NOT implement `zwlr_layer_shell_v1` -> status-indicator fallback).
    GnomeMutter,
    /// X11 session.
    X11,
    /// Unrecognized compositor; defaults conservatively to non-blocking fallback.
    Unknown,
}

impl LinuxCompositor {
    /// Returns `true` when `gtk4-layer-shell` (`zwlr_layer_shell_v1`) can anchor the floating capsule.
    pub fn supports_layer_shell(self) -> bool {
        matches!(self, Self::Wlroots | Self::KdePlasma)
    }
}

/// Detects the Linux compositor from `XDG_CURRENT_DESKTOP` and `WAYLAND_DISPLAY`.
pub fn detect_linux_compositor(
    xdg_current_desktop: Option<&str>,
    wayland_display: Option<&str>,
) -> LinuxCompositor {
    let is_wayland = wayland_display
        .map(|v| !v.trim().is_empty())
        .unwrap_or(false);
    if !is_wayland {
        return LinuxCompositor::X11;
    }

    let desktop = xdg_current_desktop.unwrap_or("").to_ascii_lowercase();
    if desktop.contains("gnome") || desktop.contains("mutter") {
        LinuxCompositor::GnomeMutter
    } else if desktop.contains("kde") || desktop.contains("plasma") {
        LinuxCompositor::KdePlasma
    } else if desktop.contains("hyprland")
        || desktop.contains("sway")
        || desktop.contains("river")
        || desktop.contains("wlroots")
        || desktop.contains("labwc")
    {
        LinuxCompositor::Wlroots
    } else {
        LinuxCompositor::Unknown
    }
}

/// Converts device-independent pixels (`dp`) to physical pixels at `dpi` (96 DPI = 100%).
pub fn scale_dp_to_px(dp: u32, dpi: u32) -> u32 {
    let effective_dpi = if dpi == 0 { 96 } else { dpi };
    let scaled = (u64::from(dp) * u64::from(effective_dpi) + 48) / 96;
    u32::try_from(scaled).unwrap_or(u32::MAX)
}

/// Describes the active native rendering backend (never WebView2).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum NativeSurfaceBackend {
    WindowsDirect2D {
        window_style: u32,
        ex_style: u32,
        per_monitor_dpi_aware: bool,
    },
    LinuxGtk4 {
        compositor: LinuxCompositor,
        layer_shell_supported: bool,
    },
    HeadlessTest,
}

impl NativeSurfaceBackend {
    /// Standing invariant (ADR-002): pure-Rust native UI never embeds WebView2.
    pub fn uses_webview(&self) -> bool {
        false
    }
}

/// Narrow OS surface adapter seam implemented by Win32 Direct2D/DComp, Linux GTK4, or test doubles.
pub trait NativeSurfaceAdapter {
    fn backend_info(&self) -> NativeSurfaceBackend;
    fn render_capsule(&mut self, spec: &CapsuleRenderSpec) -> io::Result<()>;
    fn open_sheet(&mut self, sheet: ActiveSheet) -> io::Result<()>;
}

/// Deterministic headless surface adapter used in unit tests and CLI diagnostics.
#[derive(Debug, Default)]
pub struct HeadlessSurfaceAdapter {
    pub rendered_capsules: Vec<CapsuleRenderSpec>,
    pub opened_sheets: Vec<ActiveSheet>,
}

impl NativeSurfaceAdapter for HeadlessSurfaceAdapter {
    fn backend_info(&self) -> NativeSurfaceBackend {
        NativeSurfaceBackend::HeadlessTest
    }

    fn render_capsule(&mut self, spec: &CapsuleRenderSpec) -> io::Result<()> {
        self.rendered_capsules.push(spec.clone());
        Ok(())
    }

    fn open_sheet(&mut self, sheet: ActiveSheet) -> io::Result<()> {
        self.opened_sheets.push(sheet);
        Ok(())
    }
}

/// Detects the current host's native UI backend without spawning any browser process.
pub fn current_host_backend() -> NativeSurfaceBackend {
    #[cfg(windows)]
    {
        let (window_style, ex_style) = win32::capsule_window_styles();
        NativeSurfaceBackend::WindowsDirect2D {
            window_style,
            ex_style,
            per_monitor_dpi_aware: true,
        }
    }
    #[cfg(not(windows))]
    {
        let xdg = std::env::var("XDG_CURRENT_DESKTOP").ok();
        let wayland = std::env::var("WAYLAND_DISPLAY").ok();
        let compositor = detect_linux_compositor(xdg.as_deref(), wayland.as_deref());
        NativeSurfaceBackend::LinuxGtk4 {
            compositor,
            layer_shell_supported: compositor.supports_layer_shell(),
        }
    }
}

/// Win32 Direct2D / DirectComposition window-style definitions (compile-verified on `windows-latest`).
#[cfg(windows)]
pub mod win32 {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TOPMOST, WS_POPUP,
    };

    /// Returns `(WS_POPUP, WS_EX_NOACTIVATE | WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TOOLWINDOW)`
    /// for the logo-free, non-focus-stealing floating capsule.
    pub fn capsule_window_styles() -> (u32, u32) {
        (
            WS_POPUP,
            WS_EX_NOACTIVATE | WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TOOLWINDOW,
        )
    }
}
