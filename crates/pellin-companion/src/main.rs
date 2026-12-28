#![windows_subsystem = "windows"]
//! Pellin companion — the visible half of the laptop dictation app.
//!
//! A side application that shows what the other application does
//! (Joel's framing): it observes the engine's published state and
//! reflects it — a wordless capsule, a quiet tray icon, and the two
//! sheets (Takes, Settings). It is never in the delivery chain: if
//! this process lags, hangs, or dies, dictation is completely
//! unaffected. Under the unity rule the pair presents as one
//! product: one icon, one name, one voice — engine trouble is
//! phrased as the app speaking about itself.
//!
//! Test hooks: script commands may be queued as files in
//! `commands-ui/` (open_takes | open_settings | move_capsule |
//! capsule_audit | capsule_clamp | capsule_page | quit_ui),
//! which the companion drains once a second.

use std::io::Write;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

use pellin_common::{
    drain_commands, load_audio_map, now_unix, push_command, read_state, read_takes, save_audio_map,
    sweep_retention, sweep_store, Command, Config, EngineState,
};

fn exe_dir() -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("."))
}

fn log_line(msg: &str) {
    // Mechanism rebuild (freeze hunt, Nov 8, 2026): logging NEVER
    // touches the disk on the caller's thread. The old body opened
    // and appended Pellin.log synchronously; on the message-loop
    // thread that one call blocked up to ~710 ms at take
    // transitions (wall 710 ms, cpu 0) whenever the disk was busy
    // — the visible layer froze on its own log line. Lines now go
    // onto an unbounded channel drained by a writer thread that
    // owns a single open append handle.
    use std::io::Write as _;
    static TX: std::sync::OnceLock<std::sync::Mutex<std::sync::mpsc::Sender<String>>> =
        std::sync::OnceLock::new();
    let tx = TX.get_or_init(|| {
        let (tx, rx) = std::sync::mpsc::channel::<String>();
        let path = exe_dir().join("Pellin.log");
        std::thread::spawn(move || {
            let mut f = std::fs::OpenOptions::new()
                .create(true)
                .append(true)
                .open(path)
                .ok();
            while let Ok(line) = rx.recv() {
                if let Some(f) = f.as_mut() {
                    let _ = writeln!(f, "{line}");
                    let _ = f.flush();
                }
            }
        });
        std::sync::Mutex::new(tx)
    });
    let line = format!("[{}] {msg}", now_unix());
    if let Ok(tx) = tx.lock() {
        let _ = tx.send(line);
    }
}

/// Why a bounded surface wait ended without a value.
#[cfg(windows)]
#[derive(Debug)]
enum PumpWaitError {
    /// The deadline passed with no completion: WebView2 did
    /// not answer in time.
    Timeout,
    /// The completion handler dropped its sender without
    /// sending (the creation died underneath the wait).
    Disconnected,
}

/// Wait for a WebView2 async creation result, pumping this
/// thread's messages so the face stays alive, with a HARD
/// deadline (pellin_common::surfacewait). This replaces
/// webview2-com's `wait_for_async_operation`, whose
/// `wait_with_pump` has no timeout: on Nov 23, 2026 a sheet
/// controller creation took 28,633 ms inside that wait on a
/// degraded surface and the face was hostage for the whole
/// open (the process was later terminated by Windows as
/// hung). With the bound, a wedged runtime costs the caller
/// its fallback (the down surface, the GDI sheet), never
/// the face. A completion that arrives after the deadline
/// is dropped harmlessly — its send finds no receiver.
#[cfg(windows)]
fn pump_wait<T>(rx: &std::sync::mpsc::Receiver<T>, deadline_ms: u64) -> Result<T, PumpWaitError> {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        DispatchMessageW, MsgWaitForMultipleObjects, PeekMessageW, TranslateMessage, MSG,
        PM_REMOVE, QS_ALLINPUT,
    };
    let start = std::time::Instant::now();
    loop {
        match rx.try_recv() {
            Ok(v) => return Ok(v),
            Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                return Err(PumpWaitError::Disconnected);
            }
            Err(std::sync::mpsc::TryRecvError::Empty) => {}
        }
        let elapsed = start.elapsed().as_millis() as u64;
        if pellin_common::surfacewait::wait_step(false, elapsed, deadline_ms)
            == pellin_common::surfacewait::WaitStep::TimedOut
        {
            return Err(PumpWaitError::Timeout);
        }
        unsafe {
            let mut msg: MSG = std::mem::zeroed();
            if PeekMessageW(&mut msg, 0, 0, 0, PM_REMOVE) != 0 {
                let _ = TranslateMessage(&msg);
                DispatchMessageW(&msg);
            } else {
                // Nothing waiting: sleep until a message
                // arrives or 25 ms pass, so the deadline is
                // honored promptly without spinning.
                MsgWaitForMultipleObjects(0, std::ptr::null(), 0, 25, QS_ALLINPUT);
            }
        }
    }
}

#[cfg(windows)]
pub mod win {
    use windows_sys::Win32::System::DataExchange::*;
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::System::Memory::{
        GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE,
    };
    use windows_sys::Win32::UI::HiDpi::{GetDpiForSystem, SetProcessDpiAwarenessContext};

    pub fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    // ------------------------------------------------------------ DPI
    // The companion renders its own surfaces; without an awareness
    // declaration Windows bitmap-stretches them on scaled displays
    // (the ZenBook runs 200%), which reads as a pixelated legacy app.
    // Declare per-monitor awareness V2 before any window exists, and
    // scale all layout by the system DPI factor via px().
    static DPI_SCALE: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0x3F80_0000); // 1.0f32

    pub fn init_dpi() {
        unsafe {
            // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 == -4
            SetProcessDpiAwarenessContext(-4isize);
            let dpi = GetDpiForSystem();
            if dpi > 0 {
                DPI_SCALE.store(
                    (dpi as f32 / 96.0).to_bits(),
                    std::sync::atomic::Ordering::SeqCst,
                );
            }
        }
    }

    pub fn dpi_scale() -> f32 {
        f32::from_bits(DPI_SCALE.load(std::sync::atomic::Ordering::SeqCst))
    }

    /// Logical units -> physical pixels at the current DPI scale.
    pub fn px(v: i32) -> i32 {
        (v as f32 * dpi_scale()).round() as i32
    }

    pub fn set_clipboard_utf16(text: &str) -> bool {
        unsafe {
            if OpenClipboard(0) == 0 {
                return false;
            }
            EmptyClipboard();
            let units: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
            let h = GlobalAlloc(GMEM_MOVEABLE, units.len() * 2);
            if h.is_null() {
                CloseClipboard();
                return false;
            }
            let p = GlobalLock(h) as *mut u16;
            if p.is_null() {
                CloseClipboard();
                return false;
            }
            std::ptr::copy_nonoverlapping(units.as_ptr(), p, units.len());
            GlobalUnlock(h);
            let ok = SetClipboardData(13, h as isize) != 0;
            CloseClipboard();
            ok
        }
    }

    pub fn module_handle() -> windows_sys::Win32::Foundation::HMODULE {
        unsafe { GetModuleHandleW(std::ptr::null()) }
    }
}

// ------------------------------------------------------------------ theme

#[derive(Clone, Copy)]
pub struct Tokens {
    pub bg: u32,
    pub ink: u32,
    pub muted: u32,
    pub border: u32,
}

pub const RED: u32 = 0x003B_3BC9;
pub const AMBER: u32 = 0x000A_6A9C;
pub const GREEN: u32 = 0x0052_7D2E;
pub const STEEL: u32 = 0x008A_5D2F;

pub use windows_sys::Win32::System::SystemServices::SS_LEFT;

pub fn tokens_for(cfg: &Config) -> Tokens {
    let dark = match cfg.theme.as_str() {
        "dark" => true,
        "follow" => !windows_light_theme(),
        _ => false,
    };
    if dark {
        Tokens {
            bg: 0x002C_2C2C,
            ink: 0x00FF_FFFF,
            muted: 0x00C8_C8C8,
            border: 0x003E_3E3E,
        }
    } else {
        Tokens {
            bg: 0x00F9_F9F9,
            ink: 0x001B_1B1B,
            muted: 0x0061_6161,
            border: 0x00DF_DFDF,
        }
    }
}

#[cfg(windows)]
fn windows_light_theme() -> bool {
    use windows_sys::Win32::System::Registry::*;
    unsafe {
        let sub = win::wide("Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize");
        let name = win::wide("AppsUseLightTheme");
        let mut value: u32 = 1;
        let mut size = std::mem::size_of::<u32>() as u32;
        let mut ty: u32 = 0;
        let rc = RegGetValueW(
            HKEY_CURRENT_USER,
            sub.as_ptr(),
            name.as_ptr(),
            RRF_RT_REG_DWORD,
            &mut ty,
            &mut value as *mut u32 as *mut _,
            &mut size,
        );
        rc != 0 || value != 0
    }
}

#[cfg(not(windows))]
fn windows_light_theme() -> bool {
    true
}

// ------------------------------------------------------------------ shared UI state

pub struct Ui {
    pub cfg: Mutex<Config>,
    pub last_phase: Mutex<String>,
    pub level_hist: Mutex<Vec<f32>>,
    pub delivered_since: Mutex<Option<std::time::Instant>>,
    pub phase_since: Mutex<std::time::Instant>,
    pub placement: AtomicBool,
    pub engine_down: AtomicBool,
    pub down_streak: AtomicU64,
    pub supervisor: Mutex<pellin_common::watchdog::Supervisor>,
    pub tick: AtomicU64,
}

pub static UI: OnceLock<Ui> = OnceLock::new();

pub fn ui() -> &'static Ui {
    UI.get().expect("ui initialized")
}

/// Per-take cache for the failure line's saved-confirmation
/// (see current_state): once a take's audio is confirmed on
/// disk it stays confirmed.
static FAILURE_CONFIRMED: Mutex<Option<(String, bool)>> = Mutex::new(None);

pub fn current_state() -> Option<EngineState> {
    if let Some(st) = FIXTURE_STATE.get() {
        return Some(st.clone());
    }
    let mut state = read_state(&exe_dir())?;
    if state.phase == "failed"
        && state
            .failure_line
            .as_deref()
            .map(|l| l.to_lowercase().contains("saved"))
            .unwrap_or(false)
    {
        let dir = exe_dir();
        // Defect pass U2: the engine writes the take's WAV into
        // the inbox BEFORE it publishes the failure, so the
        // recording is already saved at the first failed frame —
        // the old check waited for the compressed store copy,
        // which lands seconds later, and showed a wrong,
        // scarier line in the meantime. Confirmation now accepts
        // either artifact, and a confirmed take is not re-checked
        // on every poll.
        let take_key = state.take_id.clone().unwrap_or_default();
        let cached = FAILURE_CONFIRMED
            .lock()
            .unwrap()
            .as_ref()
            .and_then(|(id, ok)| if *id == take_key { Some(*ok) } else { None });
        let confirmed = match cached {
            Some(ok) => ok,
            None => {
                let map = load_audio_map(&dir);
                let in_store = state
                    .take_id
                    .as_ref()
                    .and_then(|id| map.stored.get(id))
                    .map(|name| {
                        use std::io::Read;
                        let mut header = [0u8; 64];
                        let mut file = match std::fs::File::open(dir.join("takes").join(name)) {
                            Ok(f) => f,
                            Err(_) => return false,
                        };
                        let count = file.read(&mut header).unwrap_or(0);
                        count >= 36
                            && &header[..4] == b"OggS"
                            && header[..count].windows(8).any(|w| w == b"OpusHead")
                    })
                    .unwrap_or(false);
                let in_inbox = state
                    .take_id
                    .as_ref()
                    .map(|id| dir.join("audio-inbox").join(format!("{id}.wav")).exists())
                    .unwrap_or(false);
                let ok = in_store || in_inbox;
                if ok {
                    *FAILURE_CONFIRMED.lock().unwrap() = Some((take_key, true));
                }
                ok
            }
        };
        if !confirmed {
            state.failure_line = Some("Not delivered. Open Past dictations to recover.".into());
        }
    }
    Some(state)
}

pub const CAPSULE_W: i32 = 148;
pub const CAPSULE_H: i32 = 40;

// Isolated, explicit visual evidence mode. Never writes state or starts the engine.
static FIXTURE_STATE: OnceLock<EngineState> = OnceLock::new();
static FIXTURE_NAME: OnceLock<String> = OnceLock::new();

#[cfg(windows)]
fn brand_icon(size: i32) -> isize {
    static CACHE: OnceLock<Mutex<std::collections::HashMap<i32, isize>>> = OnceLock::new();
    let mut cache = CACHE
        .get_or_init(|| Mutex::new(std::collections::HashMap::new()))
        .lock()
        .unwrap();
    *cache.entry(size).or_insert_with(|| create_brand_icon(size))
}

#[cfg(windows)]
fn create_brand_icon(size: i32) -> isize {
    use windows_sys::Win32::UI::WindowsAndMessaging::*;
    static BYTES: &[u8] = include_bytes!("../assets/pellin.ico");
    // An ICO is a directory, not a raw icon resource. Select the closest frame.
    let count = u16::from_le_bytes([BYTES[4], BYTES[5]]) as usize;
    let mut best = (usize::MAX, 0usize, 0usize);
    for i in 0..count {
        let d = 6 + 16 * i;
        let width = if BYTES[d] == 0 { 256 } else { BYTES[d] as i32 };
        let len = u32::from_le_bytes(BYTES[d + 8..d + 12].try_into().unwrap()) as usize;
        let off = u32::from_le_bytes(BYTES[d + 12..d + 16].try_into().unwrap()) as usize;
        // Prefer the smallest frame that is still >= the target
        // (downscaling keeps the mark's bowl readable; upscaling
        // a tiny frame mushes it — defect pass U8).
        let score = if width >= size {
            (width - size) as usize
        } else {
            10_000 + (size - width) as usize
        };
        if score < best.0 {
            best = (score, off, len);
        }
    }
    if best.1 + best.2 > BYTES.len() {
        return 0;
    }
    unsafe {
        CreateIconFromResourceEx(
            BYTES[best.1..].as_ptr() as *mut u8,
            best.2 as u32,
            1,
            0x30000,
            size,
            size,
            0,
        )
    }
}

// ------------------------------------------------------------------ capsule

