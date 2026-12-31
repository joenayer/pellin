#![windows_subsystem = "windows"]
//! Pellin engine — the invisible half of the laptop dictation app.
//!
//! Owns the take path (hook → capture → prep → decode → guard →
//! paste) and the take store, and publishes state fire-and-forget
//! for the companion (design study §4A: the companion observes; it
//! is never in the delivery chain, and if it dies dictation is
//! completely unaffected — this process never reads anything the
//! companion renders and never waits on it).
//!
//! Modes:
//!   (no args)      resident engine (hidden window + low-level hook)
//!   --gate <dir>   run the staged takes through the pipeline and
//!                  write gate-result.json (the speed-law gate, §2A)
//!   --decode <wav> one pipeline run; JSON to decode-result.json
//!   --sweep        run the retention sweep once and exit
//!   --selftest     open the configured mic ~1.5 s; JSON report
//!
//! Test hooks (inert unless set):
//!   PELLIN_TEST_AUDIO=<wav>   capture reads this file instead of the
//!                             microphone (scripted end-to-end tests)
//!   PELLIN_TEST_NO_DELIVER=1  run takes end-to-end but skip the
//!                             actual clipboard/paste step

use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::Instant;

use pellin_common::{
    append_take, audio_inbox_dir, compose_hotwords, drain_commands, last_delivered, now_unix,
    parse_corrections, parse_hotword_scores, read_takes, update_take, write_state, Command, Config,
    EngineState, TakeRecord,
};
use pellin_core::decode::{read_wav_i16, Engine, Recognizer};
use pellin_core::{chunk, guard, prep};

fn selected_engine(cfg: &Config) -> Engine {
    if let Ok(raw) = std::env::var("PELLIN_ENGINE") {
        if !raw.trim().is_empty() {
            return Engine::from_config_str(&raw);
        }
    }
    Engine::from_config_str(&cfg.engine)
}

fn exe_dir() -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.to_path_buf()))
        .unwrap_or_else(|| PathBuf::from("."))
}

fn log_line(msg: &str) {
    let path = exe_dir().join("engine.log");
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
    {
        let _ = writeln!(f, "[{}] {msg}", now_unix());
    }
}

/// Single instance per app dir (initfix round, Nov 27,
/// 2026 — the flashing fix). An older engine binary left
/// resident in this folder once ran alongside
/// PellinEngine.exe: both hooked the chord, both captured,
/// both wrote state.json — same-second double take starts
/// and the capsule strobing between two writers. The
/// guard keys on the FOLDER (via the exe dir), never the
/// binary's name, so a same-dir copy under any name
/// collides. Returns false when another engine already
/// owns this dir; the caller then exits having written
/// exactly one log line — no hook, no capture, no state
/// publish, no companion raise. The handle is held for
/// the process lifetime by never being closed; the OS
/// releases the mutex on any exit, crash included. A
/// watchdog respawn that lands while an engine lives
/// exits through here, harmlessly, and its log line is
/// the field-visible proof the class is closed.
#[cfg(windows)]
fn acquire_engine_instance() -> bool {
    let dir = exe_dir();
    let name = pellin_common::instanceguard::mutex_name("PellinEngine", &dir.to_string_lossy());
    let wide: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
    unsafe {
        let m =
            windows_sys::Win32::System::Threading::CreateMutexW(std::ptr::null(), 0, wide.as_ptr());
        if m == 0 {
            // The guard itself failed: fail OPEN. A broken
            // guard must never take dictation down with it.
            log_line("instance guard: CreateMutexW failed; continuing without it");
            return true;
        }
        if windows_sys::Win32::Foundation::GetLastError() == 183 {
            // ERROR_ALREADY_EXISTS.
            log_line("engine already running for this folder; exiting");
            return false;
        }
        true
    }
}

// ------------------------------------------------------------------
// Process placement steering (Nov 22, 2026 — the E-core fix).
//
// On hybrid CPUs (the desktop's i9-13900K: performance + efficiency
// cores) the candidate engine's decode pool was witnessed live
// (reinstall session, per-core witness) burning predominantly on
// the efficiency cores while the performance cores idled — a flat
// 1.6–1.8x decode penalty at affinity/priority/thread settings
// identical to the caretaker engine, whose decode spreads across
// all cores. Controlled --gate runs do not reproduce it (that
// mode's process context differs from the live pair's), so the
// fix steers the engine process itself, at startup, before any
// decode:
//
//   Rung 1 — opt the process out of Windows power throttling
//   (efficiency mode): SetProcessInformation(ProcessPowerThrottling)
//   with the EXECUTION_SPEED control bit managed by us and its
//   state bit clear, so the scheduler may not park this process's
//   threads on efficiency cores for power reasons.
//
//   The fallback rung — pinning the process affinity mask to the
//   highest processor efficiency class reported by
//   GetLogicalProcessorInformationEx (topology queried, never
//   hardcoded) — was implemented and held in reserve during the
//   witnessed live proof; rung 1 met the bar on its own (decode
//   windows on the performance cores, live rates at caretaker
//   parity), so the affinity rung is NOT shipped. The proof
//   record is job4/ENGINEFIX-REPORT.md (Nov 22, 2026).
//
// Every step is logged to engine.log; every failure is soft —
// placement steering must never keep the engine from starting.
#[cfg(windows)]
mod placement {
    use std::ffi::c_void;
    use windows_sys::Win32::Foundation::GetLastError;
    use windows_sys::Win32::System::Threading::{
        GetCurrentProcess, GetProcessInformation, ProcessPowerThrottling, SetProcessInformation,
        PROCESS_POWER_THROTTLING_CURRENT_VERSION, PROCESS_POWER_THROTTLING_EXECUTION_SPEED,
        PROCESS_POWER_THROTTLING_STATE,
    };

    pub fn apply() {
        unsafe {
            let proc = GetCurrentProcess();
            let size = std::mem::size_of::<PROCESS_POWER_THROTTLING_STATE>() as u32;

            // ---- Rung 1: power-throttling (efficiency mode) opt-out.
            let mut before: PROCESS_POWER_THROTTLING_STATE = std::mem::zeroed();
            before.Version = PROCESS_POWER_THROTTLING_CURRENT_VERSION;
            before.ControlMask = PROCESS_POWER_THROTTLING_EXECUTION_SPEED;
            if GetProcessInformation(
                proc,
                ProcessPowerThrottling,
                &mut before as *mut _ as *mut c_void,
                size,
            ) != 0
            {
                super::log_line(&format!(
                    "placement: power-throttling before: control={:#x} state={:#x}",
                    before.ControlMask, before.StateMask
                ));
            } else {
                super::log_line(&format!(
                    "placement: power-throttling read failed (err {})",
                    GetLastError()
                ));
            }
            let mut want: PROCESS_POWER_THROTTLING_STATE = std::mem::zeroed();
            want.Version = PROCESS_POWER_THROTTLING_CURRENT_VERSION;
            want.ControlMask = PROCESS_POWER_THROTTLING_EXECUTION_SPEED;
            want.StateMask = 0;
            let ok = SetProcessInformation(
                proc,
                ProcessPowerThrottling,
                &want as *const _ as *const c_void,
                size,
            );
            if ok != 0 {
                let mut after: PROCESS_POWER_THROTTLING_STATE = std::mem::zeroed();
                after.Version = PROCESS_POWER_THROTTLING_CURRENT_VERSION;
                after.ControlMask = PROCESS_POWER_THROTTLING_EXECUTION_SPEED;
                let mut readback = String::new();
                if GetProcessInformation(
                    proc,
                    ProcessPowerThrottling,
                    &mut after as *mut _ as *mut c_void,
                    size,
                ) != 0
                {
                    readback = format!(
                        " readback: control={:#x} state={:#x}",
                        after.ControlMask, after.StateMask
                    );
                }
                super::log_line(&format!(
                    "placement: rung1 power-throttling opt-out applied{readback}"
                ));
            } else {
                super::log_line(&format!(
                    "placement: rung1 power-throttling opt-out FAILED (err {})",
                    GetLastError()
                ));
            }
        }
    }
}

// ------------------------------------------------------------------
// Working-phase priority lift (Proposal 1, Nov 23, 2026).
//
// Step 0 of the priority-lift job (job4/PRIORITYFIX-REPORT.md)
// measured the live engine's scheduler class directly:
// BelowNormal (0x4000) — inherited at launch (Task Scheduler
// roots its task trees at BelowNormal; the identical binary
// reads Normal under a Normal parent) — while its
// power-throttling state was already opted out by the placement
// steering above. Under the Nov 23 saturation the BelowNormal
// decode starved 10–13x. So: for the working phase of each
// take — and only that phase — the engine lifts its own class
// to Normal and restores the class it found when the take
// resolves. The decision (lift only from below Normal, only
// ever to Normal, restore exactly what was found) is pure and
// lives in pellin_common::priority; this module is the Win32
// glue plus a scope guard, engaged at complete_take entry, so
// every exit from the completion path — delivered, failed,
// discarded, errored — restores by construction. Every failure
// is soft: steering must never keep a take from running.
#[cfg(windows)]
mod priority {
    use windows_sys::Win32::Foundation::GetLastError;
    use windows_sys::Win32::System::Threading::{
        GetCurrentProcess, GetPriorityClass, SetPriorityClass,
    };

    /// Scope guard: engage at complete_take entry; Drop restores.
    pub struct WorkingLift {
        restore_to: Option<u32>,
        take_id: String,
    }

    pub fn engage(take_id: &str) -> WorkingLift {
        let mut guard = WorkingLift {
            restore_to: None,
            take_id: take_id.to_string(),
        };
        unsafe {
            let proc = GetCurrentProcess();
            let current = GetPriorityClass(proc);
            match pellin_common::priority::plan_lift(current) {
                pellin_common::priority::LiftPlan::Lift { from, to } => {
                    if SetPriorityClass(proc, to) != 0 {
                        let back = GetPriorityClass(proc);
                        super::log_line(&format!(
                            "priority: working-phase lift for take {take_id}: {} ({:#x}) -> {} ({:#x}) readback {:#x}",
                            pellin_common::priority::class_label(from),
                            from,
                            pellin_common::priority::class_label(to),
                            to,
                            back
                        ));
                        guard.restore_to = Some(from);
                    } else {
                        super::log_line(&format!(
                            "priority: lift FAILED for take {take_id} (err {}); continuing at {} ({:#x})",
                            GetLastError(),
                            pellin_common::priority::class_label(current),
                            current
                        ));
                    }
                }
                pellin_common::priority::LiftPlan::Leave { current } => {
                    super::log_line(&format!(
                        "priority: take {take_id}: class {} ({:#x}) at or above NORMAL; no lift",
                        pellin_common::priority::class_label(current),
                        current
                    ));
                }
            }
        }
        guard
    }

    impl Drop for WorkingLift {
        fn drop(&mut self) {
            if let Some(prior) = self.restore_to.take() {
                unsafe {
                    let proc = GetCurrentProcess();
                    if SetPriorityClass(proc, prior) != 0 {
                        let back = GetPriorityClass(proc);
                        super::log_line(&format!(
                            "priority: restored {} ({:#x}) after take {} readback {:#x}",
                            pellin_common::priority::class_label(prior),
                            prior,
                            self.take_id,
                            back
                        ));
                    } else {
                        super::log_line(&format!(
                            "priority: restore FAILED after take {} (err {}); class left lifted",
                            self.take_id,
                            GetLastError()
                        ));
                    }
                }
            }
        }
    }
}

