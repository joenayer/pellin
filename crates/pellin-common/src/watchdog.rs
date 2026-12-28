//! Engine supervision, owned by the companion (owner doctrine,
//! Nov 8, 2026): the companion is the engine's watchdog. It watches
//! the engine's health and repairs it automatically and silently —
//! a successful self-repair is invisible to the user. Speaking (the
//! "Pellin isn't running right — restart Pellin" surface) is the
//! last resort, after bounded repair attempts have failed.
//!
//! This module is the pure decision logic; it makes no OS calls.
//! The companion's glue gathers one [`Observation`] per watch tick
//! (1 s): whether a live process exists whose image is EXACTLY the
//! sibling engine beside the companion (path-verified), how old
//! the engine's state heartbeat is, whether a take is in flight
//! (and in which phase), and the engine processes' total CPU time.
//! Only path-verified sibling processes are ever acted on — a
//! foreign process that shares the name, or one sitting on a
//! recycled PID, is invisible to this machine by construction,
//! and a staging pair never supervises (or is supervised by) the
//! installed pair, because identity is the sibling path.
//!
//! Supervision lives entirely off the take path: the glue runs it
//! on the companion's slow watch timer, fire-and-forget.
//!
//! Robustness pass (Nov 23, 2026; PROPOSALS-2026-11-23.md
//! Proposal 2, after the field freeze of Nov 23, 09:45 — the
//! watchdog killed a healthy engine mid-decode on a saturated
//! machine, repair attempts burned inside the same load episode,
//! and a manual restart left two engines running):
//!
//! 1. **Mid-take immunity.** A live engine with a take in flight
//!    is never killed inside its phase cap, whatever its
//!    heartbeat says: [`WORKING_TAKE_CAP_S`] in the working
//!    (decode) phase, [`LISTENING_TAKE_CAP_S`] in the listening
//!    (capture) phase. Listening gets the far longer cap because
//!    the two phases are bounded differently and lose different
//!    things: a hold take is bounded only by the user's own
//!    hand, a hands-free take by the engine's 15 s silence
//!    auto-stop whenever its tick runs at all — and a kill
//!    during listening destroys the in-memory recording
//!    outright, where a kill during working loses only a decode
//!    whose audio is already stored and retried. A take whose
//!    engine *process is gone* is still restarted at once
//!    (nothing left to protect), exactly as before.
//! 2. **Corroboration before any kill.** A stale heartbeat alone
//!    no longer convicts: under machine saturation a progressing
//!    decode starves the engine's publish loop, so the heartbeat
//!    ages while the engine works. A kill additionally requires
//!    the engine's CPU time to have advanced by no more than
//!    [`CPU_FLAT_EPSILON_MS`] across two consecutive ticks — a
//!    decoding engine advances its CPU even when it cannot
//!    publish; a stalled one does not. A CPU reading that goes
//!    *backwards* means a different process set (a respawn) and
//!    counts as no evidence, never as flat.
//! 3. **Settle ends on evidence; honest attempt accounting.**
//!    A fired restart is *pending*: it counts against
//!    [`MAX_ATTEMPTS`] only once its replacement engine has had
//!    a genuine chance — its first verified heartbeat postdating
//!    the restart, or [`RESTART_CHANCE_S`] elapsed without one.
//!    While the chance is open the supervisor waits, whatever a
//!    sample looks like, so one saturation episode cannot burn
//!    all attempts against engines still loading their model.
//!    When the chance completes, the usual backoff spacing
//!    applies from that moment. [`Supervisor::attempt_count`]
//!    reports counted attempts only; a pending restart is not
//!    yet one.
//! 4. **Single-engine invariant.** Every spawn request — the
//!    watchdog's own repair and every manual restart surface —
//!    is gated by [`spawn_decision`], fed by the caller's
//!    path-verified enumeration: no sibling → spawn; a healthy
//!    or mid-take sibling → adopt it, spawn nothing; a present
//!    but unhealthy sibling → terminate it, then spawn. After
//!    any repair, exactly one engine exists.
//!
//! Round 2 (Nov 23, 2026, evening; the swap session's field
//! findings on the round-1 build, companion 2ef2ec9a):
//!
//! 5. **Take-tracking reads the engine's own records, fresh.**
//!    Round 1's immunity keyed on the phase in the companion's
//!    cached state cell; on the loaded field machine that
//!    cell lagged the engine's published state by tens of
//!    seconds and never showed a command-file take's
//!    listening phase at all, so `mid_take` read false while
//!    a take was in flight and the immunity never engaged
//!    (kills at 17:52:33 and 17:53:10 EST, both logged
//!    `mid_take=false`). The glue now builds each observation
//!    from a fresh read of state.json on the watch path
//!    itself, and merges in the engine's in-flight marker:
//!    the engine writes `audio-inbox/<take-id>.inflight` at
//!    take start and removes it exactly when the take's
//!    outcome is recorded, so the marker spans precisely the
//!    in-flight window and — being a file, not a phase
//!    sample — cannot be missed by sampling. `mid_take` is
//!    phase *or* marker; a take first observed late is
//!    protected from first sight.
//! 6. **The hung verdict rests on life signs, not on a stale
//!    heartbeat plus a flat CPU.** Round 1's corroboration
//!    protected only a *decoding* engine: a healthy idle
//!    engine advances its CPU ~3 ms/s — always "flat" under
//!    the epsilon — so at idle the 8 s hung line stood alone
//!    against a republication cadence that slips to ~8–10 s
//!    when the engine's timer starves under load, and the
//!    fixed companion killed a healthy idle engine 37 s
//!    after a clean start (17:58:04 EST). Now a tick shows
//!    **life** when any channel advances: the state file's
//!    content (its hash — every republication rewrites the
//!    timestamp, so any publish is visible at the filesystem
//!    level), the engine's CPU time, or its IO write bytes.
//!    The supervisor tracks the last life sign and the
//!    republication **cadence** (the largest interval
//!    between content advances for the current engine pid),
//!    and a running engine is hung only after a full
//!    cadence-aware window with no life on any channel:
//!    [`no_life_bound_s`]. Past a mid-take cap, the kill
//!    requires the same no-life verdict. A stale heartbeat
//!    alone is a suspect, never a conviction.