#[cfg(windows)]
pub mod capsule {
    use super::*;
    use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, RECT, WPARAM};
    use windows_sys::Win32::Graphics::Gdi::{
        BeginPaint, EndPaint, GetMonitorInfoW, MonitorFromPoint, MONITORINFO, PAINTSTRUCT,
    };
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
        GetAsyncKeyState, ReleaseCapture, SetCapture,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::*;

    pub static HWND_VALUE: AtomicU64 = AtomicU64::new(0);
    static DRAG: Mutex<Option<(i32, i32, i32, i32)>> = Mutex::new(None); // cursor x/y, win x/y
    static DRAGGED: AtomicBool = AtomicBool::new(false);

    /// CSS px of transparent window around the pill on every
    /// side (Job 4 slice 2): the HTML surface's drop shadow
    /// (Entry A's --shadow reaches ~30 px) must live inside the
    /// window or the compositor clips it at the window edge.
    /// The page centers the pill in the window; every host-side
    /// position (target_pos, the saved config position) stays
    /// in PILL space and converts at the window call.
    pub const SHADOW_MARGIN: i32 = 24;

    pub fn hwnd() -> HWND {
        HWND_VALUE.load(Ordering::SeqCst) as HWND
    }

    pub fn create(parent: HWND) -> HWND {
        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinCapsuleWindow");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.style = CS_HREDRAW | CS_VREDRAW;
            wc.lpfnWndProc = Some(wnd_proc);
            wc.hInstance = hinst;
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let title = win::wide("Pellin");
            // Slice 2: no WS_EX_LAYERED — the surface is a
            // WebView2 composition visual with its own per-pixel
            // alpha (the Job 1 UpdateLayeredWindow compositor is
            // retired with the GDI paint stack). The window is
            // the pill plus SHADOW_MARGIN of room for its shadow.
            let h = CreateWindowExW(
                WS_EX_TOPMOST
                    | if FIXTURE_NAME.get().is_some() {
                        WS_EX_APPWINDOW
                    } else {
                        WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE
                    },
                class_name.as_ptr(),
                title.as_ptr(),
                WS_POPUP,
                0,
                0,
                win::px(CAPSULE_W + 2 * SHADOW_MARGIN),
                win::px(CAPSULE_H + 2 * SHADOW_MARGIN),
                parent,
                0,
                hinst,
                std::ptr::null(),
            );
            HWND_VALUE.store(h as u64, Ordering::SeqCst);
            if h != 0 {
                surface::bring_up(h);
            }
            h
        }
    }

    /// DWM-virtualized (unaware) coordinates; positions saved after
    /// it are physical. The marker file written on the first
    /// post-fix save distinguishes the two.
    static POS_SAVED_PHYSICAL: std::sync::atomic::AtomicBool =
        std::sync::atomic::AtomicBool::new(false);

    fn saved_pos_is_physical() -> bool {
        if POS_SAVED_PHYSICAL.load(Ordering::SeqCst) {
            return true;
        }
        static CHECKED: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
        *CHECKED.get_or_init(|| exe_dir().join("dpi-pos-v2").exists())
    }

    /// Where the capsule goes: the remembered spot (D6), else
    /// bottom-center of the primary work area, clamped inside it.
    pub fn target_pos() -> (i32, i32) {
        unsafe {
            let mut work: RECT = std::mem::zeroed();
            SystemParametersInfoW(SPI_GETWORKAREA, 0, &mut work as *mut _ as *mut _, 0);
            let cfg = ui().cfg.lock().unwrap();
            let saved = match (cfg.capsule_x, cfg.capsule_y) {
                (Some(x), Some(y)) if saved_pos_is_physical() => Some((x, y)),
                (Some(x), Some(y)) => Some((win::px(x), win::px(y))),
                _ => None,
            };
            let (mut x, mut y) = match saved {
                Some(p) => p,
                _ => (
                    work.left + (work.right - work.left - win::px(CAPSULE_W)) / 2,
                    work.bottom - win::px(CAPSULE_H) - win::px(12),
                ),
            };
            // Clamp inside the work area of the monitor the
            // capsule actually sits on, not always the primary:
            // a capsule saved on a second screen used to be
            // dragged back inside the primary's bounds.
            let mut mi: MONITORINFO = std::mem::zeroed();
            mi.cbSize = std::mem::size_of::<MONITORINFO>() as u32;
            let center = windows_sys::Win32::Foundation::POINT {
                x: x + win::px(CAPSULE_W) / 2,
                y: y + win::px(CAPSULE_H) / 2,
            };
            let mon = MonitorFromPoint(center, 2 /* MONITOR_DEFAULTTONEAREST */);
            let work = if mon != 0 && GetMonitorInfoW(mon, &mut mi) != 0 {
                mi.rcWork
            } else {
                work
            };
            x = x.clamp(work.left, (work.right - win::px(CAPSULE_W)).max(work.left));
            y = y.clamp(work.top, (work.bottom - win::px(CAPSULE_H)).max(work.top));
            (x, y)
        }
    }
    fn system_accent(fallback: u32) -> u32 {
        use windows_sys::Win32::System::Registry::*;
        unsafe {
            let mut color = 0u32;
            let mut n = 4u32;
            let mut ty = 0;
            if RegGetValueW(
                HKEY_CURRENT_USER,
                win::wide("Software\\Microsoft\\Windows\\DWM").as_ptr(),
                win::wide("AccentColor").as_ptr(),
                RRF_RT_REG_DWORD,
                &mut ty,
                &mut color as *mut _ as *mut _,
                &mut n,
            ) == 0
            {
                color & 0x00FFFFFF
            } else {
                fallback
            }
        }
    }

    /// The engine state the surface should show right now.
    /// Live mode reads the watcher thread's cell — never the
    /// disk on the message loop (the mechanism rebuild's rule);
    /// fixture mode reads the fixture state via current_state().
    fn state_for_surface() -> EngineState {
        if FIXTURE_STATE.get().is_some() {
            return current_state().unwrap_or_default();
        }
        crate::app::latest_state().unwrap_or_default()
    }

    /// COLORREF (0x00BBGGRR) -> CSS "#rrggbb".
    fn css(colorref: u32) -> String {
        format!(
            "#{:02x}{:02x}{:02x}",
            colorref & 0xFF,
            (colorref >> 8) & 0xFF,
            (colorref >> 16) & 0xFF
        )
    }

    /// COLORREF -> CSS "r, g, b" triplet (for rgb()/alpha use).
    fn css_rgb(colorref: u32) -> String {
        format!(
            "{}, {}, {}",
            colorref & 0xFF,
            (colorref >> 8) & 0xFF,
            (colorref >> 16) & 0xFF
        )
    }

    /// The Entry A palette the page renders with, computed from
    /// the same sources the GDI face used: tokens_for for the
    /// surfaces and inks, the Windows accent for the meter and
    /// the hands-free ring (system_accent's own fallbacks are
    /// the artifact's #005fb8 light / #60cdff dark), and the
    /// approved artifact's values where the token set has no
    /// member (border-strong, ok/bad, mic, kbd face).
    fn theme_json(cfg: &Config) -> serde_json::Value {
        let tk = tokens_for(cfg);
        let dark = tk.bg == 0x002C2C2C;
        let accent = system_accent(if dark { 0x00FFCD60 } else { 0x00B85F00 });
        serde_json::json!({
            "key": format!("{}-{:06x}", if dark { "dark" } else { "light" }, accent),
            "surface": css(tk.bg),
            "ink": css(tk.ink),
            "muted": css(tk.muted),
            "border": if dark { "#525252" } else { "#cfcfcf" },
            "accent": css(accent),
            "accent_rgb": css_rgb(accent),
            "ok": if dark { "#6ccb8f" } else { "#2e7d52" },
            "bad": if dark { "#ff7a6e" } else { "#c42b1c" },
            "mic": if dark { "#c8c8c8" } else { "#4d4d4d" },
            "work_tick": if dark { "#63798c" } else { "#9db8cf" },
            "kbd_bg": if dark { "#202020" } else { "#f9f9f9" },
            "shadow": if dark {
                "0 10px 32px rgba(0,0,0,.5),0 2px 8px rgba(0,0,0,.4)"
            } else {
                "0 10px 32px rgba(10,14,20,.28),0 2px 8px rgba(10,14,20,.18)"
            },
        })
    }

    /// Show/refresh the capsule surface for the current state.
    /// Slice 2: the page owns all motion (meter smoothing, the
    /// working sweep, the hands-free pulse, the fades); the host
    /// pushes state on change (deduplicated in the surface) and
    /// is therefore always settled — the caller's animation
    /// timer stops at once, and the render-on-change rule is
    /// the push dedupe plus the page's rAF discipline
    /// (PLAN section 1's hard rule).
    pub fn show_at_target() -> bool {
        let h = hwnd();
        if h == 0 {
            return true;
        }
        if surface::is_down() {
            // Degraded mode (PLAN section 7): the surface is
            // down, loudly logged at bring-up/failure; the tray
            // badge shows Down; dictation is untouched.
            if visible() {
                hide();
            }
            return true;
        }
        let st = state_for_surface();
        let placement = ui().placement.load(Ordering::SeqCst);
        let phase: &str = if placement {
            "placement"
        } else if st.phase == "listening" && st.handsfree {
            "handsfree"
        } else {
            st.phase.as_str()
        };
        let show = placement
            || matches!(
                phase,
                "listening" | "working" | "delivered" | "failed" | "handsfree"
            );
        if !show {
            if visible() {
                hide();
            }
            return true;
        }
        surface::push_state(&st, phase);
        if !visible() {
            position_at_target();
            unsafe {
                ShowWindow(h, SW_SHOWNOACTIVATE);
            }
        }
        true
    }

    /// Place the window so the PILL rides at target_pos() with
    /// the last reported pill size, anchored on the center of
    /// the listening rect (PLAN section 2.1): every state grows
    /// and shrinks around the spot the peripheral eye is
    /// trained on. The window is the pill plus SHADOW_MARGIN.
    fn position_at_target() {
        let h = hwnd();
        if h == 0 {
            return;
        }
        let (lx, ly) = target_pos();
        let (pw, ph) = surface::reported_pill_size();
        let win_w = win::px(pw + 2 * SHADOW_MARGIN);
        let win_h = win::px(ph + 2 * SHADOW_MARGIN);
        let cx = lx + win::px(CAPSULE_W) / 2;
        let cy = ly + win::px(CAPSULE_H) / 2;
        unsafe {
            SetWindowPos(
                h,
                HWND_TOPMOST,
                cx - win_w / 2,
                cy - win_h / 2,
                win_w,
                win_h,
                SWP_NOACTIVATE,
            );
        }
        surface::resize_webview();
    }

    pub fn hide() {
        let h = hwnd();
        if h != 0 {
            unsafe {
                ShowWindow(h, SW_HIDE);
            }
        }
        // The page stops every timer and animation when it
        // hears "rest" — hidden surface = zero rendering
        // (PLAN section 1), whichever path hid the window.
        surface::push_rest();
    }

    pub fn visible() -> bool {
        let h = hwnd();
        h != 0 && unsafe { IsWindowVisible(h) != 0 }
    }

    unsafe extern "system" fn wnd_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_PAINT => {
                // The surface's content is retained by the
                // composition host; a paint cycle only needs
                // validating (as under Job 1's compositor).
                let mut ps: PAINTSTRUCT = std::mem::zeroed();
                BeginPaint(h, &mut ps);
                EndPaint(h, &ps);
                0
            }
            WM_SIZE => {
                surface::resize_webview();
                0
            }
            WM_DPICHANGED => {
                log_line(&format!("capsule: WM_DPICHANGED dpi={}", wparam & 0xFFFF));
                surface::resize_webview();
                0
            }
            WM_LBUTTONDOWN => {
                if ui().placement.load(Ordering::SeqCst) {
                    let mut rect: RECT = std::mem::zeroed();
                    GetWindowRect(h, &mut rect);
                    let mut pt = windows_sys::Win32::Foundation::POINT { x: 0, y: 0 };
                    GetCursorPos(&mut pt);
                    *DRAG.lock().unwrap() =
                        Some((pt.x - rect.left, pt.y - rect.top, rect.left, rect.top));
                    DRAGGED.store(false, Ordering::SeqCst);
                    SetCapture(h);
                } else {
                    surface::forward_mouse(msg, wparam, lparam);
                }
                // A click on the failure capsule deliberately
                // does nothing (defect pass F9): Enter hears it
                // again, Esc dismisses — a stray click must not
                // throw the recovery away. The page's keycaps
                // are the only clickable targets, by design.
                0
            }
            WM_MOUSEMOVE => {
                if ui().placement.load(Ordering::SeqCst) {
                    if let Some((off_x, off_y, _, _)) = *DRAG.lock().unwrap() {
                        let mut pt = windows_sys::Win32::Foundation::POINT { x: 0, y: 0 };
                        unsafe {
                            GetCursorPos(&mut pt);
                            SetWindowPos(
                                h,
                                HWND_TOPMOST,
                                pt.x - off_x,
                                pt.y - off_y,
                                0,
                                0,
                                SWP_NOSIZE | SWP_NOACTIVATE,
                            );
                        }
                        DRAGGED.store(true, Ordering::SeqCst);
                    }
                } else {
                    surface::forward_mouse(msg, wparam, lparam);
                }
                0
            }
            WM_LBUTTONUP => {
                if ui().placement.load(Ordering::SeqCst) {
                    unsafe {
                        ReleaseCapture();
                    }
                    let was_drag = DRAGGED.swap(false, Ordering::SeqCst);
                    *DRAG.lock().unwrap() = None;
                    if was_drag {
                        end_placement_save();
                    }
                } else {
                    surface::forward_mouse(msg, wparam, lparam);
                }
                0
            }
            WM_RBUTTONUP => {
                // Anywhere-click also confirms placement (no drag).
                if ui().placement.load(Ordering::SeqCst) {
                    end_placement_save();
                } else {
                    surface::forward_mouse(msg, wparam, lparam);
                }
                0
            }
            WM_RBUTTONDOWN | WM_MOUSEWHEEL => {
                if !ui().placement.load(Ordering::SeqCst) {
                    surface::forward_mouse(msg, wparam, lparam);
                }
                0
            }
            _ => unsafe { DefWindowProcW(h, msg, wparam, lparam) },
        }
    }

    // ----------------------------------------------------------
    // The WebView2 surface (Job 4, slice 2)
    //
    // The capsule's HTML page hosted in WebView2 via the
    // composition controller + DirectComposition, per slice 1's
    // proven recipes: DefaultBackgroundColor transparent (the
    // opaque-white trap); physical-pixel bounds + zoom 1.0 +
    // an explicit RasterizationScale (the double-scaling trap);
    // the host re-pushes its state whenever a page signals
    // ready (a recreated surface starts blank); orphaned
    // WebView2 trees are reaped by user-data folder at startup
    // (a force-killed host leaves one behind); the runtime
    // version is logged at every startup with the drift
    // marker on change (PLAN section 7's instrument, live).
    //
    // COM discipline: every WebView2 object is created and
    // used on the companion's UI thread only. The statics are
    // hand-off containers for that thread; event handlers fire
    // on it; the state watcher thread never touches them (it
    // posts to the loop, which calls push_state).
    pub mod surface {
        use super::*;
        use std::ffi::c_void;
        use webview2_com::Microsoft::Web::WebView2::Win32::*;
        use webview2_com::*;
        use windows::core::{Interface, Result as WResult, BOOL, HSTRING, PCWSTR, PWSTR};
        use windows::Win32::Foundation::HWND as WHWND;
        use windows::Win32::Graphics::DirectComposition::{
            DCompositionCreateDevice, IDCompositionDevice, IDCompositionTarget, IDCompositionVisual,
        };
        use windows::Win32::Graphics::Dxgi::IDXGIDevice;
        use windows::Win32::System::Com::{
            CoInitializeEx, CoTaskMemFree, COINIT_APARTMENTTHREADED,
        };
        use windows::Win32::UI::HiDpi::GetDpiForWindow;

        const CAPSULE_HTML: &str = include_str!("../assets/capsule.html");
        const CAPSULE_CLAMP_HTML: &str = include_str!("../assets/capsule-clamp.html");

        static T0: OnceLock<std::time::Instant> = OnceLock::new();
        static DOWN: AtomicBool = AtomicBool::new(false);
        static SEQ: AtomicU64 = AtomicU64::new(0);
        static LAST_PUSH: Mutex<String> = Mutex::new(String::new());
        static LAST_FULL: Mutex<String> = Mutex::new(String::new());
        static PILL_CSS: Mutex<(i32, i32)> = Mutex::new((CAPSULE_W, CAPSULE_H));
        static NAV_GATE: AtomicBool = AtomicBool::new(false);

        struct ComState {
            // Held for their lifetimes (the controller and
            // webview die with them); never read directly.
            _env: ICoreWebView2Environment,
            _comp: ICoreWebView2CompositionController,
            webview: ICoreWebView2,
            _device: IDCompositionDevice,
            _target: IDCompositionTarget,
        }
        unsafe impl Send for ComState {}
        static COM: Mutex<Option<ComState>> = Mutex::new(None);

        /// The composition controller, duplicated into its own
        /// cell: WM_SIZE arrives synchronously inside
        /// SetWindowPos calls that may already hold other
        /// locks, so the resize/input paths never take COM.
        #[derive(Clone)]
        struct CompCtl(ICoreWebView2CompositionController);
        unsafe impl Send for CompCtl {}
        static COMP: Mutex<Option<CompCtl>> = Mutex::new(None);

        /// First line of main(): the cold-start clock the
        /// SURFACE_READY / PAGE_READY log lines measure from.
        pub fn mark_start() {
            T0.set(std::time::Instant::now()).ok();
        }

        fn ms() -> u128 {
            T0.get().map(|t| t.elapsed().as_millis()).unwrap_or(0)
        }

        pub fn is_down() -> bool {
            DOWN.load(Ordering::SeqCst)
        }

        /// The one WebView2 environment: a user-data folder
        /// hosts exactly one, and the capsule's bring-up owns
        /// it. The sheet surface (Job 4 slice 3) creates its
        /// own composition controller from this environment;
        /// None while the surface is down or not yet up, which
        /// the sheet reads as "fall back to the caretaker GDI
        /// sheet" — the sheet is never a dead end.
        pub fn environment() -> Option<ICoreWebView2Environment> {
            COM.lock().unwrap().as_ref().map(|c| c._env.clone())
        }

        fn whwnd(h: HWND) -> WHWND {
            WHWND(h as *mut c_void)
        }

        fn udf_dir() -> PathBuf {
            exe_dir().join("webview2-udf")
        }

        fn wide(s: &str) -> Vec<u16> {
            s.encode_utf16().chain(std::iter::once(0)).collect()
        }

        unsafe fn pwstr_to_string(p: PWSTR) -> String {
            if p.is_null() {
                return String::new();
            }
            let s = p.to_string().unwrap_or_default();
            CoTaskMemFree(Some(p.0 as *const c_void));
            s
        }

        // -------------------------------------------------- bring-up

        pub fn bring_up(hwnd: HWND) {
            // A prior run's orphaned tree first: it can hold
            // the user-data folder against this run.
            reap_orphans(&udf_dir());
            // The startup runtime check + drift instrument
            // (PLAN section 7): version logged at every start;
            // a change writes the trip marker.
            match query_runtime_version() {
                Some(v) => drift_check(&v),
                None => {
                    down("no WebView2 runtime version available at startup (ENV_FAIL)");
                    return;
                }
            }
            // Eager user-data folder (slice 1): its creation
            // cost 2,836 ms on a clean machine's first-ever
            // start. It is paid here, at companion start —
            // never at first dictation. (What remains an
            // installer concern: pre-creating it before the
            // companion's first start ever.)
            let udf = udf_dir();
            let _ = std::fs::create_dir_all(&udf);
            unsafe {
                let hr = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
                if hr.is_err() {
                    log_line(&format!("surface: CoInitializeEx -> {hr:?}"));
                }
            }
            let env = match create_environment(&udf) {
                Ok(e) => e,
                Err(e) => {
                    down(&format!("environment creation failed: {e}"));
                    return;
                }
            };
            log_line(&format!("surface: environment created ms={}", ms()));
            if !build_controller(hwnd, env) {
                return;
            }
            navigate(CAPSULE_HTML);
            log_line(&format!("SURFACE_READY ms={}", ms()));
        }

        fn down(why: &str) {
            log_line(&format!("SURFACE_DOWN: {why}"));
            DOWN.store(true, Ordering::SeqCst);
            let h = super::hwnd();
            if h != 0 {
                unsafe {
                    ShowWindow(h, SW_HIDE);
                }
            }
        }

        fn query_runtime_version() -> Option<String> {
            unsafe {
                let mut ver = PWSTR::null();
                match GetAvailableCoreWebView2BrowserVersionString(PCWSTR::null(), &mut ver) {
                    Ok(()) => {
                        let s = pwstr_to_string(ver);
                        if s.is_empty() {
                            None
                        } else {
                            Some(s)
                        }
                    }
                    Err(e) => {
                        log_line(&format!("surface: runtime version query failed: {e:?}"));
                        None
                    }
                }
            }
        }

        /// PLAN section 7's drift instrument: the baseline
        /// lives beside the binaries (a file, never a config
        /// key — the caretaker's parser never sees it); a
        /// version change logs loudly and drops drift-trip.txt
        /// for the maintenance loop.
        fn drift_check(current: &str) {
            let ver_file = exe_dir().join("wv2-version.txt");
            let prev = std::fs::read_to_string(&ver_file)
                .ok()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            log_line(&format!("WV2_VERSION {current}"));
            match prev {
                Some(p) if p != current => {
                    log_line(&format!("WV2_VERSION_CHANGED {p} -> {current}"));
                    let _ = std::fs::write(
                        exe_dir().join("drift-trip.txt"),
                        format!("VERSION_CHANGED {p} -> {current} at {}\n", now_unix()),
                    );
                }
                Some(_) => log_line("WV2 version unchanged since last start"),
                None => log_line("WV2 first recorded version (no baseline yet)"),
            }
            let _ = std::fs::write(&ver_file, current);
        }

        fn create_environment(
            udf: &PathBuf,
        ) -> std::result::Result<ICoreWebView2Environment, String> {
            let udf_w = wide(&udf.to_string_lossy());
            let options = CoreWebView2EnvironmentOptions::default();
            let options_iface: ICoreWebView2EnvironmentOptions = options.into();
            let (tx, rx) = std::sync::mpsc::channel::<WResult<ICoreWebView2Environment>>();
            let tx2 = tx.clone();
            let handler = CreateCoreWebView2EnvironmentCompletedHandler::create(Box::new(
                move |error_code, environment| {
                    error_code?;
                    let env = environment.ok_or_else(|| {
                        windows::core::Error::from(windows::core::HRESULT(-2147467261))
                    })?;
                    let _ = tx2.send(Ok(env));
                    Ok(())
                },
            ));
            let initiated = unsafe {
                CreateCoreWebView2EnvironmentWithOptions(
                    PCWSTR::null(),
                    PCWSTR(udf_w.as_ptr()),
                    &options_iface,
                    &handler,
                )
            };
            match initiated {
                Err(e) => Err(format!("environment creation failed: {e:?}")),
                Ok(()) => match crate::pump_wait(
                    &rx,
                    pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS,
                ) {
                    Ok(Ok(env)) => Ok(env),
                    Ok(Err(e)) => Err(format!("environment creation failed: {e:?}")),
                    Err(crate::PumpWaitError::Timeout) => Err(format!(
                        "environment creation timed out after {} ms (bounded wait)",
                        pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS
                    )),
                    Err(crate::PumpWaitError::Disconnected) => {
                        Err("environment creation handler disconnected".to_string())
                    }
                },
            }
        }

        fn build_controller(hwnd: HWND, env: ICoreWebView2Environment) -> bool {
            let env3: ICoreWebView2Environment3 = match env.cast() {
                Ok(e) => e,
                Err(e) => {
                    down(&format!("no Environment3: {e:?}"));
                    return false;
                }
            };
            let (tx, rx) =
                std::sync::mpsc::channel::<WResult<ICoreWebView2CompositionController>>();
            let tx2 = tx.clone();
            let wh = whwnd(hwnd);
            let handler = CreateCoreWebView2CompositionControllerCompletedHandler::create(
                Box::new(move |error_code, controller| {
                    error_code?;
                    let c = controller.ok_or_else(|| {
                        windows::core::Error::from(windows::core::HRESULT(-2147467261))
                    })?;
                    let _ = tx2.send(Ok(c));
                    Ok(())
                }),
            );
            let initiated = unsafe { env3.CreateCoreWebView2CompositionController(wh, &handler) };
            let comp = match initiated {
                Err(e) => {
                    down(&format!("composition controller failed: {e:?}"));
                    return false;
                }
                Ok(()) => match crate::pump_wait(
                    &rx,
                    pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS,
                ) {
                    Ok(Ok(c)) => c,
                    Ok(Err(e)) => {
                        down(&format!("composition controller failed: {e:?}"));
                        return false;
                    }
                    Err(crate::PumpWaitError::Timeout) => {
                        down(&format!(
                            "composition controller timed out after {} ms (bounded wait)",
                            pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS
                        ));
                        return false;
                    }
                    Err(crate::PumpWaitError::Disconnected) => {
                        down("composition controller handler disconnected");
                        return false;
                    }
                },
            };
            let ctrl: ICoreWebView2Controller = match comp.cast() {
                Ok(c) => c,
                Err(e) => {
                    down(&format!(
                        "composition controller is not a controller: {e:?}"
                    ));
                    return false;
                }
            };
            let webview = match unsafe { ctrl.CoreWebView2() } {
                Ok(w) => w,
                Err(e) => {
                    down(&format!("no CoreWebView2: {e:?}"));
                    return false;
                }
            };
            unsafe {
                // The opaque-white trap (slice 1 finding 1a):
                // the composition host clears with the
                // controller's DefaultBackgroundColor, which
                // defaults to opaque white.
                let transparent = COREWEBVIEW2_COLOR {
                    A: 0,
                    R: 0,
                    G: 0,
                    B: 0,
                };
                match ctrl.cast::<ICoreWebView2Controller2>() {
                    Ok(ctrl2) => {
                        if let Err(e) = ctrl2.SetDefaultBackgroundColor(transparent) {
                            log_line(&format!("surface: SetDefaultBackgroundColor failed: {e:?}"));
                        }
                    }
                    Err(e) => log_line(&format!("surface: no ICoreWebView2Controller2: {e:?}")),
                }
                // Web tells (PLAN section 3): no browser
                // context menu, no devtools, no zoom, no
                // status bar — the surface must not announce
                // itself as a browser.
                if let Ok(settings) = webview.Settings() {
                    let _ = settings.SetAreDefaultContextMenusEnabled(false);
                    let _ = settings.SetAreDevToolsEnabled(false);
                    let _ = settings.SetIsZoomControlEnabled(false);
                    let _ = settings.SetIsStatusBarEnabled(false);
                }
                let _ = ctrl.SetIsVisible(true);

                let mut token = 0i64;
                let msg_handler = WebMessageReceivedEventHandler::create(Box::new(|_wv, args| {
                    if let Some(args) = args {
                        let mut pw = PWSTR::null();
                        if args.TryGetWebMessageAsString(&mut pw).is_ok() {
                            let s = pwstr_to_string(pw);
                            handle_web_message(&s);
                        }
                    }
                    Ok(())
                }));
                let _ = webview.add_WebMessageReceived(&msg_handler, &mut token);

                let mut token2 = 0i64;
                let pf_handler = ProcessFailedEventHandler::create(Box::new(|_wv, args| {
                    let mut kind = COREWEBVIEW2_PROCESS_FAILED_KIND(0);
                    if let Some(a) = &args {
                        let _ = a.ProcessFailedKind(&mut kind);
                    }
                    down(&format!("ProcessFailed kind={}", kind.0));
                    Ok(())
                }));
                let _ = webview.add_ProcessFailed(&pf_handler, &mut token2);

                // Navigation is locked to the host's own page
                // (PLAN section 3 tell (e)): navigate() arms
                // the gate for exactly one navigation; anything
                // else is refused.
                let mut token3 = 0i64;
                let nav_handler = NavigationStartingEventHandler::create(Box::new(|_wv, args| {
                    if !NAV_GATE.swap(false, Ordering::SeqCst) {
                        if let Some(a) = &args {
                            let _ = a.SetCancel(true);
                            log_line("surface: navigation away from the capsule page refused");
                        }
                    }
                    Ok(())
                }));
                let _ = webview.add_NavigationStarting(&nav_handler, &mut token3);

                let mut token4 = 0i64;
                let done_handler =
                    NavigationCompletedEventHandler::create(Box::new(|_wv, args| {
                        let mut ok = BOOL(0);
                        if let Some(a) = &args {
                            let _ = a.IsSuccess(&mut ok);
                        }
                        log_line(&format!(
                            "surface: NavigationCompleted success={}",
                            ok.as_bool()
                        ));
                        Ok(())
                    }));
                let _ = webview.add_NavigationCompleted(&done_handler, &mut token4);
            }
            // DirectComposition: device -> target(HWND) ->
            // root visual; the controller renders into it.
            unsafe {
                match (|| -> WResult<(IDCompositionDevice, IDCompositionTarget, IDCompositionVisual)> {
                    let device: IDCompositionDevice = DCompositionCreateDevice(None::<&IDXGIDevice>)?;
                    let target = device.CreateTargetForHwnd(whwnd(hwnd), true)?;
                    let root = device.CreateVisual()?;
                    target.SetRoot(&root)?;
                    comp.SetRootVisualTarget(&root)?;
                    device.Commit()?;
                    Ok((device, target, root))
                })() {
                    Ok((device, target, _root)) => {
                        *COMP.lock().unwrap() = Some(CompCtl(comp.clone()));
                        *COM.lock().unwrap() = Some(ComState {
                            _env: env,
                            _comp: comp,
                            webview,
                            _device: device,
                            _target: target,
                        });
                        resize_webview();
                        true
                    }
                    Err(e) => {
                        down(&format!("DirectComposition setup failed: {e:?}"));
                        false
                    }
                }
            }
        }

        fn navigate(html: &str) {
            NAV_GATE.store(true, Ordering::SeqCst);
            let com = COM.lock().unwrap();
            if let Some(c) = com.as_ref() {
                unsafe {
                    match c.webview.NavigateToString(&HSTRING::from(html)) {
                        Ok(()) => {}
                        Err(e) => log_line(&format!("surface: NavigateToString failed: {e:?}")),
                    }
                }
            }
        }

        // -------------------------------------------------- state flow

        fn post_json(text: &str) {
            let com = COM.lock().unwrap();
            if let Some(c) = com.as_ref() {
                unsafe {
                    let _ = c.webview.PostWebMessageAsJson(&HSTRING::from(text));
                }
            }
        }

        /// Push the engine state to the page, deduplicated on
        /// everything except the sequence number: an unchanged
        /// state is never re-pushed (render-on-change).
        pub fn push_state(st: &EngineState, phase: &str) {
            if DOWN.load(Ordering::SeqCst) {
                return;
            }
            let body = serde_json::json!({
                "kind": "state",
                "phase": phase,
                "level": st.level,
                "progress": st.progress,
                "failure_line": st.failure_line,
                "take_id": st.take_id,
                "theme": super::theme_json(&ui().cfg.lock().unwrap()),
            });
            let key = body.to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if *last == key {
                    return;
                }
                *last = key;
            }
            let seq = SEQ.fetch_add(1, Ordering::SeqCst) + 1;
            let mut full = body;
            full["seq"] = serde_json::json!(seq);
            let text = full.to_string();
            *LAST_FULL.lock().unwrap() = text.clone();
            post_json(&text);
        }

        /// Tell the page the capsule is hidden: it stops every
        /// timer and animation (hidden = zero rendering).
        pub fn push_rest() {
            if DOWN.load(Ordering::SeqCst) {
                return;
            }
            let key = "{\"kind\":\"state\",\"phase\":\"rest\"}".to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if *last == key {
                    return;
                }
                *last = key;
            }
            let seq = SEQ.fetch_add(1, Ordering::SeqCst) + 1;
            let text = format!("{{\"kind\":\"state\",\"phase\":\"rest\",\"seq\":{seq}}}");
            *LAST_FULL.lock().unwrap() = text.clone();
            post_json(&text);
        }

        pub fn reported_pill_size() -> (i32, i32) {
            *PILL_CSS.lock().unwrap()
        }

        /// The DPI recipe slice 1 proved: physical-pixel
        /// bounds, zoom 1.0, and an explicit RasterizationScale
        /// (the naive SetBoundsAndZoomFactor scale double-
        /// scales under composition hosting).
        pub fn resize_webview() {
            let comp = COMP.lock().unwrap().clone();
            let Some(ctrl) = comp
                .as_ref()
                .and_then(|c| c.0.cast::<ICoreWebView2Controller>().ok())
            else {
                return;
            };
            let h = super::hwnd();
            if h == 0 {
                return;
            }
            unsafe {
                let mut rect: RECT = std::mem::zeroed();
                GetClientRect(h, &mut rect);
                let dpi = GetDpiForWindow(whwnd(h)) as f64;
                let scale = if dpi == 0.0 { 1.0 } else { dpi / 96.0 };
                let wrect = windows::Win32::Foundation::RECT {
                    left: rect.left,
                    top: rect.top,
                    right: rect.right,
                    bottom: rect.bottom,
                };
                let _ = ctrl.SetBoundsAndZoomFactor(wrect, 1.0);
                if let Ok(ctrl3) = ctrl.cast::<ICoreWebView2Controller3>() {
                    let _ = ctrl3.SetRasterizationScale(scale);
                }
            }
        }

        /// Forward host-window mouse input to the page (the
        /// composition controller takes no input on its own).
        /// Lock-light by design: COMP only, cloned out before
        /// the call — input is never sent under a state lock.
        pub fn forward_mouse(msg: u32, wparam: WPARAM, lparam: LPARAM) {
            let comp = COMP.lock().unwrap().clone();
            let Some(comp) = comp else { return };
            let kind = match msg {
                WM_MOUSEMOVE => COREWEBVIEW2_MOUSE_EVENT_KIND_MOVE,
                WM_LBUTTONDOWN => COREWEBVIEW2_MOUSE_EVENT_KIND_LEFT_BUTTON_DOWN,
                WM_LBUTTONUP => COREWEBVIEW2_MOUSE_EVENT_KIND_LEFT_BUTTON_UP,
                WM_RBUTTONDOWN => COREWEBVIEW2_MOUSE_EVENT_KIND_RIGHT_BUTTON_DOWN,
                WM_RBUTTONUP => COREWEBVIEW2_MOUSE_EVENT_KIND_RIGHT_BUTTON_UP,
                WM_MOUSEWHEEL => COREWEBVIEW2_MOUSE_EVENT_KIND_WHEEL,
                _ => return,
            };
            let lp = lparam as u32;
            let x = (lp & 0xffff) as i16 as i32;
            let y = ((lp >> 16) & 0xffff) as i16 as i32;
            let mut keys = COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS(0);
            if wparam & 0x0001 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_LEFT_BUTTON;
            }
            if wparam & 0x0002 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_RIGHT_BUTTON;
            }
            if wparam & 0x0008 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_CONTROL;
            }
            if wparam & 0x0004 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_SHIFT;
            }
            let data = if msg == WM_MOUSEWHEEL {
                (((wparam >> 16) & 0xffff) as i16 as i32) as u32
            } else {
                0
            };
            unsafe {
                let _ = comp.0.SendMouseInput(
                    kind,
                    keys,
                    data,
                    windows::Win32::Foundation::POINT { x, y },
                );
            }
        }

        // -------------------------------------------------- page -> host

        fn handle_web_message(text: &str) {
            let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else {
                log_line(&format!("surface webmsg unparsed: {text}"));
                return;
            };
            match v.get("type").and_then(|t| t.as_str()).unwrap_or("") {
                "ready" => {
                    let page = v
                        .get("page")
                        .and_then(|p| p.as_str())
                        .unwrap_or("?")
                        .to_string();
                    log_line(&format!("PAGE_READY ms={} page={page}", ms()));
                    // A (re)created surface starts blank; the
                    // host owns the state, so re-push it
                    // (slice 1 finding 2). The clamp fixture
                    // owns its own state and is left alone.
                    if page == "capsule" {
                        let last = LAST_FULL.lock().unwrap().clone();
                        if !last.is_empty() {
                            post_json(&last);
                        }
                    }
                }
                "report_size" => {
                    let w = v.get("w").and_then(|x| x.as_f64()).unwrap_or(0.0);
                    let hh = v.get("h").and_then(|x| x.as_f64()).unwrap_or(0.0);
                    apply_report_size(w, hh);
                }
                "meter_paint" => log_line(&format!("METER_PAINT {text}")),
                "audit_result" => log_line(&format!("AUDIT {text}")),
                "intent" => handle_intent(&v),
                other => log_line(&format!("surface webmsg type={other}: {text}")),
            }
        }

        fn apply_report_size(w_css: f64, h_css: f64) {
            let w = w_css.round() as i32;
            let h = h_css.round() as i32;
            if w <= 0 || h <= 0 {
                return;
            }
            {
                let mut pill = PILL_CSS.lock().unwrap();
                if *pill == (w, h) {
                    return;
                }
                *pill = (w, h);
            }
            // Placement drags the window itself; a size report
            // must never fight the user's hand.
            if ui().placement.load(Ordering::SeqCst) {
                return;
            }
            if super::visible() {
                super::position_at_target();
            }
        }

        /// Surface intents execute against the file contract
        /// exactly as the caretaker's own controls do (PLAN
        /// section 1: intents up, the host executes). Try
        /// again mirrors the takes sheet's button-for-button:
        /// ensure the retry WAV, then the retry command.
        fn handle_intent(v: &serde_json::Value) {
            let name = v.get("name").and_then(|n| n.as_str()).unwrap_or("");
            match name {
                "try_again" => {
                    let st = super::state_for_surface();
                    if st.phase == "failed" {
                        if let Some(id) = st.take_id.clone() {
                            crate::ensure_retry_wav(&exe_dir(), &id);
                            let _ = push_command(
                                &exe_dir(),
                                "commands",
                                &Command {
                                    kind: "retry".to_string(),
                                    take_id: Some(id.clone()),
                                },
                            );
                            log_line(&format!("capsule intent: try_again {id}"));
                        }
                    }
                }
                "dismiss" => {
                    let _ = push_command(
                        &exe_dir(),
                        "commands",
                        &Command {
                            kind: "dismiss_failure".to_string(),
                            take_id: None,
                        },
                    );
                    log_line("capsule intent: dismiss");
                }
                _ => log_line(&format!("capsule intent: {name} (no action)")),
            }
        }

        // -------------------------------------------------- test hooks

        /// commands-ui: capsule_audit — the loaded page runs
        /// its P-OVERLAP(a) self-audit and posts the result,
        /// which lands in Pellin.log as an AUDIT line.
        pub fn audit() {
            post_json("{\"kind\":\"cmd\",\"cmd\":\"audit\"}");
        }

        /// commands-ui: capsule_clamp — load the must-fail
        /// fixture page (its failure line is clamped to 70 px;
        /// a working audit MUST fail it on the glyph layer).
        pub fn show_clamp() {
            navigate(CAPSULE_CLAMP_HTML);
        }

        /// commands-ui: capsule_page — return to the real page.
        pub fn show_capsule() {
            navigate(CAPSULE_HTML);
        }

        // -------------------------------------------------- orphan reap

        /// Startup reap (slice 1 finding 4): a force-killed
        /// companion orphans its WebView2 tree, and the orphan
        /// can hold the user-data folder against the new run.
        /// A msedgewebview2.exe whose command line names OUR
        /// user-data folder belongs to a dead run of this app
        /// — the folder path is unique to this exe_dir — and
        /// is terminated. Nothing is killed on suspicion: the
        /// image name and the full command line must both
        /// match, and an unreadable command line means hands
        /// off.
        fn reap_orphans(udf: &PathBuf) {
            use windows_sys::Win32::System::Diagnostics::ToolHelp::{
                CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W,
                TH32CS_SNAPPROCESS,
            };
            use windows_sys::Win32::System::Threading::{
                OpenProcess, TerminateProcess, PROCESS_TERMINATE,
            };
            let needle = udf.to_string_lossy().to_lowercase();
            unsafe {
                let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
                if snap == 0 || snap == -1 {
                    return;
                }
                let mut e: PROCESSENTRY32W = std::mem::zeroed();
                e.dwSize = std::mem::size_of::<PROCESSENTRY32W>() as u32;
                if Process32FirstW(snap, &mut e) != 0 {
                    loop {
                        let end = e
                            .szExeFile
                            .iter()
                            .position(|&c| c == 0)
                            .unwrap_or(e.szExeFile.len());
                        let name = String::from_utf16_lossy(&e.szExeFile[..end]);
                        if name.eq_ignore_ascii_case("msedgewebview2.exe") {
                            if let Some(cmd) = process_command_line(e.th32ProcessID) {
                                if cmd.to_lowercase().contains(&needle) {
                                    let hproc = OpenProcess(PROCESS_TERMINATE, 0, e.th32ProcessID);
                                    if hproc != 0 {
                                        TerminateProcess(hproc, 1);
                                        windows_sys::Win32::Foundation::CloseHandle(hproc);
                                        log_line(&format!(
                                            "surface: reaped orphaned WebView2 process {}",
                                            e.th32ProcessID
                                        ));
                                    }
                                }
                            }
                        }
                        if Process32NextW(snap, &mut e) == 0 {
                            break;
                        }
                    }
                }
                windows_sys::Win32::Foundation::CloseHandle(snap);
            }
        }

        #[repr(C)]
        struct ProcessBasicInformation {
            exit_status: isize,
            peb_base: *mut u8,
            affinity: usize,
            base_priority: i32,
            unique_pid: usize,
            inherited_from: usize,
        }

        #[link(name = "ntdll")]
        extern "system" {
            fn NtQueryInformationProcess(
                process: windows_sys::Win32::Foundation::HANDLE,
                class: i32,
                info: *mut c_void,
                len: u32,
                ret_len: *mut u32,
            ) -> i32;
        }

        /// Read a process's command line through its PEB
        /// (64-bit layout: PEB.ProcessParameters at +0x20,
        /// RTL_USER_PROCESS_PARAMETERS.CommandLine
        /// UNICODE_STRING at +0x70, its Buffer at +0x78).
        fn process_command_line(pid: u32) -> Option<String> {
            use windows_sys::Win32::System::Diagnostics::Debug::ReadProcessMemory;
            use windows_sys::Win32::System::Threading::{
                OpenProcess, PROCESS_QUERY_INFORMATION, PROCESS_VM_READ,
            };
            unsafe {
                let h = OpenProcess(PROCESS_QUERY_INFORMATION | PROCESS_VM_READ, 0, pid);
                if h == 0 {
                    return None;
                }
                let out = (|| {
                    let mut pbi: ProcessBasicInformation = std::mem::zeroed();
                    let st = NtQueryInformationProcess(
                        h,
                        0,
                        &mut pbi as *mut _ as *mut c_void,
                        std::mem::size_of::<ProcessBasicInformation>() as u32,
                        std::ptr::null_mut(),
                    );
                    if st != 0 || pbi.peb_base.is_null() {
                        return None;
                    }
                    let mut params: *mut u8 = std::ptr::null_mut();
                    if ReadProcessMemory(
                        h,
                        pbi.peb_base.add(0x20) as *const c_void,
                        &mut params as *mut _ as *mut c_void,
                        8,
                        std::ptr::null_mut(),
                    ) == 0
                        || params.is_null()
                    {
                        return None;
                    }
                    let mut len: u16 = 0;
                    let mut buf: *mut u16 = std::ptr::null_mut();
                    if ReadProcessMemory(
                        h,
                        params.add(0x70) as *const c_void,
                        &mut len as *mut _ as *mut c_void,
                        2,
                        std::ptr::null_mut(),
                    ) == 0
                    {
                        return None;
                    }
                    if ReadProcessMemory(
                        h,
                        params.add(0x78) as *const c_void,
                        &mut buf as *mut _ as *mut c_void,
                        8,
                        std::ptr::null_mut(),
                    ) == 0
                        || buf.is_null()
                        || len == 0
                    {
                        return None;
                    }
                    let mut units = vec![0u16; (len / 2) as usize];
                    if ReadProcessMemory(
                        h,
                        buf as *const c_void,
                        units.as_mut_ptr() as *mut c_void,
                        len as usize,
                        std::ptr::null_mut(),
                    ) == 0
                    {
                        return None;
                    }
                    Some(String::from_utf16_lossy(&units))
                })();
                windows_sys::Win32::Foundation::CloseHandle(h);
                out
            }
        }
    }

    static PRE_PLACEMENT: Mutex<Option<(i32, i32)>> = Mutex::new(None);

    /// Placement opens: remember where the capsule sits, so Esc
    /// can cancel back to exactly it (Entry A: "Esc cancels" —
    /// the shipped build saved on Esc instead; fixed in the
    /// Nov 8 polish pass).
    pub fn begin_placement() {
        let h = hwnd();
        if h == 0 {
            return;
        }
        unsafe {
            let mut rect: RECT = std::mem::zeroed();
            GetWindowRect(h, &mut rect);
            *PRE_PLACEMENT.lock().unwrap() = Some((rect.left, rect.top));
        }
    }

    /// Placement cancelled (Esc): restore the position the
    /// capsule had when placement opened; nothing is persisted.
    pub fn end_placement_cancel() {
        let h = hwnd();
        if let Some((x, y)) = PRE_PLACEMENT.lock().unwrap().take() {
            if h != 0 {
                unsafe {
                    let mut rect: RECT = std::mem::zeroed();
                    GetWindowRect(h, &mut rect);
                    SetWindowPos(
                        h,
                        HWND_TOPMOST,
                        x,
                        y,
                        rect.right - rect.left,
                        rect.bottom - rect.top,
                        SWP_NOACTIVATE,
                    );
                }
            }
            log_line("placement cancelled - position restored");
        }
        ui().placement.store(false, Ordering::SeqCst);
        hide();
    }

    /// Placement ends: persist the capsule position (config is the
    /// companion's to edit; the engine only reads config back).
    pub fn end_placement_save() {
        let h = hwnd();
        unsafe {
            let mut rect: RECT = std::mem::zeroed();
            GetWindowRect(h, &mut rect);
            let mut cfg = ui().cfg.lock().unwrap();
            // Slice 2: the window rect includes the surface's
            // SHADOW_MARGIN; saved positions are PILL space.
            cfg.capsule_x = Some(rect.left + win::px(SHADOW_MARGIN));
            cfg.capsule_y = Some(rect.top + win::px(SHADOW_MARGIN));
            let _ = cfg.save(&exe_dir());
            POS_SAVED_PHYSICAL.store(true, Ordering::SeqCst);
            let _ = std::fs::write(exe_dir().join("dpi-pos-v2"), b"1");
            log_line(&format!(
                "capsule position saved: {},{}",
                rect.left, rect.top
            ));
        }
        ui().placement.store(false, Ordering::SeqCst);
        hide();
    }

    /// While placement is open, Esc cancels (polled by the
    /// main window's timer; the capsule never takes focus).
    pub fn placement_esc_pressed() -> bool {
        unsafe { (GetAsyncKeyState(0x1B) as i32 & 0x8000) != 0 }
    }
}

// ------------------------------------------------------------------ sheets

#[cfg(windows)]
pub mod sheets {
    use super::*;
    use pellin_common::TakeRecord;
    use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
    use windows_sys::Win32::Graphics::Gdi::*;
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::EnableWindow;
    use windows_sys::Win32::UI::WindowsAndMessaging::*;

    pub static SETTINGS_HWND: AtomicU64 = AtomicU64::new(0);
    pub static TAKES_HWND: AtomicU64 = AtomicU64::new(0);
    static TAKES_DATA: Mutex<Vec<TakeRecord>> = Mutex::new(Vec::new());
    /// Job 1 (H3): the selection update_take_detail last laid
    /// out; None means no layout yet (set every row), and is
    /// reset by refresh_takes_list.
    static SHEET_LAST_SEL: Mutex<Option<i32>> = Mutex::new(None);

    /// Job 4 slice 3: THE sheet width token — one constant, one
    /// place. The takes sheet's content width in CSS px, per
    /// PLAN section 2.2 (380). The host window adds the surface
    /// shadow margin on both sides; the page asserts its own
    /// rendered width against this value on every audit. A
    /// future width ruling changes this line and nothing else.
    pub const SHEET_WIDTH: i32 = 380;
    /// The takes sheet's content height in CSS px (the
    /// caretaker sheet's height; the list flexes inside it,
    /// and the host clamps the window to the work area).
    pub const SHEET_HEIGHT: i32 = 448;
    /// The Settings view's content height in CSS px (slice 4):
    /// seven rows at the artifact's measure do not fit the
    /// takes height. The rows region still scrolls as a safety
    /// valve when the work area clamps the window (small
    /// screens), so overlap stays impossible at any size.
    /// Raised 540 -> 624 on Nov 22, 2026 for the two Sounds
    /// rows (switch row + volume row, 83 px at the sheet's
    /// measure): the whole sheet fits at full height again,
    /// exactly as the 540 token fit the seven-row sheet.
    pub const SETTINGS_HEIGHT: i32 = 624;
    /// The engine-down view's content height in CSS px (PLAN
    /// 2.5; built in the Job 4 regression slice, Leg 0): header
    /// + two body lines + one actions row + status, at the
    /// artifact's measure. The view is a notice, not a
    /// workspace; its body region flexes so the status stays
    /// pinned to the bottom like every other view's.
    pub const DOWN_HEIGHT: i32 = 228;
    /// True while the live takes sheet is the HTML surface
    /// (sheets::surface); false when it is the caretaker GDI
    /// sheet below.
    pub static SHEET_WEB_ACTIVE: AtomicBool = AtomicBool::new(false);

    const ID_HOTKEY_EDIT: i32 = 3001;
    const ID_MIC_COMBO: i32 = 3002;
    const ID_LOGIN_CHECK: i32 = 3003;
    const ID_RET_EDIT: i32 = 3004;
    const ID_RET_COMBO: i32 = 3005;
    const ID_THEME_COMBO: i32 = 3006;
    const ID_SAVE: i32 = 3007;
    const ID_CANCEL: i32 = 3008;

    const ID_LIST: i32 = 4001;
    const ID_TRANSCRIPT: i32 = 4002;
    const ID_COPY: i32 = 4003;
    const ID_REPASTE_T: i32 = 4004;
    const ID_RETRY_T: i32 = 4005;
    const ID_HEARD: i32 = 4006;
    const ID_CORRECT: i32 = 4007;
    const ID_ADD_CORR: i32 = 4008;
    const ID_REFRESH: i32 = 4009;
    const ID_STATUS: i32 = 4010;
    const ID_TAB_TAKES: i32 = 4011;
    const ID_TAB_DICT: i32 = 4012;
    const ID_DICT_LIST: i32 = 4013;
    const ID_FIX_TITLE: i32 = 4014;
    const ID_FIX_SUBTITLE: i32 = 4015;
    const ID_PLAY_T: i32 = 4016;
    const ID_REMOVE_W: i32 = 4017;