#[cfg(not(windows))]
mod priority {
    /// Off-Windows the engine is inert; the guard is a no-op so
    /// complete_take compiles unchanged.
    pub struct WorkingLift;

    pub fn engage(_take_id: &str) -> WorkingLift {
        WorkingLift
    }
}

// ------------------------------------------------------------------ wav

fn write_wav_i16(path: &Path, samples: &[i16]) -> std::io::Result<()> {
    let data_len = (samples.len() * 2) as u32;
    let mut out = Vec::with_capacity(44 + samples.len() * 2);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&16_000u32.to_le_bytes());
    out.extend_from_slice(&32_000u32.to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for s in samples {
        out.extend_from_slice(&s.to_le_bytes());
    }
    pellin_common::write_atomic(path, &out)
}

// ------------------------------------------------------------------ pipeline

pub struct PipelineResult {
    pub text: String,
    pub words: usize,
    pub speech_s: f64,
    pub density: f64,
    pub plausible: bool,
    pub rescued: bool,
    pub decode_s: f64,
    pub overhead_s: f64,
    pub audio_s: f64,
}

fn pad_only(samples: &[i16]) -> Vec<i16> {
    let mut out = Vec::with_capacity(samples.len() + 3200 + 4800);
    out.extend(std::iter::repeat_n(0i16, 3200));
    out.extend_from_slice(samples);
    out.extend(std::iter::repeat_n(0i16, 4800));
    out
}

/// Tail pad only - the rescue buffer for the boosted decoder, which
/// must not see leading digital silence (STATUS SS25).
fn pad_only_no_head(samples: &[i16]) -> Vec<i16> {
    let mut out = Vec::with_capacity(samples.len() + 4800);
    out.extend_from_slice(samples);
    out.extend(std::iter::repeat_n(0i16, 4800));
    out
}

/// Decode preparation, chosen by the recognizer: the boosted decoder
/// gets no head pad, the plain decoder keeps the production pads.
fn prep_for(rec: &Recognizer, raw: &[i16]) -> Vec<i16> {
    if rec.is_biased() {
        prep::with_decode_padding_no_head(raw, 16_000)
    } else {
        prep::with_decode_padding(raw, 16_000)
    }
}

/// Rescue-buffer preparation, same rule as [`prep_for`].
fn pad_for(rec: &Recognizer, raw: &[i16]) -> Vec<i16> {
    if rec.is_biased() {
        pad_only_no_head(raw)
    } else {
        pad_only(raw)
    }
}

/// Decode a prepared buffer, chunked at pauses past ~80 s, with
/// chunk-level progress callbacks (the Working state's fill level).
fn decode_prepared(rec: &Recognizer, prepped: &[i16], progress: &dyn Fn(f32)) -> (String, f64) {
    let spans = chunk::spans(prepped);
    let total = spans.len() as f32;
    let mut texts: Vec<String> = Vec::new();
    let mut decode_s = 0.0f64;
    for (i, &(a, b)) in spans.iter().enumerate() {
        let t0 = Instant::now();
        let out = rec.decode_i16(&prepped[a..b]);
        decode_s += t0.elapsed().as_secs_f64();
        let t = out.text.trim().to_string();
        if !t.is_empty() {
            texts.push(t);
        }
        progress((i + 1) as f32 / total);
    }
    (texts.join(" "), decode_s)
}

/// The full take pipeline: prep, chunked decode, plausibility guard,
/// and the rescue candidate when the primary fails the guard.
pub fn run_pipeline(rec: &Recognizer, raw: &[i16], progress: &dyn Fn(f32)) -> PipelineResult {
    let wall = Instant::now();
    let feats = guard::speech_features(raw);
    let speech_s = feats.speech_s;
    let audio_s = raw.len() as f64 / 16_000.0;
    let prepped = prep_for(rec, raw);
    let (primary, decode_s) = decode_prepared(rec, &prepped, progress);
    let words = primary.split_whitespace().count();
    if guard::is_plausible_scored(words, speech_s, feats.peak_rms) {
        let total = wall.elapsed().as_secs_f64();
        return PipelineResult {
            density: guard::word_density(words, speech_s),
            text: primary,
            words,
            speech_s,
            plausible: true,
            rescued: false,
            decode_s,
            overhead_s: (total - decode_s).max(0.0),
            audio_s,
        };
    }
    let alt_buf = pad_for(rec, raw);
    let (alt_text, alt_decode_s) = decode_prepared(rec, &alt_buf, progress);
    let outcome = guard::guard_rescue_scored(&primary, &[&alt_text], speech_s, feats.peak_rms);
    let text = outcome.text.to_string();
    let words = text.split_whitespace().count();
    let total = wall.elapsed().as_secs_f64();
    let decode_s = decode_s + alt_decode_s;
    PipelineResult {
        density: guard::word_density(words, speech_s),
        text,
        words,
        speech_s,
        plausible: outcome.plausible,
        rescued: outcome.rescued,
        decode_s,
        overhead_s: (total - decode_s).max(0.0),
        audio_s,
    }
}

// ------------------------------------------------------------------ capture ring

/// The continuously-running capture. The stream never stops while
/// the engine lives (that is what makes pre-roll possible and keeps
/// the first take warm); a take is a snapshot of a sample range.
struct Ring {
    buf: Vec<f32>,
    /// Absolute index of `buf[0]`.
    base: u64,
    rate: u32,
}

struct Capture {
    ring: Arc<Mutex<Ring>>,
    /// Test mode: samples from PELLIN_TEST_AUDIO instead of the mic.
    test_audio: Option<Vec<i16>>,
    device_name: String,
    rate: u32,
    /// Set by the stream's error callback: the device died.
    stream_error: Arc<AtomicBool>,
    /// Set when a newer capture replaces this one: the callback
    /// drops samples instead of filling a ring nobody reads.
    retired: Arc<AtomicBool>,
    /// The Windows endpoint id of the device, when it could be
    /// resolved (the default-endpoint path); empty otherwise.
    endpoint_id: String,
}

static CAPTURE: RwLock<Option<Arc<Capture>>> = RwLock::new(None);

fn capture() -> Option<Arc<Capture>> {
    CAPTURE.read().unwrap().clone()
}

fn set_capture(cap: Arc<Capture>) {
    *CAPTURE.write().unwrap() = Some(cap);
}

fn f32_to_i16(x: f32) -> i16 {
    (x.clamp(-1.0, 1.0) * 32_767.0) as i16
}

fn to_16k(samples: &[f32], rate: u32) -> Vec<i16> {
    if rate == 16_000 {
        return samples.iter().map(|&x| f32_to_i16(x)).collect();
    }
    use rubato::{FftFixedIn, Resampler};
    let mut rs = match FftFixedIn::<f32>::new(rate as usize, 16_000, 1024, 1, 1) {
        Ok(r) => r,
        Err(_) => {
            let ratio = 16_000.0 / rate as f64;
            let n = (samples.len() as f64 * ratio) as usize;
            return (0..n)
                .map(|i| {
                    let src = samples
                        .get((i as f64 / ratio) as usize)
                        .copied()
                        .unwrap_or(0.0);
                    f32_to_i16(src)
                })
                .collect();
        }
    };
    let chunk_n = rs.input_frames_next();
    let mut out: Vec<f32> = Vec::new();
    let mut pos = 0;
    while pos < samples.len() {
        let mut block: Vec<f32> = samples[pos..(pos + chunk_n).min(samples.len())].to_vec();
        block.resize(chunk_n, 0.0);
        if let Ok(res) = rs.process(&[block], None) {
            out.extend_from_slice(&res[0]);
        }
        pos += chunk_n;
    }
    let expect = (samples.len() as f64 * 16_000.0 / rate as f64) as usize;
    out.truncate(expect);
    out.iter().map(|&x| f32_to_i16(x)).collect()
}

fn start_capture(cfg: &Config) -> Result<Arc<Capture>, String> {
    use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
    if let Ok(path) = std::env::var("PELLIN_TEST_AUDIO") {
        let samples = read_wav_i16(Path::new(&path)).map_err(|e| format!("test audio: {e:?}"))?;
        log_line(&format!(
            "TEST AUDIO mode: {path} ({} samples)",
            samples.len()
        ));
        let cap = Arc::new(Capture {
            ring: Arc::new(Mutex::new(Ring {
                buf: Vec::new(),
                base: 0,
                rate: 16_000,
            })),
            test_audio: Some(samples),
            device_name: "test-audio".to_string(),
            rate: 16_000,
            stream_error: Arc::new(AtomicBool::new(false)),
            retired: Arc::new(AtomicBool::new(false)),
            endpoint_id: String::new(),
        });
        set_capture(cap.clone());
        return Ok(cap);
    }
    let host = cpal::default_host();
    let device = match &cfg.mic_name {
        // A configured microphone is never silently replaced
        // (ledger G3): if the named device is absent, capture
        // fails by name and the take surfaces it — no fallback.
        Some(name) => host
            .input_devices()
            .ok()
            .and_then(|mut it| it.find(|d| d.name().map(|n| &n == name).unwrap_or(false)))
            .ok_or_else(|| format!("microphone not found: {name}"))?,
        None => host
            .default_input_device()
            .ok_or_else(|| "no input device".to_string())?,
    };
    let device_name = device.name().unwrap_or_else(|_| "<unknown>".into());
    // Endpoint identity: when the device we opened is the system
    // default, its endpoint id comes from the MMDevice default
    // endpoint. Best-effort — the name is always recorded.
    let endpoint_id = {
        let is_default = host
            .default_input_device()
            .and_then(|d| d.name().ok())
            .map(|n| n == device_name)
            .unwrap_or(false);
        if is_default {
            win::default_endpoint_id().unwrap_or_default()
        } else {
            String::new()
        }
    };
    let supported = device
        .default_input_config()
        .map_err(|e| format!("default_input_config: {e}"))?;
    let rate = supported.sample_rate().0;
    let channels = supported.channels() as usize;
    let format = supported.sample_format();
    let config: cpal::StreamConfig = supported.into();

    let cap = Arc::new(Capture {
        ring: Arc::new(Mutex::new(Ring {
            buf: Vec::new(),
            base: 0,
            rate,
        })),
        test_audio: None,
        device_name,
        rate,
        stream_error: Arc::new(AtomicBool::new(false)),
        retired: Arc::new(AtomicBool::new(false)),
        endpoint_id,
    });
    // The stream callback owns a clone of the ring (the stream lives
    // as long as the engine; never stopped — see Capture's comment).
    let ring_cb = cap.ring.clone();
    let retired_cb = cap.retired.clone();
    let err_flag = cap.stream_error.clone();
    let err_fn = move |e: cpal::StreamError| {
        err_flag.store(true, Ordering::SeqCst);
        log_line(&format!("capture error: {e}"));
    };

    macro_rules! build_stream {
        ($t:ty, $conv:expr) => {{
            device.build_input_stream(
                &config,
                move |data: &[$t], _: &cpal::InputCallbackInfo| {
                    if retired_cb.load(Ordering::SeqCst) {
                        return;
                    }
                    let conv: fn(&$t) -> f32 = $conv;
                    let mut g = ring_cb.lock().unwrap();
                    if channels <= 1 {
                        g.buf.extend(data.iter().map(|s| conv(s)));
                    } else {
                        g.buf.extend(data.chunks(channels).map(|frame| {
                            frame.iter().map(|s| conv(s)).sum::<f32>() / channels as f32
                        }));
                    }
                },
                err_fn,
                None,
            )
        }};
    }

    let stream = match format {
        cpal::SampleFormat::F32 => build_stream!(f32, |s: &f32| *s),
        cpal::SampleFormat::I16 => build_stream!(i16, |s: &i16| *s as f32 / 32_768.0),
        cpal::SampleFormat::U16 => {
            build_stream!(u16, |s: &u16| (*s as f32 - 32_768.0) / 32_768.0)
        }
        other => return Err(format!("unsupported sample format {other:?}")),
    }
    .map_err(|e| format!("build_input_stream: {e}"))?;
    stream.play().map_err(|e| format!("stream play: {e}"))?;
    // The stream must outlive this function and never be dropped.
    std::mem::forget(stream);
    log_line(&format!(
        "capture open: {} @ {} Hz",
        cap.device_name, cap.rate
    ));
    set_capture(cap.clone());
    Ok(cap)
}