/// Heartbeat age at or below which the engine counts as fresh.
/// The engine publishes state at least once a second while idle
/// and roughly every 100 ms during a take, so 3 s is already
/// several missed beats. Freshness drives the healthy formula
/// (and with it the down-surface), never a kill.
pub const HEARTBEAT_FRESH_S: i64 = 3;
/// Round 1's hung line, kept as a *suspect* marker: a running
/// engine whose heartbeat is older than this deserves a
/// closer look, but since round 2 suspicion alone never
/// kills — the no-life verdict ([`no_life_bound_s`]) governs.
/// The field's idle republication cadence slips to ~8–10 s
/// under load, right at this line, which is exactly why it
/// cannot be a kill threshold.
pub const HEARTBEAT_HUNG_S: i64 = 8;
/// The no-life window's floor (seconds): however fast an
/// engine's learned cadence, a kill needs at least this long
/// with no life sign on any channel.
pub const NO_LIFE_FLOOR_S: i64 = 30;
/// The no-life window's cap (seconds): however slow an
/// engine's learned cadence, the repair bound never exceeds
/// this — a genuinely hung engine is repaired within
/// NO_LIFE_CAP_S plus the grace/tick envelope (stated bound:
/// 70 s from the last life sign).
pub const NO_LIFE_CAP_S: i64 = 60;
/// The cadence input to the window is bounded at this
/// (seconds): one pathologically slow republication cycle
/// must not stretch the window past the cap arithmetic.
pub const CADENCE_CAP_S: i64 = 20;
/// The window is this multiple of the (bounded) learned
/// cadence: three missed republication cycles at the
/// engine's own observed pace.
pub const CADENCE_MULTIPLIER: i64 = 3;

/// The cadence-aware no-life window: how long a running
/// engine may show no life sign on any channel (state content
/// advancing, CPU advancing, IO writes advancing) before it
/// is judged hung. Three missed cycles at the engine's own
/// learned cadence, floored at 30 s and capped at 60 s.
pub fn no_life_bound_s(cadence_s: i64) -> i64 {
    (CADENCE_MULTIPLIER * cadence_s.clamp(1, CADENCE_CAP_S)).clamp(NO_LIFE_FLOOR_S, NO_LIFE_CAP_S)
}
/// Silent repair attempts allowed inside the rolling window
/// before the supervisor gives up and speaks.
pub const MAX_ATTEMPTS: usize = 3;
/// Rolling window for the crash-loop guard.
pub const WINDOW_S: i64 = 600;
/// After a *manual* restart (the user pressed "Restart Pellin"),
/// suppress further action this long: the manually started
/// engine needs time to load its model and publish fresh state.
/// (Silent restarts use the evidence-based chance window,
/// [`RESTART_CHANCE_S`], instead.)
pub const SETTLE_S: i64 = 12;
/// No supervision action during the first seconds after the
/// companion starts — the engine may still be starting too.
pub const STARTUP_GRACE_S: i64 = 10;
/// Extra spacing after each successive settle before the next
/// attempt may fire.
const BACKOFF_S: [i64; 3] = [2, 5, 15];
/// A silent restart's chance window: the settle ends at the
/// replacement engine's first verified heartbeat, or after this
/// long. The attempt counts only once the chance completes.
pub const RESTART_CHANCE_S: i64 = 30;
/// Mid-take immunity cap for the working (decode) phase: beyond
/// any plausible contention decode (the worst witnessed on
/// Nov 23, 2026 was ~18 s of wall for a 5 s decode), and far
/// beyond the 8 s hung line. Past the cap, the corroborated
/// death rules may act.
pub const WORKING_TAKE_CAP_S: i64 = 120;
/// Mid-take immunity cap for the listening (capture) phase.
/// See the module doc: listening is user-bounded (hold) or
/// engine-bounded at 15 s of silence (hands-free) whenever the
/// engine runs at all, and a kill here destroys the recording
/// itself. 900 s exceeds any plausible single dictation while
/// still bounding a truly wedged engine.
pub const LISTENING_TAKE_CAP_S: i64 = 900;
/// CPU advance (ms, summed over the sibling engine processes)
/// above this across one watch tick counts as a life sign.
/// Round 1 used the same line as a kill *corroboration* gate;
/// round 2 keeps the line but as one of three life channels
/// (see the module doc): a decoding engine advances hundreds
/// of ms per tick whenever it gets cycles at all, a
/// tick-stalled engine's residual threads advance a few ms,
/// and a healthy *idle* engine advances ~3 ms per tick —
/// which is why CPU can never be the only channel.
pub const CPU_FLAT_EPSILON_MS: i64 = 50;