    #[link(name = "winmm")]
    extern "system" {
        fn PlaySoundW(pszSound: *const u16, hmod: isize, fdwSound: u32) -> i32;
    }
    const SND_ASYNC: u32 = 0x0001;
    const SND_NODEFAULT: u32 = 0x0002;
    const SND_FILENAME: u32 = 0x0002_0000;
    static PLAYING: AtomicBool = AtomicBool::new(false);

    unsafe fn stop_playback(h: HWND) {
        if PLAYING.swap(false, Ordering::SeqCst) {
            PlaySoundW(std::ptr::null(), 0, 0);
            let t = win::wide("Play");
            SetWindowTextW(GetDlgItem(h, ID_PLAY_T), t.as_ptr());
        }
    }

    /// Play (or stop) the selected take's recording — Entry A's
    /// one addition to the Takes sheet: you cannot judge what
    /// you meant to teach the dictionary without hearing it.
    /// WAV plays directly; the Opus store is decoded to a play
    /// copy beside it with the bundled ffmpeg.
    unsafe fn play_selected(h: HWND) {
        if PLAYING.load(Ordering::SeqCst) {
            stop_playback(h);
            return;
        }
        let Some(rec) = selected_take(h) else {
            return;
        };
        if rec.audio_deleted {
            return;
        }
        let dir = exe_dir();
        let inbox_wav = dir.join("audio-inbox").join(format!("{}.wav", rec.id));
        let path = if inbox_wav.exists() {
            inbox_wav
        } else {
            let map = load_audio_map(&dir);
            let Some(stored) = map.stored.get(&rec.id).cloned() else {
                return;
            };
            let src = dir.join("takes").join(&stored);
            if stored.ends_with(".wav") {
                src
            } else {
                let tmp = dir.join("takes").join(format!("{}.play.wav", rec.id));
                let ok = silent_command(ffmpeg_path(&dir))
                    .args(["-hide_banner", "-loglevel", "error", "-y", "-i"])
                    .arg(&src)
                    .args(["-ar", "16000", "-ac", "1"])
                    .arg(&tmp)
                    .status()
                    .map(|s| s.success())
                    .unwrap_or(false);
                if !ok {
                    return;
                }
                tmp
            }
        };
        let w = win::wide(&path.to_string_lossy());
        if PlaySoundW(w.as_ptr(), 0, SND_FILENAME | SND_ASYNC | SND_NODEFAULT) != 0 {
            PLAYING.store(true, Ordering::SeqCst);
            let t = win::wide("Stop");
            SetWindowTextW(GetDlgItem(h, ID_PLAY_T), t.as_ptr());
        }
    }

    pub fn get_text(h: HWND) -> String {
        unsafe {
            let n = GetWindowTextLengthW(h);
            if n <= 0 {
                return String::new();
            }
            let mut buf = vec![0u16; (n + 1) as usize];
            GetWindowTextW(h, buf.as_mut_ptr(), n + 1);
            String::from_utf16_lossy(&buf[..n as usize])
        }
    }

    fn set_font(h: HWND) {
        unsafe {
            static FONT: OnceLock<isize> = OnceLock::new();
            let f = *FONT.get_or_init(|| {
                CreateFontW(
                    -(14.0 * win::dpi_scale()) as i32,
                    0,
                    0,
                    0,
                    400,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    win::wide("Segoe UI Variable Text").as_ptr(),
                )
            });
            SendMessageW(h, WM_SETFONT, f as usize, 1);
        }
    }

    static SHEET_MOTION: OnceLock<
        Mutex<std::collections::HashMap<isize, (std::time::Instant, bool)>>,
    > = OnceLock::new();
    unsafe fn sheet_motion(h: HWND, closing: bool) {
        SHEET_MOTION
            .get_or_init(|| Mutex::new(std::collections::HashMap::new()))
            .lock()
            .unwrap()
            .insert(h, (std::time::Instant::now(), closing));
        if !closing {
            SetLayeredWindowAttributes(h, 0, 0, LWA_ALPHA);
        }
        SetTimer(h, 50115, 16, None);
    }
    unsafe fn animate_sheet(h: HWND) {
        let state = SHEET_MOTION
            .get()
            .and_then(|map| map.lock().unwrap().get(&h).copied());
        if let Some((started, closing)) = state {
            let t = (started.elapsed().as_secs_f32() / if closing { 0.083 } else { 0.167 })
                .clamp(0.0, 1.0);
            SetLayeredWindowAttributes(
                h,
                0,
                ((if closing { 1.0 - t } else { t }) * 255.0) as u8,
                LWA_ALPHA,
            );
            if !closing {
                let mut r = std::mem::zeroed();
                GetWindowRect(h, &mut r);
                let (x, y) = center(r.right - r.left, r.bottom - r.top);
                let mut effects = 1i32;
                SystemParametersInfoW(
                    SPI_GETCLIENTAREAANIMATION,
                    0,
                    &mut effects as *mut _ as *mut _,
                    0,
                );
                let dy = if effects == 0 {
                    0
                } else {
                    (8.0 * (1.0 - t).powi(3)).round() as i32
                };
                SetWindowPos(
                    h,
                    HWND_TOPMOST,
                    x,
                    y + dy,
                    0,
                    0,
                    SWP_NOSIZE | SWP_NOACTIVATE,
                );
            }
            if t >= 1.0 {
                KillTimer(h, 50115);
                SHEET_MOTION.get().unwrap().lock().unwrap().remove(&h);
                if closing {
                    DestroyWindow(h);
                }
            }
        }
    }

    /// Job 1 (H2): cancel a pending sheet motion - above all a
    /// pending CLOSE. The close fade destroys the window 83 ms
    /// after deactivation no matter what happens in between; a
    /// sheet that is re-activated or reopened inside that
    /// window must not die under the user's click. Restores
    /// full opacity, so the sheet is exactly as it was before
    /// the fade started.
    unsafe fn sheet_motion_cancel(h: HWND) {
        let had = SHEET_MOTION
            .get()
            .map(|map| map.lock().unwrap().remove(&h).is_some())
            .unwrap_or(false);
        if had {
            KillTimer(h, 50115);
            SetLayeredWindowAttributes(h, 0, 255, LWA_ALPHA);
        }
    }

    unsafe fn sheet_color(dc: HDC) -> HBRUSH {
        let tk = tokens_for(&ui().cfg.lock().unwrap());
        SetTextColor(dc, tk.ink);
        SetBkColor(dc, tk.bg);
        static LIGHT: OnceLock<isize> = OnceLock::new();
        static DARK: OnceLock<isize> = OnceLock::new();
        let slot = if tk.bg == 0x002C2C2C { &DARK } else { &LIGHT };
        *slot.get_or_init(|| CreateSolidBrush(tk.bg))
    }

    unsafe fn header(h: HWND, label: &str) {
        let mark = child(h, "STATIC", "", 3, 16, 14, 20, 20, 0);
        SendMessageW(mark, STM_SETICON, brand_icon(win::px(20)) as usize, 0);
        child(
            h,
            "STATIC",
            &format!("Pellin  /  {label}"),
            SS_LEFT,
            46,
            15,
            300,
            22,
            0,
        );
    }

    unsafe fn text_in(
        dc: HDC,
        text: &str,
        mut r: windows_sys::Win32::Foundation::RECT,
        size: i32,
        color: u32,
        flags: u32,
    ) {
        let f = CreateFontW(
            -(size as f32 * win::dpi_scale()) as i32,
            0,
            0,
            0,
            400,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            win::wide("Segoe UI Variable Text").as_ptr(),
        );
        let old = SelectObject(dc, f);
        SetTextColor(dc, color);
        SetBkMode(dc, 1);
        let t = win::wide(text);
        DrawTextW(dc, t.as_ptr(), (t.len() - 1) as i32, &mut r, flags);
        SelectObject(dc, old);
        DeleteObject(f);
    }
    unsafe fn round_surface(
        dc: HDC,
        r: windows_sys::Win32::Foundation::RECT,
        fill: u32,
        edge: u32,
        radius: i32,
    ) {
        let b = CreateSolidBrush(fill);
        let pen = CreatePen(PS_SOLID, 1, edge);
        let ob = SelectObject(dc, b);
        let op = SelectObject(dc, pen);
        RoundRect(dc, r.left, r.top, r.right, r.bottom, radius, radius);
        SelectObject(dc, ob);
        SelectObject(dc, op);
        DeleteObject(b);
        DeleteObject(pen);
    }
    static ORIGINAL_CONTROLS: OnceLock<Mutex<std::collections::HashMap<isize, isize>>> =
        OnceLock::new();
    unsafe fn skin_control(h: HWND) {
        let old = SetWindowLongPtrW(h, GWLP_WNDPROC, flat_control_proc as *const () as isize);
        ORIGINAL_CONTROLS
            .get_or_init(|| Mutex::new(std::collections::HashMap::new()))
            .lock()
            .unwrap()
            .insert(h, old);
    }
    unsafe fn paint_control(h: HWND, dc: HDC) {
        use windows_sys::Win32::Foundation::RECT;
        let tk = tokens_for(&ui().cfg.lock().unwrap());
        let mut r = std::mem::zeroed();
        GetClientRect(h, &mut r);
        let id = GetDlgCtrlID(h);
        let enabled = windows_sys::Win32::UI::Input::KeyboardAndMouse::IsWindowEnabled(h) != 0;
        let label = get_text(h);
        let accent = if tk.bg == 0x002C2C2C {
            0x00FFCD60
        } else {
            0x00B85F00
        };
        let fill = if tk.bg == 0x002C2C2C {
            0x00393939
        } else {
            0x00FFFFFF
        };
        if id == ID_DICT_LIST {
            FillRect(dc, &r, sheet_color(dc));
            let count = SendMessageW(h, LB_GETCOUNT, 0, 0).max(0) as usize;
            let first = SendMessageW(h, LB_GETTOPINDEX, 0, 0).max(0) as usize;
            for i in first..count {
                // Row pitch is a logical 36 — scale it (and the
                // insets) like every other sheet painter value,
                // or the words draw at half spacing inside their
                // double-height items at 200%.
                let y = ((i - first) as i32) * win::px(36);
                if y >= r.bottom {
                    break;
                }
                let n = SendMessageW(h, LB_GETTEXTLEN, i, 0).max(0) as usize;
                let mut t = vec![0u16; n + 1];
                SendMessageW(h, LB_GETTEXT, i, t.as_mut_ptr() as LPARAM);
                let word = String::from_utf16_lossy(&t[..n]);
                text_in(
                    dc,
                    &word,
                    RECT {
                        left: win::px(16),
                        top: y,
                        right: r.right - win::px(16),
                        bottom: y + win::px(36),
                    },
                    14,
                    tk.ink,
                    DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS,
                );
                let pen = CreatePen(PS_SOLID, 1, tk.border);
                let op = SelectObject(dc, pen);
                MoveToEx(dc, win::px(16), y + win::px(35), std::ptr::null_mut());
                LineTo(dc, r.right - win::px(16), y + win::px(35));
                SelectObject(dc, op);
                DeleteObject(pen);
            }
        } else if id == ID_LOGIN_CHECK {
            FillRect(dc, &r, sheet_color(dc));
            text_in(
                dc,
                "Open when the computer starts",
                r,
                14,
                tk.ink,
                DT_LEFT | DT_VCENTER | DT_SINGLELINE,
            );
            let on = SendMessageW(h, BM_GETCHECK, 0, 0) == 1;
            let track = RECT {
                left: r.right - win::px(40),
                top: win::px(1),
                right: r.right,
                bottom: win::px(21),
            };
            round_surface(
                dc,
                track,
                if on { accent } else { fill },
                if on { accent } else { tk.muted },
                win::px(20),
            );
            let x = if on {
                r.right - win::px(16)
            } else {
                r.right - win::px(36)
            };
            let dot = RECT {
                left: x,
                top: win::px(5),
                right: x + win::px(12),
                bottom: win::px(17),
            };
            round_surface(
                dc,
                dot,
                if on {
                    if tk.bg == 0x002C2C2C {
                        0
                    } else {
                        0xFFFFFF
                    }
                } else {
                    tk.muted
                },
                if on { accent } else { tk.muted },
                win::px(12),
            );
        } else if id == ID_TAB_TAKES || id == ID_TAB_DICT {
            FillRect(dc, &r, sheet_color(dc));
            text_in(
                dc,
                &label,
                r,
                14,
                tk.ink,
                DT_CENTER | DT_VCENTER | DT_SINGLELINE,
            );
            let dict = IsWindowVisible(GetDlgItem(GetParent(h), ID_DICT_LIST)) != 0;
            if (id == ID_TAB_DICT) == dict {
                let line = RECT {
                    left: r.left + win::px(12),
                    top: r.bottom - win::px(3),
                    right: r.right - win::px(12),
                    bottom: r.bottom,
                };
                round_surface(dc, line, accent, accent, win::px(3));
            }
        } else {
            let primary = enabled && (id == ID_SAVE || id == ID_ADD_CORR || id == ID_REPASTE_T);
            round_surface(
                dc,
                r,
                if primary { accent } else { fill },
                if primary { accent } else { tk.border },
                win::px(8),
            );
            if [ID_MIC_COMBO, ID_RET_COMBO, ID_THEME_COMBO].contains(&id) {
                let mut t = r;
                t.left += win::px(11);
                t.right -= win::px(26);
                text_in(
                    dc,
                    &label,
                    t,
                    14,
                    tk.ink,
                    DT_LEFT | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS,
                );
                let pen = CreatePen(PS_SOLID, 1, tk.muted);
                let op = SelectObject(dc, pen);
                let x = r.right - win::px(15);
                let y = (r.bottom + r.top) / 2;
                MoveToEx(dc, x - win::px(3), y - win::px(1), std::ptr::null_mut());
                LineTo(dc, x, y + win::px(2));
                LineTo(dc, x + win::px(3), y - win::px(1));
                SelectObject(dc, op);
                DeleteObject(pen);
            } else {
                text_in(
                    dc,
                    &label,
                    r,
                    14,
                    if primary {
                        if tk.bg == 0x002C2C2C {
                            0
                        } else {
                            0xFFFFFF
                        }
                    } else if enabled {
                        tk.ink
                    } else {
                        tk.muted
                    },
                    DT_CENTER | DT_VCENTER | DT_SINGLELINE,
                );
            }
        }
    }
    unsafe extern "system" fn flat_control_proc(
        h: HWND,
        msg: u32,
        w: WPARAM,
        l: LPARAM,
    ) -> LRESULT {
        let old = ORIGINAL_CONTROLS
            .get()
            .and_then(|m| m.lock().unwrap().get(&h).copied())
            .unwrap_or(0);
        if msg == WM_PAINT {
            let mut ps = std::mem::zeroed();
            let dc = BeginPaint(h, &mut ps);
            paint_control(h, dc);
            EndPaint(h, &ps);
            return 0;
        }
        if msg == WM_PRINTCLIENT {
            paint_control(h, w as HDC);
            return 0;
        }
        if msg == WM_ERASEBKGND || msg == WM_NCPAINT {
            return 1;
        }
        let result = CallWindowProcW(std::mem::transmute(old), h, msg, w, l);
        if msg == WM_LBUTTONUP || msg == WM_KEYUP || msg == CB_SETCURSEL || msg == BM_SETCHECK {
            InvalidateRect(h, std::ptr::null(), 0);
        }
        if msg == WM_NCDESTROY {
            if let Some(m) = ORIGINAL_CONTROLS.get() {
                m.lock().unwrap().remove(&h);
            }
        }
        result
    }
    unsafe fn sheet_decorations(h: HWND, dc: HDC) {
        use windows_sys::Win32::Foundation::RECT;
        let tk = tokens_for(&ui().cfg.lock().unwrap());
        let mut r = std::mem::zeroed();
        GetClientRect(h, &mut r);
        let ys: &[i32] = if GetDlgItem(h, ID_HOTKEY_EDIT) != 0 {
            &[44, 100, 152, 204, 256, 308]
        } else {
            &[44, 84]
        };
        let pen = CreatePen(PS_SOLID, 1, tk.border);
        let op = SelectObject(dc, pen);
        for &y in ys {
            MoveToEx(dc, 0, y, std::ptr::null_mut());
            LineTo(dc, r.right, y);
        }
        SelectObject(dc, op);
        DeleteObject(pen);
        for id in [ID_HOTKEY_EDIT, ID_RET_EDIT, ID_CORRECT] {
            let edit = GetDlgItem(h, id);
            if edit == 0 || IsWindowVisible(edit) == 0 {
                continue;
            }
            let mut er: RECT = std::mem::zeroed();
            GetWindowRect(edit, &mut er);
            MapWindowPoints(0, h, &mut er as *mut RECT as *mut _, 2);
            er.left -= 5;
            er.top -= 5;
            er.right += 5;
            er.bottom += 5;
            round_surface(
                dc,
                er,
                if tk.bg == 0x002C2C2C {
                    0x00393939
                } else {
                    0xFFFFFF
                },
                tk.border,
                win::px(8),
            );
        }
    }

    fn child(
        parent: HWND,
        class: &str,
        text: &str,
        style: u32,
        x: i32,
        y: i32,
        w: i32,
        h: i32,
        id: i32,
    ) -> HWND {
        unsafe {
            // All sheet layout is authored in logical units; scale to
            // physical pixels at this single choke point (DPI fix).
            let (x, y, w, h) = (win::px(x), win::px(y), win::px(w), win::px(h));
            let c = win::wide(class);
            let t = win::wide(text);
            let hnd = CreateWindowExW(
                0,
                c.as_ptr(),
                t.as_ptr(),
                WS_CHILD
                    | WS_VISIBLE
                    | if class == "EDIT" {
                        style & !WS_BORDER
                    } else {
                        style
                    },
                if class == "EDIT" { x + win::px(5) } else { x },
                if class == "EDIT" { y + win::px(5) } else { y },
                if class == "EDIT" { w - win::px(10) } else { w },
                if class == "EDIT" { h - win::px(10) } else { h },
                parent,
                id as HWND,
                win::module_handle(),
                std::ptr::null(),
            );
            set_font(hnd);
            if class == "BUTTON" || class == "COMBOBOX" || id == ID_DICT_LIST {
                skin_control(hnd);
            }
            if class == "STATIC" && h <= 18 {
                static CAPTION: OnceLock<isize> = OnceLock::new();
                let f = *CAPTION.get_or_init(|| {
                    CreateFontW(
                        -(12.0 * win::dpi_scale()) as i32,
                        0,
                        0,
                        0,
                        400,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        win::wide("Segoe UI Variable Text").as_ptr(),
                    )
                });
                SendMessageW(hnd, WM_SETFONT, f as usize, 1);
            }
            hnd
        }
    }

    fn combo_add(h: HWND, text: &str) {
        let t = win::wide(text);
        unsafe {
            SendMessageW(h, CB_ADDSTRING, 0, t.as_ptr() as LPARAM);
        }
    }

    fn combo_sel(h: HWND) -> i32 {
        unsafe { SendMessageW(h, CB_GETCURSEL, 0, 0) as i32 }
    }

    fn center(w: i32, h: i32) -> (i32, i32) {
        if FIXTURE_NAME.get().is_some() {
            return (100, 100);
        }
        unsafe {
            let mut r: windows_sys::Win32::Foundation::RECT = std::mem::zeroed();
            SystemParametersInfoW(
                SPI_GETWORKAREA,
                0,
                &mut r as *mut windows_sys::Win32::Foundation::RECT as *mut _,
                0,
            );
            (
                (r.right - w - 12).max(r.left),
                (r.bottom - h - 12).max(r.top),
            )
        }
    }

    /// "14:02" local time for a unix timestamp.
    pub fn time_label(ts: i64) -> String {
        #[cfg(windows)]
        unsafe {
            use windows_sys::Win32::Foundation::{FILETIME, SYSTEMTIME};
            use windows_sys::Win32::Storage::FileSystem::FileTimeToLocalFileTime;
            use windows_sys::Win32::System::Time::FileTimeToSystemTime;
            let ticks = ((ts + 11_644_473_600) * 10_000_000) as u64;
            let ft = FILETIME {
                dwLowDateTime: (ticks & 0xFFFF_FFFF) as u32,
                dwHighDateTime: (ticks >> 32) as u32,
            };
            let mut local = FILETIME {
                dwLowDateTime: 0,
                dwHighDateTime: 0,
            };
            if FileTimeToLocalFileTime(&ft, &mut local) == 0 {
                return String::new();
            }
            let mut st: SYSTEMTIME = std::mem::zeroed();
            if FileTimeToSystemTime(&local, &mut st) == 0 {
                return String::new();
            }
            format!("{:02}:{:02}", st.wHour, st.wMinute)
        }
        #[cfg(not(windows))]
        {
            let _ = ts;
            String::new()
        }
    }

    // ---------------------------------------------------------- settings

    /// Defect pass U1 (mechanism rebuild): a sheet's layered
    /// surface is what the screen shows, so force every control
    /// to paint into it synchronously BEFORE the sheet becomes
    /// visible. A sheet can then never appear in pieces.
    unsafe fn render_fully(h: HWND) {
        RedrawWindow(
            h,
            std::ptr::null(),
            0,
            RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW,
        );
        UpdateWindow(h);
    }

    /// Job 4 slice 4: Settings is an HTML view of the one
    /// sheet window now (PLAN section 2.4). The caretaker GDI
    /// settings sheet below remains the fallback for when the
    /// surface cannot come up (and the fixture renderer).
    pub fn open_settings() {
        if FIXTURE_NAME.get().is_none() {
            if SHEET_WEB_ACTIVE.load(Ordering::SeqCst) {
                surface::show_view(surface::SheetView::Settings);
                return;
            }
            if surface::open_sheet_view(surface::SheetView::Settings) {
                return;
            }
        }
        open_settings_gdi();
    }