impl Capture {
    /// Absolute index just past the newest captured sample.
    fn head(&self) -> u64 {
        if self.test_audio.is_some() {
            return 0;
        }
        let g = self.ring.lock().unwrap();
        g.base + g.buf.len() as u64
    }

    /// 16 kHz mono samples for the absolute range [from, to).
    fn snapshot(&self, from: u64, to: u64) -> Vec<i16> {
        if let Some(audio) = &self.test_audio {
            return audio.clone();
        }
        let g = self.ring.lock().unwrap();
        let start = from.saturating_sub(g.base) as usize;
        let end = (to.saturating_sub(g.base) as usize).min(g.buf.len());
        if start >= end {
            return Vec::new();
        }
        to_16k(&g.buf[start..end], g.rate)
    }

    /// Drop old samples, keeping `keep` seconds behind the head.
    fn compact(&self, keep_s: f64) {
        if self.test_audio.is_some() {
            return;
        }
        let mut g = self.ring.lock().unwrap();
        let keep = (keep_s * g.rate as f64) as usize;
        if g.buf.len() > keep * 2 {
            let drop = g.buf.len() - keep;
            g.buf.drain(..drop);
            g.base += drop as u64;
        }
    }

    /// RMS level of the newest ~60 ms, normalized 0..1 for the meter.
    fn level(&self) -> f32 {
        if let Some(audio) = &self.test_audio {
            if audio.is_empty() {
                return 0.0;
            }
            let n = audio.len().min(960);
            let tail = &audio[audio.len() - n..];
            let rms = (tail
                .iter()
                .map(|&x| (x as f64 / 32768.0).powi(2))
                .sum::<f64>()
                / n as f64)
                .sqrt();
            return (rms * 5.0).clamp(0.0, 1.0) as f32;
        }
        let g = self.ring.lock().unwrap();
        let n = (g.rate as usize * 60) / 1000;
        if g.buf.len() < n || n == 0 {
            return 0.0;
        }
        let tail = &g.buf[g.buf.len() - n..];
        let rms = (tail.iter().map(|&x| (x as f64).powi(2)).sum::<f64>() / n as f64).sqrt();
        (rms * 5.0).clamp(0.0, 1.0) as f32
    }
}

// ------------------------------------------------------------------ delivery

#[cfg(windows)]
pub mod win {
    use windows_sys::Win32::System::DataExchange::*;
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::System::Memory::{
        GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock, GMEM_MOVEABLE,
    };
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::*;

    pub use windows_sys::Win32::UI::WindowsAndMessaging::KBDLLHOOKSTRUCT;

    pub fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    /// The endpoint id of the default capture device, via the
    /// MMDevice API (best-effort: None when COM or the device
    /// stack will not answer). The two COM pointers are leaked
    /// deliberately — this runs once per capture open and the
    /// objects are tiny.
    pub fn default_endpoint_id() -> Option<String> {
        use windows_sys::core::GUID;
        use windows_sys::Win32::Media::Audio::*;
        use windows_sys::Win32::System::Com::*;
        unsafe {
            let _ = CoInitializeEx(std::ptr::null(), COINIT_MULTITHREADED as u32);
            // MMDeviceEnumerator CLSID / IMMDeviceEnumerator IID.
            let clsid = GUID {
                data1: 0xBCDE0395,
                data2: 0xE52F,
                data3: 0x467C,
                data4: [0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E],
            };
            let iid = GUID {
                data1: 0xA95664D2,
                data2: 0x9614,
                data3: 0x4F35,
                data4: [0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6],
            };
            let mut enumerator: IMMDeviceEnumerator = std::ptr::null_mut();
            if CoCreateInstance(
                &clsid,
                std::ptr::null_mut(),
                CLSCTX_ALL,
                &iid,
                &mut enumerator as *mut IMMDeviceEnumerator as *mut *mut std::ffi::c_void,
            ) < 0
            {
                return None;
            }
            // windows-sys 0.52 exposes these interfaces only as
            // raw pointers, so the two calls go through the COM
            // vtbls directly (layouts per the MMDevice ABI:
            // IUnknowns three slots, then the interfaces own
            // methods in declaration order).
            #[repr(C)]
            struct EnumeratorVtbl {
                query_interface: usize,
                add_ref: usize,
                release: usize,
                enum_audio_endpoints: usize,
                get_default_audio_endpoint: unsafe extern "system" fn(
                    *mut std::ffi::c_void,
                    i32,
                    i32,
                    *mut *mut std::ffi::c_void,
                ) -> i32,
            }
            #[repr(C)]
            struct DeviceVtbl {
                query_interface: usize,
                add_ref: usize,
                release: usize,
                activate: usize,
                open_property_store: usize,
                get_id: unsafe extern "system" fn(*mut std::ffi::c_void, *mut *mut u16) -> i32,
            }
            let mut device: IMMDevice = std::ptr::null_mut();
            let ev = *(enumerator as *const *const EnumeratorVtbl);
            // EDataFlow::eCapture = 1, ERole::eConsole = 0.
            if ((*ev).get_default_audio_endpoint)(enumerator, 1, 0, &mut device) < 0 {
                return None;
            }
            let mut id_ptr: *mut u16 = std::ptr::null_mut();
            let dv = *(device as *const *const DeviceVtbl);
            if ((*dv).get_id)(device, &mut id_ptr) < 0 || id_ptr.is_null() {
                return None;
            }
            let mut len = 0;
            while *id_ptr.add(len) != 0 {
                len += 1;
            }
            let id = String::from_utf16_lossy(std::slice::from_raw_parts(id_ptr, len));
            CoTaskMemFree(id_ptr as *mut std::ffi::c_void);
            Some(id)
        }
    }

    /// A snapshot of the clipboard's memory-backed formats,
    /// taken before a paste delivery replaces them, so the user's
    /// clipboard can be handed back afterwards (defect pass F4).
    /// Formats whose data is not a memory block (bitmaps, palettes,
    /// owner-display) cannot be byte-copied; a paste replaces them
    /// just as it did before snapshots existed.
    pub struct ClipboardSnapshot {
        formats: Vec<(u32, Option<Vec<u8>>)>,
    }

    pub fn clipboard_sequence() -> u32 {
        unsafe { GetClipboardSequenceNumber() }
    }

    pub fn snapshot_clipboard() -> Option<ClipboardSnapshot> {
        unsafe {
            if OpenClipboard(0) == 0 {
                return None;
            }
            let mut formats = Vec::new();
            let mut fmt = EnumClipboardFormats(0);
            while fmt != 0 {
                let h = GetClipboardData(fmt);
                if h == 0 {
                    // Delayed-rendered format: keep the registration.
                    formats.push((fmt, None));
                } else {
                    let mem = h as *mut std::ffi::c_void;
                    let p = GlobalLock(mem);
                    if !p.is_null() {
                        let size = GlobalSize(mem);
                        let bytes = std::slice::from_raw_parts(p as *const u8, size).to_vec();
                        GlobalUnlock(mem);
                        formats.push((fmt, Some(bytes)));
                    }
                }
                fmt = EnumClipboardFormats(fmt);
            }
            CloseClipboard();
            Some(ClipboardSnapshot { formats })
        }
    }

    pub fn restore_clipboard(snap: &ClipboardSnapshot) -> bool {
        unsafe {
            if OpenClipboard(0) == 0 {
                return false;
            }
            EmptyClipboard();
            let mut ok = true;
            for (fmt, data) in &snap.formats {
                match data {
                    None => {
                        if SetClipboardData(*fmt, 0) == 0 {
                            ok = false;
                        }
                    }
                    Some(bytes) => {
                        let h = GlobalAlloc(GMEM_MOVEABLE, bytes.len().max(1));
                        if h.is_null() {
                            ok = false;
                            continue;
                        }
                        let p = GlobalLock(h) as *mut u8;
                        if p.is_null() {
                            ok = false;
                            continue;
                        }
                        std::ptr::copy_nonoverlapping(bytes.as_ptr(), p, bytes.len());
                        GlobalUnlock(h);
                        if SetClipboardData(*fmt, h as isize) == 0 {
                            ok = false;
                        }
                    }
                }
            }
            CloseClipboard();
            ok
        }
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

    fn send_key(vk: u16, up: bool) {
        let input = INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: vk,
                    wScan: 0,
                    dwFlags: if up { KEYEVENTF_KEYUP } else { 0 },
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        };
        unsafe {
            SendInput(1, &input, std::mem::size_of::<INPUT>() as i32);
        }
    }

    pub fn paste_ctrl_v() {
        send_key(VK_CONTROL as u16, false);
        send_key(VK_V as u16, false);
        send_key(VK_V as u16, true);
        send_key(VK_CONTROL as u16, true);
    }

    pub fn type_unicode(text: &str) -> usize {
        let mut inputs: Vec<INPUT> = Vec::new();
        for unit in text.encode_utf16() {
            for flags in [KEYEVENTF_UNICODE, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP] {
                inputs.push(INPUT {
                    r#type: INPUT_KEYBOARD,
                    Anonymous: INPUT_0 {
                        ki: KEYBDINPUT {
                            wVk: 0,
                            wScan: unit,
                            dwFlags: flags,
                            time: 0,
                            dwExtraInfo: 0,
                        },
                    },
                });
            }
        }
        let mut sent = 0;
        unsafe {
            for chunk in inputs.chunks(64) {
                sent += SendInput(
                    chunk.len() as u32,
                    chunk.as_ptr(),
                    std::mem::size_of::<INPUT>() as i32,
                ) as usize;
            }
        }
        sent
    }

    pub fn module_handle() -> windows_sys::Win32::Foundation::HMODULE {
        unsafe { GetModuleHandleW(std::ptr::null()) }
    }
    pub use windows_sys::Win32::System::Console::{AttachConsole, ATTACH_PARENT_PROCESS};
}