/// One liveness sample, gathered by the companion's glue.
#[derive(Clone, Copy, Debug, Default)]
pub struct Observation {
    /// Current time, seconds (same clock as the state heartbeat).
    pub now_s: i64,
    /// A live process exists whose image is exactly the sibling
    /// engine next to the companion (path-verified by the glue).
    pub engine_running: bool,
    /// Seconds since the engine's state heartbeat; `i64::MAX`
    /// when there is no state at all.
    pub heartbeat_age_s: i64,
    /// The heartbeat belongs to one of the running sibling
    /// processes (the state's pid was path-verified by the glue).
    pub heartbeat_verified: bool,
    /// A take is in flight, per the engine's own records as
    /// read fresh by the glue on this tick: phase listening or
    /// working in the current state, *or* an in-flight marker
    /// (`audio-inbox/<take-id>.inflight`) present on disk.
    /// Load-bearing since the Nov 23, 2026 robustness pass: a
    /// live mid-take engine is immune to kills inside its
    /// phase cap (see the module doc). Round 2 widened the
    /// sources after the cached-cell lag hid a command-file
    /// take from the round-1 supervisor entirely.
    pub mid_take: bool,
    /// The in-flight take is in its working (decode) phase, per
    /// the current published state. False while listening,
    /// false when the only in-flight evidence is the marker
    /// (the take is then classed listening for its cap), and
    /// false when no take is in flight.
    pub working: bool,
    /// Total CPU time (kernel + user, milliseconds) of the
    /// path-verified sibling engine processes at this tick, as
    /// read by the glue; `None` when no verified process exists
    /// or the read failed. A rise above
    /// [`CPU_FLAT_EPSILON_MS`] across a tick is a life sign.
    pub engine_cpu_ms: Option<i64>,
    /// Hash (FNV-1a, computed by the glue) of the state file's
    /// raw bytes as read on this tick; 0 when there is no
    /// readable state. Every republication rewrites the
    /// timestamp, so a changed hash is the engine's content
    /// advancing — a life sign, visible at the filesystem
    /// level even when the parsed heartbeat is stale or the
    /// pid cannot be verified. Counted toward life only when
    /// the heartbeat is verified to belong to a running
    /// sibling: a foreign writer's churn is not the engine's
    /// life.
    pub state_hash: u64,
    /// The pid named in the current state (0 when there is no
    /// state). Life and cadence tracking are keyed to this
    /// identity: a new engine instance starts with a clean
    /// slate rather than inheriting its predecessor's cadence.
    pub state_pid: u32,
    /// Total IO write bytes (WriteTransferCount, summed over
    /// the path-verified sibling engine processes) at this
    /// tick, as read by the glue; `None` when unavailable. Any
    /// increase across a tick is a life sign: a live engine
    /// writes (state, log, take audio, the take store), a
    /// stalled one writes nothing.
    pub engine_io_write_bytes: Option<i64>,
}

/// What the glue should do after an observation.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    /// Nothing: healthy, inside a grace/settle/backoff/chance
    /// window, merely suspect, protected by mid-take immunity,
    /// uncorroborated, or already loud and still unhealed.
    None,
    /// Spawn the sibling engine. When `kill_first` is set, the
    /// glue first terminates the path-verified hung processes
    /// (never any other process).
    Restart { kill_first: bool, mid_take: bool },
    /// Repair attempts are exhausted inside the window: surface
    /// the one loud message. Emitted once per loud episode.
    GoLoud,
}

/// What a spawn request should do, given the caller's
/// path-verified picture of the sibling engine (robustness
/// pass, change 4). Every spawn path — watchdog repair and
/// manual restart alike — is gated by this decision so that
/// after any repair exactly one engine exists.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SpawnDecision {
    /// No sibling engine is running: start one.
    Spawn,
    /// A sibling engine is already running and is either
    /// healthy or mid-take: start nothing. (Mid-take always
    /// adopts — no spawn path may kill a take in flight.)
    Adopt,
    /// A sibling engine is running but is neither healthy nor
    /// mid-take: terminate it (path-verified pids only), then
    /// start its replacement.
    KillThenSpawn,
}

/// The spawn gate (change 4): decide from the enumerated facts.
/// `sibling_healthy` uses the same formula as the watch tick:
/// the heartbeat belongs to a running sibling and is fresh.
pub fn spawn_decision(
    sibling_running: bool,
    sibling_healthy: bool,
    sibling_mid_take: bool,
) -> SpawnDecision {
    match (sibling_running, sibling_healthy, sibling_mid_take) {
        (false, _, _) => SpawnDecision::Spawn,
        (true, true, _) | (true, _, true) => SpawnDecision::Adopt,
        (true, false, false) => SpawnDecision::KillThenSpawn,
    }
}

/// Spacing after the attempt that brings the counted total to
/// `counted` (1-based), per the backoff ladder.
fn backoff_after(counted: usize) -> i64 {
    BACKOFF_S[(counted.max(1) - 1).min(BACKOFF_S.len() - 1)]
}

/// The supervisor state machine.
pub struct Supervisor {
    boot_s: i64,
    attempts: Vec<i64>,
    next_try_s: i64,
    loud: bool,
    /// A restart whose replacement engine has not yet had its
    /// chance (change 3): the restart's fire time. The attempt
    /// joins `attempts` only when the chance completes.
    pending_restart_s: Option<i64>,
    /// Life-sign tracking (round 2): the previous tick's raw
    /// channel samples, the last tick any channel showed life,
    /// and the republication cadence learned for the current
    /// engine pid — the largest interval between content
    /// advances, reset when the state's pid changes.
    prev_state_hash: u64,
    prev_cpu_ms: Option<i64>,
    prev_io_write_bytes: Option<i64>,
    last_life_s: Option<i64>,
    last_advance_s: Option<i64>,
    cadence_s: i64,
    life_pid: u32,
    /// First tick of the current continuous mid-take episode,
    /// and of its working phase (change 1's caps).
    take_since_s: Option<i64>,
    working_since_s: Option<i64>,
}

impl Supervisor {
    pub fn new(now_s: i64) -> Self {
        Supervisor {
            boot_s: now_s,
            attempts: Vec::new(),
            next_try_s: 0,
            loud: false,
            pending_restart_s: None,
            prev_state_hash: 0,
            prev_cpu_ms: None,
            prev_io_write_bytes: None,
            last_life_s: None,
            last_advance_s: None,
            cadence_s: 0,
            life_pid: 0,
            take_since_s: None,
            working_since_s: None,
        }
    }

    /// True while the loud surface should be up.
    pub fn is_loud(&self) -> bool {
        self.loud
    }

    /// Repair attempts currently inside the rolling window.
    /// A pending restart — one whose engine has not yet had its
    /// chance — is not yet an attempt and is not counted here.
    pub fn attempt_count(&self) -> usize {
        self.attempts.len()
    }