    fn open_settings_gdi() {
        let existing = SETTINGS_HWND.load(Ordering::SeqCst) as HWND;
        if existing != 0 {
            unsafe {
                sheet_motion_cancel(existing);
                render_fully(existing);
                ShowWindow(existing, SW_SHOW);
                SetForegroundWindow(existing);
            }
            return;
        }
        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinSettingsSheet");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.style = CS_HREDRAW | CS_VREDRAW;
            wc.lpfnWndProc = Some(settings_proc);
            wc.hInstance = hinst;
            wc.hbrBackground = 6 as HBRUSH; // COLOR_WINDOW + 1
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let (w, h) = (win::px(380), win::px(384));
            let (x, y) = center(w, h);
            let title = win::wide("Pellin — Settings");
            let hwnd = CreateWindowExW(
                WS_EX_TOPMOST
                    | WS_EX_LAYERED
                    | if FIXTURE_NAME.get().is_some() {
                        WS_EX_APPWINDOW
                    } else {
                        WS_EX_TOOLWINDOW
                    },
                class_name.as_ptr(),
                title.as_ptr(),
                WS_POPUP | WS_BORDER,
                x,
                y,
                w,
                h,
                0,
                0,
                hinst,
                std::ptr::null(),
            );
            SetWindowRgn(
                hwnd,
                CreateRoundRectRgn(0, 0, w + 1, h + 1, win::px(16), win::px(16)),
                1,
            );
            SETTINGS_HWND.store(hwnd as u64, Ordering::SeqCst);
            render_fully(hwnd);
            sheet_motion(hwnd, false);
            ShowWindow(hwnd, SW_SHOW);
            if FIXTURE_NAME.get().is_some() {
                SetForegroundWindow(hwnd);
            }
        }
    }

    unsafe fn build_settings_controls(h: HWND) {
        let cfg = ui().cfg.lock().unwrap().clone();
        header(h, "Settings");
        child(h, "STATIC", "Shortcut key", SS_LEFT, 16, 54, 170, 20, 0);
        child(
            h,
            "STATIC",
            "Hold to speak. Tap twice hands-free.",
            SS_LEFT,
            16,
            76,
            270,
            18,
            0,
        );
        child(h, "STATIC", "Alt +", SS_LEFT, 277, 54, 40, 20, 0);
        let letter = cfg.hotkey.rsplit('+').next().unwrap_or("S").trim();
        child(
            h,
            "EDIT",
            letter,
            WS_BORDER | ES_CENTER as u32,
            320,
            51,
            42,
            26,
            ID_HOTKEY_EDIT,
        );
        child(h, "STATIC", "Microphone", SS_LEFT, 16, 108, 140, 20, 0);
        child(
            h,
            "STATIC",
            "The microphone Pellin listens with.",
            SS_LEFT,
            16,
            132,
            250,
            18,
            0,
        );
        let mic = child(
            h,
            "COMBOBOX",
            "",
            CBS_DROPDOWNLIST as u32 | WS_VSCROLL,
            128,
            105,
            234,
            140,
            ID_MIC_COMBO,
        );
        combo_add(mic, "Your computer's usual microphone");
        let mut sel = 0;
        if FIXTURE_NAME.get().is_none() {
            use cpal::traits::{DeviceTrait, HostTrait};
            if let Ok(devices) = cpal::default_host().input_devices() {
                for (i, d) in devices.enumerate() {
                    if let Ok(name) = d.name() {
                        combo_add(mic, &name);
                        if cfg.mic_name.as_deref() == Some(name.as_str()) {
                            sel = (i + 1) as i32;
                        }
                    }
                }
            }
        }
        SendMessageW(mic, CB_SETCURSEL, sel as usize, 0);
        let login = child(
            h,
            "BUTTON",
            "Open when the computer starts",
            BS_AUTOCHECKBOX as u32,
            16,
            160,
            346,
            22,
            ID_LOGIN_CHECK,
        );
        SendMessageW(
            login,
            BM_SETCHECK,
            if cfg.start_at_login { 1 } else { 0 },
            0,
        );
        child(
            h,
            "STATIC",
            "Ready when you sign in.",
            SS_LEFT,
            16,
            184,
            270,
            18,
            0,
        );
        child(
            h,
            "STATIC",
            "Keep my recordings for",
            SS_LEFT,
            16,
            212,
            160,
            20,
            0,
        );
        child(
            h,
            "STATIC",
            "Only the sound is kept. Your words stay for good.",
            SS_LEFT,
            16,
            238,
            340,
            18,
            0,
        );
        let days = if cfg.retention_days < 0.0 {
            String::new()
        } else {
            format!("{}", cfg.retention_days)
        };
        child(
            h,
            "EDIT",
            &days,
            WS_BORDER | ES_CENTER as u32,
            183,
            209,
            48,
            26,
            ID_RET_EDIT,
        );
        let ret = child(
            h,
            "COMBOBOX",
            "",
            CBS_DROPDOWNLIST as u32 | WS_VSCROLL,
            240,
            209,
            122,
            140,
            ID_RET_COMBO,
        );
        for p in ["1 day", "3 days", "7 days", "30 days", "Forever"] {
            combo_add(ret, p);
        }
        let idx = match cfg.retention_days {
            x if x < 0.0 => 4,
            x if x <= 1.0 => 0,
            x if x <= 3.0 => 1,
            x if x <= 7.0 => 2,
            _ => 3,
        };
        SendMessageW(ret, CB_SETCURSEL, idx, 0);
        child(h, "STATIC", "Look", SS_LEFT, 16, 264, 150, 20, 0);
        child(
            h,
            "STATIC",
            "Choose light, dark, or Windows.",
            SS_LEFT,
            16,
            290,
            270,
            18,
            0,
        );
        let theme = child(
            h,
            "COMBOBOX",
            "",
            CBS_DROPDOWNLIST as u32 | WS_VSCROLL,
            170,
            261,
            192,
            140,
            ID_THEME_COMBO,
        );
        for t in ["Light", "Follow Windows", "Dark"] {
            combo_add(theme, t);
        }
        let idx = match cfg.theme.as_str() {
            "follow" => 1,
            "dark" => 2,
            _ => 0,
        };
        SendMessageW(theme, CB_SETCURSEL, idx, 0);
        child(
            h,
            "BUTTON",
            "Save",
            BS_DEFPUSHBUTTON as u32,
            190,
            334,
            80,
            32,
            ID_SAVE,
        );
        child(
            h,
            "BUTTON",
            "Cancel",
            BS_PUSHBUTTON as u32,
            282,
            334,
            80,
            32,
            ID_CANCEL,
        );
    }

    unsafe fn save_settings(h: HWND) {
        let mut cfg = ui().cfg.lock().unwrap().clone();
        let letter = get_text(GetDlgItem(h, ID_HOTKEY_EDIT));
        let letter = letter.trim().to_uppercase();
        if letter.len() == 1 {
            cfg.hotkey = format!("Alt+{letter}");
        }
        let mic_combo = GetDlgItem(h, ID_MIC_COMBO);
        let msel = combo_sel(mic_combo);
        if msel <= 0 {
            cfg.mic_name = None;
        } else {
            // Read the selected device name text.
            let len = SendMessageW(mic_combo, CB_GETLBTEXTLEN, msel as usize, 0);
            if len > 0 {
                let mut buf = vec![0u16; (len + 1) as usize];
                SendMessageW(
                    mic_combo,
                    CB_GETLBTEXT,
                    msel as usize,
                    buf.as_mut_ptr() as LPARAM,
                );
                cfg.mic_name = Some(String::from_utf16_lossy(&buf[..len as usize]));
            }
        }
        cfg.start_at_login = SendMessageW(GetDlgItem(h, ID_LOGIN_CHECK), BM_GETCHECK, 0, 0) == 1;
        let retc = combo_sel(GetDlgItem(h, ID_RET_COMBO));
        let days_text = get_text(GetDlgItem(h, ID_RET_EDIT));
        cfg.retention_days = if retc == 4 {
            -1.0
        } else {
            days_text.trim().parse::<f64>().unwrap_or(match retc {
                0 => 1.0,
                2 => 7.0,
                3 => 30.0,
                _ => 3.0,
            })
        };
        cfg.theme = match combo_sel(GetDlgItem(h, ID_THEME_COMBO)) {
            1 => "follow",
            2 => "dark",
            _ => "light",
        }
        .to_string();
        if cfg.save(&exe_dir()).is_ok() {
            *ui().cfg.lock().unwrap() = cfg;
            log_line("settings saved");
        }
        DestroyWindow(h);
    }

    unsafe extern "system" fn settings_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_PAINT => {
                let mut ps = std::mem::zeroed();
                let dc = BeginPaint(h, &mut ps);
                sheet_decorations(h, dc);
                EndPaint(h, &ps);
                0
            }

            WM_TIMER if wparam == 50115 => {
                animate_sheet(h);
                0
            }

            WM_KEYDOWN if wparam == 0x1B => {
                sheet_motion(h, true);
                0
            }
            WM_ACTIVATE
                if (wparam & 0xFFFF) == WA_INACTIVE as usize && FIXTURE_NAME.get().is_none() =>
            {
                sheet_motion(h, true);
                0
            }
            WM_ACTIVATE => {
                // Re-activated inside a pending close fade: the
                // close is cancelled (Job 1, H2).
                sheet_motion_cancel(h);
                0
            }

            WM_ERASEBKGND => {
                let mut r: windows_sys::Win32::Foundation::RECT = std::mem::zeroed();
                GetClientRect(h, &mut r);
                FillRect(wparam as HDC, &r, sheet_color(wparam as HDC));
                1
            }
            WM_CTLCOLORSTATIC | WM_CTLCOLORLISTBOX | WM_CTLCOLOREDIT => sheet_color(wparam as HDC),

            WM_CREATE => {
                build_settings_controls(h);
                0
            }
            WM_COMMAND => {
                if FIXTURE_NAME.get().is_some() {
                    return 0;
                }
                let id = (wparam & 0xFFFF) as i32;
                let code = ((wparam >> 16) & 0xFFFF) as u32;
                if id == ID_SAVE {
                    save_settings(h);
                } else if id == ID_CANCEL {
                    sheet_motion(h, true);
                } else if id == ID_RET_COMBO && code == CBN_SELCHANGE {
                    let days = ["1", "3", "7", "30", ""];
                    let sel = combo_sel(GetDlgItem(h, ID_RET_COMBO));
                    if (0..5).contains(&sel) {
                        let t = win::wide(days[sel as usize]);
                        SetWindowTextW(GetDlgItem(h, ID_RET_EDIT), t.as_ptr());
                    }
                }
                0
            }
            WM_CLOSE => {
                sheet_motion(h, true);
                0
            }
            WM_DESTROY => {
                SETTINGS_HWND.store(0, Ordering::SeqCst);
                0
            }
            _ => DefWindowProcW(h, msg, wparam, lparam),
        }
    }

    // ---------------------------------------------------------- takes

    /// Job 4 slice 3: the takes sheet's front door. The HTML
    /// surface is the sheet now (PLAN slice 3); the caretaker
    /// GDI sheet below remains as the fallback for when the
    /// surface cannot come up (no runtime / environment down),
    /// so opening the sheet is never a dead end. Fixture mode
    /// keeps the GDI sheet: it renders fixture records from
    /// TAKES_DATA, which the surface (a store reader) does not.
    pub fn open_takes() {
        let existing = TAKES_HWND.load(Ordering::SeqCst) as HWND;
        if existing != 0 {
            if SHEET_WEB_ACTIVE.load(Ordering::SeqCst) {
                surface::raise_sheet();
            } else {
                unsafe {
                    sheet_motion_cancel(existing);
                    refresh_takes_list(existing);
                    render_fully(existing);
                    ShowWindow(existing, SW_SHOW);
                    SetForegroundWindow(existing);
                }
            }
            return;
        }
        if FIXTURE_NAME.get().is_none() && surface::open_sheet_view(surface::SheetView::Takes) {
            return;
        }
        open_takes_gdi();
    }

    /// The tray toggle (PLAN section 3: the sheet closes on a
    /// tray toggle, an explicit act): with the HTML sheet open,
    /// the tray's open gesture closes it; otherwise it opens.
    /// The GDI sheet keeps its historical open/raise behavior.
    pub fn toggle_takes() {
        if SHEET_WEB_ACTIVE.load(Ordering::SeqCst) && TAKES_HWND.load(Ordering::SeqCst) != 0 {
            surface::close_sheet();
        } else {
            open_takes();
        }
    }

    /// The caretaker GDI takes sheet (pre-slice-3 body, kept
    /// whole as the surface fallback and the fixture renderer).
    fn open_takes_gdi() {
        let existing = TAKES_HWND.load(Ordering::SeqCst) as HWND;
        if existing != 0 {
            unsafe {
                sheet_motion_cancel(existing);
                refresh_takes_list(existing);
                render_fully(existing);
                ShowWindow(existing, SW_SHOW);
                SetForegroundWindow(existing);
            }
            return;
        }
        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinTakesSheet");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.style = CS_HREDRAW | CS_VREDRAW;
            wc.lpfnWndProc = Some(takes_proc);
            wc.hInstance = hinst;
            wc.hbrBackground = 6 as HBRUSH; // COLOR_WINDOW + 1
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let (w, h) = (win::px(380), win::px(448));
            let (x, y) = center(w, h);
            let title = win::wide("Pellin — Past dictations");
            let hwnd = CreateWindowExW(
                WS_EX_TOPMOST
                    | WS_EX_LAYERED
                    | if FIXTURE_NAME.get().is_some() {
                        WS_EX_APPWINDOW
                    } else {
                        WS_EX_TOOLWINDOW
                    },
                class_name.as_ptr(),
                title.as_ptr(),
                WS_POPUP | WS_BORDER,
                x,
                y,
                w,
                h,
                0,
                0,
                hinst,
                std::ptr::null(),
            );
            SetWindowRgn(
                hwnd,
                CreateRoundRectRgn(0, 0, w + 1, h + 1, win::px(16), win::px(16)),
                1,
            );
            TAKES_HWND.store(hwnd as u64, Ordering::SeqCst);
            render_fully(hwnd);
            sheet_motion(hwnd, false);
            ShowWindow(hwnd, SW_SHOW);
            if FIXTURE_NAME.get().is_some() {
                SetForegroundWindow(hwnd);
            }
        }
    }

    pub fn open_dictionary() {
        // Job 4 slice 4: My words is a live HTML view of the
        // sheet now (PLAN section 2.3), reading and writing the
        // same corrections.txt through the same algorithms as
        // the caretaker view below. (Slice 3 staged a handoff
        // to the caretaker sheet here; this slice replaces that
        // staging.) The GDI dictionary view remains the
        // fallback when the surface cannot come up, and the
        // fixture renderer.
        if FIXTURE_NAME.get().is_none() {
            if SHEET_WEB_ACTIVE.load(Ordering::SeqCst) {
                surface::show_view(surface::SheetView::Words);
                return;
            }
            if surface::open_sheet_view(surface::SheetView::Words) {
                return;
            }
        }
        if SHEET_WEB_ACTIVE.load(Ordering::SeqCst) {
            surface::close_sheet();
            open_takes_gdi();
        } else {
            open_takes();
        }
        unsafe {
            dictionary_view(TAKES_HWND.load(Ordering::SeqCst) as HWND, true);
        }
    }

    fn take_label(r: &TakeRecord) -> String {
        let when = time_label(r.ts);
        match r.outcome.as_str() {
            "delivered" => format!("{when} · {} words · delivered", r.words),
            "failed_guard" | "failed_empty" | "failed_paste" => {
                format!("{when} · not delivered")
            }
            "interrupted" => format!("{when} · interrupted"),
            _ => format!("{when} · {}", r.outcome),
        }
    }

    unsafe fn refresh_takes_list(h: HWND) {
        let mut takes = read_takes(&exe_dir());
        takes.reverse(); // newest first
        let list = GetDlgItem(h, ID_LIST);
        SendMessageW(list, LB_RESETCONTENT, 0, 0);
        for (i, r) in takes.iter().enumerate() {
            let label = win::wide(&take_label(r));
            let idx = SendMessageW(list, LB_ADDSTRING, 0, label.as_ptr() as LPARAM);
            SendMessageW(list, LB_SETITEMDATA, idx as usize, i as LPARAM);
        }
        *TAKES_DATA.lock().unwrap() = takes;
        *SHEET_LAST_SEL.lock().unwrap() = None;
        if !TAKES_DATA.lock().unwrap().is_empty() {
            SendMessageW(list, LB_SETCURSEL, 0, 0);
            update_take_detail(h, 0);
        }
    }

    unsafe fn selected_take(h: HWND) -> Option<TakeRecord> {
        let list = GetDlgItem(h, ID_LIST);
        let sel = SendMessageW(list, LB_GETCURSEL, 0, 0) as i32;
        if sel < 0 {
            return None;
        }
        TAKES_DATA.lock().unwrap().get(sel as usize).cloned()
    }

    #[repr(C)]
    struct RowMeasure {
        kind: u32,
        id: u32,
        item: u32,
        width: u32,
        height: u32,
        data: usize,
    }
    #[repr(C)]
    struct RowDraw {
        kind: u32,
        id: u32,
        item: u32,
        action: u32,
        state: u32,
        hwnd: HWND,
        dc: HDC,
        rect: windows_sys::Win32::Foundation::RECT,
        data: usize,
    }
    unsafe fn paint_take_row(item: &RowDraw) {
        use windows_sys::Win32::Foundation::RECT;
        let tk = tokens_for(&ui().cfg.lock().unwrap());
        let selected = item.state & 1 != 0;
        let bg = if selected {
            if tk.bg == 0x002C2C2C {
                0x00383838
            } else {
                0x00F0F0F0
            }
        } else {
            tk.bg
        };
        let brush = CreateSolidBrush(bg);
        FillRect(item.dc, &item.rect, brush);
        DeleteObject(brush);
        let records = TAKES_DATA.lock().unwrap();
        let Some(rec) = records.get(item.item as usize) else {
            return;
        };
        let y = item.rect.top;
        // The item rect arrives in physical pixels; every offset
        // below is a logical design value and must be scaled, or
        // at 200% the row's lines draw at half positions with
        // double-size fonts and clip into each other (found in
        // the Nov 8 polish pass — this painter predates the DPI
        // fix and never got scaled).
        let px = win::px;
        let failed = rec.outcome.starts_with("failed");
        let accent = if tk.bg == 0x002C2C2C {
            0x00FFCD60
        } else {
            0x00B85F00
        };
        let status = if failed { "Not delivered" } else { "Delivered" };
        let when = if rec.id.starts_with("fixture") {
            if rec.id == "fixture0" {
                "14:02".into()
            } else if rec.id == "fixture1" {
                "13:58".into()
            } else {
                "13:44".into()
            }
        } else {
            time_label(rec.ts)
        };
        let mark = if failed { "△" } else { "✓" };
        text_in(
            item.dc,
            mark,
            RECT {
                left: px(14),
                top: y + px(8),
                right: px(32),
                bottom: y + px(28),
            },
            14,
            if failed {
                if tk.bg == 0x002C2C2C {
                    0x0000E1FC
                } else {
                    0x00005D9D
                }
            } else {
                tk.muted
            },
            DT_CENTER | DT_SINGLELINE,
        );
        let meta = format!("{when}  ·  {} words  ·  {status}", rec.words);
        if selected {
            text_in(
                item.dc,
                &meta,
                RECT {
                    left: px(42),
                    top: y + px(7),
                    right: px(362),
                    bottom: y + px(25),
                },
                12,
                tk.muted,
                DT_SINGLELINE,
            );
            text_in(
                item.dc,
                &rec.transcript,
                RECT {
                    left: px(42),
                    top: y + px(30),
                    right: px(360),
                    bottom: y + px(82),
                },
                14,
                tk.ink,
                DT_WORDBREAK,
            );
            text_in(
                item.dc,
                "Teach a word",
                RECT {
                    left: px(42),
                    top: y + px(82),
                    right: px(360),
                    bottom: y + px(100),
                },
                12,
                accent,
                DT_SINGLELINE,
            );
        } else {
            // Same reading order as a selected row (defect pass
            // U4): the time/words/status line first, then the
            // words that were said.
            text_in(
                item.dc,
                &meta,
                RECT {
                    left: px(42),
                    top: y + px(7),
                    right: px(362),
                    bottom: y + px(25),
                },
                12,
                tk.muted,
                DT_SINGLELINE,
            );
            text_in(
                item.dc,
                if rec.transcript.is_empty() {
                    "No transcript available"
                } else {
                    &rec.transcript
                },
                RECT {
                    left: px(42),
                    top: y + px(26),
                    right: px(360),
                    bottom: y + px(45),
                },
                14,
                tk.ink,
                DT_SINGLELINE | DT_END_ELLIPSIS,
            );
        }
        let pen = CreatePen(PS_SOLID, 1, tk.border);
        let op = SelectObject(item.dc, pen);
        MoveToEx(item.dc, 0, item.rect.bottom - 1, std::ptr::null_mut());
        LineTo(item.dc, item.rect.right, item.rect.bottom - 1);
        SelectObject(item.dc, op);
        DeleteObject(pen);
    }

    unsafe fn update_take_detail(h: HWND, _idx: usize) {
        let list = GetDlgItem(h, ID_LIST);
        let sel = SendMessageW(list, LB_GETCURSEL, 0, 0) as i32;
        let count = SendMessageW(list, LB_GETCOUNT, 0, 0) as i32;
        // Job 1 (H3): only the rows whose selection state
        // changed need a new height - the previously selected
        // row shrinks, the newly selected one grows. Rewriting
        // every row on every click made the whole list churn
        // under the cursor. The first call after a refresh
        // (layout memory reset) still sets every row, as before.
        {
            let mut last = SHEET_LAST_SEL.lock().unwrap();
            match *last {
                Some(prev) if prev == sel => {}
                Some(prev) => {
                    if prev >= 0 && prev < count {
                        SendMessageW(list, LB_SETITEMHEIGHT, prev as usize, win::px(52) as isize);
                    }
                    if sel >= 0 {
                        SendMessageW(list, LB_SETITEMHEIGHT, sel as usize, win::px(104) as isize);
                    }
                }
                None => {
                    for i in 0..count {
                        SendMessageW(
                            list,
                            LB_SETITEMHEIGHT,
                            i as usize,
                            (if i == sel { win::px(104) } else { win::px(52) }) as isize,
                        );
                    }
                }
            }
            *last = Some(sel);
        }
        InvalidateRect(list, std::ptr::null(), 0);
        if let Some(rec) = selected_take(h) {
            let text = if rec.transcript.is_empty() {
                "No transcript available.".to_string()
            } else {
                rec.transcript.clone()
            };
            let t = win::wide(&text);
            SetWindowTextW(GetDlgItem(h, ID_TRANSCRIPT), t.as_ptr());
            let playable = !rec.audio_deleted
                && (exe_dir()
                    .join("audio-inbox")
                    .join(format!("{}.wav", rec.id))
                    .exists()
                    || load_audio_map(&exe_dir()).stored.contains_key(&rec.id));
            // Try again works on any take whose recording is
            // still on disk, delivered ones included: teach My
            // words a word, then re-hear the dictation it came
            // from — that loop is the point of the button
            // (defect pass F6).
            let retryable = playable;
            EnableWindow(GetDlgItem(h, ID_RETRY_T), if retryable { 1 } else { 0 });
            stop_playback(h);
            EnableWindow(GetDlgItem(h, ID_PLAY_T), if playable { 1 } else { 0 });
            // Prefill the correction's heard-side with the first
            // selected word of the transcript is beyond a simple
            // sheet; the user types it (scene-of-the-error entry
            // stays one click from the word in a later pass).
        }
    }

    unsafe fn build_takes_controls(h: HWND) {
        header(h, "Past dictations");
        child(
            h,
            "BUTTON",
            "Past dictations",
            BS_PUSHBUTTON as u32,
            16,
            46,
            118,
            38,
            ID_TAB_TAKES,
        );
        child(
            h,
            "BUTTON",
            "My words",
            BS_PUSHBUTTON as u32,
            142,
            46,
            96,
            38,
            ID_TAB_DICT,
        );
        child(
            h,
            "LISTBOX",
            "",
            WS_VSCROLL | LBS_HASSTRINGS as u32,
            0,
            84,
            378,
            224,
            ID_DICT_LIST,
        );
        let dict = GetDlgItem(h, ID_DICT_LIST);
        let words = if FIXTURE_NAME.get().is_some() {
            "Pellin\nPaper Love\nJoel Mayer".to_string()
        } else {
            std::fs::read_to_string(exe_dir().join("corrections.txt")).unwrap_or_default()
        };
        for line in words.lines().filter(|l| !l.trim().is_empty()) {
            let word = line.split("->").last().unwrap_or(line).trim();
            let w = win::wide(word);
            SendMessageW(dict, LB_ADDSTRING, 0, w.as_ptr() as LPARAM);
        }
        SendMessageW(dict, LB_SETITEMHEIGHT, 0, win::px(36) as isize);
        ShowWindow(dict, SW_HIDE);
        child(
            h,
            "LISTBOX",
            "",
            WS_VSCROLL | LBS_NOTIFY as u32 | LBS_HASSTRINGS as u32 | LBS_OWNERDRAWVARIABLE as u32,
            0,
            84,
            378,
            224,
            ID_LIST,
        );
        // Existing detail handler retains a hidden text target; transcript draws in its selected row.
        let transcript = child(h, "STATIC", "", SS_LEFT, 16, 84, 0, 0, ID_TRANSCRIPT);
        ShowWindow(transcript, SW_HIDE);
        child(
            h,
            "BUTTON",
            "Copy",
            BS_PUSHBUTTON as u32,
            16,
            314,
            60,
            28,
            ID_COPY,
        );
        child(
            h,
            "BUTTON",
            "Paste",
            BS_PUSHBUTTON as u32,
            84,
            314,
            100,
            28,
            ID_REPASTE_T,
        );
        child(
            h,
            "BUTTON",
            "Try again",
            BS_PUSHBUTTON as u32,
            192,
            314,
            104,
            28,
            ID_RETRY_T,
        );
        child(
            h,
            "BUTTON",
            "Play",
            BS_PUSHBUTTON as u32,
            304,
            314,
            56,
            28,
            ID_PLAY_T,
        );
        child(
            h,
            "STATIC",
            "Teach a word",
            SS_LEFT,
            16,
            350,
            344,
            18,
            ID_FIX_TITLE,
        );
        child(
            h,
            "STATIC",
            "This take stays as spoken.",
            SS_LEFT,
            16,
            370,
            344,
            16,
            ID_FIX_SUBTITLE,
        );
        child(h, "EDIT", "", WS_BORDER, 16, 392, 224, 30, ID_CORRECT);
        child(
            h,
            "BUTTON",
            "Add word",
            BS_PUSHBUTTON as u32,
            252,
            392,
            108,
            30,
            ID_ADD_CORR,
        );
        let remove_word = child(
            h,
            "BUTTON",
            "Remove word",
            BS_PUSHBUTTON as u32,
            252,
            132,
            108,
            28,
            ID_REMOVE_W,
        );
        ShowWindow(remove_word, SW_HIDE);
        let refresh = child(
            h,
            "BUTTON",
            "Refresh",
            BS_PUSHBUTTON as u32,
            280,
            12,
            80,
            28,
            ID_REFRESH,
        );
        let _ = refresh;
        let status = child(h, "STATIC", "", SS_LEFT, 16, 426, 344, 13, ID_STATUS);
        let _ = status;
        if FIXTURE_NAME.get().is_some() {
            let records = vec![
                TakeRecord {
                    id: "fixture0".into(),
                    transcript: "Um, let’s send the Paper Love samples to Joel on Monday.".into(),
                    words: 14,
                    outcome: "delivered".into(),
                    ..TakeRecord::default()
                },
                TakeRecord {
                    id: "fixture1".into(),
                    transcript: "We should move the Thursday review to the afternoon.".into(),
                    words: 10,
                    outcome: "failed_guard".into(),
                    ..TakeRecord::default()
                },
                TakeRecord {
                    id: "fixture2".into(),
                    transcript: "The package is ready for the morning collection.".into(),
                    words: 9,
                    outcome: "delivered".into(),
                    ..TakeRecord::default()
                },
            ];
            let list = GetDlgItem(h, ID_LIST);
            *TAKES_DATA.lock().unwrap() = records.clone();
            for r in &records {
                let w = win::wide(&r.transcript);
                SendMessageW(list, LB_ADDSTRING, 0, w.as_ptr() as LPARAM);
            }
            SendMessageW(list, LB_SETCURSEL, 0, 0);
            update_take_detail(h, 0);
            if FIXTURE_NAME.get().map(|s| s.as_str()) == Some("dictionary") {
                dictionary_view(h, true);
            }
        } else {
            refresh_takes_list(h);
        }
    }

    unsafe fn dictionary_view(h: HWND, dictionary: bool) {
        for id in [
            ID_LIST,
            ID_COPY,
            ID_REPASTE_T,
            ID_RETRY_T,
            ID_PLAY_T,
            ID_FIX_TITLE,
            ID_FIX_SUBTITLE,
        ] {
            ShowWindow(
                GetDlgItem(h, id),
                if dictionary { SW_HIDE } else { SW_SHOW },
            );
        }
        ShowWindow(
            GetDlgItem(h, ID_DICT_LIST),
            if dictionary { SW_SHOW } else { SW_HIDE },
        );
        ShowWindow(
            GetDlgItem(h, ID_REMOVE_W),
            if dictionary { SW_SHOW } else { SW_HIDE },
        );
        SetWindowPos(
            GetDlgItem(h, ID_DICT_LIST),
            0,
            0,
            win::px(168),
            win::px(378),
            win::px(196),
            SWP_NOZORDER | SWP_NOACTIVATE,
        );
        SetWindowPos(
            GetDlgItem(h, ID_CORRECT),
            0,
            win::px(21),
            if dictionary {
                win::px(101)
            } else {
                win::px(392)
            },
            win::px(214),
            win::px(22),
            SWP_NOZORDER | SWP_NOACTIVATE,
        );
        SetWindowPos(
            GetDlgItem(h, ID_ADD_CORR),
            0,
            win::px(252),
            if dictionary {
                win::px(96)
            } else {
                win::px(392)
            },
            win::px(108),
            win::px(32),
            SWP_NOZORDER | SWP_NOACTIVATE,
        );
        SetWindowPos(
            GetDlgItem(h, ID_STATUS),
            0,
            win::px(16),
            if dictionary {
                win::px(374)
            } else {
                win::px(426)
            },
            win::px(344),
            win::px(14),
            SWP_NOZORDER | SWP_NOACTIVATE,
        );
        let height = if dictionary { 400 } else { 448 };
        SetWindowPos(
            h,
            0,
            0,
            0,
            win::px(380),
            win::px(height),
            SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE,
        );
        // Job 1 (H1): this region takes the same scaled
        // values as the two creation sites. The raw numbers
        // it carried clipped the sheet to its top-left
        // corner at any scale above 100%.
        SetWindowRgn(
            h,
            CreateRoundRectRgn(
                0,
                0,
                win::px(380) + 1,
                win::px(height) + 1,
                win::px(16),
                win::px(16),
            ),
            1,
        );
        InvalidateRect(h, std::ptr::null(), 1);
        InvalidateRect(GetDlgItem(h, ID_TAB_TAKES), std::ptr::null(), 1);
        InvalidateRect(GetDlgItem(h, ID_TAB_DICT), std::ptr::null(), 1);
    }

    /// Defect pass F7: a word can be taken back out. The list
    /// shows the corrections file's non-empty lines in order, so
    /// the selected index names the line to drop; the engine
    /// notices the file change and re-teaches itself, exactly
    /// as it does for an added word.
    unsafe fn remove_correction(h: HWND) {
        let list = GetDlgItem(h, ID_DICT_LIST);
        let sel = SendMessageW(list, LB_GETCURSEL, 0, 0) as i32;
        if sel < 0 {
            return;
        }
        let path = exe_dir().join("corrections.txt");
        let text = std::fs::read_to_string(&path).unwrap_or_default();
        let mut kept: Vec<&str> = Vec::new();
        let mut removed: Option<String> = None;
        let mut idx = 0i32;
        for line in text.lines() {
            if line.trim().is_empty() {
                continue;
            }
            if idx == sel && removed.is_none() {
                removed = Some(line.split("->").last().unwrap_or(line).trim().to_string());
            } else {
                kept.push(line);
            }
            idx += 1;
        }
        let Some(word) = removed else { return };
        let mut body = kept.join("\n");
        if !body.is_empty() {
            body.push('\n');
        }
        let ok = std::fs::write(&path, body).is_ok();
        if ok {
            SendMessageW(list, LB_DELETESTRING, sel as usize, 0);
        }
        let status = if ok {
            format!("Removed “{word}”.")
        } else {
            "Could not remove the word.".to_string()
        };
        let t = win::wide(&status);
        SetWindowTextW(GetDlgItem(h, ID_STATUS), t.as_ptr());
        log_line(&format!("correction removed: {word:?}"));
    }

    unsafe fn add_correction(h: HWND) {
        let heard = get_text(GetDlgItem(h, ID_HEARD));
        let correct = get_text(GetDlgItem(h, ID_CORRECT));
        let heard = heard.trim();
        let correct = correct.trim();
        if correct.is_empty() {
            return;
        }
        let line = if heard.is_empty() {
            format!("{correct}\n")
        } else {
            format!("{heard} -> {correct}\n")
        };
        let path = exe_dir().join("corrections.txt");
        let ok = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .and_then(|mut f| {
                use std::io::Write;
                f.write_all(line.as_bytes())
            })
            .is_ok();
        let status = if ok {
            format!("Saved “{correct}” for next time.")
        } else {
            "Could not save the correction.".to_string()
        };
        let t = win::wide(&status);
        SetWindowTextW(GetDlgItem(h, ID_STATUS), t.as_ptr());
        log_line(&format!("correction added: {line:?}"));
    }

    unsafe extern "system" fn takes_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_MEASUREITEM => {
                let row = &mut *(lparam as *mut RowMeasure);
                if row.id == ID_LIST as u32 {
                    row.height = win::px(52) as u32;
                    return 1;
                }
                0
            }
            WM_DRAWITEM => {
                let row = &*(lparam as *const RowDraw);
                if row.id == ID_LIST as u32 {
                    paint_take_row(row);
                    return 1;
                }
                0
            }

            WM_PAINT => {
                let mut ps = std::mem::zeroed();
                let dc = BeginPaint(h, &mut ps);
                sheet_decorations(h, dc);
                EndPaint(h, &ps);
                0
            }

            WM_TIMER if wparam == 50115 => {
                animate_sheet(h);
                0
            }

            WM_KEYDOWN if wparam == 0x1B => {
                sheet_motion(h, true);
                0
            }
            WM_ACTIVATE
                if (wparam & 0xFFFF) == WA_INACTIVE as usize && FIXTURE_NAME.get().is_none() =>
            {
                sheet_motion(h, true);
                0
            }
            WM_ACTIVATE => {
                // Re-activated inside a pending close fade: the
                // close is cancelled (Job 1, H2).
                sheet_motion_cancel(h);
                0
            }

            WM_ERASEBKGND => {
                let mut r: windows_sys::Win32::Foundation::RECT = std::mem::zeroed();
                GetClientRect(h, &mut r);
                FillRect(wparam as HDC, &r, sheet_color(wparam as HDC));
                1
            }
            WM_CTLCOLORSTATIC | WM_CTLCOLORLISTBOX | WM_CTLCOLOREDIT => sheet_color(wparam as HDC),

            WM_CREATE => {
                build_takes_controls(h);
                0
            }
            WM_COMMAND => {
                if FIXTURE_NAME.get().is_some() {
                    return 0;
                }
                let id = (wparam & 0xFFFF) as i32;
                let code = ((wparam >> 16) & 0xFFFF) as u32;
                match id {
                    ID_LIST if code == LBN_SELCHANGE => update_take_detail(h, 0),
                    ID_COPY => {
                        if let Some(rec) = selected_take(h) {
                            win::set_clipboard_utf16(&rec.transcript);
                        }
                    }
                    ID_PLAY_T => play_selected(h),
                    ID_REPASTE_T => {
                        if let Some(rec) = selected_take(h) {
                            ShowWindow(h, SW_HIDE);
                            DestroyWindow(h);
                            let _ = push_command(
                                &exe_dir(),
                                "commands",
                                &Command {
                                    kind: "repaste".to_string(),
                                    take_id: Some(rec.id),
                                },
                            );
                        }
                    }
                    ID_RETRY_T => {
                        if let Some(rec) = selected_take(h) {
                            crate::ensure_retry_wav(&exe_dir(), &rec.id);
                            let _ = push_command(
                                &exe_dir(),
                                "commands",
                                &Command {
                                    kind: "retry".to_string(),
                                    take_id: Some(rec.id),
                                },
                            );
                            let t = win::wide("Hearing it again — watch the capsule.");
                            SetWindowTextW(GetDlgItem(h, ID_STATUS), t.as_ptr());
                        }
                    }
                    ID_TAB_TAKES => dictionary_view(h, false),
                    ID_TAB_DICT => dictionary_view(h, true),
                    ID_ADD_CORR => add_correction(h),
                    ID_REMOVE_W => remove_correction(h),
                    ID_REFRESH => refresh_takes_list(h),
                    _ => {}
                }
                0
            }
            WM_CLOSE => {
                sheet_motion(h, true);
                0
            }
            WM_DESTROY => {
                TAKES_HWND.store(0, Ordering::SeqCst);
                0
            }
            _ => DefWindowProcW(h, msg, wparam, lparam),
        }
    }

    // ------------------------------------------------------
    // The takes sheet surface (Job 4, slice 3)
    //
    // The Past dictations view as an HTML surface in the
    // companion, hosted exactly per slice 1/2's proven recipe:
    // a composition controller on the ONE WebView2 environment
    // (the capsule's — a user-data folder hosts exactly one),
    // DirectComposition into the sheet window, transparent
    // DefaultBackgroundColor, physical bounds + zoom 1.0 +
    // explicit RasterizationScale, state re-pushed on page
    // ready. The sheet is a reader + commander of the store:
    // the host pushes take rows; the page posts intents keyed
    // by take id; the host executes them against the pair's
    // real paths (clipboard, repaste command, retry command,
    // the host-intercepted media channel for Play).
    //
    // Sheet law (PLAN section 3) replaces the caretaker's
    // close-on-deactivate + fade wholesale: NO WM_ACTIVATE
    // close exists here. The sheet closes only on an explicit
    // act — its close control, Esc, a tray toggle, Paste, the
    // My words handoff, or a take starting (the app loop's
    // listening destroy, which targets TAKES_HWND as before).
    // On close the host returns focus to the window that had
    // it when the sheet opened.
    //
    // Lifecycle per the plan: the sheet's WebView is created
    // on open and destroyed on close (the environment itself
    // is the capsule's and persists). If the environment is
    // unavailable the open falls back to the caretaker GDI
    // sheet — the sheet is never a dead end.
    pub mod surface {
        use super::*;
        use std::ffi::c_void;
        use webview2_com::Microsoft::Web::WebView2::Win32::*;
        use webview2_com::*;
        use windows::core::{Interface, Result as WResult, HSTRING, PCWSTR, PWSTR};
        use windows::Win32::Foundation::HWND as WHWND;
        use windows::Win32::Graphics::DirectComposition::{
            DCompositionCreateDevice, IDCompositionDevice, IDCompositionTarget, IDCompositionVisual,
        };
        use windows::Win32::Graphics::Dxgi::IDXGIDevice;
        use windows::Win32::System::Com::StructuredStorage::CreateStreamOnHGlobal;
        use windows::Win32::System::Com::{CoTaskMemFree, STREAM_SEEK_SET};
        use windows::Win32::UI::HiDpi::GetDpiForWindow;

        const TAKES_HTML: &str = include_str!("../assets/takes.html");
        const TAKES_CLAMP_HTML: &str = include_str!("../assets/takes-clamp.html");
        const TAKES_OVERLAY_HTML: &str = include_str!("../assets/takes-overlay.html");
        const WORDS_HTML: &str = include_str!("../assets/words.html");
        const WORDS_CLAMP_HTML: &str = include_str!("../assets/words-clamp.html");
        const WORDS_OVERLAY_HTML: &str = include_str!("../assets/words-overlay.html");
        const SETTINGS_HTML: &str = include_str!("../assets/settings.html");
        const SETTINGS_CLAMP_HTML: &str = include_str!("../assets/settings-clamp.html");
        const SETTINGS_OVERLAY_HTML: &str = include_str!("../assets/settings-overlay.html");
        const DOWN_HTML: &str = include_str!("../assets/down.html");
        const DOWN_CLAMP_HTML: &str = include_str!("../assets/down-clamp.html");
        const DOWN_OVERLAY_HTML: &str = include_str!("../assets/down-overlay.html");
        /// Entry A's legibility font, served over the media
        /// channel like the brand mark. The files are the old
        /// app's own bundled copies (Atkinson Hyperlegible
        /// Next, SIL OFL), embedded so the surface never
        /// depends on a font being installed.
        const FONT_REGULAR: &[u8] = include_bytes!("../assets/font-atkinson-regular.ttf");
        const FONT_SEMIBOLD: &[u8] = include_bytes!("../assets/font-atkinson-semibold.ttf");

        /// CSS px of transparent window around the sheet on
        /// every side; the page's shadow lives there (the
        /// capsule's margin, same value).
        const SHADOW_MARGIN: i32 = 24;
        const WM_APP_MEDIA: u32 = WM_APP + 7;

        /// Which of the sheet's views the window is showing.
        /// One window, four views (PLAN section 2; the down
        /// view is section 2.5): a view is a page in this
        /// window, never a new window.
        #[derive(Clone, Copy, PartialEq, Eq)]
        pub enum SheetView {
            Takes,
            Words,
            Settings,
            Down,
        }
        static VIEW: Mutex<SheetView> = Mutex::new(SheetView::Takes);
        /// The view the sheet was on when the engine-down view
        /// took it over (PLAN 2.5: the down notice swaps the
        /// view in the same window). When the engine comes
        /// back, the sheet returns to this view instead of
        /// closing — but only if the down view opened the
        /// takeover; None means the down view owns the window
        /// and recovery closes it.
        static PRE_DOWN_VIEW: Mutex<Option<SheetView>> = Mutex::new(None);

        fn current_view() -> SheetView {
            *VIEW.lock().unwrap()
        }

        fn page_for(view: SheetView) -> &'static str {
            match view {
                SheetView::Takes => TAKES_HTML,
                SheetView::Words => WORDS_HTML,
                SheetView::Settings => SETTINGS_HTML,
                SheetView::Down => DOWN_HTML,
            }
        }

        fn height_for(view: SheetView) -> i32 {
            match view {
                SheetView::Settings => SETTINGS_HEIGHT,
                SheetView::Down => DOWN_HEIGHT,
                _ => SHEET_HEIGHT,
            }
        }

        static HWND_VALUE: AtomicU64 = AtomicU64::new(0);
        static PREV_FG: AtomicU64 = AtomicU64::new(0);
        static DOWN: AtomicBool = AtomicBool::new(false);
        static NAV_GATE: AtomicBool = AtomicBool::new(false);
        static T_OPEN: Mutex<Option<std::time::Instant>> = Mutex::new(None);
        static LAST_PUSH: Mutex<String> = Mutex::new(String::new());
        static STORE_KEY: Mutex<String> = Mutex::new(String::new());
        static CLASS_READY: OnceLock<bool> = OnceLock::new();

        struct SheetCom {
            env: ICoreWebView2Environment,
            _comp: ICoreWebView2CompositionController,
            ctrl: ICoreWebView2Controller,
            webview: ICoreWebView2,
            _device: IDCompositionDevice,
            _target: IDCompositionTarget,
        }
        unsafe impl Send for SheetCom {}
        static COM: Mutex<Option<SheetCom>> = Mutex::new(None);

        #[derive(Clone)]
        struct CompCtl(ICoreWebView2CompositionController);
        unsafe impl Send for CompCtl {}
        static COMP: Mutex<Option<CompCtl>> = Mutex::new(None);

        /// Actions the page asked for that must run only after
        /// the sheet window is fully destroyed (destroying the
        /// controller inside its own message callback is not a
        /// thing to do): Paste delivers into the window focus
        /// returns to; Quit ends the app once its surface is
        /// gone.
        enum Deferred {
            Paste(String),
            Quit,
        }
        static DEFER: Mutex<Option<Deferred>> = Mutex::new(None);

        struct PendingRetry {
            id: String,
            before_json: String,
        }
        static PENDING_RETRY: Mutex<Option<PendingRetry>> = Mutex::new(None);

        // -------------------------------------------- media jobs

        struct MediaJob {
            id: u64,
            args: ICoreWebView2WebResourceRequestedEventArgs,
            deferral: ICoreWebView2Deferral,
        }
        unsafe impl Send for MediaJob {}
        static MEDIA_JOBS: Mutex<Vec<MediaJob>> = Mutex::new(Vec::new());
        static MEDIA_DONE: Mutex<Vec<(u64, Vec<u8>, String)>> = Mutex::new(Vec::new());
        static MEDIA_SEQ: AtomicU64 = AtomicU64::new(0);

        enum MediaPlan {
            Ready(Vec<u8>, String),
            ReadFile(PathBuf, String),
            Decode(PathBuf),
        }

        pub fn hwnd() -> HWND {
            HWND_VALUE.load(Ordering::SeqCst) as HWND
        }

        fn whwnd(h: HWND) -> WHWND {
            WHWND(h as *mut c_void)
        }

        fn wide(s: &str) -> Vec<u16> {
            s.encode_utf16().chain(std::iter::once(0)).collect()
        }

        unsafe fn pwstr_to_string(p: PWSTR) -> String {
            if p.is_null() {
                return String::new();
            }
            let s = p.to_string().unwrap_or_default();
            CoTaskMemFree(Some(p.0 as *const c_void));
            s
        }

        fn open_ms() -> u128 {
            T_OPEN
                .lock()
                .unwrap()
                .map(|t| t.elapsed().as_millis())
                .unwrap_or(0)
        }

        // -------------------------------------------------- open/close

        /// Open the HTML takes sheet. False means "cannot" —
        /// the caller falls back to the caretaker GDI sheet.

        /// Bring the sheet to the foreground for real. A plain
        /// SetForegroundWindow from this thread is denied whenever
        /// the companion did not receive the last input event (the
        /// commands-ui open path, or a tray click the shell ate);
        /// attaching to the current foreground thread's input
        /// queue first makes the activation land, and the result
        /// is verified and logged either way.
        fn activate_sheet(h: HWND) {
            unsafe {
                if GetForegroundWindow() == h {
                    log_line("SHEET_FG ok=true (already foreground)");
                    return;
                }
                let fg = GetForegroundWindow();
                let my_tid = windows_sys::Win32::System::Threading::GetCurrentThreadId();
                let fg_tid = if fg != 0 {
                    GetWindowThreadProcessId(fg, std::ptr::null_mut())
                } else {
                    0
                };
                let attached = fg_tid != 0
                    && fg_tid != my_tid
                    && windows_sys::Win32::System::Threading::AttachThreadInput(my_tid, fg_tid, 1)
                        != 0;
                SetForegroundWindow(h);
                windows_sys::Win32::UI::Input::KeyboardAndMouse::SetActiveWindow(h);
                if attached {
                    windows_sys::Win32::System::Threading::AttachThreadInput(my_tid, fg_tid, 0);
                }
                log_line(&format!("SHEET_FG ok={}", GetForegroundWindow() == h));
            }
        }

        pub fn open_sheet() -> bool {
            open_sheet_view(SheetView::Takes)
        }

        /// The sheet window's bounds for a view: content +
        /// shadow margin, bottom-right anchored with a 12 px
        /// margin, clamped inside the work area (the page's
        /// list/rows region flexes; a sheet taller than the
        /// screen is wrong on any machine).
        unsafe fn sheet_bounds(view: SheetView, dpi: u32) -> (i32, i32, i32, i32) {
            let scale = if dpi == 0 { 1.0 } else { dpi as f64 / 96.0 };
            let mut win_w = ((SHEET_WIDTH + 2 * SHADOW_MARGIN) as f64 * scale).round() as i32;
            let mut win_h = ((height_for(view) + 2 * SHADOW_MARGIN) as f64 * scale).round() as i32;
            let mut wa = windows_sys::Win32::Foundation::RECT {
                left: 0,
                top: 0,
                right: 4096,
                bottom: 4096,
            };
            let cap_h = crate::capsule::hwnd();
            let mon = MonitorFromWindow(cap_h, MONITOR_DEFAULTTONEAREST);
            if mon != 0 {
                let mut mi: MONITORINFO = std::mem::zeroed();
                mi.cbSize = std::mem::size_of::<MONITORINFO>() as u32;
                if GetMonitorInfoW(mon, &mut mi) != 0 {
                    wa = mi.rcWork;
                }
            }
            let wa_w = wa.right - wa.left;
            let wa_h = wa.bottom - wa.top;
            if win_w > wa_w - 8 {
                win_w = (wa_w - 8).max(200);
            }
            if win_h > wa_h - 8 {
                win_h = (wa_h - 8).max(200);
            }
            let x = (wa.right - win_w - 12).max(wa.left);
            let y = (wa.bottom - win_h - 12).max(wa.top);
            (x, y, win_w, win_h)
        }

        pub fn open_sheet_view(view: SheetView) -> bool {
            if hwnd() != 0 {
                show_view(view);
                return true;
            }
            if DOWN.load(Ordering::SeqCst) {
                log_line("sheet: surface is down - GDI sheet fallback");
                return false;
            }
            let Some(env) = crate::capsule::surface::environment() else {
                log_line(
                    "sheet: no WebView2 environment (capsule surface down) - GDI sheet fallback",
                );
                return false;
            };
            *T_OPEN.lock().unwrap() = Some(std::time::Instant::now());
            *VIEW.lock().unwrap() = view;
            unsafe {
                PREV_FG.store(GetForegroundWindow() as u64, Ordering::SeqCst);
                let hinst = win::module_handle();
                let class = win::wide("PellinSheetWindow");
                let ready = *CLASS_READY.get_or_init(|| {
                    let mut wc: WNDCLASSEXW = std::mem::zeroed();
                    wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
                    wc.lpfnWndProc = Some(sheet_proc);
                    wc.hInstance = hinst;
                    wc.lpszClassName = class.as_ptr();
                    wc.hCursor = LoadCursorW(0, IDC_ARROW);
                    RegisterClassExW(&wc) != 0
                });
                if !ready {
                    log_line("sheet: window class registration failed - GDI sheet fallback");
                    return false;
                }
                let cap_h = crate::capsule::hwnd();
                let dpi = if cap_h != 0 {
                    GetDpiForWindow(whwnd(cap_h))
                } else {
                    96
                };
                let (x, y, win_w, win_h) = sheet_bounds(view, dpi);
                let h = CreateWindowExW(
                    WS_EX_TOPMOST | WS_EX_TOOLWINDOW,
                    class.as_ptr(),
                    std::ptr::null(),
                    WS_POPUP,
                    x,
                    y,
                    win_w,
                    win_h,
                    0,
                    0,
                    hinst,
                    std::ptr::null(),
                );
                if h == 0 {
                    log_line("sheet: CreateWindowExW failed - GDI sheet fallback");
                    return false;
                }
                HWND_VALUE.store(h as u64, Ordering::SeqCst);
                TAKES_HWND.store(h as u64, Ordering::SeqCst);
                SHEET_WEB_ACTIVE.store(true, Ordering::SeqCst);
                if !build_controller(h, env) {
                    DestroyWindow(h);
                    return false;
                }
                log_line(&format!("SHEET_CONTROLLER ms={}", open_ms()));
                navigate(page_for(view));
                resize_sheet();
                ShowWindow(h, SW_SHOW);
                activate_sheet(h);
                focus_page();
                true
            }
        }

        /// Switch the open sheet to another view (the tray
        /// entries, the tab strip). Asking for the view already
        /// showing only raises and re-pushes: a form being
        /// edited is never reloaded out from under its user.
        pub fn show_view(view: SheetView) {
            let h = hwnd();
            if h == 0 {
                open_sheet_view(view);
                return;
            }
            unsafe {
                ShowWindow(h, SW_SHOW);
            }
            activate_sheet(h);
            focus_page();
            if current_view() == view {
                push_current(true);
                return;
            }
            *VIEW.lock().unwrap() = view;
            let dpi = unsafe { GetDpiForWindow(whwnd(h)) };
            let (x, y, w, hh) = unsafe { sheet_bounds(view, dpi) };
            unsafe {
                SetWindowPos(h, 0, x, y, w, hh, SWP_NOZORDER);
            }
            navigate(page_for(view));
            // The incoming page pushes its own data when it
            // posts ready; resize now so its first layout is
            // already at the view's final size.
            resize_sheet();
        }

        pub fn raise_sheet() {
            let h = hwnd();
            if h == 0 {
                return;
            }
            unsafe {
                ShowWindow(h, SW_SHOW);
            }
            activate_sheet(h);
            focus_page();
            push_current(true);
        }

        /// Explicit close. WM_DESTROY does the teardown and
        /// the focus return, whichever path destroys us.
        pub fn close_sheet() {
            let h = hwnd();
            if h != 0 {
                unsafe {
                    DestroyWindow(h);
                }
            }
        }

        fn focus_page() {
            let com = COM.lock().unwrap();
            if let Some(c) = com.as_ref() {
                unsafe {
                    let _ = c
                        .ctrl
                        .MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
                }
            }
        }

        fn on_destroy(h: HWND) {
            {
                let mut com = COM.lock().unwrap();
                if let Some(c) = com.take() {
                    unsafe {
                        let _ = c.ctrl.Close();
                    }
                }
                *COMP.lock().unwrap() = None;
            }
            if HWND_VALUE.swap(0, Ordering::SeqCst) == h as u64
                && TAKES_HWND.load(Ordering::SeqCst) == h as u64
            {
                TAKES_HWND.store(0, Ordering::SeqCst);
            }
            SHEET_WEB_ACTIVE.store(false, Ordering::SeqCst);
            *LAST_PUSH.lock().unwrap() = String::new();
            let defer = DEFER.lock().unwrap().take();
            // Focus return (PLAN section 3): the window that
            // had focus when the sheet opened gets it back, on
            // every close path — Esc, the close control, the
            // tray toggle, Paste, and a take starting.
            let prev = PREV_FG.swap(0, Ordering::SeqCst) as HWND;
            unsafe {
                if prev != 0 && prev != h && IsWindow(prev) != 0 {
                    SetForegroundWindow(prev);
                }
            }
            log_line("sheet: closed (focus returned)");
            match defer {
                Some(Deferred::Paste(id)) => {
                    let _ = push_command(
                        &exe_dir(),
                        "commands",
                        &Command {
                            kind: "repaste".to_string(),
                            take_id: Some(id.clone()),
                        },
                    );
                    log_line(&format!(
                        "sheet intent: paste {id} (repaste command pushed)"
                    ));
                }
                Some(Deferred::Quit) => {
                    log_line("sheet intent: quit (app quitting from the down view)");
                    unsafe {
                        windows_sys::Win32::UI::WindowsAndMessaging::PostQuitMessage(0);
                    }
                }
                None => {}
            }
        }

        // -------------------------------------------------- window proc

        unsafe extern "system" fn sheet_proc(
            h: HWND,
            msg: u32,
            wparam: WPARAM,
            lparam: LPARAM,
        ) -> LRESULT {
            match msg {
                WM_PAINT => {
                    paint_card(h);
                    0
                }
                WM_ERASEBKGND => 1,
                WM_SIZE | WM_DPICHANGED => {
                    resize_sheet();
                    0
                }
                WM_ACTIVATE => {
                    // Activation moves DOM focus in (keyboard
                    // belongs to the page). Deactivation does
                    // NOTHING — the sheet stands (PLAN section
                    // 3; the caretaker's close-on-deactivate is
                    // gone from this window entirely).
                    if (wparam & 0xFFFF) != WA_INACTIVE as usize {
                        focus_page();
                    }
                    0
                }
                WM_LBUTTONDOWN | WM_LBUTTONUP | WM_RBUTTONDOWN | WM_RBUTTONUP | WM_MOUSEMOVE
                | WM_MOUSEWHEEL => {
                    forward_mouse(msg, wparam, lparam);
                    0
                }
                WM_APP_MEDIA => {
                    media_complete(wparam as u64);
                    0
                }
                WM_CLOSE => {
                    DestroyWindow(h);
                    0
                }
                WM_DESTROY => {
                    on_destroy(h);
                    0
                }
                _ => DefWindowProcW(h, msg, wparam, lparam),
            }
        }

        /// Paint the card opaque in the window's OWN surface.
        /// A composition-hosted window that never paints leaves
        /// its redirection surface fully transparent, and DWM's
        /// hit walk reads that alpha: routed clicks fell
        /// through the sheet to the desktop (slice 3's proofs:
        /// SendInput clicks and QMP hardware clicks produced
        /// no window message at all, while PostMessage clicks
        /// worked). Filling the card rect here gives the window
        /// real alpha under the page; the composition target
        /// renders the page over it, so nothing visual changes.
        /// The shadow margin is never painted and stays
        /// click-through, as a shadow should.
        fn paint_card(h: HWND) {
            use windows_sys::Win32::Graphics::Gdi::{
                BeginPaint, CreateSolidBrush, DeleteObject, EndPaint, FillRect, PAINTSTRUCT,
            };
            unsafe {
                let mut ps: PAINTSTRUCT = std::mem::zeroed();
                let dc = BeginPaint(h, &mut ps);
                if dc != 0 {
                    let mut rect: windows_sys::Win32::Foundation::RECT = std::mem::zeroed();
                    GetClientRect(h, &mut rect);
                    let dpi = GetDpiForWindow(whwnd(h));
                    let scale = if dpi == 0 { 1.0 } else { dpi as f64 / 96.0 };
                    let m = (SHADOW_MARGIN as f64 * scale).round() as i32;
                    let card = windows_sys::Win32::Foundation::RECT {
                        left: rect.left + m,
                        top: rect.top + m,
                        right: rect.right - m,
                        bottom: rect.bottom - m,
                    };
                    let brush = CreateSolidBrush(0x00F9F9F9);
                    FillRect(dc, &card, brush);
                    if brush != 0 {
                        DeleteObject(brush);
                    }
                    EndPaint(h, &ps);
                }
            }
        }

        // -------------------------------------------------- controller

        fn build_controller(hwnd: HWND, env: ICoreWebView2Environment) -> bool {
            let env3: ICoreWebView2Environment3 = match env.cast() {
                Ok(e) => e,
                Err(e) => {
                    log_line(&format!("sheet: no Environment3: {e:?}"));
                    return false;
                }
            };
            let (tx, rx) =
                std::sync::mpsc::channel::<WResult<ICoreWebView2CompositionController>>();
            let tx2 = tx.clone();
            let wh = whwnd(hwnd);
            let handler = CreateCoreWebView2CompositionControllerCompletedHandler::create(
                Box::new(move |error_code, controller| {
                    error_code?;
                    let c = controller.ok_or_else(|| {
                        windows::core::Error::from(windows::core::HRESULT(-2147467261))
                    })?;
                    let _ = tx2.send(Ok(c));
                    Ok(())
                }),
            );
            let initiated = unsafe { env3.CreateCoreWebView2CompositionController(wh, &handler) };
            let comp = match initiated {
                Err(e) => {
                    log_line(&format!("sheet: composition controller failed: {e:?}"));
                    return false;
                }
                Ok(()) => match crate::pump_wait(
                    &rx,
                    pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS,
                ) {
                    Ok(Ok(c)) => c,
                    Ok(Err(e)) => {
                        log_line(&format!("sheet: composition controller failed: {e:?}"));
                        return false;
                    }
                    Err(crate::PumpWaitError::Timeout) => {
                        log_line(&format!(
                            "sheet: composition controller timed out after {} ms (bounded wait)",
                            pellin_common::surfacewait::CONTROLLER_WAIT_DEADLINE_MS
                        ));
                        return false;
                    }
                    Err(crate::PumpWaitError::Disconnected) => {
                        log_line("sheet: composition controller handler disconnected");
                        return false;
                    }
                },
            };
            let ctrl: ICoreWebView2Controller = match comp.cast() {
                Ok(c) => c,
                Err(e) => {
                    log_line(&format!(
                        "sheet: composition controller is not a controller: {e:?}"
                    ));
                    return false;
                }
            };
            let webview = match unsafe { ctrl.CoreWebView2() } {
                Ok(w) => w,
                Err(e) => {
                    log_line(&format!("sheet: no CoreWebView2: {e:?}"));
                    return false;
                }
            };
            unsafe {
                // Transparent background (the opaque-white
                // trap), and the section 3 web tells off.
                let transparent = COREWEBVIEW2_COLOR {
                    A: 0,
                    R: 0,
                    G: 0,
                    B: 0,
                };
                match ctrl.cast::<ICoreWebView2Controller2>() {
                    Ok(ctrl2) => {
                        if let Err(e) = ctrl2.SetDefaultBackgroundColor(transparent) {
                            log_line(&format!("sheet: SetDefaultBackgroundColor failed: {e:?}"));
                        }
                    }
                    Err(e) => log_line(&format!("sheet: no ICoreWebView2Controller2: {e:?}")),
                }
                if let Ok(settings) = webview.Settings() {
                    // Default menus stay ENABLED at the settings
                    // level so ContextMenuRequested fires; the
                    // handler below shapes every menu (section
                    // 3(a)): nothing anywhere, except a working
                    // edit menu in edit fields.
                    let _ = settings.SetAreDefaultContextMenusEnabled(true);
                    let _ = settings.SetAreDevToolsEnabled(false);
                    let _ = settings.SetIsZoomControlEnabled(false);
                    let _ = settings.SetIsStatusBarEnabled(false);
                }
                let _ = ctrl.SetIsVisible(true);

                let mut token = 0i64;
                let msg_handler = WebMessageReceivedEventHandler::create(Box::new(|_wv, args| {
                    if let Some(args) = args {
                        let mut pw = PWSTR::null();
                        if args.TryGetWebMessageAsString(&mut pw).is_ok() {
                            let s = pwstr_to_string(pw);
                            handle_web_message(&s);
                        } else {
                            // The capsule convention is that
                            // pages post stringified JSON; a page
                            // that posts a raw object lands here.
                            // Read it as JSON and SAY SO — this
                            // path must never fail silently (it
                            // cost a full proof run in slice 3's
                            // first attempt: every page message
                            // was dropped without a trace).
                            let mut pj = PWSTR::null();
                            if args.WebMessageAsJson(&mut pj).is_ok() {
                                let s = pwstr_to_string(pj);
                                log_line(
                                    "sheet webmsg: object post read as JSON (page should stringify)",
                                );
                                handle_web_message(&s);
                            } else {
                                log_line("sheet webmsg: unreadable message dropped");
                            }
                        }
                    }
                    Ok(())
                }));
                let _ = webview.add_WebMessageReceived(&msg_handler, &mut token);

                let mut token2 = 0i64;
                let pf_handler = ProcessFailedEventHandler::create(Box::new(|_wv, args| {
                    let mut kind = COREWEBVIEW2_PROCESS_FAILED_KIND(0);
                    if let Some(a) = &args {
                        let _ = a.ProcessFailedKind(&mut kind);
                    }
                    log_line(&format!("SHEET_PROCESS_FAILED kind={}", kind.0));
                    DOWN.store(true, Ordering::SeqCst);
                    let h = HWND_VALUE.load(Ordering::SeqCst) as HWND;
                    if h != 0 {
                        PostMessageW(h, WM_CLOSE, 0, 0);
                    }
                    Ok(())
                }));
                let _ = webview.add_ProcessFailed(&pf_handler, &mut token2);

                // Section 3(a): the context-menu shaping. An
                // empty item collection + Handled shows no menu
                // at all; an editable target keeps only the
                // standard edit commands.
                let mut token_cm = 0i64;
                let cm_handler = ContextMenuRequestedEventHandler::create(Box::new(|_wv, args| {
                    if let Some(args) = args {
                        {
                            let editable = match args.ContextMenuTarget() {
                                Ok(t) => {
                                    let mut b = windows::core::BOOL::from(false);
                                    let _ = t.IsEditable(&mut b);
                                    b.as_bool()
                                }
                                Err(_) => false,
                            };
                            if let Ok(items) = args.MenuItems() {
                                let mut count = 0u32;
                                let _ = items.Count(&mut count);
                                // Backwards: a removal does not
                                // disturb the indices still to
                                // visit.
                                for i in (0..count).rev() {
                                    let keep = editable
                                        && match items.GetValueAtIndex(i) {
                                            Ok(item) => {
                                                let mut p = PWSTR::null();
                                                let name = if item.Name(&mut p).is_ok() {
                                                    pwstr_to_string(p)
                                                } else {
                                                    String::new()
                                                };
                                                matches!(
                                                    name.as_str(),
                                                    "cut"
                                                        | "copy"
                                                        | "paste"
                                                        | "selectAll"
                                                        | "undo"
                                                        | "redo"
                                                )
                                            }
                                            Err(_) => false,
                                        };
                                    if !keep {
                                        let _ = items.RemoveValueAtIndex(i);
                                    }
                                }
                            }
                            // NOT SetHandled: on this
                            // runtime (157.0.4341.46, proven
                            // in the slice-4 mode probe)
                            // Handled=true suppresses the
                            // menu outright; leaving it false
                            // shows the collection as shaped
                            // here - the four edit commands
                            // for a field, nothing elsewhere.
                            log_line(&format!("sheet: context menu shaped (editable={editable})"));
                        }
                    }
                    Ok(())
                }));
                match webview.cast::<ICoreWebView2_11>() {
                    Ok(wv11) => match wv11.add_ContextMenuRequested(&cm_handler, &mut token_cm) {
                        Ok(()) => log_line("sheet: context-menu handler registered"),
                        Err(e) => log_line(&format!("sheet: context-menu handler FAILED: {e:?}")),
                    },
                    Err(e) => log_line(&format!(
                        "sheet: no ICoreWebView2_11 for context menus: {e:?}"
                    )),
                }

                let mut token3 = 0i64;
                let nav_handler = NavigationStartingEventHandler::create(Box::new(|_wv, args| {
                    if !NAV_GATE.swap(false, Ordering::SeqCst) {
                        if let Some(a) = &args {
                            let _ = a.SetCancel(true);
                            log_line("sheet: navigation away from the sheet page refused");
                        }
                    }
                    Ok(())
                }));
                let _ = webview.add_NavigationStarting(&nav_handler, &mut token3);

                // The media channel (slice 1's proven design):
                // the page's <audio> and brand image load from
                // media.pellin.invalid; the host intercepts and
                // serves validated bytes. Nothing else on that
                // origin exists.
                let _ = webview.AddWebResourceRequestedFilter(
                    &HSTRING::from("https://media.pellin.invalid/*"),
                    COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL,
                );
                let mut token4 = 0i64;
                let rr_handler = WebResourceRequestedEventHandler::create(Box::new(|_wv, args| {
                    if let Some(args) = args {
                        handle_media_request(&args);
                    }
                    Ok(())
                }));
                let _ = webview.add_WebResourceRequested(&rr_handler, &mut token4);
            }
            unsafe {
                match (|| -> WResult<(IDCompositionDevice, IDCompositionTarget, IDCompositionVisual)> {
                    let device: IDCompositionDevice = DCompositionCreateDevice(None::<&IDXGIDevice>)?;
                    let target = device.CreateTargetForHwnd(whwnd(hwnd), true)?;
                    let root = device.CreateVisual()?;
                    target.SetRoot(&root)?;
                    comp.SetRootVisualTarget(&root)?;
                    device.Commit()?;
                    Ok((device, target, root))
                })() {
                    Ok((device, target, _root)) => {
                        *COMP.lock().unwrap() = Some(CompCtl(comp.clone()));
                        *COM.lock().unwrap() = Some(SheetCom {
                            env,
                            _comp: comp,
                            ctrl,
                            webview,
                            _device: device,
                            _target: target,
                        });
                        true
                    }
                    Err(e) => {
                        log_line(&format!("sheet: DirectComposition setup failed: {e:?}"));
                        false
                    }
                }
            }
        }

        fn navigate(html: &str) {
            NAV_GATE.store(true, Ordering::SeqCst);
            let com = COM.lock().unwrap();
            if let Some(c) = com.as_ref() {
                unsafe {
                    if let Err(e) = c.webview.NavigateToString(&HSTRING::from(html)) {
                        log_line(&format!("sheet: NavigateToString failed: {e:?}"));
                    }
                }
            }
        }

        fn post_json(text: &str) {
            let com = COM.lock().unwrap();
            if let Some(c) = com.as_ref() {
                unsafe {
                    let _ = c.webview.PostWebMessageAsJson(&HSTRING::from(text));
                }
            }
        }

        /// The DPI recipe (slice 1): physical-pixel bounds,
        /// zoom 1.0, explicit RasterizationScale.
        pub fn resize_sheet() {
            let comp = COMP.lock().unwrap().clone();
            let Some(ctrl) = comp
                .as_ref()
                .and_then(|c| c.0.cast::<ICoreWebView2Controller>().ok())
            else {
                return;
            };
            let h = hwnd();
            if h == 0 {
                return;
            }
            unsafe {
                let mut rect: windows_sys::Win32::Foundation::RECT = std::mem::zeroed();
                GetClientRect(h, &mut rect);
                let dpi = GetDpiForWindow(whwnd(h)) as f64;
                let scale = if dpi == 0.0 { 1.0 } else { dpi / 96.0 };
                let wrect = windows::Win32::Foundation::RECT {
                    left: rect.left,
                    top: rect.top,
                    right: rect.right,
                    bottom: rect.bottom,
                };
                let _ = ctrl.SetBoundsAndZoomFactor(wrect, 1.0);
                if let Ok(ctrl3) = ctrl.cast::<ICoreWebView2Controller3>() {
                    let _ = ctrl3.SetRasterizationScale(scale);
                }
            }
        }

        /// Host-window mouse input forwarded to the page (the
        /// composition controller takes no input on its own).
        pub fn forward_mouse(msg: u32, wparam: WPARAM, lparam: LPARAM) {
            let comp = COMP.lock().unwrap().clone();
            let Some(comp) = comp else { return };
            if msg == WM_LBUTTONDOWN {
                focus_page();
            }
            let kind = match msg {
                WM_MOUSEMOVE => COREWEBVIEW2_MOUSE_EVENT_KIND_MOVE,
                WM_LBUTTONDOWN => COREWEBVIEW2_MOUSE_EVENT_KIND_LEFT_BUTTON_DOWN,
                WM_LBUTTONUP => COREWEBVIEW2_MOUSE_EVENT_KIND_LEFT_BUTTON_UP,
                WM_RBUTTONDOWN => COREWEBVIEW2_MOUSE_EVENT_KIND_RIGHT_BUTTON_DOWN,
                WM_RBUTTONUP => COREWEBVIEW2_MOUSE_EVENT_KIND_RIGHT_BUTTON_UP,
                WM_MOUSEWHEEL => COREWEBVIEW2_MOUSE_EVENT_KIND_WHEEL,
                _ => return,
            };
            let lp = lparam as u32;
            let x = (lp & 0xffff) as i16 as i32;
            let y = ((lp >> 16) & 0xffff) as i16 as i32;
            let mut keys = COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS(0);
            if wparam & 0x0001 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_LEFT_BUTTON;
            }
            if wparam & 0x0002 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_RIGHT_BUTTON;
            }
            if wparam & 0x0008 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_CONTROL;
            }
            if wparam & 0x0004 != 0 {
                keys |= COREWEBVIEW2_MOUSE_EVENT_VIRTUAL_KEYS_SHIFT;
            }
            let data = if msg == WM_MOUSEWHEEL {
                (((wparam >> 16) & 0xffff) as i16 as i32) as u32
            } else {
                0
            };
            unsafe {
                let _ = comp.0.SendMouseInput(
                    kind,
                    keys,
                    data,
                    windows::Win32::Foundation::POINT { x, y },
                );
            }
        }

        // -------------------------------------------------- data flow

        // The capsule surface keeps its own copies of these
        // palette helpers (module-private there); the sheet
        // computes the same values from the same sources.
        fn system_accent(fallback: u32) -> u32 {
            use windows_sys::Win32::System::Registry::*;
            unsafe {
                let mut color = 0u32;
                let mut n = 4u32;
                let mut ty = 0;
                if RegGetValueW(
                    HKEY_CURRENT_USER,
                    win::wide("Software\\Microsoft\\Windows\\DWM").as_ptr(),
                    win::wide("AccentColor").as_ptr(),
                    RRF_RT_REG_DWORD,
                    &mut ty,
                    &mut color as *mut _ as *mut _,
                    &mut n,
                ) == 0
                {
                    color & 0x00FFFFFF
                } else {
                    fallback
                }
            }
        }

        /// COLORREF (0x00BBGGRR) -> CSS "#rrggbb".
        fn css(colorref: u32) -> String {
            format!(
                "#{:02x}{:02x}{:02x}",
                colorref & 0xFF,
                (colorref >> 8) & 0xFF,
                (colorref >> 16) & 0xFF
            )
        }

        /// COLORREF -> CSS "r, g, b" triplet.
        fn css_rgb(colorref: u32) -> String {
            format!(
                "{}, {}, {}",
                colorref & 0xFF,
                (colorref >> 8) & 0xFF,
                (colorref >> 16) & 0xFF
            )
        }

        fn sheet_theme_json(cfg: &Config) -> serde_json::Value {
            let tk = tokens_for(cfg);
            let dark = tk.bg == 0x002C2C2C;
            let accent = system_accent(if dark { 0x00FFCD60 } else { 0x00B85F00 });
            serde_json::json!({
                "sheet_bg": css(tk.bg),
                "surface": if dark { "#383838" } else { "#ffffff" },
                "ink": css(tk.ink),
                "muted": css(tk.muted),
                "border": if dark { "#3d3d3d" } else { "#e2e2e2" },
                "border_strong": css(tk.border),
                "accent": css(accent),
                "accent_rgb": css_rgb(accent),
                "ok": if dark { "#6ccb8f" } else { "#2e7d52" },
                "bad": if dark { "#ff7a6e" } else { "#c42b1c" },
                "sel_bg": if dark { "#2c4258" } else { "#e9f2fb" },
                "shadow": if dark {
                    "0 10px 32px rgba(0,0,0,.5),0 2px 8px rgba(0,0,0,.4)"
                } else {
                    "0 10px 32px rgba(10,14,20,.28),0 2px 8px rgba(10,14,20,.18)"
                },
            })
        }

        /// The caretaker's playability rule, shared by the
        /// list's enablement and the media resolver: audio
        /// exists iff the record has not lost it AND (the
        /// take's WAV still sits in the inbox OR the store map
        /// holds its compressed file).
        fn take_has_audio(dir: &std::path::Path, rec: &TakeRecord) -> bool {
            !rec.audio_deleted
                && (dir
                    .join("audio-inbox")
                    .join(format!("{}.wav", rec.id))
                    .exists()
                    || load_audio_map(dir).stored.contains_key(&rec.id))
        }

        /// Push the whole list (the store is small; the push
        /// is deduplicated). The host computes every field the
        /// page renders — the page invents nothing.
        pub fn push_takes(force: bool) {
            if hwnd() == 0 {
                return;
            }
            let dir = exe_dir();
            let mut takes = read_takes(&dir);
            takes.reverse();
            let rows: Vec<serde_json::Value> = takes
                .iter()
                .map(|r| {
                    serde_json::json!({
                        "id": r.id,
                        "time": time_label(r.ts),
                        "words": r.words,
                        "outcome": r.outcome,
                        "rescued": r.rescued,
                        "transcript": r.transcript,
                        "has_audio": take_has_audio(&dir, r),
                        "duration_s": r.duration_s,
                    })
                })
                .collect();
            let cfg = ui().cfg.lock().unwrap().clone();
            let body = serde_json::json!({
                "kind": "takes",
                "sheet_width": SHEET_WIDTH,
                "theme": sheet_theme_json(&cfg),
                "legibility_font": cfg.legibility_font,
                "takes": rows,
            });
            let text = body.to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if !force && *last == text {
                    return;
                }
                *last = text.clone();
            }
            post_json(&text);
        }

        fn push_status(text: &str) {
            let body = serde_json::json!({ "kind": "status", "text": text });
            post_json(&body.to_string());
        }

        /// Push whichever view is current (the ready handler,
        /// raises, view switches). Each view's push carries the
        /// same theme + legibility fields from the same cfg.
        pub fn push_current(force: bool) {
            match current_view() {
                SheetView::Takes => push_takes(force),
                SheetView::Words => push_words(force),
                SheetView::Settings => push_settings(force),
                SheetView::Down => push_down(force),
            }
        }

        /// The engine-down view's push (PLAN 2.5): the notice
        /// is static copy; the push carries only the shared
        /// chrome fields, like every other view.
        pub fn push_down(force: bool) {
            let cfg = ui().cfg.lock().unwrap().clone();
            let body = serde_json::json!({
                "kind": "down",
                "sheet_width": SHEET_WIDTH,
                "theme": sheet_theme_json(&cfg),
                "legibility_font": cfg.legibility_font,
            });
            let text = body.to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if !force && *last == text {
                    return;
                }
                *last = text.clone();
            }
            post_json(&text);
        }

        /// The dictionary, exactly as the caretaker's list
        /// reads it: corrections.txt's non-empty lines in file
        /// order, each shown as its correction side
        /// (`line.split("->").last().trim()`), indexed among
        /// the non-empty lines — the index a removal names.
        fn dictionary_words() -> Vec<(usize, String)> {
            let text =
                std::fs::read_to_string(exe_dir().join("corrections.txt")).unwrap_or_default();
            let mut out: Vec<(usize, String)> = Vec::new();
            for line in text.lines() {
                if line.trim().is_empty() {
                    continue;
                }
                let word = line.split("->").last().unwrap_or(line).trim().to_string();
                out.push((out.len(), word));
            }
            out
        }

        /// Push the My words list (slice 4). The host owns the
        /// file; the page renders rows and reports intents.
        pub fn push_words(force: bool) {
            if hwnd() == 0 {
                return;
            }
            let cfg = ui().cfg.lock().unwrap().clone();
            let rows: Vec<serde_json::Value> = dictionary_words()
                .iter()
                .map(|(i, w)| serde_json::json!({ "i": i, "word": w }))
                .collect();
            let body = serde_json::json!({
                "kind": "words",
                "sheet_width": SHEET_WIDTH,
                "theme": sheet_theme_json(&cfg),
                "legibility_font": cfg.legibility_font,
                "words": rows,
            });
            let text = body.to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if !force && *last == text {
                    return;
                }
                *last = text.clone();
            }
            post_json(&text);
        }

        /// Push the Settings snapshot (slice 4): the cfg values
        /// the page edits, plus the microphone device list
        /// enumerated the caretaker's way (cpal input devices;
        /// the page adds the "usual microphone" entry itself,
        /// which is mic_name = None).
        pub fn push_settings(force: bool) {
            if hwnd() == 0 {
                return;
            }
            let cfg = ui().cfg.lock().unwrap().clone();
            let mut devices: Vec<String> = Vec::new();
            {
                use cpal::traits::{DeviceTrait, HostTrait};
                if let Ok(found) = cpal::default_host().input_devices() {
                    for d in found {
                        if let Ok(name) = d.name() {
                            devices.push(name);
                        }
                    }
                }
            }
            let letter = |chord: &str| chord.rsplit('+').next().unwrap_or("").trim().to_string();
            let body = serde_json::json!({
                "kind": "settings",
                "sheet_width": SHEET_WIDTH,
                "theme": sheet_theme_json(&cfg),
                "legibility_font": cfg.legibility_font,
                "values": {
                    "hotkey_letter": letter(&cfg.hotkey),
                    "handsfree_letter": letter(&cfg.handsfree_hotkey),
                    "mic_name": cfg.mic_name,
                    "devices": devices,
                    "start_at_login": cfg.start_at_login,
                    "legibility_font": cfg.legibility_font,
                    "retention_days": cfg.retention_days,
                    "look": cfg.theme,
                    "earcons": cfg.earcons,
                    "earcon_volume": cfg.earcon_volume,
                },
            });
            let text = body.to_string();
            {
                let mut last = LAST_PUSH.lock().unwrap();
                if !force && *last == text {
                    return;
                }
                *last = text.clone();
            }
            post_json(&text);
        }

        fn words_key() -> String {
            let p = exe_dir().join("corrections.txt");
            match std::fs::metadata(&p) {
                Ok(m) => {
                    let nanos = m
                        .modified()
                        .ok()
                        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                        .map(|d| d.as_nanos())
                        .unwrap_or(0);
                    format!("{}:{}", m.len(), nanos)
                }
                Err(_) => "none".to_string(),
            }
        }

        fn store_key() -> String {
            let dir = exe_dir();
            let meta = |p: PathBuf| -> String {
                match std::fs::metadata(&p) {
                    Ok(m) => {
                        let nanos = m
                            .modified()
                            .ok()
                            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                            .map(|d| d.as_nanos())
                            .unwrap_or(0);
                        format!("{}:{}", m.len(), nanos)
                    }
                    Err(_) => "none".to_string(),
                }
            };
            format!(
                "{}|{}",
                meta(dir.join("takes").join("takes.jsonl")),
                meta(dir.join("takes").join("audio-map.json"))
            )
        }

        /// The watch-timer tick (1 Hz, UI thread): while the
        /// sheet is open, a changed store re-pushes — this is
        /// how a retry's outcome lands in the open sheet, with
        /// its completion status line.
        pub fn on_store_tick() {
            if !SHEET_WEB_ACTIVE.load(Ordering::SeqCst) || hwnd() == 0 {
                return;
            }
            // Settings is a snapshot by design (PLAN section
            // 2.4): an external write must never reset a form
            // mid-edit, so the tick never re-pushes that view.
            if current_view() == SheetView::Settings {
                return;
            }
            if current_view() == SheetView::Words {
                let key = words_key();
                let changed = {
                    let mut last = STORE_KEY.lock().unwrap();
                    if *last == key {
                        false
                    } else {
                        *last = key;
                        true
                    }
                };
                if changed {
                    push_words(false);
                }
                return;
            }
            let key = store_key();
            let changed = {
                let mut last = STORE_KEY.lock().unwrap();
                if *last == key {
                    false
                } else {
                    *last = key;
                    true
                }
            };
            if !changed {
                return;
            }
            push_takes(false);
            let pending = PENDING_RETRY.lock().unwrap().take();
            if let Some(pr) = pending {
                let dir = exe_dir();
                let now = read_takes(&dir)
                    .iter()
                    .find(|r| r.id == pr.id)
                    .map(|r| serde_json::to_string(r).unwrap_or_default());
                match now {
                    Some(cur) if cur != pr.before_json => {
                        let outcome = serde_json::from_str::<serde_json::Value>(&cur)
                            .ok()
                            .and_then(|v| {
                                v.get("outcome")
                                    .and_then(|o| o.as_str())
                                    .map(|s| s.to_string())
                            })
                            .unwrap_or_default();
                        let before_outcome =
                            serde_json::from_str::<serde_json::Value>(&pr.before_json)
                                .ok()
                                .and_then(|v| {
                                    v.get("outcome")
                                        .and_then(|o| o.as_str())
                                        .map(|s| s.to_string())
                                })
                                .unwrap_or_default();
                        let text = if outcome == "delivered" && before_outcome != "delivered" {
                            "It landed this time \u{2014} delivered."
                        } else if outcome == "delivered" {
                            "Decoded again \u{2014} the words came out the same."
                        } else {
                            "Still not delivered \u{2014} the recording is kept, so you can try again."
                        };
                        push_status(text);
                        log_line(&format!("sheet: retry of {} completed -> {outcome}", pr.id));
                    }
                    _ => {
                        // Unchanged so far; keep waiting.
                        *PENDING_RETRY.lock().unwrap() = Some(pr);
                    }
                }
            }
        }

        // -------------------------------------------------- page -> host

        fn handle_web_message(text: &str) {
            let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else {
                log_line(&format!("sheet webmsg unparsed: {text}"));
                return;
            };
            match v.get("type").and_then(|t| t.as_str()).unwrap_or("") {
                "ready" => {
                    log_line(&format!("SHEET_READY ms={}", open_ms()));
                    // A (re)created surface starts blank; the
                    // host owns the data, so re-push it (the
                    // current view's data).
                    push_current(true);
                    // Keyboard input must reach the page (Esc,
                    // arrows, Enter): a composition-hosted
                    // controller only takes key input once it
                    // holds focus.
                    focus_page();
                }
                "select" => {
                    let id = v.get("id").and_then(|i| i.as_str()).unwrap_or("");
                    log_line(&format!("SHEET_SELECT id={id}"));
                }
                "status" => {
                    let t = v.get("text").and_then(|i| i.as_str()).unwrap_or("");
                    log_line(&format!("SHEET_STATUS {t}"));
                }
                "play_event" => {
                    log_line(&format!("SHEET_PLAY {text}"));
                }
                "audit_result" => log_line(&format!("SHEET_AUDIT {text}")),
                "intent" => handle_intent(&v),
                other => log_line(&format!("sheet webmsg type={other}: {text}")),
            }
        }

        fn find_take(id: &str) -> Option<TakeRecord> {
            read_takes(&exe_dir()).into_iter().find(|r| r.id == id)
        }

        fn handle_intent(v: &serde_json::Value) {
            let name = v.get("intent").and_then(|n| n.as_str()).unwrap_or("");
            let id = v.get("id").and_then(|i| i.as_str()).unwrap_or("");
            match name {
                "close_sheet" => {
                    let h = hwnd();
                    if h != 0 {
                        unsafe {
                            PostMessageW(h, WM_CLOSE, 0, 0);
                        }
                    }
                }
                "refresh" => {
                    push_takes(true);
                    push_status("Refreshed \u{2014} the list is up to date.");
                    log_line("sheet intent: refresh");
                }
                "open_words" => {
                    // Slice 4: My words is a view of this same
                    // window now — no handoff, no close.
                    show_view(SheetView::Words);
                    log_line("sheet intent: open_words (view switch)");
                }
                "open_takes" => {
                    show_view(SheetView::Takes);
                    log_line("sheet intent: open_takes (view switch)");
                }
                "add_word" => {
                    let text = v.get("text").and_then(|t| t.as_str()).unwrap_or("");
                    add_word(text);
                }
                "remove_word" => {
                    let index = v.get("index").and_then(|i| i.as_i64()).unwrap_or(-1);
                    remove_word(index);
                }
                "restart_engine" => {
                    // The down view's Restart (PLAN 2.5): the
                    // same act the caretaker down sheet's button
                    // runs — the pair's own engine relaunch path
                    // plus the supervisor's manual-restart note.
                    // The view stays up until the watchdog sees
                    // the engine healthy and hides it.
                    log_line("sheet intent: restart_engine (down view)");
                    crate::app::restart_engine_from_surface();
                }
                "quit_app" => {
                    // Deferred like Paste: the quit lands after
                    // the sheet window is destroyed (on_destroy),
                    // never inside this message callback.
                    *DEFER.lock().unwrap() = Some(Deferred::Quit);
                    let h = hwnd();
                    if h != 0 {
                        unsafe {
                            PostMessageW(h, WM_CLOSE, 0, 0);
                        }
                    }
                }
                "save_settings" => {
                    save_settings_surface(v.get("values").unwrap_or(&serde_json::Value::Null));
                }
                "cancel_settings" => {
                    // Snapshot semantics: nothing was written;
                    // closing discards the page's copy.
                    let h = hwnd();
                    if h != 0 {
                        unsafe {
                            PostMessageW(h, WM_CLOSE, 0, 0);
                        }
                    }
                    log_line("sheet intent: cancel_settings (discarded)");
                }
                "copy_take" => {
                    if let Some(rec) = find_take(id) {
                        if !rec.transcript.is_empty() {
                            win::set_clipboard_utf16(&rec.transcript);
                            push_status("Copied \u{2014} the words are on the clipboard.");
                            log_line(&format!("sheet intent: copy {id}"));
                        }
                    }
                }
                "paste_take" => {
                    if let Some(rec) = find_take(id) {
                        if !rec.transcript.is_empty() {
                            *DEFER.lock().unwrap() = Some(Deferred::Paste(rec.id.clone()));
                            let h = hwnd();
                            if h != 0 {
                                unsafe {
                                    PostMessageW(h, WM_CLOSE, 0, 0);
                                }
                            }
                            log_line(&format!("sheet intent: paste {id} (closing to deliver)"));
                        }
                    }
                }
                "retry_take" => {
                    if let Some(rec) = find_take(id) {
                        let dir = exe_dir();
                        if take_has_audio(&dir, &rec) {
                            *PENDING_RETRY.lock().unwrap() = Some(PendingRetry {
                                id: rec.id.clone(),
                                before_json: serde_json::to_string(&rec).unwrap_or_default(),
                            });
                            crate::ensure_retry_wav(&dir, &rec.id);
                            let _ = push_command(
                                &dir,
                                "commands",
                                &Command {
                                    kind: "retry".to_string(),
                                    take_id: Some(rec.id.clone()),
                                },
                            );
                            log_line(&format!("sheet intent: retry {}", rec.id));
                        } else {
                            push_status(
                                "This take\u{2019}s recording is gone, so Try again and Play are off.",
                            );
                            log_line(&format!("sheet intent: retry {id} refused (no audio)"));
                        }
                    }
                }
                _ => log_line(&format!("sheet intent: {name} (no action)")),
            }
        }

        /// Teach a word (slice 4): the caretaker add path,
        /// byte for byte — append `{word}\n` to corrections.txt
        /// (the heard-empty case of add_correction), so a word
        /// saved here is indistinguishable from one the
        /// caretaker saved. Refusals (empty, duplicate) write
        /// nothing; the page pre-checks both, the host is the
        /// authority and re-checks against the live file.
        fn add_word(text: &str) {
            let word = text.trim();
            if word.is_empty() {
                push_status("Type a word first.");
                log_line("sheet intent: add_word refused (empty)");
                return;
            }
            let dup = dictionary_words()
                .iter()
                .any(|(_, w)| w.to_lowercase() == word.to_lowercase());
            if dup {
                push_status(&format!("\"{word}\" is already in My words."));
                log_line(&format!(
                    "sheet intent: add_word refused (duplicate {word:?})"
                ));
                return;
            }
            let line = format!("{word}\n");
            let path = exe_dir().join("corrections.txt");
            let ok = std::fs::OpenOptions::new()
                .create(true)
                .append(true)
                .open(&path)
                .and_then(|mut f| {
                    use std::io::Write;
                    f.write_all(line.as_bytes())
                })
                .is_ok();
            if ok {
                log_line(&format!("correction added: {line:?}"));
                push_words(true);
                push_status(&format!("Added \"{word}\"."));
            } else {
                push_status("Could not save the word.");
                log_line("sheet intent: add_word write failed");
            }
        }

        /// Remove a word (slice 4): the caretaker remove path,
        /// byte for byte — drop the index-th non-empty line,
        /// keep every other line's raw text, rejoin with "\n"
        /// plus a trailing "\n" when anything remains.
        fn remove_word(index: i64) {
            let path = exe_dir().join("corrections.txt");
            let text = std::fs::read_to_string(&path).unwrap_or_default();
            let mut kept: Vec<&str> = Vec::new();
            let mut removed: Option<String> = None;
            let mut idx = 0i64;
            for line in text.lines() {
                if line.trim().is_empty() {
                    continue;
                }
                if idx == index && removed.is_none() {
                    removed = Some(line.split("->").last().unwrap_or(line).trim().to_string());
                } else {
                    kept.push(line);
                }
                idx += 1;
            }
            let Some(word) = removed else {
                push_words(true);
                log_line(&format!(
                    "sheet intent: remove_word index {index} not found"
                ));
                return;
            };
            let mut body = kept.join("\n");
            if !body.is_empty() {
                body.push('\n');
            }
            if std::fs::write(&path, body).is_ok() {
                log_line(&format!("correction removed: {word:?}"));
                push_words(true);
                push_status(&format!("Removed \"{word}\"."));
            } else {
                push_status("Could not remove the word.");
                log_line("sheet intent: remove_word write failed");
            }
        }

        /// Save settings (slice 4): the caretaker save path —
        /// the same field semantics as save_settings in the GDI
        /// sheet, sourced from the page's field set instead of
        /// window controls, then cfg.save() + the ui() swap,
        /// exactly as the caretaker does. Two additions ride
        /// the same write: the hands-free chord (altd: the two
        /// letters must differ — a duplicate refuses the WHOLE
        /// save, nothing is written) and the legibility flag.
        /// The Sounds switch and volume (earcons /
        /// earcon_volume) ride the same write since Nov 22,
        /// 2026.
        fn save_settings_surface(vals: &serde_json::Value) {
            let mut cfg = ui().cfg.lock().unwrap().clone();
            let letter_of = |key: &str| -> String {
                vals.get(key)
                    .and_then(|s| s.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_uppercase()
            };
            let hk = letter_of("hotkey_letter");
            let hf = letter_of("handsfree_letter");
            if hk.chars().count() == 1 && hf.chars().count() == 1 && hk == hf {
                push_status("The Shortcut key and Hands-free key must use different letters.");
                log_line("sheet intent: save_settings refused (duplicate letters)");
                return;
            }
            if hk.chars().count() == 1 {
                cfg.hotkey = format!("Alt+{hk}");
            }
            if hf.chars().count() == 1 {
                cfg.handsfree_hotkey = format!("Alt+{hf}");
            }
            cfg.mic_name = match vals.get("mic_name") {
                Some(serde_json::Value::String(s)) if !s.trim().is_empty() => Some(s.clone()),
                _ => None,
            };
            if let Some(b) = vals.get("start_at_login").and_then(|b| b.as_bool()) {
                cfg.start_at_login = b;
            }
            if let Some(b) = vals.get("legibility_font").and_then(|b| b.as_bool()) {
                cfg.legibility_font = b;
            }
            // Sounds (earcon controls, Nov 22, 2026): the
            // on/off switch and the volume ride the same write;
            // volume clamps to the renderer's 0..=100 scale.
            if let Some(b) = vals.get("earcons").and_then(|b| b.as_bool()) {
                cfg.earcons = b;
            }
            if let Some(n) = vals.get("earcon_volume").and_then(|n| n.as_u64()) {
                cfg.earcon_volume = (n as u32).min(100);
            }
            // Retention, caretaker semantics: the Forever
            // preset stores -1 and wins; otherwise the number
            // box parses; otherwise the chosen preset's days;
            // otherwise the caretaker's catch-all (3).
            if vals
                .get("keep_forever")
                .and_then(|b| b.as_bool())
                .unwrap_or(false)
            {
                cfg.retention_days = -1.0;
            } else {
                let text = vals
                    .get("keep_days_text")
                    .and_then(|s| s.as_str())
                    .unwrap_or("");
                cfg.retention_days = text
                    .trim()
                    .parse::<f64>()
                    .ok()
                    .or_else(|| vals.get("keep_preset_days").and_then(|n| n.as_f64()))
                    .unwrap_or(3.0);
            }
            cfg.theme = match vals.get("look").and_then(|s| s.as_str()) {
                Some("dark") => "dark",
                Some("follow") => "follow",
                _ => "light",
            }
            .to_string();
            if cfg.save(&exe_dir()).is_ok() {
                *ui().cfg.lock().unwrap() = cfg;
                log_line("settings saved");
                push_settings(true);
                push_status("Settings saved.");
            } else {
                push_status("Settings could not be saved.");
                log_line("sheet intent: save_settings write failed");
            }
        }

        // -------------------------------------------------- test hooks

        /// commands-ui: takes_audit — the loaded page runs its
        /// P-OVERLAP(a) self-audit; the result lands in
        /// Pellin.log as a SHEET_AUDIT line.
        pub fn audit() {
            post_json("{\"kind\":\"cmd\",\"cmd\":\"audit\"}");
        }

        /// commands-ui: settings_font_view — scroll the
        /// legibility row into view (test hook: on a short
        /// screen the row sits below the rows region's fold;
        /// the audit reports its keypoint in that scrolled
        /// state, and a driver clicks it while it holds).
        pub fn scroll_font() {
            post_json("{\"kind\":\"cmd\",\"cmd\":\"scroll_font\"}");
        }

        /// commands-ui: settings_sounds_view — scroll the
        /// Sounds row into view (test hook, same pattern as
        /// settings_font_view: the Sounds and Volume rows sit
        /// below the legibility row, so on a short screen they
        /// are the first rows under the fold).
        pub fn scroll_sounds() {
            post_json("{\"kind\":\"cmd\",\"cmd\":\"scroll_sounds\"}");
        }

        /// commands-ui: takes_select — position the selection
        /// on a take deep in the list (the P-OVERLAP captures'
        /// scroll positioning; core click assertions stay on
        /// real input).
        pub fn select_take(id: &str) {
            let body = serde_json::json!({ "kind": "cmd", "cmd": "select", "id": id });
            post_json(&body.to_string());
        }

        /// commands-ui: takes_clamp — the must-fail glyph
        /// fixture (selected row clamped to the old fixed
        /// height; a working audit MUST fail it).
        pub fn show_clamp() {
            navigate(TAKES_CLAMP_HTML);
        }

        /// commands-ui: takes_overlay — the adversarial
        /// mis-layered fixture (an invisible overlay across
        /// the sheet; element-at-point MUST fail it).
        pub fn show_overlay() {
            navigate(TAKES_OVERLAY_HTML);
        }

        /// commands-ui: takes_page — back to the real page.
        pub fn show_page() {
            navigate(TAKES_HTML);
        }

        /// commands-ui: words_clamp — the must-fail glyph
        /// fixture for My words (the unbreakable word clipped
        /// in a fixed-height row; a working audit MUST fail
        /// it on the glyph layer).
        pub fn show_words_clamp() {
            *VIEW.lock().unwrap() = SheetView::Words;
            navigate(WORDS_CLAMP_HTML);
        }

        /// commands-ui: words_overlay — the adversarial
        /// mis-layered My words fixture (an invisible overlay
        /// across the sheet; element-at-point MUST fail it).
        pub fn show_words_overlay() {
            *VIEW.lock().unwrap() = SheetView::Words;
            navigate(WORDS_OVERLAY_HTML);
        }

        /// commands-ui: words_page — back to the real My
        /// words page (a direct navigate, like takes_page:
        /// after a fixture the view state already says Words,
        /// so show_view would only re-push and stay put).
        pub fn show_words_page() {
            *VIEW.lock().unwrap() = SheetView::Words;
            navigate(WORDS_HTML);
        }

        /// commands-ui: settings_clamp — the must-fail glyph
        /// fixture for Settings (the microphone combo squeezed
        /// to the caretaker's old narrow width; the phrase
        /// cannot render whole and the audit MUST fail it).
        pub fn show_settings_clamp() {
            *VIEW.lock().unwrap() = SheetView::Settings;
            navigate(SETTINGS_CLAMP_HTML);
        }

        /// commands-ui: settings_overlay — the adversarial
        /// mis-layered Settings fixture.
        pub fn show_settings_overlay() {
            *VIEW.lock().unwrap() = SheetView::Settings;
            navigate(SETTINGS_OVERLAY_HTML);
        }

        /// commands-ui: settings_page — back to the real
        /// Settings page (direct navigate, as words_page).
        pub fn show_settings_page() {
            *VIEW.lock().unwrap() = SheetView::Settings;
            navigate(SETTINGS_HTML);
        }

        /// commands-ui: takes_play_wav — play the selected
        /// take through the host-decode WAV path (?fmt=wav),
        /// the plan's pre-specified fallback, exercised on
        /// purpose.
        pub fn play_wav() {
            post_json("{\"kind\":\"cmd\",\"cmd\":\"play_wav\"}");
        }

        /// Show the engine-down view (PLAN 2.5): the SAME
        /// sheet window, view swapped — never a second window.
        /// If the sheet is open on another view, that view is
        /// remembered and restored when the engine comes back;
        /// if the sheet is closed, the down view opens it.
        /// False means the surface could not come up — the
        /// caller falls back to the caretaker GDI down sheet.
        pub fn show_down_view() -> bool {
            let h = hwnd();
            if h != 0 {
                let cur = current_view();
                if cur != SheetView::Down {
                    *PRE_DOWN_VIEW.lock().unwrap() = Some(cur);
                    show_view(SheetView::Down);
                    log_line("sheet: view swapped to down (engine down)");
                }
                true
            } else {
                *PRE_DOWN_VIEW.lock().unwrap() = None;
                open_sheet_view(SheetView::Down)
            }
        }

        /// The engine is back: leave the down view. Restores
        /// the view the takeover interrupted; closes the sheet
        /// when the down view owned the window. A no-op when
        /// the current view is not Down (the user already
        /// navigated away — that dismissal stands).
        pub fn hide_down_view() {
            if hwnd() == 0 || current_view() != SheetView::Down {
                *PRE_DOWN_VIEW.lock().unwrap() = None;
                return;
            }
            match PRE_DOWN_VIEW.lock().unwrap().take() {
                Some(prev) => {
                    show_view(prev);
                    log_line("sheet: down view cleared, previous view restored");
                }
                None => close_sheet(),
            }
        }

        /// commands-ui: down_page — the real down page (direct
        /// navigate, as words_page; proof harness only — the
        /// production path is show_down_view).
        pub fn show_down_page() {
            *VIEW.lock().unwrap() = SheetView::Down;
            navigate(DOWN_HTML);
        }

        /// commands-ui: down_clamp — the adversarial clamped
        /// down fixture (must fail on the glyph layer).
        pub fn show_down_clamp() {
            *VIEW.lock().unwrap() = SheetView::Down;
            navigate(DOWN_CLAMP_HTML);
        }

        /// commands-ui: down_overlay — the adversarial
        /// mis-layered down fixture (must fail on
        /// element-at-point).
        pub fn show_down_overlay() {
            *VIEW.lock().unwrap() = SheetView::Down;
            navigate(DOWN_OVERLAY_HTML);
        }

        // -------------------------------------------------- media channel

        /// The brand mark, served from the sole logo source:
        /// the PNG frame inside the embedded pellin.ico
        /// (smallest frame at least 20 px), extracted by the
        /// host — the page carries no copy of the logo.
        fn brand_png() -> Option<Vec<u8>> {
            static CACHE: OnceLock<Option<Vec<u8>>> = OnceLock::new();
            CACHE
                .get_or_init(|| {
                    let ico = include_bytes!("../assets/pellin.ico");
                    if ico.len() < 6 {
                        return None;
                    }
                    let count = u16::from_le_bytes([ico[4], ico[5]]) as usize;
                    let mut best: Option<(u32, &[u8])> = None;
                    for i in 0..count {
                        let e = 6 + i * 16;
                        if e + 16 > ico.len() {
                            break;
                        }
                        let w = if ico[e] == 0 { 256 } else { ico[e] as u32 };
                        let size =
                            u32::from_le_bytes([ico[e + 8], ico[e + 9], ico[e + 10], ico[e + 11]])
                                as usize;
                        let off = u32::from_le_bytes([
                            ico[e + 12],
                            ico[e + 13],
                            ico[e + 14],
                            ico[e + 15],
                        ]) as usize;
                        if size < 8 || off + size > ico.len() {
                            continue;
                        }
                        let img = &ico[off..off + size];
                        if img[..4] != [0x89, 0x50, 0x4E, 0x47] {
                            continue; // PNG-compressed frames only
                        }
                        if w >= 20 && best.map(|(bw, _)| w < bw).unwrap_or(true) {
                            best = Some((w, img));
                        }
                    }
                    best.map(|(_, b)| b.to_vec())
                })
                .clone()
        }

        /// Resolve a take id to a media plan, the production
        /// way (the spike's resolver, plus the inbox-first
        /// rule the caretaker's Play uses): the record must
        /// exist and still hold its audio; every path stays
        /// inside the store.
        fn resolve_take_plan(id: &str, want_wav: bool) -> Option<MediaPlan> {
            if id.is_empty() || id.contains('/') || id.contains('\\') || id.contains("..") {
                return None;
            }
            let dir = exe_dir();
            let takes = read_takes(&dir);
            let rec = takes.iter().find(|r| r.id == id)?;
            if rec.audio_deleted {
                return None;
            }
            let inbox = dir.join("audio-inbox").join(format!("{id}.wav"));
            if inbox.exists() {
                return Some(MediaPlan::ReadFile(inbox, "audio/wav".to_string()));
            }
            let map = load_audio_map(&dir);
            let file = map.stored.get(id)?;
            if file.contains('/') || file.contains('\\') || file.contains("..") {
                return None;
            }
            let path = dir.join("takes").join(file);
            let canon_store = dir.canonicalize().ok()?;
            let canon = path.canonicalize().ok()?;
            if !canon.starts_with(&canon_store) {
                return None;
            }
            let is_wav = file.to_lowercase().ends_with(".wav");
            if want_wav && !is_wav {
                Some(MediaPlan::Decode(canon))
            } else {
                Some(MediaPlan::ReadFile(
                    canon,
                    if is_wav { "audio/wav" } else { "audio/ogg" }.to_string(),
                ))
            }
        }

        fn handle_media_request(args: &ICoreWebView2WebResourceRequestedEventArgs) {
            let uri = unsafe {
                let mut p = PWSTR::null();
                match args.Request() {
                    Ok(r) if r.Uri(&mut p).is_ok() => pwstr_to_string(p),
                    _ => String::new(),
                }
            };
            let Some(rest) = uri.strip_prefix("https://media.pellin.invalid/") else {
                return;
            };
            let (path, query) = match rest.split_once('?') {
                Some((p, q)) => (p, q),
                None => (rest, ""),
            };
            let want_wav = query.split('&').any(|kv| kv == "fmt=wav");
            let plan = if path == "brand.png" {
                brand_png().map(|b| MediaPlan::Ready(b, "image/png".to_string()))
            } else if path == "font/atkinson.ttf" {
                Some(MediaPlan::Ready(
                    FONT_REGULAR.to_vec(),
                    "font/ttf".to_string(),
                ))
            } else if path == "font/atkinson-semibold.ttf" {
                Some(MediaPlan::Ready(
                    FONT_SEMIBOLD.to_vec(),
                    "font/ttf".to_string(),
                ))
            } else if let Some(id) = path.strip_prefix("take/") {
                resolve_take_plan(id, want_wav)
            } else {
                None
            };
            let deferral = match unsafe { args.GetDeferral() } {
                Ok(d) => d,
                Err(e) => {
                    log_line(&format!("sheet media: GetDeferral failed: {e:?}"));
                    return;
                }
            };
            let job_id = MEDIA_SEQ.fetch_add(1, Ordering::SeqCst) + 1;
            MEDIA_JOBS.lock().unwrap().push(MediaJob {
                id: job_id,
                args: args.clone(),
                deferral,
            });
            let h = hwnd();
            match plan {
                Some(plan) => {
                    std::thread::spawn(move || media_produce(job_id, plan, h));
                }
                None => {
                    MEDIA_DONE
                        .lock()
                        .unwrap()
                        .push((job_id, Vec::new(), "text/plain".to_string()));
                    unsafe {
                        PostMessageW(h, WM_APP_MEDIA, job_id as WPARAM, 0);
                    }
                }
            }
        }

        /// Worker-thread half of a media response: bytes only,
        /// no COM (the spike's discipline).
        fn media_produce(id: u64, plan: MediaPlan, sheet_h: HWND) {
            let (bytes, ctype): (Vec<u8>, String) = match plan {
                MediaPlan::Ready(b, c) => (b, c),
                MediaPlan::ReadFile(p, c) => {
                    let b = std::fs::read(&p).unwrap_or_default();
                    log_line(&format!(
                        "SHEET_MEDIA job {id}: serving {} ({} bytes)",
                        p.display(),
                        b.len()
                    ));
                    (b, c)
                }
                MediaPlan::Decode(src) => {
                    let dir = exe_dir();
                    let tmp = dir.join(format!("media-sheet-{id}.wav"));
                    let mut cmd = crate::silent_command(&crate::ffmpeg_path(&dir));
                    let status = cmd
                        .args(["-y", "-v", "error", "-i"])
                        .arg(&src)
                        .arg(&tmp)
                        .status();
                    match status {
                        Ok(s) if s.success() => {
                            let b = std::fs::read(&tmp).unwrap_or_default();
                            let _ = std::fs::remove_file(&tmp);
                            log_line(&format!(
                                "SHEET_MEDIA job {id}: host-decode WAV {} bytes",
                                b.len()
                            ));
                            (b, "audio/wav".to_string())
                        }
                        other => {
                            log_line(&format!("SHEET_MEDIA job {id}: ffmpeg failed: {other:?}"));
                            (Vec::new(), "audio/wav".to_string())
                        }
                    }
                }
            };
            MEDIA_DONE.lock().unwrap().push((id, bytes, ctype));
            unsafe {
                PostMessageW(sheet_h, WM_APP_MEDIA, id as WPARAM, 0);
            }
        }

        /// UI-thread completion of a parked media request.
        fn media_complete(id: u64) {
            let job = {
                let mut jobs = MEDIA_JOBS.lock().unwrap();
                let pos = jobs.iter().position(|j| j.id == id);
                pos.map(|p| jobs.remove(p))
            };
            let Some(job) = job else { return };
            let (bytes, ctype) = {
                let mut done = MEDIA_DONE.lock().unwrap();
                let pos = done.iter().position(|(j, _, _)| *j == id);
                pos.map(|p| {
                    let (_, b, c) = done.remove(p);
                    (b, c)
                })
                .unwrap_or_default()
            };
            let env = COM.lock().unwrap().as_ref().map(|c| c.env.clone());
            let Some(env) = env else { return };
            unsafe {
                let done = (|| -> WResult<()> {
                    let stream = CreateStreamOnHGlobal(
                        windows::Win32::Foundation::HGLOBAL(std::ptr::null_mut()),
                        true,
                    )?;
                    if !bytes.is_empty() {
                        stream
                            .Write(bytes.as_ptr() as *const c_void, bytes.len() as u32, None)
                            .ok()?;
                        stream.Seek(0, STREAM_SEEK_SET, None)?;
                    }
                    let headers = wide(&format!(
                        "Content-Type: {ctype}\r\nCache-Control: no-store\r\n"
                    ));
                    let reason = wide(if bytes.is_empty() { "Not Found" } else { "OK" });
                    let resp = env.CreateWebResourceResponse(
                        &stream,
                        if bytes.is_empty() { 404 } else { 200 },
                        PCWSTR(reason.as_ptr()),
                        PCWSTR(headers.as_ptr()),
                    )?;
                    job.args.SetResponse(&resp)?;
                    job.deferral.Complete()
                })();
                match done {
                    Ok(()) => log_line(&format!(
                        "SHEET_MEDIA job {id}: response set ({} bytes)",
                        bytes.len()
                    )),
                    Err(e) => log_line(&format!("SHEET_MEDIA job {id}: completion failed: {e:?}")),
                }
            }
        }
    }
}