/// Deliver text per the configured mode. Returns the outcome class:
/// "paste" | "clipboard" | "type" | "failed".
fn deliver(text: &str, cfg: &Config) -> &'static str {
    if std::env::var("PELLIN_TEST_NO_DELIVER").is_ok() {
        log_line("delivery skipped (PELLIN_TEST_NO_DELIVER)");
        return "paste";
    }
    #[cfg(windows)]
    {
        match cfg.delivery.as_str() {
            "clipboard" => {
                if win::set_clipboard_utf16(text) {
                    "clipboard"
                } else {
                    "failed"
                }
            }
            "type" => {
                if win::type_unicode(text) > 0 {
                    "type"
                } else {
                    "failed"
                }
            }
            _ => {
                // Clipboard first (the words are safe there), then
                // paste — and hand the user's clipboard back once
                // the paste has landed (F4): restore the snapshot
                // ~450 ms later, only if nobody else has touched
                // the clipboard in the meantime.
                let snap = win::snapshot_clipboard();
                if win::set_clipboard_utf16(text) {
                    std::thread::sleep(std::time::Duration::from_millis(30));
                    win::paste_ctrl_v();
                    if let Some(snap) = snap {
                        let seq = win::clipboard_sequence();
                        std::thread::spawn(move || {
                            std::thread::sleep(std::time::Duration::from_millis(450));
                            if win::clipboard_sequence() == seq {
                                win::restore_clipboard(&snap);
                            }
                        });
                    }
                    "paste"
                } else {
                    log_line("clipboard failed; falling back to typing");
                    if win::type_unicode(text) > 0 {
                        "type"
                    } else {
                        "failed"
                    }
                }
            }
        }
    }
    #[cfg(not(windows))]
    {
        let _ = (text, cfg);
        "paste"
    }
}

// ------------------------------------------------------------------ resident engine

#[cfg(windows)]
mod engine_app {
    use super::*;
    use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
    use windows_sys::Win32::System::Registry::*;
    use windows_sys::Win32::System::Threading::GetCurrentProcessId;
    use windows_sys::Win32::UI::WindowsAndMessaging::*;

    const WM_APP_PTT_DOWN: u32 = 0x8000 + 1;
    const WM_APP_PTT_UP: u32 = 0x8000 + 2;
    const WM_APP_HF_STOP: u32 = 0x8000 + 3;
    const WM_APP_CANCEL: u32 = 0x8000 + 4;
    const WM_APP_RETRY: u32 = 0x8000 + 5;
    /// Alt+D hands-free toggle key (Job 2 phase 2, F2).
    const WM_APP_HF_TOGGLE: u32 = 0x8000 + 6;
    /// Alt+V paste-last global key (Job 2 phase 2, F4).
    const WM_APP_PASTE_LAST: u32 = 0x8000 + 7;
    /// Alt+C copy-last global key (Job 2 phase 2, F4).
    const WM_APP_COPY_LAST: u32 = 0x8000 + 8;
    const TIMER_ID: usize = 1;

    /// Per-take capture-health tracking (desktop port device
    /// doctrine): when the take began, where the capture head
    /// was, and when it last moved.
    struct HealthTrack {
        start: Instant,
        head0: u64,
        last_head: u64,
        last_advance: Instant,
    }

    pub struct App {
        pub cfg: RwLock<Config>,
        pub state: Mutex<EngineState>,
        pub recognizer: Mutex<Option<Recognizer>>,
        pub bias_loaded: Mutex<bool>,
        pub in_take: AtomicBool,
        pub handsfree: AtomicBool,
        pub ptt_active: AtomicBool,
        /// Queued initiation (initfix round, Nov 27, 2026): a
        /// take-start intent that arrived while the previous
        /// take was finishing, held in the pure decision of
        /// pellin_common::initqueue until a tick finds the
        /// engine ready.
        pub init_queue: Mutex<pellin_common::initqueue::InitQueue>,
        /// Held flags for the press-edge-only chords (Alt+D
        /// toggle, Alt+V, Alt+C): set on keydown, cleared on
        /// keyup, so auto-repeat never re-fires them.
        pub hf_held: AtomicBool,
        pub paste_held: AtomicBool,
        pub copy_held: AtomicBool,
        /// Hands-free silence auto-stop tracker (Job 2 phase 2,
        /// F3); reset at every take start.
        pub silence_stop: Mutex<pellin_common::silence::SilenceStop>,
        /// Hash of the pack toggle + pack file + scores file as
        /// last loaded; watch_files reloads when it moves.
        pub pack_hash: Mutex<u64>,
        pub swallow_up: AtomicBool,
        /// Entry A failure keyboard contract: true while the
        /// failure capsule still holds Enter/Esc (armed at
        /// fail(), released by any other key — see failkeys).
        pub fail_armed: AtomicBool,
        /// The vk whose keydown the hook swallowed, so its
        /// keyup is swallowed too (0 = none).
        pub swallowed_vk: AtomicU32,
        pub take_start_abs: AtomicU64,
        pub take_id: Mutex<Option<String>>,
        pub failed_take: Mutex<Option<String>>,
        pub delivered_at: Mutex<Option<Instant>>,
        take_health: Mutex<Option<HealthTrack>>,
        take_device: Mutex<Option<(String, String)>>,
        pub down_at_ms: AtomicU64,
        pub last_up_ms: AtomicU64,
        pub last_tap_ms: AtomicU64,
        pub cfg_mtime: Mutex<Option<std::time::SystemTime>>,
        pub corr_hash: Mutex<u64>,
        pub tick: AtomicU64,
    }

    pub static APP: OnceLock<App> = OnceLock::new();
    static HWND_PTR: AtomicU64 = AtomicU64::new(0);