    /// The user pressed "Restart Pellin" on the loud surface:
    /// re-arm supervision from a clean slate and give the
    /// manually started engine its settle window. A pending
    /// silent attempt is superseded by the human's act.
    pub fn note_manual_restart(&mut self, now_s: i64) {
        self.attempts.clear();
        self.pending_restart_s = None;
        self.loud = false;
        self.next_try_s = now_s + SETTLE_S;
    }

    /// Feed one liveness sample; get back what to do.
    pub fn observe(&mut self, obs: Observation) -> Action {
        let now = obs.now_s;
        self.attempts.retain(|&t| now - t < WINDOW_S);

        // Life-sign bookkeeping (round 2): did any channel —
        // state content, CPU, IO writes — advance since the
        // previous tick? A new engine identity (the state's pid
        // changed) restarts the learning: its cadence is its
        // own, and it gets the floor window from first sight.
        if obs.state_pid != 0 && obs.state_pid != self.life_pid {
            self.life_pid = obs.state_pid;
            self.cadence_s = 0;
            self.last_advance_s = None;
            self.last_life_s = Some(now);
            self.prev_state_hash = obs.state_hash;
            self.prev_cpu_ms = None;
            self.prev_io_write_bytes = None;
        }
        if self.last_life_s.is_none() {
            self.last_life_s = Some(now);
        }
        let content_advanced =
            obs.state_hash != 0 && obs.state_hash != self.prev_state_hash && obs.heartbeat_verified;
        if content_advanced {
            if let Some(prev_adv) = self.last_advance_s {
                self.cadence_s = self.cadence_s.max(now - prev_adv);
            }
            self.last_advance_s = Some(now);
        }
        let cpu_life = matches!(
            (self.prev_cpu_ms, obs.engine_cpu_ms),
            (Some(prev), Some(cur)) if cur > prev + CPU_FLAT_EPSILON_MS
        );
        let io_life = matches!(
            (self.prev_io_write_bytes, obs.engine_io_write_bytes),
            (Some(prev), Some(cur)) if cur > prev
        );
        if content_advanced || cpu_life || io_life {
            self.last_life_s = Some(now);
        }
        self.prev_state_hash = obs.state_hash;
        self.prev_cpu_ms = obs.engine_cpu_ms;
        self.prev_io_write_bytes = obs.engine_io_write_bytes;

        // Mid-take episode tracking (change 1).
        if obs.mid_take {
            if self.take_since_s.is_none() {
                self.take_since_s = Some(now);
            }
        } else {
            self.take_since_s = None;
        }
        if obs.working {
            if self.working_since_s.is_none() {
                self.working_since_s = Some(now);
            }
        } else {
            self.working_since_s = None;
        }

        // Settle ends on evidence (change 3): resolve a pending
        // restart whose engine has had its chance — it spoke
        // (a verified heartbeat postdating the restart) or the
        // chance window ran out. Only then does it count.
        if let Some(restart_s) = self.pending_restart_s {
            let spoke = obs.engine_running
                && obs.heartbeat_verified
                && obs.heartbeat_age_s != i64::MAX
                && now - obs.heartbeat_age_s >= restart_s;
            if spoke || now - restart_s >= RESTART_CHANCE_S {
                self.attempts.push(restart_s);
                self.pending_restart_s = None;
                self.next_try_s = now + backoff_after(self.attempts.len());
            } else {
                // Still inside the chance window: no verdict
                // yet, whatever this sample looks like.
                return Action::None;
            }
        }

        let healthy = obs.engine_running
            && obs.heartbeat_verified
            && obs.heartbeat_age_s <= HEARTBEAT_FRESH_S;
        if healthy {
            self.loud = false;
            return Action::None;
        }
        if self.loud {
            // Already spoken. Stay spoken until health returns or
            // the user restarts the engine by hand.
            return Action::None;
        }
        if now - self.boot_s < STARTUP_GRACE_S || now < self.next_try_s {
            return Action::None;
        }

        let dead = !obs.engine_running;
        // The hung verdict (round 2): a running engine that has
        // shown no life sign on any channel for the full
        // cadence-aware window. A stale heartbeat alone — even
        // far past the old HEARTBEAT_HUNG_S line — is a suspect,
        // never a conviction: a starved-but-alive engine
        // republishes late but *does* republish, and its
        // content advance resets this clock.
        let no_life_for = self.last_life_s.map(|t| now - t).unwrap_or(0);
        let hung = obs.engine_running && no_life_for >= no_life_bound_s(self.cadence_s);
        if !dead && !hung {
            // Running, and life was seen inside the window (or
            // the heartbeat is merely young-stale). No case.
            return Action::None;
        }
        if hung && obs.mid_take {
            // Mid-take immunity (change 1): a live engine with a
            // take in flight is not killed inside its phase cap,
            // however silent it reads. Past the cap, the no-life
            // verdict that brought us here is itself the
            // corroboration — a take whose engine still shows
            // any life sign never reaches this branch at all.
            let (since, cap) = if obs.working {
                (self.working_since_s, WORKING_TAKE_CAP_S)
            } else {
                (self.take_since_s, LISTENING_TAKE_CAP_S)
            };
            let duration = since.map(|s| now - s).unwrap_or(0);
            if duration < cap {
                return Action::None;
            }
        }
        if self.attempts.len() >= MAX_ATTEMPTS {
            self.loud = true;
            return Action::GoLoud;
        }
        // Fire the restart. It is pending, not counted, until
        // its engine has had its chance (change 3).
        self.pending_restart_s = Some(now);
        self.next_try_s = now + RESTART_CHANCE_S;
        Action::Restart {
            kill_first: hung,
            mid_take: obs.mid_take,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Default sample: the state content is *frozen* (hash
    /// constant across all helpers, so switching helpers never
    /// fakes a content advance) and the CPU reads a constant
    /// 10_000 ms (flat) unless a test says otherwise. Tests
    /// that need a publishing engine build one with `sample`.
    fn obs(now_s: i64, running: bool, age: i64, verified: bool) -> Observation {
        Observation {
            now_s,
            engine_running: running,
            heartbeat_age_s: age,
            heartbeat_verified: verified,
            mid_take: false,
            working: false,
            engine_cpu_ms: Some(10_000),
            state_hash: 99,
            state_pid: 4242,
            engine_io_write_bytes: None,
        }
    }

    /// Sample with an explicit CPU reading and the same frozen
    /// state content, so the CPU channel is the only possible
    /// life sign.
    fn obs_cpu(now_s: i64, running: bool, age: i64, verified: bool, cpu: i64) -> Observation {
        Observation {
            engine_cpu_ms: Some(cpu),
            ..obs(now_s, running, age, verified)
        }
    }

    /// A running, verified engine silent on every channel:
    /// frozen content, flat CPU, no IO channel.
    fn stale(now_s: i64, age: i64) -> Observation {
        obs(now_s, true, age, true)
    }

    /// Fully explicit sample for the round-2 life-channel
    /// tests.
    fn sample(now_s: i64, hash: u64, age: i64, cpu: Option<i64>, io: Option<i64>) -> Observation {
        Observation {
            now_s,
            engine_running: true,
            heartbeat_age_s: age,
            heartbeat_verified: true,
            mid_take: false,
            working: false,
            engine_cpu_ms: cpu,
            state_hash: hash,
            state_pid: 4242,
            engine_io_write_bytes: io,
        }
    }

    fn healthy(now_s: i64) -> Observation {
        obs(now_s, true, 0, true)
    }

    fn dead(now_s: i64) -> Observation {
        obs(now_s, false, i64::MAX, false)
    }

    fn working(now_s: i64, age: i64, cpu: i64) -> Observation {
        Observation {
            mid_take: true,
            working: true,
            ..obs_cpu(now_s, true, age, true, cpu)
        }
    }

    fn listening(now_s: i64, age: i64, cpu: i64) -> Observation {
        Observation {
            mid_take: true,
            working: false,
            ..obs_cpu(now_s, true, age, true, cpu)
        }
    }

    #[test]
    fn healthy_engine_is_left_alone() {
        let mut s = Supervisor::new(1_000);
        for t in (1_000..1_100).step_by(1) {
            assert_eq!(s.observe(healthy(t)), Action::None);
        }
        assert_eq!(s.attempt_count(), 0);
        assert!(!s.is_loud());
    }

    #[test]
    fn startup_grace_suppresses_action() {
        let mut s = Supervisor::new(1_000);
        // Engine dead from the companion's first tick: the engine
        // may still be starting — no action inside the grace.
        assert_eq!(s.observe(dead(1_003)), Action::None);
        assert_eq!(s.observe(dead(1_009)), Action::None);
        // Past the grace, the death is acted on.
        assert_eq!(
            s.observe(dead(1_010)),
            Action::Restart {
                kill_first: false,
                mid_take: false
            }
        );
    }

    #[test]
    fn idle_death_is_repaired_silently() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(20)), Action::None);
        assert_eq!(
            s.observe(dead(21)),
            Action::Restart {
                kill_first: false,
                mid_take: false
            }
        );
        // The replacement is inside its chance window: continued
        // dead samples do not spawn again, and the restart is
        // not yet a counted attempt.
        assert_eq!(s.observe(dead(22)), Action::None);
        assert_eq!(s.observe(dead(30)), Action::None);
        assert_eq!(s.attempt_count(), 0);
        // It comes back inside the chance: the attempt counts,
        // the repair stays silent, nothing ever surfaced.
        assert_eq!(s.observe(healthy(33)), Action::None);
        assert!(!s.is_loud());
        assert_eq!(s.attempt_count(), 1);
    }