// ------------------------------------------------------------------ earcons

/// Earcons (Job 2 phase 2, F5): short synthesized tones on the
/// take lifecycle, played from the phase transitions `on_poll`
/// observes. The waveforms are rendered by
/// `pellin_common::tones` (pure sines with shaped envelopes —
/// tones, not music; nothing copyrighted, no asset files) and
/// played from memory via PlaySoundW SND_MEMORY, so nothing
/// touches the disk on the poll path. Volume and the on/off
/// switch live in Config (`earcons`, `earcon_volume` — the old
/// app's 100). Rendered buffers are cached per volume value;
/// a volume change re-renders once and leaks the previous set
/// (a few hundred KB at most, and volume changes are rare).
#[cfg(windows)]
mod earcons {
    use super::*;
    use pellin_common::tones::{render, Tone};

    const SND_ASYNC: u32 = 0x0001;
    const SND_NODEFAULT: u32 = 0x0002;
    const SND_MEMORY: u32 = 0x0004;

    #[link(name = "winmm")]
    extern "system" {
        fn PlaySoundW(pszSound: *const u16, hmod: isize, fdwSound: u32) -> i32;
    }

    static CACHE: Mutex<Option<(u32, &'static [Vec<u8>; 4])>> = Mutex::new(None);

    fn buffers(volume: u32) -> &'static [Vec<u8>; 4] {
        let mut slot = CACHE.lock().unwrap();
        if let Some((v, bufs)) = *slot {
            if v == volume {
                return bufs;
            }
        }
        let bufs: &'static [Vec<u8>; 4] = Box::leak(Box::new([
            render(Tone::Start, volume),
            render(Tone::Stop, volume),
            render(Tone::Delivered, volume),
            render(Tone::Failed, volume),
        ]));
        *slot = Some((volume, bufs));
        bufs
    }

    pub fn play(tone: Tone) {
        let (enabled, volume) = {
            let cfg = ui().cfg.lock().unwrap();
            (cfg.earcons, cfg.earcon_volume)
        };
        if !enabled {
            return;
        }
        let bufs = buffers(volume);
        let idx = match tone {
            Tone::Start => 0,
            Tone::Stop => 1,
            Tone::Delivered => 2,
            Tone::Failed => 3,
        };
        let data = &bufs[idx];
        unsafe {
            PlaySoundW(
                data.as_ptr() as *const u16,
                0,
                SND_MEMORY | SND_ASYNC | SND_NODEFAULT,
            );
        }
    }
}