    pub fn app() -> &'static App {
        APP.get().expect("app initialized")
    }

    fn hwnd() -> HWND {
        HWND_PTR.load(Ordering::SeqCst) as HWND
    }

    fn post(msg: u32) {
        let h = hwnd();
        if h != 0 {
            unsafe {
                PostMessageW(h, msg, 0, 0);
            }
        }
    }

    fn now_ms() -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }

    fn hash_bytes(b: &[u8]) -> u64 {
        let mut h = 0xcbf29ce484222325u64;
        for &x in b {
            h ^= x as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        h
    }

    impl App {
        fn publish(&self) {
            let mut st = self.state.lock().unwrap().clone();
            st.ts = now_unix();
            st.pid = unsafe { GetCurrentProcessId() };
            let _ = write_state(&exe_dir(), &st);
        }

        fn set_phase(&self, phase: &str) {
            {
                let mut st = self.state.lock().unwrap();
                st.phase = phase.to_string();
                if phase != "failed" {
                    st.failure_kind = None;
                    st.failure_line = None;
                    self.fail_armed.store(false, Ordering::SeqCst);
                }
                if phase != "working" {
                    st.progress = 0.0;
                }
                if phase != "listening" {
                    st.level = 0.0;
                }
                st.handsfree = self.handsfree.load(Ordering::SeqCst);
            }
            self.publish();
        }

        fn fail(&self, kind: &str, line: &str, take_id: &str) {
            self.fail_armed.store(true, Ordering::SeqCst);
            {
                let mut st = self.state.lock().unwrap();
                st.phase = "failed".to_string();
                st.failure_kind = Some(kind.to_string());
                st.failure_line = Some(line.to_string());
                st.take_id = Some(take_id.to_string());
            }
            *self.failed_take.lock().unwrap() = Some(take_id.to_string());
            self.publish();
        }
    }

    // ------------------------------------------------------------ takes

    /// The device name a new capture should open right now:
    /// the configured microphone when one is set (present or
    /// not — presence is start_capture's problem, and a missing
    /// configured device must surface, never substitute), else
    /// the system default.
    fn desired_device_name(cfg: &Config) -> Option<String> {
        use cpal::traits::{DeviceTrait, HostTrait};
        if let Some(name) = &cfg.mic_name {
            return Some(name.clone());
        }
        let host = cpal::default_host();
        host.default_input_device().and_then(|d| d.name().ok())
    }

    /// If the device a new take should use differs from the one
    /// the running capture holds (the user switched microphones,
    /// or the default changed), reopen capture on the right
    /// device. The old stream is retired: its callback drops
    /// samples from here on, so its ring stops growing.
    fn refresh_capture_device(cfg: &Config, force: bool) {
        let Some(cap) = capture() else { return };
        if cap.test_audio.is_some() {
            return;
        }
        let Some(want) = desired_device_name(cfg) else {
            return;
        };
        // Reopen when the device changed, when the running
        // stream has died under us (its error callback fired),
        // or when the caller forces recovery after an abort: a
        // dead stream is never inherited by the next take.
        let died = cap.stream_error.load(Ordering::SeqCst);
        if !force && !died && want == cap.device_name {
            return;
        }
        match start_capture(cfg) {
            Ok(new_cap) => {
                cap.retired.store(true, Ordering::SeqCst);
                log_line(&format!(
                    "capture reopened: {} -> {}",
                    cap.device_name, new_cap.device_name
                ));
            }
            Err(e) => log_line(&format!("capture reopen failed: {e}")),
        }
    }

    /// Capture-health abort: the take's microphone delivered
    /// nothing, or died mid-take. Ends the take at once with a
    /// loud failure and a stored record; the partial audio is
    /// kept and can be re-decoded from Past dictations.
    fn abort_take_capture(no_audio: bool) {
        let a = app();
        if !a.in_take.swap(false, Ordering::SeqCst) {
            return;
        }
        let id = a.take_id.lock().unwrap().clone().unwrap_or_default();
        let (device_name, endpoint_id) = capture()
            .map(|c| (c.device_name.clone(), c.endpoint_id.clone()))
            .unwrap_or_default();
        let samples = capture()
            .map(|cap| {
                let from = a.take_start_abs.load(Ordering::SeqCst);
                cap.snapshot(from, cap.head())
            })
            .unwrap_or_default();
        // The failure names the device (owner doctrine): a
        // no-audio take surfaces with the microphone identified.
        let short: String = device_name.chars().take(28).collect();
        let line = if no_audio {
            format!("No sound from {short}. It\u{2019}s saved.")
        } else {
            format!("{short} stopped. It\u{2019}s saved.")
        };
        a.handsfree.store(false, Ordering::SeqCst);
        let dir = exe_dir();
        let audio_name = format!("{id}.wav");
        let has_audio = !samples.is_empty();
        if has_audio {
            let _ = write_wav_i16(&audio_inbox_dir(&dir).join(&audio_name), &samples);
        }
        let _ = std::fs::remove_file(dir.join("audio-inbox").join(format!("{id}.inflight")));
        let rec = TakeRecord {
            id: id.clone(),
            ts: now_unix(),
            audio_file: if has_audio { audio_name } else { String::new() },
            audio_deleted: !has_audio,
            transcript: String::new(),
            words: 0,
            speech_s: 0.0,
            density: 0.0,
            plausible: false,
            rescued: false,
            outcome: "failed_mic".to_string(),
            duration_s: samples.len() as f64 / 16_000.0,
            device: device_name,
            endpoint: endpoint_id,
        };
        store_record(&dir, &rec, false);
        a.fail("mic", &line, &id);
        log_line(&format!("take {id} aborted: {line}"));
        // Recover the stream now, so the next take never
        // inherits the dead one.
        let cfg = a.cfg.read().unwrap().clone();
        refresh_capture_device(&cfg, true);
    }

    fn begin_take(handsfree: bool) {
        let a = app();
        // Failure takeover (Entry A): a fresh hold while a failure
        // shows dismisses the failure and starts the new take.
        if a.state.lock().unwrap().phase == "failed" {
            *a.failed_take.lock().unwrap() = None;
            a.set_phase("ready");
        }
        let phase = a.state.lock().unwrap().phase.clone();
        if phase != "ready" || a.in_take.load(Ordering::SeqCst) {
            log_line(&format!("initiation ignored: phase={phase}"));
            return;
        }
        let cfg = a.cfg.read().unwrap().clone();
        refresh_capture_device(&cfg, false);
        // Configured-microphone doctrine (ledger G3): if the
        // user picked a microphone and the live capture is not
        // on it — the mic is missing, or capture never opened —
        // the take surfaces by name and records NOTHING from any
        // other device. A hold must never silently record from
        // the wrong microphone, and never silently vanish either.
        let missing_mic: Option<String> = match &cfg.mic_name {
            Some(name) => match capture() {
                Some(cap) if cap.test_audio.is_some() => None,
                Some(cap) if cap.device_name == *name => None,
                _ => Some(name.clone()),
            },
            None => None,
        };
        if let Some(name) = missing_mic {
            let id = format!("take-{}", now_unix());
            let short: String = name.chars().take(28).collect();
            let line = format!("{short} isn\u{2019}t connected.");
            let dir = exe_dir();
            let rec = TakeRecord {
                id: id.clone(),
                ts: now_unix(),
                audio_file: String::new(),
                audio_deleted: true,
                transcript: String::new(),
                words: 0,
                speech_s: 0.0,
                density: 0.0,
                plausible: false,
                rescued: false,
                outcome: "failed_mic".to_string(),
                duration_s: 0.0,
                device: name.clone(),
                endpoint: String::new(),
            };
            store_record(&dir, &rec, false);
            a.fail("mic", &line, &id);
            log_line(&format!("take {id} refused: {line}"));
            return;
        }
        let Some(cap) = capture() else {
            log_line("initiation ignored: no capture");
            return;
        };
        let rate = cap.rate as u64;
        let head = cap.head();
        let start = head.saturating_sub(rate / 2); // 500 ms pre-roll
        a.take_start_abs.store(start, Ordering::SeqCst);
        let id = format!("take-{}", now_unix());
        // In-flight marker: if the engine dies mid-take, startup
        // recovery turns the partial WAV into an interrupted record.
        let marker = audio_inbox_dir(&exe_dir()).join(format!("{id}.inflight"));
        let _ = std::fs::write(&marker, id.as_bytes());
        *a.take_id.lock().unwrap() = Some(id);
        a.handsfree.store(handsfree, Ordering::SeqCst);
        a.in_take.store(true, Ordering::SeqCst);
        *a.take_health.lock().unwrap() = Some(HealthTrack {
            start: Instant::now(),
            head0: head,
            last_head: head,
            last_advance: Instant::now(),
        });
        *a.silence_stop.lock().unwrap() =
            pellin_common::silence::SilenceStop::new(cfg.handsfree_silence_stop_s);
        *a.take_device.lock().unwrap() = Some((cap.device_name.clone(), cap.endpoint_id.clone()));
        a.set_phase("listening");
        log_line(&format!(
            "take started ({})",
            if handsfree { "hands-free" } else { "hold" }
        ));
    }

    fn finish_take() {
        let a = app();
        if !a.in_take.swap(false, Ordering::SeqCst) {
            return;
        }
        let Some(cap) = capture() else { return };
        let from = a.take_start_abs.load(Ordering::SeqCst);
        let samples = cap.snapshot(from, cap.head());
        let id = a.take_id.lock().unwrap().clone().unwrap_or_default();
        a.handsfree.store(false, Ordering::SeqCst);
        a.set_phase("working");
        std::thread::spawn(move || {
            complete_take(id, samples, false);
        });
    }

    fn cancel_take() {
        let a = app();
        if !a.in_take.swap(false, Ordering::SeqCst) {
            return;
        }
        let id = a.take_id.lock().unwrap().clone().unwrap_or_default();
        let _ = std::fs::remove_file(exe_dir().join("audio-inbox").join(format!("{id}.inflight")));
        let _ = std::fs::remove_file(exe_dir().join("audio-inbox").join(format!("{id}.wav")));
        a.handsfree.store(false, Ordering::SeqCst);
        a.set_phase("ready");
        log_line("take cancelled");
    }

    /// Shared completion: pipeline → record → deliver → state.
    /// `is_retry` re-runs against a stored take instead of live audio.
    fn complete_take(id: String, samples: Vec<i16>, is_retry: bool) {
        let a = app();
        // Working-phase priority lift (Proposal 1): engaged for
        // the whole completion — pipeline, record, deliver — and
        // restored by the guard's Drop on every exit path below
        // (discard, model-missing fail, guard fail, delivered).
        let _working_lift = priority::engage(&id);
        let dir = exe_dir();
        if samples.len() < 1600 {
            let _ = std::fs::remove_file(dir.join("audio-inbox").join(format!("{id}.inflight")));
            // A discarded tap must not arm the double-tap gesture.
            a.last_tap_ms.store(0, Ordering::SeqCst);
            a.set_phase("ready");
            log_line("take too short; discarded");
            return;
        }
        // Save the raw audio first: whatever happens next, the take
        // exists and can be re-decoded, never re-spoken.
        let audio_name = format!("{id}.wav");
        let _ = write_wav_i16(&audio_inbox_dir(&dir).join(&audio_name), &samples);
        let progress = |p: f32| {
            let mut st = a.state.lock().unwrap();
            st.progress = p;
            drop(st);
            a.publish();
        };
        let result = {
            let guard_rec = a.recognizer.lock().unwrap();
            let Some(rec) = guard_rec.as_ref() else {
                a.fail("model", "Pellin isn't ready yet", &id);
                return;
            };
            if is_retry {
                retry_pipeline(rec, &samples, &progress)
            } else {
                run_pipeline(rec, &samples, &progress)
            }
        };
        let (device, endpoint) = a.take_device.lock().unwrap().take().unwrap_or_default();
        let mut rec = TakeRecord {
            id: id.clone(),
            ts: now_unix(),
            audio_file: audio_name,
            audio_deleted: false,
            transcript: result.text.clone(),
            words: result.words,
            speech_s: result.speech_s,
            density: result.density,
            plausible: result.plausible,
            rescued: result.rescued,
            outcome: String::new(),
            duration_s: result.audio_s,
            device,
            endpoint,
        };
        let _ = std::fs::remove_file(dir.join("audio-inbox").join(format!("{id}.inflight")));
        if result.text.is_empty() {
            rec.outcome = "failed_empty".to_string();
            store_record(&dir, &rec, is_retry);
            a.fail("empty", "Nothing heard. It\u{2019}s saved.", &id);
        } else if !result.plausible {
            rec.outcome = "failed_guard".to_string();
            store_record(&dir, &rec, is_retry);
            a.fail("guard", "Not delivered. It\u{2019}s saved.", &id);
        } else {
            let cfg = a.cfg.read().unwrap().clone();
            match deliver(&result.text, &cfg) {
                "failed" => {
                    rec.outcome = "failed_paste".to_string();
                    store_record(&dir, &rec, is_retry);
                    a.fail(
                        "paste",
                        "Couldn't paste — your words are in Past dictations",
                        &id,
                    );
                }
                _ => {
                    rec.outcome = "delivered".to_string();
                    store_record(&dir, &rec, is_retry);
                    *a.delivered_at.lock().unwrap() = Some(Instant::now());
                    a.set_phase("delivered");
                }
            }
        }
        log_line(&format!(
            "take {id} done: outcome={} words={} decode={:.2}s overhead={:.3}s",
            rec.outcome, rec.words, result.decode_s, result.overhead_s
        ));
    }

    fn store_record(dir: &Path, rec: &TakeRecord, is_update: bool) {
        if is_update {
            let _ = update_take(dir, rec);
        } else {
            let _ = append_take(dir, rec);
        }
    }

    /// Retry decode (the failure capsule's Enter): the primary plus
    /// the rescue candidate, rescue rule picks.
    fn retry_pipeline(rec: &Recognizer, raw: &[i16], progress: &dyn Fn(f32)) -> PipelineResult {
        let wall = Instant::now();
        let feats = guard::speech_features(raw);
        let speech_s = feats.speech_s;
        let audio_s = raw.len() as f64 / 16_000.0;
        let prepped = prep_for(rec, raw);
        let (primary, d1) = decode_prepared(rec, &prepped, progress);
        let alt_buf = pad_for(rec, raw);
        let (alt_text, d2) = decode_prepared(rec, &alt_buf, progress);
        let outcome = guard::guard_rescue_scored(&primary, &[&alt_text], speech_s, feats.peak_rms);
        let text = outcome.text.to_string();
        let words = text.split_whitespace().count();
        let decode_s = d1 + d2;
        PipelineResult {
            density: guard::word_density(words, speech_s),
            text,
            words,
            speech_s,
            plausible: outcome.plausible,
            rescued: outcome.rescued,
            decode_s,
            overhead_s: (wall.elapsed().as_secs_f64() - decode_s).max(0.0),
            audio_s,
        }
    }

    fn retry_take(take_id: &str) {
        let a = app();
        let phase = a.state.lock().unwrap().phase.clone();
        if phase != "ready" && phase != "failed" {
            return;
        }
        let dir = exe_dir();
        let Some(rec) = read_takes(&dir).into_iter().find(|r| r.id == take_id) else {
            return;
        };
        if rec.audio_deleted || rec.audio_file.is_empty() {
            return;
        }
        let wav = dir.join("audio-inbox").join(&rec.audio_file);
        let wav = if wav.exists() {
            wav
        } else {
            dir.join("takes").join(&rec.audio_file)
        };
        let Ok(samples) = read_wav_i16(&wav) else {
            return;
        };
        a.set_phase("working");
        *a.take_device.lock().unwrap() = Some((rec.device.clone(), rec.endpoint.clone()));
        let id = rec.id.clone();
        std::thread::spawn(move || complete_take(id, samples, true));
    }

    fn repaste(take_id: Option<&str>) {
        let a = app();
        if a.state.lock().unwrap().phase != "ready" {
            return;
        }
        let dir = exe_dir();
        let takes = read_takes(&dir);
        let rec = match take_id {
            Some(id) => takes.iter().find(|r| r.id == id),
            None => last_delivered(&takes),
        };
        if let Some(rec) = rec {
            if !rec.transcript.is_empty() {
                let cfg = a.cfg.read().unwrap().clone();
                deliver(&rec.transcript, &cfg);
                log_line(&format!("re-pasted take {}", rec.id));
            }
        }
    }

    /// Copy-last (Alt+C, Job 2 phase 2, F4): the newest
    /// delivered take's text goes onto the clipboard and STAYS
    /// there — no paste, no snapshot/restore; putting the words
    /// on the clipboard is the whole act. Same ready-phase gate
    /// and same target selection as repaste.
    fn copy_last() {
        let a = app();
        if a.state.lock().unwrap().phase != "ready" {
            return;
        }
        let dir = exe_dir();
        let takes = read_takes(&dir);
        if let Some(rec) = last_delivered(&takes) {
            if !rec.transcript.is_empty() {
                if win::set_clipboard_utf16(&rec.transcript) {
                    log_line(&format!("copied take {} to the clipboard", rec.id));
                } else {
                    log_line(&format!(
                        "copy of take {} failed: the clipboard refused",
                        rec.id
                    ));
                }
            }
        }
    }

    // ------------------------------------------------------------ recognizer

    fn corrections_now() -> (String, Vec<u8>) {
        let path = exe_dir().join("corrections.txt");
        let bytes = std::fs::read(&path).unwrap_or_default();
        let text = String::from_utf8_lossy(&bytes).into_owned();
        (text, bytes)
    }

    /// The vocabulary pack's file name beside the engine
    /// (Job 3's deliverable; Job 2 phase 2 wires it in).
    const PACK_FILE: &str = "pack-ai-tech-2026.txt";
    /// The measured per-entry scores' file name beside the
    /// engine (Job 2 phase 2's efficacy pass writes it).
    const SCORES_FILE: &str = "hotword-scores.tsv";

    /// The pack's lines, when the pack is enabled and present.
    fn pack_lines(cfg: &Config) -> Vec<String> {
        if !cfg.ai_pack_enabled {
            return Vec::new();
        }
        std::fs::read_to_string(exe_dir().join(PACK_FILE))
            .map(|t| t.lines().map(str::to_string).collect())
            .unwrap_or_default()
    }

    /// The measured-score table, when present.
    fn score_table() -> Vec<(String, f64)> {
        std::fs::read_to_string(exe_dir().join(SCORES_FILE))
            .map(|t| parse_hotword_scores(&t))
            .unwrap_or_default()
    }

    /// Hash of everything `load_recognizer` consumes beyond
    /// corrections.txt — the selected engine, the pack toggle,
    /// the pack file, the scores file — so watch_files can
    /// respawn the load when any of it moves, over the same path
    /// a dictionary edit travels.
    fn pack_hash(cfg: &Config) -> u64 {
        let mut bytes = vec![cfg.ai_pack_enabled as u8];
        bytes.extend(selected_engine(cfg).config_id().as_bytes());
        if cfg.ai_pack_enabled {
            bytes.extend(std::fs::read(exe_dir().join(PACK_FILE)).unwrap_or_default());
        }
        bytes.extend(std::fs::read(exe_dir().join(SCORES_FILE)).unwrap_or_default());
        hash_bytes(&bytes)
    }

    fn load_recognizer() {
        let a = app();
        let cfg = a.cfg.read().unwrap().clone();
        let dir = exe_dir();
        let (corr_text, _) = corrections_now();
        let corrections = parse_corrections(&corr_text);
        let pack = pack_lines(&cfg);
        let scores = score_table();
        // The composed hotwords: personal lines (with measured
        // :score annotations where the efficacy pass earned
        // them) + the pack's lines, deduped. The biased/greedy
        // decision follows the composition — with the pack on
        // and an empty personal dictionary the engine runs beam
        // search on the pack alone, the configuration Job 3's
        // pack-alone corpus gate validated.
        let engine = selected_engine(&cfg);
        let content = compose_hotwords(&corrections, &pack, &scores);
        let biased = engine.supports_hotwords() && !content.trim().is_empty();
        let hotwords_path = dir.join("hotwords.txt");
        let rec = if biased {
            let _ = std::fs::write(&hotwords_path, &content);
            Recognizer::load_with_bias(
                &cfg.models_root(&dir),
                engine,
                cfg.threads.unwrap_or(4),
                &hotwords_path,
            )
        } else {
            Recognizer::load(&cfg.models_root(&dir), engine, cfg.threads.unwrap_or(4))
        };
        match rec {
            Ok(r) => {
                *a.recognizer.lock().unwrap() = Some(r);
                *a.bias_loaded.lock().unwrap() = biased;
                if a.state.lock().unwrap().phase == "loading" {
                    a.set_phase("ready");
                }
                log_line(&format!(
                    "recognizer loaded (threads {}, biased {}, hotwords {} lines: {} personal, {} pack, {} scored)",
                    cfg.threads.unwrap_or(4),
                    biased,
                    content.lines().count(),
                    corrections.len(),
                    pack.len(),
                    scores.len()
                ));
            }
            Err(e) => log_line(&format!("recognizer load failed: {e:?}")),
        }
    }

    /// First run only: measure the thread count on this device
    /// (study §6) using the bundled bench clip, then persist it.
    fn bench_threads_if_needed() {
        let a = app();
        if a.cfg.read().unwrap().threads.is_some() {
            return;
        }
        let dir = exe_dir();
        let bench_wav = dir.join("assets").join("bench.wav");
        let chosen = (|| -> Option<u32> {
            let samples = read_wav_i16(&bench_wav).ok()?;
            let prepped = prep::with_decode_padding(&samples, 16_000);
            let cfg = a.cfg.read().unwrap().clone();
            let mut best: Option<(u32, f64)> = None;
            for t in [2u32, 4, 6, 8] {
                let rec =
                    Recognizer::load(&cfg.models_root(&dir), selected_engine(&cfg), t).ok()?;
                let t0 = Instant::now();
                let _ = rec.decode_i16(&prepped);
                let dt = t0.elapsed().as_secs_f64();
                log_line(&format!("thread bench: {t} threads -> {dt:.2}s"));
                if best.map(|(_, b)| dt < b).unwrap_or(true) {
                    best = Some((t, dt));
                }
            }
            best.map(|(t, _)| t)
        })()
        .unwrap_or(4);
        let mut cfg = a.cfg.write().unwrap();
        cfg.threads = Some(chosen);
        let _ = cfg.save(&dir);
        log_line(&format!("threads measured on-device: {chosen}"));
    }

    // ------------------------------------------------------------ login entry

    fn ensure_login_entry(cfg: &Config) {
        unsafe {
            let sub = win::wide("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
            let mut key: HKEY = 0;
            if RegCreateKeyExW(
                HKEY_CURRENT_USER,
                sub.as_ptr(),
                0,
                std::ptr::null(),
                0,
                KEY_SET_VALUE | KEY_QUERY_VALUE,
                std::ptr::null(),
                &mut key,
                std::ptr::null_mut(),
            ) != 0
            {
                return;
            }
            let name = win::wide("Pellin");
            if cfg.start_at_login {
                let exe = std::env::current_exe()
                    .map(|p| format!("\"{}\"", p.to_string_lossy()))
                    .unwrap_or_default();
                let val = win::wide(&exe);
                RegSetValueExW(
                    key,
                    name.as_ptr(),
                    0,
                    REG_SZ,
                    val.as_ptr() as *const u8,
                    (val.len() * 2) as u32,
                );
            } else {
                RegDeleteValueW(key, name.as_ptr());
            }
            RegCloseKey(key);
        }
    }

    // ------------------------------------------------------------ hook + window

    unsafe extern "system" fn hook_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
        if code >= 0 {
            let a = app();
            let info = &*(lparam as *const win::KBDLLHOOKSTRUCT);
            let cfg_vk = a.cfg.read().unwrap().hotkey_vk();
            let hf_vk = a.cfg.read().unwrap().handsfree_vk();
            let alt_down = info.flags & LLKHF_ALTDOWN != 0;
            match wparam as u32 {
                WM_KEYDOWN | WM_SYSKEYDOWN => {
                    if info.vkCode == cfg_vk && alt_down {
                        post(WM_APP_PTT_DOWN);
                    } else if info.vkCode == hf_vk && alt_down && hf_vk != cfg_vk {
                        // Alt+D hands-free toggle (Job 2 phase 2,
                        // F2; design in job2/altd.md). Press-edge
                        // only: the held flag keeps auto-repeat
                        // from re-firing the toggle; the keyup
                        // branch below clears it and posts nothing.
                        // Like the PTT chord, it is never swallowed
                        // — Alt+D keeps its in-app meanings.
                        if !a.hf_held.swap(true, Ordering::SeqCst) {
                            post(WM_APP_HF_TOGGLE);
                        }
                    } else if info.vkCode == 0x56 && alt_down {
                        // Alt+V paste-last (Job 2 phase 2, F4;
                        // fixed letter, Joel's customized key).
                        if !a.paste_held.swap(true, Ordering::SeqCst) {
                            post(WM_APP_PASTE_LAST);
                        }
                    } else if info.vkCode == 0x43 && alt_down {
                        // Alt+C copy-last (Job 2 phase 2, F4;
                        // fixed letter, the old app's default).
                        if !a.copy_held.swap(true, Ordering::SeqCst) {
                            post(WM_APP_COPY_LAST);
                        }
                    } else if a.state.lock().unwrap().phase == "failed" {
                        // Failure keyboard contract (Entry A): only
                        // Enter and Esc are held, only until any
                        // other key is pressed; held keys are
                        // swallowed so they never reach the app
                        // underneath. Everything else passes.
                        let key = match info.vkCode {
                            0x0D => pellin_common::failkeys::Key::Enter,
                            0x1B => pellin_common::failkeys::Key::Esc,
                            _ => pellin_common::failkeys::Key::Other,
                        };
                        let (action, armed) = pellin_common::failkeys::on_key(
                            a.fail_armed.load(Ordering::SeqCst),
                            key,
                        );
                        a.fail_armed.store(armed, Ordering::SeqCst);
                        match action {
                            pellin_common::failkeys::Action::Retry => {
                                a.swallowed_vk.store(info.vkCode, Ordering::SeqCst);
                                post(WM_APP_RETRY);
                                return 1;
                            }
                            pellin_common::failkeys::Action::Dismiss => {
                                a.swallowed_vk.store(info.vkCode, Ordering::SeqCst);
                                post(WM_APP_CANCEL);
                                return 1;
                            }
                            pellin_common::failkeys::Action::Pass => {}
                        }
                    } else if info.vkCode == 0x1B {
                        // VK_ESCAPE
                        post(WM_APP_CANCEL);
                    } else if info.vkCode == 0x0D {
                        // VK_RETURN
                        post(WM_APP_RETRY);
                    }
                }
                WM_KEYUP | WM_SYSKEYUP => {
                    // The keyup paired with a swallowed keydown is
                    // swallowed too.
                    if info.vkCode != 0 && info.vkCode == a.swallowed_vk.load(Ordering::SeqCst) {
                        a.swallowed_vk.store(0, Ordering::SeqCst);
                        return 1;
                    }
                    // The press-edge chords' held flags clear on
                    // keyup; a keyup posts nothing (altd design).
                    if info.vkCode == hf_vk {
                        a.hf_held.store(false, Ordering::SeqCst);
                    }
                    if info.vkCode == 0x56 {
                        a.paste_held.store(false, Ordering::SeqCst);
                    }
                    if info.vkCode == 0x43 {
                        a.copy_held.store(false, Ordering::SeqCst);
                    }
                    if info.vkCode == cfg_vk {
                        post(WM_APP_PTT_UP);
                    }
                }
                _ => {}
            }
        }
        CallNextHookEx(0, code, wparam, lparam)
    }

    unsafe extern "system" fn wnd_proc(
        h: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        let a = app();
        match msg {
            WM_APP_PTT_DOWN => {
                if a.ptt_active.swap(true, Ordering::SeqCst) {
                    return 0; // key repeat
                }
                if a.in_take.load(Ordering::SeqCst) && a.handsfree.load(Ordering::SeqCst) {
                    a.swallow_up.store(true, Ordering::SeqCst);
                    finish_take();
                    return 0;
                }
                if !a.in_take.load(Ordering::SeqCst) {
                    let now = now_ms();
                    a.down_at_ms.store(now, Ordering::SeqCst);
                    // Queued initiation (initfix): a press that
                    // lands while the previous take is finishing
                    // (working / delivered) is queued, not
                    // dropped — the tick fires it at ready if
                    // the key is still held. See initqueue.
                    let phase = a.state.lock().unwrap().phase.clone();
                    let decision = {
                        a.init_queue
                            .lock()
                            .unwrap()
                            .arrive(&phase, pellin_common::initqueue::IntentKind::Ptt)
                    };
                    match decision {
                        pellin_common::initqueue::Arrive::Queued { replaced } => {
                            log_line(&format!(
                                "initiation queued: phase={phase} kind=ptt{}",
                                match replaced {
                                    Some(k) => format!(" (replaced {})", k.label()),
                                    None => String::new(),
                                }
                            ));
                        }
                        _ => {
                            let since_up = now.saturating_sub(a.last_up_ms.load(Ordering::SeqCst));
                            let last_tap = a.last_tap_ms.load(Ordering::SeqCst);
                            let double_tap = since_up < 400 && last_tap > 0 && last_tap < 300;
                            begin_take(double_tap);
                        }
                    }
                }
                0
            }
            WM_APP_PTT_UP => {
                if !a.ptt_active.swap(false, Ordering::SeqCst) {
                    return 0;
                }
                if a.swallow_up.swap(false, Ordering::SeqCst) {
                    return 0;
                }
                if a.in_take.load(Ordering::SeqCst) && !a.handsfree.load(Ordering::SeqCst) {
                    let dur = now_ms().saturating_sub(a.down_at_ms.load(Ordering::SeqCst));
                    a.last_tap_ms.store(dur, Ordering::SeqCst);
                    a.last_up_ms.store(now_ms(), Ordering::SeqCst);
                    finish_take();
                }
                0
            }
            WM_APP_HF_STOP => {
                if a.in_take.load(Ordering::SeqCst) && a.handsfree.load(Ordering::SeqCst) {
                    finish_take();
                }
                0
            }
            WM_APP_HF_TOGGLE => {
                // The decision is pure (pellin_common::handsfree)
                // and, per the altd design, touches none of the
                // PTT tap bookkeeping: a toggle start neither arms
                // nor consumes the double-tap gesture, and a hold
                // take is never hijacked.
                match pellin_common::handsfree::toggle_action(
                    a.in_take.load(Ordering::SeqCst),
                    a.handsfree.load(Ordering::SeqCst),
                ) {
                    pellin_common::handsfree::ToggleAction::Start => {
                        let phase = a.state.lock().unwrap().phase.clone();
                        let decision = {
                            a.init_queue
                                .lock()
                                .unwrap()
                                .arrive(&phase, pellin_common::initqueue::IntentKind::HandsFree)
                        };
                        match decision {
                            pellin_common::initqueue::Arrive::Queued { replaced } => {
                                log_line(&format!(
                                    "initiation queued: phase={phase} kind=handsfree{}",
                                    match replaced {
                                        Some(k) => format!(" (replaced {})", k.label()),
                                        None => String::new(),
                                    }
                                ));
                            }
                            _ => begin_take(true),
                        }
                    }
                    pellin_common::handsfree::ToggleAction::Stop => finish_take(),
                    pellin_common::handsfree::ToggleAction::Ignore => {}
                }
                0
            }
            WM_APP_PASTE_LAST => {
                repaste(None);
                0
            }
            WM_APP_COPY_LAST => {
                copy_last();
                0
            }
            WM_APP_CANCEL => {
                let phase = a.state.lock().unwrap().phase.clone();
                if a.in_take.load(Ordering::SeqCst) {
                    cancel_take();
                } else if phase == "failed" {
                    *a.failed_take.lock().unwrap() = None;
                    a.set_phase("ready");
                }
                0
            }
            WM_APP_RETRY => {
                if a.state.lock().unwrap().phase == "failed" {
                    if let Some(id) = a.failed_take.lock().unwrap().clone() {
                        retry_take(&id);
                    }
                }
                0
            }
            WM_TIMER => {
                on_tick();
                0
            }
            WM_DESTROY => {
                KillTimer(h, TIMER_ID);
                PostQuitMessage(0);
                0
            }
            _ => DefWindowProcW(h, msg, wparam, lparam),
        }
    }

    fn on_tick() {
        let a = app();
        let tick = a.tick.fetch_add(1, Ordering::SeqCst);
        let phase = a.state.lock().unwrap().phase.clone();

        // State heartbeat / live level / delivered expiry.
        match phase.as_str() {
            "listening" => {
                if let Some(cap) = capture() {
                    let mut st = a.state.lock().unwrap();
                    st.level = cap.level();
                    drop(st);
                }
                a.publish();
                // Capture health: a take that hears nothing, or
                // whose microphone dies mid-take, fails loudly at
                // once instead of riding silently to an empty
                // verdict (desktop port device doctrine).
                if let Some(cap) = capture() {
                    if cap.test_audio.is_none() {
                        let v = {
                            let mut g = a.take_health.lock().unwrap();
                            match g.as_mut() {
                                Some(h) => {
                                    let head = cap.head();
                                    let now = Instant::now();
                                    if head != h.last_head {
                                        h.last_head = head;
                                        h.last_advance = now;
                                    }
                                    pellin_common::capturewatch::verdict(
                                        cap.stream_error.load(Ordering::SeqCst),
                                        h.start.elapsed().as_millis() as u64,
                                        head.saturating_sub(h.head0),
                                        cap.rate,
                                        h.last_advance.elapsed().as_millis() as u64,
                                    )
                                }
                                None => pellin_common::capturewatch::Verdict::Ok,
                            }
                        };
                        match v {
                            pellin_common::capturewatch::Verdict::NoAudio => {
                                abort_take_capture(true)
                            }
                            pellin_common::capturewatch::Verdict::Died => abort_take_capture(false),
                            pellin_common::capturewatch::Verdict::Ok => {}
                        }
                    }
                }
                // Hands-free silence auto-stop (Job 2 phase 2,
                // F3): a hands-free take that has heard only
                // silence for the configured limit ends itself —
                // finish, not cancel, so the words captured so
                // far decode and deliver exactly as if the user
                // had pressed the key. Hold takes never come
                // here (the tracker only runs hands-free).
                if a.handsfree.load(Ordering::SeqCst) {
                    let level = a.state.lock().unwrap().level;
                    let fire = a.silence_stop.lock().unwrap().observe(now_ms(), level);
                    if fire {
                        log_line(&format!(
                            "hands-free auto-stop: {} s of silence",
                            a.cfg.read().unwrap().handsfree_silence_stop_s
                        ));
                        finish_take();
                    }
                }
                // Partial flush every ~2 s: the in-flight take's
                // audio lands progressively, so an engine crash
                // leaves a recoverable take, not a hole.
                if tick % 20 == 0 {
                    if let (Some(cap), Some(id)) = (capture(), a.take_id.lock().unwrap().clone()) {
                        let from = a.take_start_abs.load(Ordering::SeqCst);
                        let samples = cap.snapshot(from, cap.head());
                        if samples.len() > 1600 {
                            let _ = write_wav_i16(
                                &audio_inbox_dir(&exe_dir()).join(format!("{id}.wav")),
                                &samples,
                            );
                        }
                    }
                }
            }
            "delivered" => {
                a.publish();
                let done = a
                    .delivered_at
                    .lock()
                    .unwrap()
                    .map(|t| t.elapsed().as_secs_f32() > 1.2)
                    .unwrap_or(false);
                if done {
                    *a.delivered_at.lock().unwrap() = None;
                    a.set_phase("ready");
                }
            }
            "working" | "failed" => a.publish(),
            _ => {
                if tick % 10 == 0 {
                    a.publish();
                }
            }
        }

        // Queued initiation (initfix): resolve the pending
        // intent against the phase as it stands now — fire it
        // if the engine is ready (a queued hold only while the
        // key is still held), drop it, logged, if its window
        // closed without a ready tick. Every outcome is logged:
        // after this round no initiation vanishes silently.
        {
            let phase_now = a.state.lock().unwrap().phase.clone();
            let outcome = {
                a.init_queue
                    .lock()
                    .unwrap()
                    .on_tick(&phase_now, a.ptt_active.load(Ordering::SeqCst))
            };
            match outcome {
                pellin_common::initqueue::Tick::StartPtt => {
                    log_line("queued initiation fired: kind=ptt");
                    begin_take(false);
                }
                pellin_common::initqueue::Tick::StartHandsFree => {
                    log_line("queued initiation fired: kind=handsfree");
                    begin_take(true);
                }
                pellin_common::initqueue::Tick::DropPttReleased => {
                    log_line("queued initiation dropped: key released before ready");
                }
                pellin_common::initqueue::Tick::DropStale(kind) => {
                    log_line(&format!(
                        "queued initiation dropped: phase={phase_now} kind={}",
                        kind.label()
                    ));
                }
                pellin_common::initqueue::Tick::None => {}
            }
        }

        // Ring compaction: keep 5 idle seconds behind the head.
        if !a.in_take.load(Ordering::SeqCst) {
            if let Some(cap) = capture() {
                cap.compact(5.0);
            }
        }

        // Every ~2 s: commands, config/corrections watch.
        if tick % 20 == 0 {
            for cmd in drain_commands(&exe_dir(), "commands") {
                handle_command(&cmd);
            }
            watch_files();
        }
    }

    fn handle_command(cmd: &Command) {
        let a = app();
        match cmd.kind.as_str() {
            "handsfree_start" => {
                if !a.in_take.load(Ordering::SeqCst) {
                    begin_take(true);
                }
            }
            "handsfree_stop" => post(WM_APP_HF_STOP),
            "dismiss_failure" => post(WM_APP_CANCEL),
            "retry" => {
                if let Some(id) = &cmd.take_id {
                    retry_take(id);
                }
            }
            "repaste" => repaste(cmd.take_id.as_deref()),
            "quit" => {
                log_line("quit command received");
                let h = hwnd();
                if h != 0 {
                    unsafe {
                        PostMessageW(h, WM_DESTROY, 0, 0);
                    }
                }
            }
            _ => {}
        }
    }

    fn watch_files() {
        let a = app();
        let dir = exe_dir();
        // Config: reload on mtime change.
        let cfg_path = dir.join("pellin-app.json");
        let mtime = std::fs::metadata(&cfg_path).and_then(|m| m.modified()).ok();
        let changed = {
            let mut slot = a.cfg_mtime.lock().unwrap();
            let changed = *slot != mtime;
            *slot = mtime;
            changed
        };
        if changed {
            let new_cfg = Config::load(&dir);
            ensure_login_entry(&new_cfg);
            *a.cfg.write().unwrap() = new_cfg;
            log_line("config reloaded");
        }
        // Corrections: on content change, reload the recognizer
        // between takes (D4 biasing engages/disengages here).
        let (_, bytes) = corrections_now();
        let h = hash_bytes(&bytes);
        let corr_changed = {
            let mut slot = a.corr_hash.lock().unwrap();
            let changed = *slot != h;
            *slot = h;
            changed
        };
        if corr_changed
            && !a.in_take.load(Ordering::SeqCst)
            && a.state.lock().unwrap().phase == "ready"
        {
            log_line("corrections changed; reloading recognizer");
            std::thread::spawn(load_recognizer);
        }
        // Pack toggle / pack file / scores file: the same reload
        // path, so flipping the pack in the config (or a fleet
        // update landing new measured scores) reaches the
        // recognizer between takes.
        let ph = pack_hash(&a.cfg.read().unwrap());
        let pack_changed = {
            let mut slot = a.pack_hash.lock().unwrap();
            let changed = *slot != ph;
            *slot = ph;
            changed
        };
        if pack_changed
            && !a.in_take.load(Ordering::SeqCst)
            && a.state.lock().unwrap().phase == "ready"
        {
            log_line("pack or scores changed; reloading recognizer");
            std::thread::spawn(load_recognizer);
        }
    }

    // ------------------------------------------------------------ startup

    fn recover_interrupted() {
        let dir = exe_dir();
        let takes = audio_inbox_dir(&dir);
        let Ok(entries) = std::fs::read_dir(&takes) else {
            return;
        };
        let known: Vec<String> = read_takes(&dir).into_iter().map(|r| r.id).collect();
        for e in entries.flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            if let Some(id) = name.strip_suffix(".inflight") {
                let id = id.to_string();
                let wav = takes.join(format!("{id}.wav"));
                if wav.exists() && !known.contains(&id) {
                    let samples = read_wav_i16(&wav).unwrap_or_default();
                    let _ = append_take(
                        &dir,
                        &TakeRecord {
                            id: id.clone(),
                            ts: now_unix(),
                            audio_file: format!("{id}.wav"),
                            audio_deleted: false,
                            transcript: String::new(),
                            words: 0,
                            speech_s: 0.0,
                            density: 0.0,
                            plausible: false,
                            rescued: false,
                            outcome: "interrupted".to_string(),
                            duration_s: samples.len() as f64 / 16_000.0,
                            device: String::new(),
                            endpoint: String::new(),
                        },
                    );
                    log_line(&format!("recovered interrupted take {id}"));
                }
                let _ = std::fs::remove_file(e.path());
            }
        }
    }

    pub fn run() -> i32 {
        let dir = exe_dir();
        let cfg = Config::load(&dir);
        let (_, corr_bytes) = corrections_now();
        let app_state = App {
            cfg: RwLock::new(cfg.clone()),
            state: Mutex::new(EngineState {
                phase: "loading".to_string(),
                pid: unsafe { GetCurrentProcessId() },
                ts: now_unix(),
                ..Default::default()
            }),
            recognizer: Mutex::new(None),
            bias_loaded: Mutex::new(false),
            in_take: AtomicBool::new(false),
            handsfree: AtomicBool::new(false),
            ptt_active: AtomicBool::new(false),
            init_queue: Mutex::new(pellin_common::initqueue::InitQueue::new()),
            hf_held: AtomicBool::new(false),
            paste_held: AtomicBool::new(false),
            copy_held: AtomicBool::new(false),
            silence_stop: Mutex::new(pellin_common::silence::SilenceStop::new(
                cfg.handsfree_silence_stop_s,
            )),
            pack_hash: Mutex::new(pack_hash(&cfg)),
            swallow_up: AtomicBool::new(false),
            fail_armed: AtomicBool::new(false),
            swallowed_vk: AtomicU32::new(0),
            take_start_abs: AtomicU64::new(0),
            take_id: Mutex::new(None),
            failed_take: Mutex::new(None),
            delivered_at: Mutex::new(None),
            take_health: Mutex::new(None),
            take_device: Mutex::new(None),
            down_at_ms: AtomicU64::new(0),
            last_up_ms: AtomicU64::new(0),
            last_tap_ms: AtomicU64::new(0),
            cfg_mtime: Mutex::new(
                std::fs::metadata(dir.join("pellin-app.json"))
                    .and_then(|m| m.modified())
                    .ok(),
            ),
            corr_hash: Mutex::new(hash_bytes(&corr_bytes)),
            tick: AtomicU64::new(0),
        };
        APP.set(app_state).ok();
        let a = app();
        a.publish();

        ensure_login_entry(&cfg);
        recover_interrupted();
        // Recordings are the companion's job (study SS4A): the engine
        // never sweeps, compresses, or ages audio.

        // Capture opens now (and never closes): the mic stays warm
        // and the pre-roll ring is always filling.
        match start_capture(&cfg) {
            Ok(_) => {}
            Err(e) => {
                log_line(&format!("capture open failed: {e}"));
                // Name the configured microphone when there is
                // one (ledger G3) — the generic line is only for
                // "no microphone at all."
                match &cfg.mic_name {
                    Some(name) => {
                        let short: String = name.chars().take(28).collect();
                        a.fail("mic", &format!("{short} isn\u{2019}t connected."), "");
                    }
                    None => a.fail("mic", "No microphone found", ""),
                }
            }
        }

        // Model load (and first-run thread bench) off the UI thread.
        std::thread::spawn(|| {
            bench_threads_if_needed();
            load_recognizer();
        });

        // Offer the companion its start (fire-and-forget; if it is
        // already running, its single-instance guard exits the new
        // one immediately). The engine never waits on it.
        let companion = dir.join("Pellin.exe");
        if companion.exists() {
            let _ = std::process::Command::new(&companion).spawn();
        }

        unsafe {
            let hinst = win::module_handle();
            let class_name = win::wide("PellinEngineWindow");
            let mut wc: WNDCLASSEXW = std::mem::zeroed();
            wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
            wc.lpfnWndProc = Some(wnd_proc);
            wc.hInstance = hinst;
            wc.lpszClassName = class_name.as_ptr();
            RegisterClassExW(&wc);
            let title = win::wide("Pellin Engine");
            let h = CreateWindowExW(
                0,
                class_name.as_ptr(),
                title.as_ptr(),
                0,
                0,
                0,
                0,
                0,
                HWND_MESSAGE,
                0,
                hinst,
                std::ptr::null(),
            );
            if h == 0 {
                log_line("engine window creation failed");
                return 1;
            }
            HWND_PTR.store(h as u64, Ordering::SeqCst);
            SetTimer(h, TIMER_ID, 100, None);
            let hook = SetWindowsHookExW(WH_KEYBOARD_LL, Some(hook_proc), hinst, 0);
            if hook == 0 {
                log_line("engine hook install failed");
                return 1;
            }
            log_line("engine started");
            let mut msg: MSG = std::mem::zeroed();
            loop {
                let r = GetMessageW(&mut msg, 0, 0, 0);
                if r <= 0 {
                    break;
                }
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
            UnhookWindowsHookEx(hook);
        }
        0
    }
}