    #[test]
    fn young_stale_heartbeat_is_only_a_suspect() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(20)), Action::None);
        // 5 s stale: past fresh (3), short of hung (8).
        assert_eq!(s.observe(obs(25, true, 5, true)), Action::None);
        assert_eq!(s.observe(healthy(26)), Action::None);
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn hung_engine_is_killed_and_restarted() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(20)), Action::None);
        // Process alive, but silent on every channel since
        // t=20. Round 1 killed at the 8 s heartbeat line; round
        // 2 does not — a stale heartbeat alone is a suspect.
        assert_eq!(s.observe(stale(28, 8)), Action::None);
        // The full no-life floor (30 s of silence) is the
        // verdict.
        assert_eq!(
            s.observe(stale(50, 30)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
        assert_eq!(s.observe(healthy(63)), Action::None);
        assert_eq!(s.attempt_count(), 1);
        assert!(!s.is_loud());
    }

    #[test]
    fn unverifiable_heartbeat_never_counts_as_health() {
        let mut s = Supervisor::new(0);
        // A fresh-looking state file whose pid the glue could not
        // path-verify (foreign process, recycled pid): not health.
        // While young it is only a suspect...
        assert_eq!(s.observe(obs(30, true, 1, false)), Action::None);
        // ...but a running sibling with no verified life sign
        // for the full no-life window is treated as hung. (The
        // unverified file's own churn does not count as life:
        // content advance is gated on verification.)
        assert_eq!(
            s.observe(obs(61, true, 40, false)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    #[test]
    fn mid_take_death_restarts_and_marks_the_log() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(20)), Action::None);
        let mut o = dead(21);
        o.mid_take = true;
        // The process is gone: immunity protects a live engine's
        // take, not a corpse. Restart at once, as before.
        assert_eq!(
            s.observe(o),
            Action::Restart {
                kill_first: false,
                mid_take: true
            }
        );
    }

    #[test]
    fn settle_ends_at_first_verified_heartbeat() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(10)), Action::None);
        // Death at t=20: silent restart fires, pending.
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        assert_eq!(s.attempt_count(), 0);
        // The replacement speaks at t=26 — six seconds in, far
        // inside the 30 s chance: the settle ends on evidence
        // and the attempt counts from that moment.
        assert_eq!(s.observe(healthy(26)), Action::None);
        assert_eq!(s.attempt_count(), 1);
        // Its death right after is a new episode, spaced by the
        // first backoff (2 s from the resolution): quiet at 27,
        // the second restart fires at 28.
        assert_eq!(s.observe(dead(27)), Action::None);
        assert!(matches!(s.observe(dead(28)), Action::Restart { .. }));
    }

    #[test]
    fn attempt_counts_only_after_the_chance_expires_unanswered() {
        let mut s = Supervisor::new(0);
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        // Inside the chance the restart is pending, not counted,
        // and no second restart can fire.
        assert_eq!(s.observe(dead(35)), Action::None);
        assert_eq!(s.observe(dead(49)), Action::None);
        assert_eq!(s.attempt_count(), 0);
        // At 30 s unanswered the chance completes: the attempt
        // counts, and the backoff (2 s) spaces the next one.
        assert_eq!(s.observe(dead(50)), Action::None);
        assert_eq!(s.attempt_count(), 1);
        assert!(matches!(s.observe(dead(52)), Action::Restart { .. }));
    }

    #[test]
    fn settle_and_backoff_space_the_attempts() {
        let mut s = Supervisor::new(0);
        // Attempt 1 fires at t=20. Its chance completes at the
        // first sample at/after t=50; backoff 2 then spaces the
        // next fire to t=52.
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(49)), Action::None); // chance open
        assert_eq!(s.observe(dead(50)), Action::None); // chance completes
        assert_eq!(s.observe(dead(51)), Action::None); // backoff
                                                       // Attempt 2 at t=52; chance completes at t=82, backoff 5.
        assert!(matches!(s.observe(dead(52)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(82)), Action::None);
        assert_eq!(s.observe(dead(86)), Action::None);
        // Attempt 3 at t=87; its chance completes at t=117.
        assert!(matches!(s.observe(dead(87)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(117)), Action::None);
        assert_eq!(s.attempt_count(), 3);
    }

    #[test]
    fn crash_loop_goes_loud_once_then_waits_for_health_or_the_user() {
        let mut s = Supervisor::new(0);
        // Three silent attempts, each given its full chance and
        // spaced by the backoff ladder (fire 20/52/87, chances
        // complete 50/82/117, next-try 52/87/132).
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(50)), Action::None);
        assert!(matches!(s.observe(dead(52)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(82)), Action::None);
        assert!(matches!(s.observe(dead(87)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(117)), Action::None);
        // Still dead after the third chance + backoff: speak, once.
        assert_eq!(s.observe(dead(132)), Action::GoLoud);
        assert!(s.is_loud());
        // No repeated loud actions and no more silent spawns.
        assert_eq!(s.observe(dead(150)), Action::None);
        assert_eq!(s.observe(dead(300)), Action::None);
        // The engine recovering on its own clears the loud state.
        assert_eq!(s.observe(healthy(301)), Action::None);
        assert!(!s.is_loud());
    }

    #[test]
    fn manual_restart_rearms_supervision() {
        let mut s = Supervisor::new(0);
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(50)), Action::None);
        assert!(matches!(s.observe(dead(52)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(82)), Action::None);
        assert!(matches!(s.observe(dead(87)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(117)), Action::None);
        assert_eq!(s.observe(dead(132)), Action::GoLoud);
        // User presses Restart Pellin: clean slate + settle.
        s.note_manual_restart(200);
        assert!(!s.is_loud());
        assert_eq!(s.attempt_count(), 0);
        assert_eq!(s.observe(dead(205)), Action::None); // settling
        assert_eq!(s.observe(healthy(212)), Action::None);
        // A later death is again a silent repair, not instant loud.
        assert!(matches!(s.observe(dead(300)), Action::Restart { .. }));
        assert!(!s.is_loud());
    }

    #[test]
    fn manual_restart_clears_a_pending_attempt() {
        let mut s = Supervisor::new(0);
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        // The human restarts by hand mid-chance: the pending
        // silent attempt is superseded, never counted.
        s.note_manual_restart(25);
        assert_eq!(s.attempt_count(), 0);
        assert_eq!(s.observe(dead(36)), Action::None); // settle to 37
        assert!(matches!(s.observe(dead(40)), Action::Restart { .. }));
        assert_eq!(s.attempt_count(), 0); // the new one is pending
    }

    #[test]
    fn attempts_age_out_of_the_window() {
        let mut s = Supervisor::new(0);
        assert!(matches!(s.observe(dead(20)), Action::Restart { .. }));
        assert_eq!(s.observe(dead(50)), Action::None);
        assert!(matches!(s.observe(dead(52)), Action::Restart { .. }));
        // Both replacements eventually spoke: attempts counted.
        assert_eq!(s.observe(healthy(100)), Action::None);
        assert_eq!(s.attempt_count(), 2);
        // Long healthy stretch: by t=700 both attempts have aged
        // out of the 600 s window, so the next death is a fresh
        // silent repair, not the loud path.
        assert!(matches!(s.observe(dead(700)), Action::Restart { .. }));
        assert!(!s.is_loud());
    }

    // --------------------------------------------------
    // Robustness pass (Nov 23, 2026): changes 1 and 2.

    #[test]
    fn mid_take_working_suppresses_kill_well_past_the_hung_line() {
        let mut s = Supervisor::new(0);
        // A take enters the working phase at t=20, heartbeat
        // fresh, CPU advancing as it decodes.
        assert_eq!(s.observe(working(20, 0, 10_000)), Action::None);
        // The publish loop starves under load: the heartbeat
        // ages far past the hung line while the decode's CPU
        // keeps advancing. No action, ever, inside the cap —
        // not even on the ticks where the CPU sample is flat.
        assert_eq!(s.observe(working(30, 10, 15_000)), Action::None);
        assert_eq!(s.observe(working(45, 25, 15_000)), Action::None);
        assert_eq!(s.observe(working(80, 60, 40_000)), Action::None);
        assert_eq!(s.attempt_count(), 0);
        assert!(!s.is_loud());
        // The take resolves and the engine is healthy again:
        // nothing was ever attempted.
        assert_eq!(s.observe(healthy(90)), Action::None);
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn mid_take_working_cap_allows_corroborated_kill() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(working(20, 0, 10_000)), Action::None);
        // Working, heartbeat frozen, CPU flat — but only 10 s
        // into the take: immunity holds.
        assert_eq!(s.observe(working(30, 10, 10_000)), Action::None);
        // 119 s into the working phase: still inside the cap.
        assert_eq!(s.observe(working(139, 119, 10_000)), Action::None);
        // At the 120 s cap with a stale heartbeat and a flat
        // CPU, the corroborated death rules act.
        assert_eq!(
            s.observe(working(140, 120, 10_000)),
            Action::Restart {
                kill_first: true,
                mid_take: true
            }
        );
    }

    #[test]
    fn mid_take_working_past_cap_survives_while_cpu_advances() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(working(20, 0, 10_000)), Action::None);
        // Past the cap and heartbeat-stale, but the CPU advanced
        // by seconds since the last tick: a decode is
        // progressing. No kill.
        assert_eq!(s.observe(working(200, 180, 900_000)), Action::None);
        assert_eq!(s.observe(working(260, 240, 1_800_000)), Action::None);
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn mid_take_listening_is_protected_and_immunity_is_take_scoped() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(listening(20, 0, 10_000)), Action::None);
        // Listening, heartbeat stale, CPU flat (capture is
        // cheap): protected — a kill would destroy the
        // in-memory recording.
        assert_eq!(s.observe(listening(120, 100, 10_000)), Action::None);
        assert_eq!(s.attempt_count(), 0);
        // The take ends; the engine reads healthy. Then the
        // same silent picture *idle*, held for the full
        // no-life window, is a normal hung case: immunity was
        // scoped to the take.
        assert_eq!(s.observe(healthy(130)), Action::None);
        assert_eq!(
            s.observe(stale(161, 31)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    #[test]
    fn listening_cap_eventually_allows_corroborated_kill() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(listening(20, 0, 10_000)), Action::None);
        // 899 s into a listening episode that never resolves,
        // heartbeat frozen, CPU flat: still protected.
        assert_eq!(s.observe(listening(919, 899, 10_000)), Action::None);
        // At the 900 s cap the corroborated rules act: an
        // engine wedged mid-"listening" is eventually repaired.
        assert_eq!(
            s.observe(listening(920, 900, 10_000)),
            Action::Restart {
                kill_first: true,
                mid_take: true
            }
        );
    }

    #[test]
    fn kill_blocked_while_cpu_advances_then_fires_when_flat() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(obs_cpu(20, true, 0, true, 0)), Action::None);
        // Idle, heartbeat past the old hung line — but the CPU
        // advanced 900 ms since the last tick: the engine is
        // working, not hung. No kill.
        assert_eq!(s.observe(obs_cpu(28, true, 8, true, 900)), Action::None);
        assert_eq!(s.observe(obs_cpu(29, true, 9, true, 1_800)), Action::None);
        // The CPU goes flat (1_800 -> 1_800). Round 1 killed on
        // this pair; round 2 does not — a flat pair is not a
        // verdict. The kill waits for the full no-life window
        // since the last advance (t=29).
        assert_eq!(s.observe(obs_cpu(30, true, 10, true, 1_800)), Action::None);
        assert_eq!(
            s.observe(obs_cpu(59, true, 39, true, 1_800)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    #[test]
    fn cpu_going_backwards_is_no_evidence() {
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(obs_cpu(20, true, 0, true, 5_000)), Action::None);
        // The CPU total drops (a respawned process set): a
        // backwards step is not a life sign...
        assert_eq!(s.observe(obs_cpu(28, true, 8, true, 100)), Action::None);
        // ...and flat readings after it are not a verdict by
        // themselves either (round 1 killed on this pair). The
        // kill waits for the full no-life window since the
        // last advance (t=20).
        assert_eq!(s.observe(obs_cpu(49, true, 29, true, 100)), Action::None);
        assert_eq!(
            s.observe(obs_cpu(50, true, 30, true, 100)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    // --------------------------------------------------
    // Robustness pass (Nov 23, 2026): change 4, the spawn gate.

    #[test]
    fn spawn_gate_spawns_when_no_sibling() {
        assert_eq!(spawn_decision(false, false, false), SpawnDecision::Spawn);
        assert_eq!(spawn_decision(false, true, true), SpawnDecision::Spawn);
    }

    #[test]
    fn spawn_gate_adopts_a_healthy_sibling() {
        assert_eq!(spawn_decision(true, true, false), SpawnDecision::Adopt);
    }

    #[test]
    fn spawn_gate_adopts_a_mid_take_sibling_even_if_unhealthy() {
        // No spawn path may kill a take in flight: a mid-take
        // sibling is adopted even when its heartbeat is stale.
        assert_eq!(spawn_decision(true, false, true), SpawnDecision::Adopt);
        assert_eq!(spawn_decision(true, true, true), SpawnDecision::Adopt);
    }

    #[test]
    fn spawn_gate_kills_then_spawns_over_an_unhealthy_sibling() {
        assert_eq!(
            spawn_decision(true, false, false),
            SpawnDecision::KillThenSpawn
        );
    }

    // --------------------------------------------------
    // Round 2 (Nov 23, 2026, evening): life signs and the
    // cadence-aware no-life window.

    #[test]
    fn no_life_bound_is_cadence_aware() {
        // Floor: three missed cycles can never shrink the
        // window under 30 s, however fast the cadence.
        assert_eq!(no_life_bound_s(0), 30);
        assert_eq!(no_life_bound_s(1), 30);
        assert_eq!(no_life_bound_s(10), 30);
        // Linear in the learned cadence between floor and cap.
        assert_eq!(no_life_bound_s(15), 45);
        assert_eq!(no_life_bound_s(20), 60);
        // Cap: a slower cadence input is bounded first, so the
        // window never exceeds 60 s.
        assert_eq!(no_life_bound_s(25), 60);
        assert_eq!(no_life_bound_s(100), 60);
    }

    #[test]
    fn idle_engine_at_field_cadence_is_never_killed() {
        // The 17:58:04 field case as a unit test: an idle
        // engine republishing every ~9 s under load (heartbeat
        // age cycling 0..8, right at the old hung line), CPU
        // flat as a healthy idle engine's is. Ten minutes of
        // it: no kill, no counted attempt.
        let mut s = Supervisor::new(0);
        for t in 20..=620 {
            let hash = ((t - 20) / 9 + 1) as u64;
            let age = (t - 20) % 9;
            assert_eq!(
                s.observe(sample(t, hash, age, Some(10_000), None)),
                Action::None,
                "killed at t={t}"
            );
        }
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn starved_idle_with_25s_gaps_survives() {
        // Republication slipping to 25 s gaps — far past the
        // old 8 s line, three-plus would-be kill cycles under
        // the round-1 rule — while the engine stays alive and
        // its content keeps advancing at that pace.
        let mut s = Supervisor::new(0);
        for t in 20..=170 {
            let hash = ((t - 20) / 25 + 1) as u64;
            let age = (t - 20) % 25;
            assert_eq!(
                s.observe(sample(t, hash, age, Some(10_000), None)),
                Action::None,
                "killed at t={t}"
            );
        }
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn starved_idle_silence_beyond_learned_bound_is_repaired() {
        let mut s = Supervisor::new(0);
        // Advances at 20 (first sight), 45 and 70: the learned
        // cadence is 25 s, so the window is the 60 s cap.
        assert_eq!(
            s.observe(sample(20, 1, 0, Some(10_000), None)),
            Action::None
        );
        assert_eq!(
            s.observe(sample(45, 2, 0, Some(10_000), None)),
            Action::None
        );
        assert_eq!(
            s.observe(sample(70, 3, 0, Some(10_000), None)),
            Action::None
        );
        // Silence from t=70: 59 s in, still inside the window
        // the engine's own cadence earned...
        assert_eq!(
            s.observe(sample(129, 3, 59, Some(10_000), None)),
            Action::None
        );
        // ...at 60 s of silence the verdict lands.
        assert_eq!(
            s.observe(sample(130, 3, 60, Some(10_000), None)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    #[test]
    fn content_advance_alone_is_life() {
        // No CPU channel, no IO channel: content advancing on
        // its own keeps the engine alive indefinitely. (The
        // heartbeat age is held artificially stale to isolate
        // the channel; in the field an advancing file's
        // timestamp advances with it.)
        let mut s = Supervisor::new(0);
        for t in (20..=220).step_by(5) {
            assert_eq!(
                s.observe(sample(t, t as u64, 40, None, None)),
                Action::None,
                "killed at t={t}"
            );
        }
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn io_advance_alone_is_life() {
        // Frozen content, flat CPU: IO write bytes advancing on
        // their own are life.
        let mut s = Supervisor::new(0);
        for t in (20..=220).step_by(5) {
            assert_eq!(
                s.observe(sample(t, 99, t - 20, Some(10_000), Some(t * 100))),
                Action::None,
                "killed at t={t}"
            );
        }
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn hung_engine_repaired_at_the_floor_bound() {
        // A genuinely hung engine from companion boot: no
        // publish, no CPU movement, no IO. The repair fires at
        // the 30 s floor — inside the stated 70 s bound — and
        // not a tick earlier.
        let mut s = Supervisor::new(0);
        assert_eq!(
            s.observe(sample(1, 99, 1, Some(10_000), Some(0))),
            Action::None
        );
        assert_eq!(
            s.observe(sample(30, 99, 30, Some(10_000), Some(0))),
            Action::None
        );
        assert_eq!(
            s.observe(sample(31, 99, 31, Some(10_000), Some(0))),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }

    #[test]
    fn take_first_observed_in_working_phase_is_immune() {
        // The supervisor's first sight of the take is already
        // the working phase (the listening samples were never
        // seen — the round-1 field miss). Protection runs from
        // first sight, inside the working cap.
        let mut s = Supervisor::new(0);
        assert_eq!(s.observe(healthy(20)), Action::None);
        for t in [25, 60, 100] {
            assert_eq!(
                s.observe(working(t, t - 20, 10_000)),
                Action::None,
                "killed at t={t}"
            );
        }
        assert_eq!(s.attempt_count(), 0);
    }

    #[test]
    fn cadence_resets_when_the_engine_pid_changes() {
        let mut s = Supervisor::new(0);
        // Engine A advances at a 20 s cadence: its window
        // would be the 60 s cap.
        assert_eq!(
            s.observe(sample(20, 1, 0, Some(10_000), None)),
            Action::None
        );
        assert_eq!(
            s.observe(sample(40, 2, 0, Some(10_000), None)),
            Action::None
        );
        assert_eq!(
            s.observe(sample(60, 3, 0, Some(10_000), None)),
            Action::None
        );
        // A new engine instance (pid 7777) is first seen at
        // t=70 and is silent from birth. It does not inherit
        // A's cadence: the floor window applies from first
        // sight.
        let b = |t: i64, age: i64| Observation {
            state_pid: 7777,
            ..sample(t, 9, age, Some(10_000), None)
        };
        assert_eq!(s.observe(b(70, 0)), Action::None);
        assert_eq!(s.observe(b(99, 29)), Action::None);
        assert_eq!(
            s.observe(b(100, 30)),
            Action::Restart {
                kill_first: true,
                mid_take: false
            }
        );
    }
}