// ------------------------------------------------------------------ tray + main

#[cfg(windows)]
mod app {
    use super::*;
    use windows_sys::Win32::Foundation::{FILETIME, HWND, LPARAM, LRESULT, POINT, WPARAM};
    use windows_sys::Win32::Graphics::Gdi::*;
    use windows_sys::Win32::System::Diagnostics::ToolHelp::{
        CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W,
        TH32CS_SNAPPROCESS,
    };
    use windows_sys::Win32::System::Threading::{
        GetProcessTimes, OpenProcess, QueryFullProcessImageNameW, TerminateProcess,
        PROCESS_QUERY_LIMITED_INFORMATION, PROCESS_TERMINATE,
    };
    use windows_sys::Win32::UI::Shell::*;
    use windows_sys::Win32::UI::WindowsAndMessaging::*;

    static MAIN_HWND: AtomicU64 = AtomicU64::new(0);

    /// Mechanism rebuild (freeze hunt, Nov 8, 2026): the latest
    /// engine state, refreshed by the watcher thread below. The
    /// message loop reads ONLY this cell — never the disk — so a
    /// slow or busy disk can no longer freeze the visible layer.
    static STATE_CELL: Mutex<Option<EngineState>> = Mutex::new(None);
    const WM_STATE_CHANGED: u32 = WM_USER + 9;