// ------------------------------------------------------------------ CLI modes

fn write_result_file(name: &str, value: &serde_json::Value) {
    let _ = std::fs::write(exe_dir().join(name), value.to_string());
    #[cfg(windows)]
    unsafe {
        win::AttachConsole(win::ATTACH_PARENT_PROCESS);
        if let Ok(mut f) = std::fs::OpenOptions::new().write(true).open("CONOUT$") {
            let _ = writeln!(f, "{}", value);
        }
    }
}

fn load_recognizer_plain(cfg: &Config) -> Result<Recognizer, String> {
    let threads = std::env::var("PELLIN_THREADS")
        .ok()
        .and_then(|v| v.parse().ok())
        .or(cfg.threads)
        .unwrap_or(4);
    Recognizer::load(&cfg.models_root(&exe_dir()), selected_engine(cfg), threads)
        .map_err(|e| format!("{e:?}"))
}

fn cli_gate(corpus: &str) -> i32 {
    let cfg = Config::load(&exe_dir());
    let rec = match load_recognizer_plain(&cfg) {
        Ok(r) => r,
        Err(e) => {
            write_result_file("gate-result.json", &serde_json::json!({"error": e}));
            return 1;
        }
    };
    let mut files: Vec<PathBuf> = std::fs::read_dir(corpus)
        .map(|rd| {
            rd.flatten()
                .map(|e| e.path())
                .filter(|p| p.to_string_lossy().ends_with("-raw.wav"))
                .collect()
        })
        .unwrap_or_default();
    files.sort();
    let mut rows = Vec::new();
    for f in files {
        let name = f.file_name().unwrap().to_string_lossy().into_owned();
        match read_wav_i16(&f) {
            Ok(samples) => {
                let r = run_pipeline(&rec, &samples, &|_| {});
                rows.push(serde_json::json!({
                    "take": name.replace("-raw.wav", ""),
                    "audio_s": r.audio_s, "decode_s": r.decode_s,
                    "overhead_s": r.overhead_s, "words": r.words,
                    "plausible": r.plausible, "text": r.text,
                }));
            }
            Err(e) => rows.push(serde_json::json!({"take": name, "error": format!("{e:?}")})),
        }
    }
    write_result_file("gate-result.json", &serde_json::json!({"rows": rows}));
    0
}