    pub fn latest_state() -> Option<EngineState> {
        STATE_CELL.lock().unwrap().clone()
    }

    /// Owns every state.json read (poll_state, including the
    /// failure-save confirmation inside current_state) on its own
    /// thread, publishes into STATE_CELL, and wakes the loop when
    /// the drawn snapshot changes. The 60 ms TIMER_POLL remains as
    /// a backstop for the loop's wall-clock logic.
    fn spawn_state_watcher() {
        std::thread::spawn(move || {
            let mut last_snap: Option<(String, u32, u32, Option<String>, bool)> = None;
            loop {
                let st = poll_state();
                let snap = st.as_ref().map(|s| {
                    (
                        s.phase.clone(),
                        s.level.to_bits(),
                        s.progress.to_bits(),
                        s.failure_line.clone(),
                        s.handsfree,
                    )
                });
                // The cell always carries the LATEST state (the
                // watchdog reads its heartbeat ts); the snapshot
                // compare gates only the wake-up message. (Run 7
                // regression: publishing on change alone froze the
                // ts and the watchdog killed a healthy engine.)
                *STATE_CELL.lock().unwrap() = st;
                if snap != last_snap {
                    last_snap = snap;
                    let h = MAIN_HWND.load(Ordering::SeqCst) as HWND;
                    if h != 0 {
                        unsafe {
                            PostMessageW(h, WM_STATE_CHANGED, 0, 0);
                        }
                    }
                }
                std::thread::sleep(std::time::Duration::from_millis(30));
            }
        });
    }
    static DOWN_HWND: AtomicU64 = AtomicU64::new(0);

    const WM_TRAYICON: u32 = WM_USER + 1;
    const TIMER_POLL: usize = 1;
    const TIMER_WATCH: usize = 2;
    const TIMER_ANIMATE: usize = 3;

    const MENU_RECENT_BASE: i32 = 1100;
    const MENU_REPASTE: i32 = 1002;
    const MENU_HANDSFREE: i32 = 1003;
    const MENU_TAKES: i32 = 1004;
    const MENU_MOVE: i32 = 1005;
    const MENU_SETTINGS: i32 = 1006;
    const MENU_QUIT: i32 = 1007;
    const MENU_DICTIONARY: i32 = 1008;
    const MENU_RESTART: i32 = 1009;

    const ID_DOWN_RESTART: i32 = 2001;
    const ID_DOWN_QUIT: i32 = 2002;

    fn main_hwnd() -> HWND {
        MAIN_HWND.load(Ordering::SeqCst) as HWND
    }

    fn make_icon() -> windows_sys::Win32::Foundation::HANDLE {
        brand_icon(win::px(16))
    }

    fn tray_add() {
        unsafe {
            let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
            nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
            nid.hWnd = main_hwnd();
            nid.uID = 1;
            nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
            nid.uCallbackMessage = WM_TRAYICON;
            nid.hIcon = make_icon();
            let tip = win::wide("Pellin");
            nid.szTip[..tip.len().min(127)].copy_from_slice(&tip[..tip.len().min(127)]);
            Shell_NotifyIconW(NIM_ADD, &nid);
        }
    }

    fn tray_remove() {
        unsafe {
            let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
            nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
            nid.hWnd = main_hwnd();
            nid.uID = 1;
            Shell_NotifyIconW(NIM_DELETE, &nid);
        }
    }

    /// The tray icon's three states (Entry A): plain while all
    /// is well, an amber dot while a dictation sits undelivered,
    /// a red dot while Pellin Engine is down.
    #[derive(Clone, Copy, PartialEq, Eq)]
    enum TrayState {
        Ready,
        Undelivered,
        Down,
    }

    static TRAY_STATE: AtomicU32 = AtomicU32::new(u32::MAX);
    static UNDELIVERED_LATCH: AtomicBool = AtomicBool::new(false);

    fn badge_icon(dot: u32) -> windows_sys::Win32::Foundation::HANDLE {
        static CACHE: OnceLock<Mutex<std::collections::HashMap<u32, isize>>> = OnceLock::new();
        let mut cache = CACHE
            .get_or_init(|| Mutex::new(std::collections::HashMap::new()))
            .lock()
            .unwrap();
        if let Some(&h) = cache.get(&dot) {
            return h;
        }
        unsafe {
            let base = brand_icon(win::px(16));
            let mut info: ICONINFO = std::mem::zeroed();
            let mut handle = 0;
            if GetIconInfo(base, &mut info) != 0 {
                let size = win::px(16);
                // Job 1: the badge dot was a GDI Ellipse - a hard
                // aliased edge, an accidental black outline from
                // the DC's default pen, and no say over the
                // bitmap's alpha byte. Draw it per-pixel instead:
                // a disc with a one-pixel anti-aliased fringe,
                // composited source-over so the icon's own alpha
                // survives. Same geometry as before (diameter
                // 7/16 of the icon, bottom-right, 1 px inset).
                let dc = CreateCompatibleDC(0);
                let mut bmi: BITMAPINFO = std::mem::zeroed();
                bmi.bmiHeader.biSize = std::mem::size_of::<BITMAPINFOHEADER>() as u32;
                bmi.bmiHeader.biWidth = size;
                bmi.bmiHeader.biHeight = -size;
                bmi.bmiHeader.biPlanes = 1;
                bmi.bmiHeader.biBitCount = 32;
                let mut pxbuf = vec![0u32; (size * size) as usize];
                if GetDIBits(
                    dc,
                    info.hbmColor,
                    0,
                    size as u32,
                    pxbuf.as_mut_ptr() as *mut std::ffi::c_void,
                    &mut bmi,
                    DIB_RGB_COLORS,
                ) != 0
                {
                    let d = (size * 7) / 16;
                    let cx = (size - d - 1) as f32 + d as f32 / 2.0;
                    let cy = cx;
                    let r = d as f32 / 2.0;
                    // The dot color is a COLORREF (red low byte).
                    let dr = (dot & 255) as f32;
                    let dg = ((dot >> 8) & 255) as f32;
                    let db = ((dot >> 16) & 255) as f32;
                    for y in 0..size {
                        for x in 0..size {
                            let dist = ((x as f32 + 0.5 - cx).powi(2)
                                + (y as f32 + 0.5 - cy).powi(2))
                            .sqrt();
                            let cov = (r + 0.5 - dist).clamp(0.0, 1.0);
                            if cov <= 0.0 {
                                continue;
                            }
                            let i = (y * size + x) as usize;
                            let bgra = pxbuf[i];
                            let ba = ((bgra >> 24) & 255) as f32 / 255.0;
                            let oa = cov + ba * (1.0 - cov);
                            let chan = |src: f32, pix: u32, sh: u32| -> u32 {
                                let dch = ((pix >> sh) & 255) as f32;
                                let v = if oa > 0.0 {
                                    (src * cov + dch * ba * (1.0 - cov)) / oa
                                } else {
                                    0.0
                                };
                                (v.round() as u32) << sh
                            };
                            // The pixel is 0xAARRGGBB in memory.
                            pxbuf[i] = ((oa * 255.0).round() as u32) << 24
                                | chan(dr, bgra, 16)
                                | chan(dg, bgra, 8)
                                | chan(db, bgra, 0);
                        }
                    }
                    SetDIBits(
                        dc,
                        info.hbmColor,
                        0,
                        size as u32,
                        pxbuf.as_ptr() as *const std::ffi::c_void,
                        &bmi,
                        DIB_RGB_COLORS,
                    );
                }
                DeleteDC(dc);
                handle = CreateIconIndirect(&info);
                DeleteObject(info.hbmColor);
                DeleteObject(info.hbmMask);
            }
            cache.insert(dot, handle);
            handle
        }
    }

    fn tray_update() {
        let phase = latest_state().map(|s| s.phase).unwrap_or_default();
        if phase == "failed" {
            UNDELIVERED_LATCH.store(true, Ordering::SeqCst);
        } else if phase == "delivered" {
            UNDELIVERED_LATCH.store(false, Ordering::SeqCst);
        }
        // The tray badge shows Down when the engine is down
        // OR the capsule surface is (slice 2; the engine-down
        // sheet and menu stay watchdog-driven as before).
        let state = if ui().engine_down.load(Ordering::SeqCst) || capsule::surface::is_down() {
            TrayState::Down
        } else if UNDELIVERED_LATCH.load(Ordering::SeqCst) {
            TrayState::Undelivered
        } else {
            TrayState::Ready
        };
        let key = state as u32;
        if TRAY_STATE.swap(key, Ordering::SeqCst) == key {
            return;
        }
        unsafe {
            let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
            nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
            nid.hWnd = main_hwnd();
            nid.uID = 1;
            nid.uFlags = NIF_ICON;
            nid.hIcon = match state {
                TrayState::Ready => make_icon(),
                TrayState::Undelivered => badge_icon(0x00005D9D),
                TrayState::Down => badge_icon(0x003B3BC9),
            };
            Shell_NotifyIconW(NIM_MODIFY, &nid);
        }
    }

    fn engine_cmd(kind: &str, take_id: Option<String>) {
        let _ = push_command(
            &exe_dir(),
            "commands",
            &Command {
                kind: kind.to_string(),
                take_id,
            },
        );
    }

    // ------------------------------------------------------------ tray menu

    pub fn fixture_menu() {
        MAIN_HWND.store(capsule::hwnd() as u64, Ordering::SeqCst);
        show_tray_menu();
    }

    fn show_tray_menu() {
        unsafe {
            let menu = CreatePopupMenu();
            let down = ui().engine_down.load(Ordering::SeqCst);
            let status = if down {
                "Pellin — Not running right"
            } else {
                "Pellin — Ready"
            };
            AppendMenuW(menu, MF_STRING | MF_GRAYED, 0, win::wide(status).as_ptr());
            AppendMenuW(menu, MF_SEPARATOR, 0, std::ptr::null());
            if down {
                // Entry A's degraded menu: Restart first, then
                // only what still works without the engine
                // (defect pass F8).
                AppendMenuW(
                    menu,
                    MF_STRING,
                    MENU_RESTART as usize,
                    win::wide("Restart Pellin").as_ptr(),
                );
                AppendMenuW(menu, MF_SEPARATOR, 0, std::ptr::null());
                AppendMenuW(
                    menu,
                    MF_STRING,
                    MENU_TAKES as usize,
                    win::wide("Past dictations…").as_ptr(),
                );
                AppendMenuW(menu, MF_SEPARATOR, 0, std::ptr::null());
                AppendMenuW(
                    menu,
                    MF_STRING,
                    MENU_QUIT as usize,
                    win::wide("Quit Pellin").as_ptr(),
                );
            } else {
                // The full menu (defect pass F5/F8): Paste again,
                // recent dictations, hands-free — all wired to
                // the handlers that already existed — then the
                // sheets and Quit.
                AppendMenuW(
                    menu,
                    MF_STRING,
                    MENU_REPASTE as usize,
                    win::wide("Paste my last words again").as_ptr(),
                );
                let recent = CreatePopupMenu();
                let mut takes = read_takes(&exe_dir());
                takes.reverse();
                if takes.is_empty() {
                    AppendMenuW(
                        recent,
                        MF_STRING | MF_GRAYED,
                        0,
                        win::wide("No dictations yet").as_ptr(),
                    );
                }
                for (i, rec) in takes.iter().take(5).enumerate() {
                    let label = if rec.outcome == "delivered" && !rec.transcript.is_empty() {
                        let first: String = rec.transcript.chars().take(28).collect();
                        format!("{} words · {}", rec.words, first)
                    } else {
                        "Not delivered".to_string()
                    };
                    AppendMenuW(
                        recent,
                        MF_STRING,
                        (MENU_RECENT_BASE + i as i32) as usize,
                        win::wide(&label).as_ptr(),
                    );
                }
                AppendMenuW(
                    menu,
                    MF_STRING | MF_POPUP,
                    recent as usize,
                    win::wide("Recent dictations").as_ptr(),
                );
                AppendMenuW(menu, MF_SEPARATOR, 0, std::ptr::null());
                let phase = current_state().map(|s| s.phase).unwrap_or_default();
                let hf_label = if phase == "listening" {
                    "Stop hands-free"
                } else {
                    "Start hands-free"
                };
                for (id, label) in [
                    (MENU_TAKES, "Past dictations…"),
                    (MENU_DICTIONARY, "My words…"),
                    (MENU_HANDSFREE, hf_label),
                    (MENU_MOVE, "Move it…"),
                    (MENU_SETTINGS, "Settings…"),
                ] {
                    AppendMenuW(menu, MF_STRING, id as usize, win::wide(label).as_ptr());
                }
                AppendMenuW(menu, MF_SEPARATOR, 0, std::ptr::null());
                AppendMenuW(
                    menu,
                    MF_STRING,
                    MENU_QUIT as usize,
                    win::wide("Quit Pellin").as_ptr(),
                );
            }

            let mut pt = POINT { x: 0, y: 0 };
            GetCursorPos(&mut pt);
            SetForegroundWindow(main_hwnd());
            TrackPopupMenu(
                menu,
                TPM_RIGHTBUTTON,
                pt.x,
                pt.y,
                0,
                main_hwnd(),
                std::ptr::null(),
            );
            DestroyMenu(menu);
        }
    }

    // ------------------------------------------------------------ engine watch

    /// The full image path of a live process, if it can be read.
    fn process_image_path(pid: u32) -> Option<String> {
        unsafe {
            let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if h == 0 {
                return None;
            }
            let mut buf = [0u16; 520];
            let mut len = buf.len() as u32;
            let ok = QueryFullProcessImageNameW(h, 0, buf.as_mut_ptr(), &mut len);
            windows_sys::Win32::Foundation::CloseHandle(h);
            if ok == 0 {
                None
            } else {
                Some(String::from_utf16_lossy(&buf[..len as usize]))
            }
        }
    }

    /// Fast pair check for the watchdog's common case: is this
    /// exact pid alive and running the sibling engine's image?
    fn pid_is_engine(pid: u32) -> bool {
        let target = exe_dir()
            .join("PellinEngine.exe")
            .to_string_lossy()
            .to_lowercase();
        process_image_path(pid)
            .map(|p| p.to_lowercase() == target)
            .unwrap_or(false)
    }

    /// Pids of live processes whose image is EXACTLY the sibling
    /// engine beside this companion — the watchdog's pair identity
    /// (owner doctrine, Nov 8, 2026). Only these pids are ever
    /// believed, spawned alongside, or terminated: a foreign
    /// process sharing the name, a recycled pid, or a staging
    /// pair's engine in another folder are all invisible here.
    fn sibling_engine_pids() -> Vec<u32> {
        let target = exe_dir()
            .join("PellinEngine.exe")
            .to_string_lossy()
            .to_lowercase();
        let mut out = Vec::new();
        unsafe {
            let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
            if snap == 0 || snap == -1 {
                return out;
            }
            let mut e: PROCESSENTRY32W = std::mem::zeroed();
            e.dwSize = std::mem::size_of::<PROCESSENTRY32W>() as u32;
            if Process32FirstW(snap, &mut e) != 0 {
                loop {
                    let end = e
                        .szExeFile
                        .iter()
                        .position(|&c| c == 0)
                        .unwrap_or(e.szExeFile.len());
                    let name = String::from_utf16_lossy(&e.szExeFile[..end]);
                    if name.eq_ignore_ascii_case("PellinEngine.exe") {
                        if let Some(p) = process_image_path(e.th32ProcessID) {
                            if p.to_lowercase() == target {
                                out.push(e.th32ProcessID);
                            }
                        }
                    }
                    if Process32NextW(snap, &mut e) == 0 {
                        break;
                    }
                }
            }
            windows_sys::Win32::Foundation::CloseHandle(snap);
        }
        out
    }

    /// Terminate one process. Only ever called with pids returned
    /// by `sibling_engine_pids` (path-verified hung engines).
    fn kill_process(pid: u32) {
        unsafe {
            let h = OpenProcess(PROCESS_TERMINATE, 0, pid);
            if h != 0 {
                TerminateProcess(h, 1);
                windows_sys::Win32::Foundation::CloseHandle(h);
            }
        }
    }

    /// Start this companion's own sibling engine, and nothing else.
    fn spawn_sibling_engine() {
        let engine = exe_dir().join("PellinEngine.exe");
        let _ = silent_command(engine).spawn();
    }

    /// FNV-1a over the state file's raw bytes (the same hash
    /// the engine uses for its take-store records). The
    /// supervisor compares consecutive samples: every
    /// republication rewrites the timestamp, so a changed hash
    /// is the engine's content advancing.
    fn state_hash(bytes: &[u8]) -> u64 {
        let mut h: u64 = 0xcbf29ce484222325;
        for &b in bytes {
            h ^= b as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        h
    }

    /// The supervision path's own read of the engine's record
    /// (round 2): state.json read directly on the watch path,
    /// cached on (length, mtime) in a cache this path owns —
    /// never the UI watcher thread's cell, whose lag on the
    /// loaded field machine hid a take from the round-1
    /// supervisor (see on_watch). Returns the parsed state and
    /// the raw content's hash; (None, 0) when there is no
    /// readable state. The parse is the plain record as
    /// written; the failure-line confirmation `current_state`
    /// performs is a display concern and stays off this path.
    fn supervision_read() -> (Option<EngineState>, u64) {
        static CACHE: Mutex<Option<(u64, i64, u64, EngineState)>> = Mutex::new(None);
        if FIXTURE_STATE.get().is_some() {
            return (current_state(), 0);
        }
        let path = exe_dir().join("state.json");
        let meta = match std::fs::metadata(&path) {
            Ok(m) => m,
            Err(_) => {
                *CACHE.lock().unwrap() = None;
                return (None, 0);
            }
        };
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_nanos() as i64)
            .unwrap_or(0);
        let key = (meta.len(), mtime);
        {
            let cache = CACHE.lock().unwrap();
            if let Some((len, mt, hash, st)) = &*cache {
                if (*len, *mt) == key {
                    return (Some(st.clone()), *hash);
                }
            }
        }
        let bytes = match std::fs::read(&path) {
            Ok(b) => b,
            Err(_) => return (None, 0),
        };
        let hash = state_hash(&bytes);
        match serde_json::from_slice::<EngineState>(&bytes) {
            Ok(st) => {
                *CACHE.lock().unwrap() = Some((key.0, key.1, hash, st.clone()));
                (Some(st), hash)
            }
            Err(_) => (None, 0),
        }
    }

    /// Whether a take is in flight per the engine's on-disk
    /// marker: the engine writes `audio-inbox/<take-id>.inflight`
    /// at take start and removes it exactly when the take's
    /// outcome is recorded, so a marker on disk spans precisely
    /// the in-flight window — and, being a file rather than a
    /// phase sample, cannot be missed by sampling (round 2).
    fn take_marker_present() -> bool {
        let dir = exe_dir().join("audio-inbox");
        match std::fs::read_dir(&dir) {
            Ok(rd) => rd
                .flatten()
                .any(|e| e.file_name().to_string_lossy().ends_with(".inflight")),
            Err(_) => false,
        }
    }

    /// Total IO write bytes (WriteTransferCount) of the given
    /// path-verified engine processes — a life channel for the
    /// supervisor (round 2): a live engine writes (state, log,
    /// take audio, the take store), a stalled one writes
    /// nothing. `None` when there is nothing to read or every
    /// read fails.
    fn engine_io_write_bytes(pids: &[u32]) -> Option<i64> {
        use windows_sys::Win32::System::Threading::{GetProcessIoCounters, IO_COUNTERS};
        let mut total: i64 = 0;
        let mut any = false;
        for &pid in pids {
            unsafe {
                let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
                if h == 0 {
                    continue;
                }
                let mut io: IO_COUNTERS = std::mem::zeroed();
                let ok = GetProcessIoCounters(h, &mut io);
                windows_sys::Win32::Foundation::CloseHandle(h);
                if ok != 0 {
                    total += io.WriteTransferCount as i64;
                    any = true;
                }
            }
        }
        if any {
            Some(total)
        } else {
            None
        }
    }

    /// Total CPU time (kernel + user, milliseconds) of the given
    /// path-verified engine processes — one of the watchdog's
    /// life channels (robustness pass, Nov 23, 2026, change 2;
    /// round 2 made it one of three). `None` when there is
    /// nothing to read or every read fails.
    fn engine_cpu_ms(pids: &[u32]) -> Option<i64> {
        fn ft_ms(f: &FILETIME) -> i64 {
            ((((f.dwHighDateTime as u64) << 32) | f.dwLowDateTime as u64) / 10_000) as i64
        }
        let mut total: i64 = 0;
        let mut any = false;
        for &pid in pids {
            unsafe {
                let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
                if h == 0 {
                    continue;
                }
                let mut creation: FILETIME = std::mem::zeroed();
                let mut exit: FILETIME = std::mem::zeroed();
                let mut kernel: FILETIME = std::mem::zeroed();
                let mut user: FILETIME = std::mem::zeroed();
                let ok = GetProcessTimes(h, &mut creation, &mut exit, &mut kernel, &mut user);
                windows_sys::Win32::Foundation::CloseHandle(h);
                if ok != 0 {
                    total += ft_ms(&kernel) + ft_ms(&user);
                    any = true;
                }
            }
        }
        if any {
            Some(total)
        } else {
            None
        }
    }

    /// The path-verified sibling picture the spawn gate is fed
    /// with: (live sibling pids, heartbeat healthy, take in
    /// flight). Mirrors the watch tick's own computation exactly
    /// (fast path on the heartbeat's pid, full enumeration when
    /// the named pid does not check out).
    fn sibling_picture() -> (Vec<u32>, bool, bool) {
        // Round 2: the gate reads the same fresh record and the
        // same in-flight merge as the watch tick (see on_watch),
        // so no spawn path can judge a take by a lagged cache.
        let (st, _state_hash) = supervision_read();
        let pids = match st.as_ref() {
            Some(s) if s.pid != 0 && pid_is_engine(s.pid) => vec![s.pid],
            _ => sibling_engine_pids(),
        };
        let now = now_unix();
        let verified = st.as_ref().map(|s| pids.contains(&s.pid)).unwrap_or(false);
        let healthy = !pids.is_empty()
            && verified
            && st
                .as_ref()
                .map(|s| now - s.ts <= pellin_common::watchdog::HEARTBEAT_FRESH_S)
                .unwrap_or(false);
        let mid_take = take_marker_present()
            || st
                .as_ref()
                .map(|s| s.phase == "listening" || s.phase == "working")
                .unwrap_or(false);
        (pids, healthy, mid_take)
    }

    /// The one gated engine (re)launch (robustness pass,
    /// change 4): every manual spawn path — the down view's
    /// Restart, the GDI down sheet, the tray menu — funnels
    /// through the pure spawn gate in pellin-common, fed by the
    /// path-verified sibling picture, so a second engine is
    /// never started over a live one and a mid-take engine is
    /// never terminated by a restart request. Returns the
    /// gate's decision.
    fn spawn_engine_gated(context: &str) -> pellin_common::watchdog::SpawnDecision {
        use pellin_common::watchdog::{spawn_decision, SpawnDecision};
        let (pids, healthy, mid_take) = sibling_picture();
        let decision = spawn_decision(!pids.is_empty(), healthy, mid_take);
        match decision {
            SpawnDecision::Spawn => {
                spawn_sibling_engine();
                log_line(&format!("engine spawn ({context}): no sibling running"));
            }
            SpawnDecision::Adopt => {
                log_line(&format!(
                    "engine spawn skipped ({context}): sibling already running (healthy={healthy}, mid_take={mid_take})"
                ));
            }
            SpawnDecision::KillThenSpawn => {
                for pid in &pids {
                    kill_process(*pid);
                }
                spawn_sibling_engine();
                log_line(&format!(
                    "engine spawn ({context}): terminated {} unhealthy sibling(s) first",
                    pids.len()
                ));
            }
        }
        decision
    }

    /// The down view's Restart act (PLAN 2.5), shared by the
    /// HTML surface and the caretaker sheet: relaunch the
    /// sibling engine and tell the supervisor a human asked,
    /// exactly as the caretaker down sheet's button has
    /// always done. The down surface itself is hidden by the
    /// watchdog when the engine reads healthy again.
    pub fn restart_engine_from_surface() {
        spawn_engine_gated("down-sheet restart");
        ui().supervisor
            .lock()
            .unwrap()
            .note_manual_restart(now_unix());
        log_line("engine restart requested from down-sheet");
    }

    /// Show the engine-down surface (PLAN 2.5): the HTML
    /// sheet's down view when the surface is available — the
    /// same sheet window, view swapped. The caretaker GDI
    /// window below is the fallback for when the surface
    /// itself is down, and the fixture renderer.
    fn show_engine_down() {
        if FIXTURE_NAME.get().is_none() && sheets::surface::show_down_view() {
            return;
        }
        log_line("engine down: HTML surface unavailable, GDI down sheet shown");
        show_engine_down_gdi();
    }

    /// Hide whichever down surface is up: the HTML view
    /// leaves (restoring the view it interrupted, or closing
    /// the sheet it owned); the GDI window hides if it was
    /// ever shown.
    fn hide_engine_down() {
        sheets::surface::hide_down_view();
        hide_engine_down_gdi();
    }