fn cli_decode(wav: &str) -> i32 {
    let cfg = Config::load(&exe_dir());
    let rec = match load_recognizer_plain(&cfg) {
        Ok(r) => r,
        Err(e) => {
            write_result_file("decode-result.json", &serde_json::json!({"error": e}));
            return 1;
        }
    };
    match read_wav_i16(Path::new(wav)) {
        Ok(samples) => {
            let r = run_pipeline(&rec, &samples, &|_| {});
            write_result_file(
                "decode-result.json",
                &serde_json::json!({
                    "wav": wav, "text": r.text, "words": r.words,
                    "speech_s": r.speech_s, "density": r.density,
                    "plausible": r.plausible, "rescued": r.rescued,
                    "decode_s": r.decode_s, "overhead_s": r.overhead_s,
                    "audio_s": r.audio_s,
                }),
            );
            0
        }
        Err(e) => {
            write_result_file(
                "decode-result.json",
                &serde_json::json!({"error": format!("{e:?}")}),
            );
            1
        }
    }
}

fn cli_selftest() -> i32 {
    let cfg = Config::load(&exe_dir());
    match start_capture(&cfg) {
        Ok(cap) => {
            std::thread::sleep(std::time::Duration::from_millis(1500));
            let level = cap.level();
            write_result_file(
                "selftest-result.json",
                &serde_json::json!({
                    "device": cap.device_name, "rate": cap.rate,
                    "level": level, "pass": true,
                }),
            );
            0
        }
        Err(e) => {
            write_result_file("selftest-result.json", &serde_json::json!({"error": e}));
            1
        }
    }
}

fn main() -> std::process::ExitCode {
    // Invisibility doctrine: the engine is a background process in the
    // Windows sense. Suppress the OS fault dialog (SEM_NOGPFAULTERRORBOX)
    // and critical-error boxes so a fault can never surface a window
    // naming the engine; the companion detects engine death and speaks
    // for the product instead.
    #[cfg(windows)]
    unsafe {
        extern "system" {
            fn SetErrorMode(mode: u32) -> u32;
        }
        SetErrorMode(0x0001 | 0x8000);
    }
    let args: Vec<String> = std::env::args().collect();
    // Single instance per app dir, acquired before anything
    // that logs, hooks, captures, or publishes state — and
    // only for the resident engine. The one-shot CLI modes
    // (--gate / --decode / --selftest) are tools that must
    // be able to run beside a live engine, so they are not
    // guarded.
    let cli_mode = (args.len() >= 3 && (args[1] == "--gate" || args[1] == "--decode"))
        || (args.len() >= 2 && args[1] == "--selftest");
    #[cfg(windows)]
    if !cli_mode && !acquire_engine_instance() {
        return std::process::ExitCode::from(0u8);
    }
    // Placement steering next, before any mode runs: on hybrid CPUs
    // the live decode pool must not land on the efficiency cores
    // (see the placement module; every step logs to engine.log).
    #[cfg(windows)]
    placement::apply();
    log_line(&format!("engine launch args: {}", args[1..].join(" ")));
    let code = if args.len() >= 3 && args[1] == "--gate" {
        cli_gate(&args[2])
    } else if args.len() >= 3 && args[1] == "--decode" {
        cli_decode(&args[2])
    } else if args.len() >= 2 && args[1] == "--selftest" {
        cli_selftest()
    } else {
        #[cfg(windows)]
        {
            engine_app::run()
        }
        #[cfg(not(windows))]
        {
            1
        }
    };
    std::process::ExitCode::from(code as u8)
}