    fn show_engine_down_gdi() {
        if DOWN_HWND.load(Ordering::SeqCst) != 0 {
            return;
        }
        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinEngineDown");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.lpfnWndProc = Some(down_proc);
            wc.hInstance = hinst;
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let sx = GetSystemMetrics(SM_CXSCREEN);
            let sy = GetSystemMetrics(SM_CYSCREEN);
            let (w, h) = (win::px(400), win::px(190));
            let title = win::wide("Pellin");
            let hwnd = CreateWindowExW(
                WS_EX_TOPMOST,
                class_name.as_ptr(),
                title.as_ptr(),
                WS_POPUP | WS_BORDER,
                (sx - w) / 2,
                (sy - h) / 2,
                w,
                h,
                0,
                0,
                hinst,
                std::ptr::null(),
            );
            DOWN_HWND.store(hwnd as u64, Ordering::SeqCst);
            ShowWindow(hwnd, SW_SHOW);
            log_line("engine-down message shown");
        }
    }

    fn hide_engine_down_gdi() {
        let h = DOWN_HWND.load(Ordering::SeqCst) as HWND;
        if h != 0 {
            unsafe {
                DestroyWindow(h);
            }
            DOWN_HWND.store(0, Ordering::SeqCst);
        }
    }

    /// Job 1: the engine-down sheet's children were the only
    /// controls in the pair never given the sheet font - mirror
    /// sheets::set_font (Segoe UI Variable Text, 14 at scale).
    fn down_set_font(h: HWND) {
        unsafe {
            static FONT: OnceLock<isize> = OnceLock::new();
            let f = *FONT.get_or_init(|| {
                CreateFontW(
                    -(14.0 * win::dpi_scale()) as i32,
                    0,
                    0,
                    0,
                    400,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    win::wide("Segoe UI Variable Text").as_ptr(),
                )
            });
            SendMessageW(h, WM_SETFONT, f as usize, 1);
        }
    }

    unsafe extern "system" fn down_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_CREATE => {
                let mk = |class: &str,
                          text: &str,
                          style: u32,
                          x: i32,
                          y: i32,
                          w: i32,
                          hh: i32,
                          id: i32| {
                    let c = win::wide(class);
                    let t = win::wide(text);
                    // Job 1: these children were created with raw
                    // unscaled geometry - at 150%/200% the window
                    // grew and they didn't (text clipped into
                    // raw-sized boxes).
                    let hwnd = CreateWindowExW(
                        0,
                        c.as_ptr(),
                        t.as_ptr(),
                        WS_CHILD | WS_VISIBLE | style,
                        win::px(x),
                        win::px(y),
                        win::px(w),
                        win::px(hh),
                        h,
                        id as HWND,
                        win::module_handle(),
                        std::ptr::null(),
                    );
                    if hwnd != 0 {
                        down_set_font(hwnd);
                    }
                    hwnd
                };
                mk(
                    "STATIC",
                    "Pellin isn't running right",
                    SS_LEFT,
                    16,
                    14,
                    360,
                    22,
                    0,
                );
                mk(
                    "STATIC",
                    "The part of Pellin that listens has stopped. Restart Pellin to keep dictating, or open Past dictations to review previous recordings.",
                    SS_LEFT,
                    16,
                    42,
                    360,
                    36,
                    0,
                );
                mk(
                    "BUTTON",
                    "Restart Pellin",
                    BS_DEFPUSHBUTTON as u32,
                    16,
                    96,
                    130,
                    28,
                    ID_DOWN_RESTART,
                );
                mk(
                    "BUTTON",
                    "Quit",
                    BS_PUSHBUTTON as u32,
                    160,
                    96,
                    90,
                    28,
                    ID_DOWN_QUIT,
                );
                0
            }
            WM_COMMAND => {
                if FIXTURE_NAME.get().is_some() {
                    return 0;
                }
                let id = (wparam & 0xFFFF) as i32;
                if id == ID_DOWN_RESTART {
                    // The same shared act as the HTML down view's
                    // Restart (gated spawn + the supervisor's
                    // manual-restart note), then hide.
                    restart_engine_from_surface();
                    hide_engine_down();
                } else if id == ID_DOWN_QUIT {
                    PostQuitMessage(0);
                }
                0
            }
            WM_CLOSE => {
                hide_engine_down();
                0
            }
            WM_DESTROY => {
                DOWN_HWND.store(0, Ordering::SeqCst);
                0
            }
            _ => DefWindowProcW(h, msg, wparam, lparam),
        }
    }

    // ------------------------------------------------------------ poll + watch

    /// The poll's state read, cached on the state file's
    /// (length, mtime): the engine rewrites state.json on change
    /// plus a 1 Hz heartbeat, so most 60 ms polls find the file
    /// untouched and reuse the last parse. The companion's idle
    /// CPU floor (2.2% of one core while doing nothing, measured
    /// Nov 8, 2026) was this file read + JSON parse ~17x a
    /// second, forever.
    fn poll_state() -> Option<EngineState> {
        static CACHE: Mutex<Option<(u64, i64, EngineState)>> = Mutex::new(None);
        if FIXTURE_STATE.get().is_some() {
            return current_state();
        }
        let path = exe_dir().join("state.json");
        let meta = std::fs::metadata(&path).ok()?;
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_nanos() as i64)
            .unwrap_or(0);
        let key = (meta.len(), mtime);
        {
            let cache = CACHE.lock().unwrap();
            if let Some((len, mt, st)) = &*cache {
                if (*len, *mt) == key {
                    return Some(st.clone());
                }
            }
        }
        let fresh = current_state();
        if let Some(st) = &fresh {
            *CACHE.lock().unwrap() = Some((key.0, key.1, st.clone()));
        }
        fresh
    }

    fn on_poll() {
        let u = ui();
        u.tick.fetch_add(1, Ordering::SeqCst);
        let st = latest_state();
        let phase = st
            .as_ref()
            .map(|s| s.phase.clone())
            .unwrap_or_else(|| "loading".to_string());

        // Phase transitions get logged (the test suite greps these).
        {
            let mut last = u.last_phase.lock().unwrap();
            if *last != phase {
                log_line(&format!("phase: {phase}"));
                let prev = std::mem::replace(&mut *last, phase.clone());
                *u.phase_since.lock().unwrap() = std::time::Instant::now();
                if phase == "delivered" {
                    *u.delivered_since.lock().unwrap() = Some(std::time::Instant::now());
                }
                // Earcons (Job 2 phase 2, F5): start when a take
                // opens; stop only when a recording ends into
                // decode (a failed->working retry is not a stop);
                // delivered and failed on their own phases. A
                // cancelled take (listening -> ready) is silent —
                // it is none of the four ruled events.
                let tone = match (prev.as_str(), phase.as_str()) {
                    (_, "listening") => Some(pellin_common::tones::Tone::Start),
                    ("listening", "working") => Some(pellin_common::tones::Tone::Stop),
                    (_, "delivered") => Some(pellin_common::tones::Tone::Delivered),
                    (_, "failed") => Some(pellin_common::tones::Tone::Failed),
                    _ => None,
                };
                if let Some(tone) = tone {
                    super::earcons::play(tone);
                }
            }
        }

        if phase == "listening" {
            unsafe {
                let settings = sheets::SETTINGS_HWND.load(Ordering::SeqCst) as HWND;
                let takes = sheets::TAKES_HWND.load(Ordering::SeqCst) as HWND;
                if settings != 0 {
                    DestroyWindow(settings);
                }
                if takes != 0 {
                    DestroyWindow(takes);
                }
            }
        }

        // Placement mode: esc confirms; a starting take cancels it.
        if u.placement.load(Ordering::SeqCst) {
            if phase == "listening" || phase == "working" {
                u.placement.store(false, Ordering::SeqCst);
                capsule::hide();
                log_line("placement cancelled by a take");
            } else if capsule::placement_esc_pressed() {
                capsule::end_placement_cancel();
            }
            return;
        }

        // Level history for the meter (last 5 polls while listening).
        if phase == "listening" {
            if let Some(s) = &st {
                let mut hist = u.level_hist.lock().unwrap();
                hist.push(s.level);
                if hist.len() > 5 {
                    hist.remove(0);
                }
            }
        }

        let show = matches!(
            phase.as_str(),
            "listening" | "working" | "delivered" | "failed"
        );
        let delivered_expired = phase == "delivered"
            && u.delivered_since
                .lock()
                .unwrap()
                .map(|t| t.elapsed().as_secs_f32() >= 0.683)
                .unwrap_or(false);
        static LAST_SHOWN: Mutex<Option<(String, u32, u32, Option<String>, bool)>> =
            Mutex::new(None);
        let snap = st.as_ref().map(|s| {
            (
                s.phase.clone(),
                s.level.to_bits(),
                s.progress.to_bits(),
                s.failure_line.clone(),
                s.handsfree,
            )
        });
        if show && !delivered_expired {
            // Wake the animation timer only when the state the
            // capsule draws from actually changed since the last
            // poll (hands-free listening excepted: its ring pulse
            // is wall-clock driven, so it wakes every poll and
            // the gate quantizes it). The first cut of the
            // render-loop fix re-armed the 16 ms timer on EVERY
            // poll, so show_at_target still ran ~62x/s doing
            // file reads and font measurement even when the gate
            // skipped every paint — the on-device CPU measurement
            // caught it (5.26% of a core beside a static failure
            // capsule instead of ~0). The frame gate inside
            // show_at_target still decides every repaint.
            let changed = {
                let mut last = LAST_SHOWN.lock().unwrap();
                let c = *last != snap;
                if c {
                    *last = snap.clone();
                }
                c
            } || (phase == "listening"
                && st.as_ref().map(|s| s.handsfree).unwrap_or(false));
            if changed {
                unsafe {
                    SetTimer(
                        MAIN_HWND.load(Ordering::SeqCst) as HWND,
                        TIMER_ANIMATE,
                        16,
                        None,
                    );
                }
                capsule::show_at_target();
            }
        } else {
            *LAST_SHOWN.lock().unwrap() = None;
            if capsule::visible() {
                capsule::hide();
            }
        }
    }

    fn on_watch() {
        let u = ui();
        // Script/test commands for the companion's own surface.
        for cmd in drain_commands(&exe_dir(), "commands-ui") {
            match cmd.kind.as_str() {
                "open_takes" => sheets::open_takes(),
                "capsule_audit" => capsule::surface::audit(),
                "capsule_clamp" => capsule::surface::show_clamp(),
                "capsule_page" => capsule::surface::show_capsule(),
                "takes_audit" => sheets::surface::audit(),
                "takes_clamp" => sheets::surface::show_clamp(),
                "takes_overlay" => sheets::surface::show_overlay(),
                "takes_page" => sheets::surface::show_page(),
                "takes_play_wav" => sheets::surface::play_wav(),
                "takes_select" => {
                    if let Some(id) = cmd.take_id.as_deref() {
                        sheets::surface::select_take(id);
                    }
                }
                "open_settings" => sheets::open_settings(),
                "open_words" => sheets::open_dictionary(),
                "words_audit" => sheets::surface::audit(),
                "words_clamp" => sheets::surface::show_words_clamp(),
                "words_overlay" => sheets::surface::show_words_overlay(),
                "words_page" => sheets::surface::show_words_page(),
                "settings_audit" => sheets::surface::audit(),
                "settings_font_view" => sheets::surface::scroll_font(),
                "settings_sounds_view" => sheets::surface::scroll_sounds(),
                "settings_clamp" => sheets::surface::show_settings_clamp(),
                "settings_overlay" => sheets::surface::show_settings_overlay(),
                "settings_page" => sheets::surface::show_settings_page(),
                "down_page" => sheets::surface::show_down_page(),
                "down_clamp" => sheets::surface::show_down_clamp(),
                "down_overlay" => sheets::surface::show_down_overlay(),
                "down_audit" => sheets::surface::audit(),
                "engine_down_show" => show_engine_down(),
                "engine_down_hide" => hide_engine_down(),
                "move_capsule" => start_placement(),
                "quit_ui" => unsafe {
                    PostQuitMessage(0);
                },
                _ => {}
            }
        }
        // Job 4 slice 3: while the HTML takes sheet is open, a
        // changed store re-pushes (a retry's outcome lands in
        // the open sheet with its completion status).
        sheets::surface::on_store_tick();
        // Engine supervision (owner doctrine, Nov 8, 2026): the
        // companion is the engine's watchdog. Liveness is sampled
        // on this slow timer — never on the take path — with the
        // pair identity path-verified, and the pure supervisor in
        // pellin-common decides: silent repair first; the loud
        // surface only when bounded repair attempts are exhausted.
        // Round 2 (Nov 23, 2026, evening): the sample is read
        // fresh from the engine's own record on this path
        // (supervision_read), not from the UI's cached state
        // cell — on the loaded field machine that cell lagged
        // the engine's published state by tens of seconds and
        // hid a command-file take's listening phase entirely,
        // so the round-1 supervisor killed mid-take twice with
        // mid_take=false. The in-flight marker is merged in for
        // the same reason: it cannot be missed by sampling.
        let (st, state_hash) = supervision_read();
        let marker = take_marker_present();
        // Fast path: the engine named in the heartbeat is alive
        // at the expected path — one process query instead of a
        // full ToolHelp snapshot of every process on the machine
        // each second. The full enumeration runs only when the
        // named pid does not check out (deaths, respawns).
        let pids = match st.as_ref() {
            Some(s) if s.pid != 0 && pid_is_engine(s.pid) => vec![s.pid],
            _ => sibling_engine_pids(),
        };
        let now = now_unix();
        let verified = st.as_ref().map(|s| pids.contains(&s.pid)).unwrap_or(false);
        let healthy = !pids.is_empty()
            && verified
            && st
                .as_ref()
                .map(|s| now - s.ts <= pellin_common::watchdog::HEARTBEAT_FRESH_S)
                .unwrap_or(false);
        let obs = pellin_common::watchdog::Observation {
            now_s: now,
            engine_running: !pids.is_empty(),
            heartbeat_age_s: st.as_ref().map(|s| now - s.ts).unwrap_or(i64::MAX),
            heartbeat_verified: verified,
            mid_take: marker
                || st
                    .as_ref()
                    .map(|s| s.phase == "listening" || s.phase == "working")
                    .unwrap_or(false),
            working: st.as_ref().map(|s| s.phase == "working").unwrap_or(false),
            engine_cpu_ms: engine_cpu_ms(&pids),
            state_hash,
            state_pid: st.as_ref().map(|s| s.pid).unwrap_or(0),
            engine_io_write_bytes: engine_io_write_bytes(&pids),
        };
        let (action, attempts) = {
            let mut sup = u.supervisor.lock().unwrap();
            let a = sup.observe(obs);
            (a, sup.attempt_count())
        };
        use pellin_common::watchdog::Action;
        match action {
            Action::Restart {
                kill_first,
                mid_take,
            } => {
                // The supervisor's verdict is the kill authority;
                // the gate discipline still applies to the spawn
                // itself: with kill_first the enumerated hung
                // pids are terminated first (as always), and a
                // no-kill restart spawns only when no sibling is
                // in fact running — a sample that read "dead"
                // while an engine actually lives (a respawn race)
                // must never start a second engine over it. The
                // next ticks re-judge that engine on fresh
                // evidence. `attempts` counts completed chances,
                // so the attempt now firing is attempts + 1.
                let spawned = if kill_first {
                    for pid in &pids {
                        kill_process(*pid);
                    }
                    spawn_sibling_engine();
                    true
                } else if pids.is_empty() {
                    spawn_sibling_engine();
                    true
                } else {
                    false
                };
                if spawned {
                    log_line(&format!(
                        "watchdog: engine restarted silently (attempt {}, kill_first={kill_first}, mid_take={mid_take})",
                        attempts + 1
                    ));
                } else {
                    log_line("watchdog: restart deferred — a sibling engine is already running");
                }
            }
            Action::GoLoud => {
                if !u.engine_down.swap(true, Ordering::SeqCst) {
                    show_engine_down();
                }
                log_line("watchdog: repair attempts exhausted - engine down surface shown");
            }
            Action::None => {}
        }
        if healthy && u.engine_down.swap(false, Ordering::SeqCst) {
            hide_engine_down();
            log_line("engine is back");
        }
    }

    fn start_placement() {
        let phase = current_state()
            .map(|s| s.phase)
            .unwrap_or_else(|| "loading".to_string());
        if phase == "listening" || phase == "working" {
            // Mid-take refusal (D6): the capsule is locked while a
            // take is alive; placement requests are dropped.
            log_line("placement refused: take in progress");
            return;
        }
        capsule::begin_placement();
        ui().placement.store(true, Ordering::SeqCst);
        capsule::show_at_target();
        log_line("placement started");
    }

    // ------------------------------------------------------------ main window

    unsafe extern "system" fn wnd_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_TRAYICON => {
                let ev = (lparam & 0xFFFF) as u32;
                if ev == WM_RBUTTONUP || ev == WM_CONTEXTMENU {
                    show_tray_menu();
                } else if ev == WM_LBUTTONUP {
                    sheets::toggle_takes();
                }
                0
            }
            WM_COMMAND => {
                if FIXTURE_NAME.get().is_some() {
                    return 0;
                }
                let id = (wparam & 0xFFFF) as i32;
                if id == MENU_RESTART {
                    spawn_engine_gated("tray restart");
                    ui().supervisor
                        .lock()
                        .unwrap()
                        .note_manual_restart(now_unix());
                    log_line("engine restart requested from tray menu");
                } else if id == MENU_TAKES {
                    sheets::toggle_takes();
                } else if id == MENU_DICTIONARY {
                    sheets::open_dictionary();
                } else if id == MENU_SETTINGS {
                    sheets::open_settings();
                } else if id == MENU_MOVE {
                    start_placement();
                } else if id == MENU_REPASTE {
                    engine_cmd("repaste", None);
                } else if id == MENU_HANDSFREE {
                    let phase = current_state().map(|s| s.phase).unwrap_or_default();
                    if phase == "listening" {
                        engine_cmd("handsfree_stop", None);
                    } else {
                        engine_cmd("handsfree_start", None);
                    }
                } else if id == MENU_QUIT {
                    engine_cmd("quit", None);
                    tray_remove();
                    PostQuitMessage(0);
                } else if (MENU_RECENT_BASE..MENU_RECENT_BASE + 5).contains(&id) {
                    let idx = (id - MENU_RECENT_BASE) as usize;
                    let mut takes = read_takes(&exe_dir());
                    takes.reverse();
                    if let Some(rec) = takes.get(idx) {
                        if rec.outcome == "delivered" && !rec.transcript.is_empty() {
                            win::set_clipboard_utf16(&rec.transcript);
                            log_line(&format!("copied recent take {}", rec.id));
                        } else {
                            sheets::open_takes();
                        }
                    }
                }
                0
            }
            WM_STATE_CHANGED => {
                on_poll();
                0
            }
            WM_TIMER => {
                if wparam == TIMER_POLL {
                    on_poll();
                    tray_update();
                } else if wparam == TIMER_ANIMATE {
                    if capsule::visible() {
                        if capsule::show_at_target() {
                            // Settled (render-loop fix): the
                            // frame cannot change until the poll
                            // timer brings new state — stop the
                            // 16 ms timer instead of spinning it.
                            KillTimer(h, TIMER_ANIMATE);
                        }
                    } else {
                        KillTimer(h, TIMER_ANIMATE);
                    }
                } else if wparam == TIMER_WATCH {
                    on_watch();
                }
                0
            }
            WM_DESTROY => {
                tray_remove();
                PostQuitMessage(0);
                0
            }
            _ => DefWindowProcW(h, msg, wparam, lparam),
        }
    }

    pub fn run() -> i32 {
        let dir = exe_dir();
        // Single instance.
        unsafe {
            let name = win::wide("PellinCompanionSingleInstance");
            let m = windows_sys::Win32::System::Threading::CreateMutexW(
                std::ptr::null(),
                0,
                name.as_ptr(),
            );
            if m == 0 || windows_sys::Win32::Foundation::GetLastError() == 183 {
                // ERROR_ALREADY_EXISTS — a companion is already up.
                if m != 0 {
                    return 0;
                }
            }
        }
        let cfg = Config::load(&dir);
        UI.set(Ui {
            cfg: Mutex::new(cfg),
            last_phase: Mutex::new(String::new()),
            level_hist: Mutex::new(Vec::new()),
            delivered_since: Mutex::new(None),
            phase_since: Mutex::new(std::time::Instant::now()),
            placement: AtomicBool::new(false),
            engine_down: AtomicBool::new(false),
            down_streak: AtomicU64::new(0),
            supervisor: Mutex::new(pellin_common::watchdog::Supervisor::new(now_unix())),
            tick: AtomicU64::new(0),
        })
        .ok();

        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinCompanionWindow");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.lpfnWndProc = Some(wnd_proc);
            wc.hInstance = hinst;
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let title = win::wide("Pellin");
            let h = CreateWindowExW(
                0,
                class_name.as_ptr(),
                title.as_ptr(),
                WS_OVERLAPPED,
                0,
                0,
                0,
                0,
                0,
                0,
                hinst,
                std::ptr::null(),
            );
            if h == 0 {
                log_line("companion window creation failed");
                return 1;
            }
            MAIN_HWND.store(h as u64, Ordering::SeqCst);
            capsule::create(h);
            tray_add();
            SetTimer(h, TIMER_POLL, 60, None);
            SetTimer(h, TIMER_WATCH, 1000, None);
            SetTimer(h, TIMER_ANIMATE, 16, None);
            spawn_state_watcher();
            std::thread::spawn(|| {
                let d = exe_dir();
                let cfg = Config::load(&d);
                let n = sweep_store(&d, cfg.retention_days, now_unix())
                    + sweep_retention(&d, cfg.retention_days, now_unix());
                if n > 0 {
                    log_line(&format!("retention sweep deleted {n} recordings"));
                }
                crate::audio_loop(d);
            });
            log_line("companion started");
            let mut msg: MSG = std::mem::zeroed();
            loop {
                let r = GetMessageW(&mut msg, 0, 0, 0);
                if r <= 0 {
                    break;
                }
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }
        0
    }
}

// ------------------------------------------------------------ recordings
//
// Joel's ruling (Nov 6, 2026; study SS4A): persistence, compression, and
// aging of recordings are the companion's work, never the engine's. The
// engine leaves raw WAV in `audio-inbox/`; this process turns it into
// Opus at 16 kbps (about 103 KB/min vs 1,920 KB/min raw) and files it
// into the store, on its own schedule, off the take path.

/// Every process the companion spawns runs windowless
/// (CREATE_NO_WINDOW): a console-subsystem child (ffmpeg) of a
/// GUI process otherwise gets a fresh console window on screen.
fn silent_command<S: AsRef<std::ffi::OsStr>>(program: S) -> std::process::Command {
    use std::os::windows::process::CommandExt;
    let mut c = std::process::Command::new(program);
    c.creation_flags(0x08000000);
    c
}

fn ffmpeg_path(dir: &std::path::Path) -> std::path::PathBuf {
    dir.join("ffmpeg.exe")
}

/// Compress every settled inbox WAV into the store. Returns how many
/// recordings were stored. Skips the take currently in flight.
pub fn process_inbox(dir: &std::path::Path) -> usize {
    let inbox = dir.join("audio-inbox");
    let Ok(rd) = std::fs::read_dir(&inbox) else {
        return 0;
    };
    let busy_id = read_state(dir).and_then(|s| {
        if s.phase == "listening" || s.phase == "working" {
            s.take_id
        } else {
            None
        }
    });
    let mut done = 0;
    for e in rd.flatten() {
        let p = e.path();
        if p.extension().and_then(|x| x.to_str()) != Some("wav") {
            continue;
        }
        let stem = p
            .file_stem()
            .unwrap_or_default()
            .to_string_lossy()
            .into_owned();
        if busy_id.as_deref() == Some(stem.as_str()) {
            continue;
        }
        // Let the engine's final write settle before touching the file.
        let fresh = e
            .metadata()
            .and_then(|m| m.modified())
            .map(|t| t.elapsed().map(|d| d.as_secs() < 3).unwrap_or(false))
            .unwrap_or(false);
        if fresh {
            continue;
        }
        if compress_one(dir, &p, &stem) {
            done += 1;
        }
    }
    done
}

fn compress_one(dir: &std::path::Path, wav: &std::path::Path, stem: &str) -> bool {
    let ff = ffmpeg_path(dir);
    if !ff.exists() {
        log_line("ffmpeg.exe missing - recording left uncompressed in the inbox");
        return false;
    }
    let _ = std::fs::create_dir_all(dir.join("takes"));
    let out = dir.join("takes").join(format!("{stem}.opus"));
    let ok = silent_command(&ff)
        .args(["-hide_banner", "-loglevel", "error", "-y", "-i"])
        .arg(wav)
        .args([
            "-c:a",
            "libopus",
            "-b:a",
            "16k",
            "-application",
            "voip",
            "-ar",
            "16000",
            "-ac",
            "1",
        ])
        .arg(&out)
        .status()
        .map(|s| s.success())
        .unwrap_or(false);
    if ok && out.exists() {
        let mut map = load_audio_map(dir);
        map.stored.insert(stem.to_string(), format!("{stem}.opus"));
        save_audio_map(dir, &map);
        let _ = std::fs::remove_file(wav);
        log_line(&format!("recording stored compressed: {stem}.opus"));
        true
    } else {
        log_line(&format!(
            "compression failed for {stem} - raw kept in the inbox"
        ));
        false
    }
}

/// If a stored (compressed) recording needs to be decoded again, hand
/// the engine back a plain 16 kHz WAV in the inbox first.
pub fn ensure_retry_wav(dir: &std::path::Path, take_id: &str) {
    let wav = dir.join("audio-inbox").join(format!("{take_id}.wav"));
    if wav.exists() {
        return;
    }
    let map = load_audio_map(dir);
    let Some(stored) = map.stored.get(take_id) else {
        return;
    };
    let ff = ffmpeg_path(dir);
    let src = dir.join("takes").join(stored);
    let _ = std::fs::create_dir_all(dir.join("audio-inbox"));
    let _ = silent_command(&ff)
        .args(["-hide_banner", "-loglevel", "error", "-y", "-i"])
        .arg(&src)
        .args(["-ar", "16000", "-ac", "1"])
        .arg(&wav)
        .status();
}

/// The recordings loop: compress what lands, age what expires.
pub fn audio_loop(dir: std::path::PathBuf) {
    let mut tick: u64 = 0;
    loop {
        std::thread::sleep(std::time::Duration::from_secs(2));
        tick += 1;
        process_inbox(&dir);
        if tick % 1800 == 900 {
            let cfg = Config::load(&dir);
            let n = sweep_store(&dir, cfg.retention_days, now_unix())
                + sweep_retention(&dir, cfg.retention_days, now_unix());
            if n > 0 {
                log_line(&format!("retention sweep deleted {n} recordings"));
            }
        }
    }
}

#[cfg(windows)]
static TRAY_CAPTURE_PATH: OnceLock<PathBuf> = OnceLock::new();
#[cfg(windows)]
static TRAY_CAPTURE_OK: AtomicBool = AtomicBool::new(false);
#[cfg(windows)]
unsafe extern "system" fn capture_tray_timer(h: isize, _msg: u32, id: usize, _time: u32) {
    use windows_sys::Win32::UI::WindowsAndMessaging::*;
    let menu = FindWindowW(win::wide("#32768").as_ptr(), std::ptr::null());
    if menu != 0 {
        if let Some(path) = TRAY_CAPTURE_PATH.get() {
            TRAY_CAPTURE_OK.store(capture_fixture_bmp(menu, path).is_ok(), Ordering::SeqCst);
        }
        KillTimer(h, id);
        EndMenu();
    }
}

#[cfg(windows)]
unsafe fn capture_fixture_bmp(h: isize, path: &std::path::Path) -> std::io::Result<()> {
    use windows_sys::Win32::Graphics::Gdi::*;
    use windows_sys::Win32::UI::WindowsAndMessaging::*;
    #[link(name = "user32")]
    extern "system" {
        fn PrintWindow(h: isize, dc: isize, flags: u32) -> i32;

    }

    let mut r = std::mem::zeroed();
    GetWindowRect(h, &mut r);
    let width = r.right - r.left;
    let height = r.bottom - r.top;
    let source = GetDC(h);
    let dc = CreateCompatibleDC(source);
    let bmp = CreateCompatibleBitmap(source, width, height);
    let old = SelectObject(dc, bmp);
    let ok = PrintWindow(h, dc, 2);
    SelectObject(dc, old);
    let mut info: BITMAPINFO = std::mem::zeroed();
    info.bmiHeader.biSize = std::mem::size_of::<BITMAPINFOHEADER>() as u32;
    info.bmiHeader.biWidth = width;
    info.bmiHeader.biHeight = -height;
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    info.bmiHeader.biCompression = BI_RGB;
    let mut pixels = vec![0u8; (width * height * 4) as usize];
    GetDIBits(
        dc,
        bmp,
        0,
        height as u32,
        pixels.as_mut_ptr() as *mut _,
        &mut info,
        DIB_RGB_COLORS,
    );
    DeleteObject(bmp);
    DeleteDC(dc);
    ReleaseDC(h, source);

    if ok == 0 {
        return Err(std::io::Error::last_os_error());
    }
    let mut out = std::fs::File::create(path)?;
    out.write_all(b"BM")?;
    out.write_all(&(54 + pixels.len() as u32).to_le_bytes())?;
    out.write_all(&[0; 4])?;
    out.write_all(&54u32.to_le_bytes())?;
    let header =
        std::slice::from_raw_parts(&info.bmiHeader as *const BITMAPINFOHEADER as *const u8, 40);
    out.write_all(header)?;
    out.write_all(&pixels)?;
    Ok(())
}

fn main() -> std::process::ExitCode {
    #[cfg(windows)]
    capsule::surface::mark_start();
    #[cfg(windows)]
    win::init_dpi();
    #[cfg(windows)]
    if std::env::args().nth(1).as_deref() == Some("--visual-fixture") {
        use windows_sys::Win32::UI::WindowsAndMessaging::*;
        let name = std::env::args()
            .nth(2)
            .unwrap_or_else(|| "listening".into());
        let dark = std::env::args().any(|a| a == "--dark");
        let _ = FIXTURE_NAME.set(name.clone());
        let phase = match name.as_str() {
            "handsfree" => "listening",
            "settings" | "takes" | "dictionary" => "ready",
            x => x,
        };
        let st = EngineState {
            phase: phase.into(),
            handsfree: name == "handsfree",
            level: 0.14,
            progress: 0.56,
            failure_line: Some("Not delivered. It\u{2019}s saved.".into()),
            ..EngineState::default()
        };
        let _ = FIXTURE_STATE.set(st);
        let mut cfg = Config::default();
        cfg.theme = if dark { "dark" } else { "light" }.into();
        UI.set(Ui {
            cfg: Mutex::new(cfg),
            last_phase: Mutex::new(String::new()),
            level_hist: Mutex::new(vec![]),
            delivered_since: Mutex::new(None),
            phase_since: Mutex::new(std::time::Instant::now() - std::time::Duration::from_secs(2)),
            placement: AtomicBool::new(false),
            engine_down: AtomicBool::new(false),
            down_streak: AtomicU64::new(0),
            supervisor: Mutex::new(pellin_common::watchdog::Supervisor::new(now_unix())),
            tick: AtomicU64::new(10),
        })
        .ok();
        unsafe {
            if name == "settings" {
                sheets::open_settings();
            } else if name == "takes" || name == "dictionary" {
                sheets::open_takes();
            } else {
                capsule::create(0);
                capsule::show_at_target();
                if name == "tray" {
                    let args: Vec<String> = std::env::args().collect();
                    if let Some(path) = args
                        .iter()
                        .position(|a| a == "--capture-bmp")
                        .and_then(|i| args.get(i + 1))
                    {
                        let _ = TRAY_CAPTURE_PATH.set(PathBuf::from(path));
                        SetTimer(capsule::hwnd(), 50116, 500, Some(capture_tray_timer));
                    }
                    app::fixture_menu();
                    if TRAY_CAPTURE_PATH.get().is_some() {
                        return if TRAY_CAPTURE_OK.load(Ordering::SeqCst) {
                            std::process::ExitCode::SUCCESS
                        } else {
                            std::process::ExitCode::FAILURE
                        };
                    }
                }
            }
            let start = std::time::Instant::now();
            let mut msg: MSG = std::mem::zeroed();
            let args: Vec<String> = std::env::args().collect();
            let export = args
                .iter()
                .position(|a| a == "--capture-bmp")
                .and_then(|i| args.get(i + 1))
                .map(PathBuf::from);
            while start.elapsed().as_secs() < 600 {
                while PeekMessageW(&mut msg, 0, 0, 0, PM_REMOVE) != 0 {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
                // Sheets populate on a timer; give them longer
                // than the capsule before capturing, or the
                // capture can catch a half-built sheet.
                let wait_ms = if name == "settings" || name == "takes" || name == "dictionary" {
                    1500
                } else {
                    500
                };
                if start.elapsed().as_millis() > wait_ms {
                    if let Some(path) = &export {
                        let h = if name == "settings" {
                            sheets::SETTINGS_HWND.load(Ordering::SeqCst) as isize
                        } else if name == "takes" || name == "dictionary" {
                            sheets::TAKES_HWND.load(Ordering::SeqCst) as isize
                        } else {
                            capsule::hwnd()
                        };
                        return if capture_fixture_bmp(h, path).is_ok() {
                            std::process::ExitCode::SUCCESS
                        } else {
                            std::process::ExitCode::FAILURE
                        };
                    }
                }
                std::thread::sleep(std::time::Duration::from_millis(16));
            }
        }
        return std::process::ExitCode::SUCCESS;
    }

    log_line(&format!(
        "companion launch args: {}",
        std::env::args().skip(1).collect::<Vec<_>>().join(" ")
    ));
    if std::env::args()
        .nth(1)
        .map(|a| a == "--sweep")
        .unwrap_or(false)
    {
        let dir = exe_dir();
        let cfg = Config::load(&dir);
        let compressed = process_inbox(&dir);
        let deleted = sweep_store(&dir, cfg.retention_days, now_unix())
            + sweep_retention(&dir, cfg.retention_days, now_unix());
        let _ = std::fs::write(
            dir.join("sweep-result.json"),
            serde_json::json!({"deleted": deleted, "compressed": compressed}).to_string(),
        );
        return std::process::ExitCode::from(0u8);
    }
    #[cfg(windows)]
    {
        std::process::ExitCode::from(app::run() as u8)
    }
    #[cfg(not(windows))]
    {
        std::process::ExitCode::from(1u8)
    }
}
