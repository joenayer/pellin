//! Queued initiation: what happens to a take-start intent —
//! the Alt+S hold chord or the Alt+D hands-free toggle — that
//! arrives while the previous take is still finishing, in
//! phase "working" (the decode) or "delivered" (the 1.2 s
//! pose). Before this module, begin_take dropped such an
//! intent silently: the press left no trace in any log, and
//! a key held from inside the window never re-fired, because
//! key auto-repeat is eaten by the ptt_active repeat guard.
//! The user had to notice the dead press and press again —
//! the field defect behind the initfix round (Nov 27, 2026):
//! "double and triple clicks every shortcut initiation".
//!
//! The rules, decided here so the engine glue stays thin:
//!
//! - An intent arriving in "working" or "delivered" is
//!   QUEUED in a single pending slot. A newer intent replaces
//!   an older queued one (the caller logs the replacement).
//! - An intent arriving in "ready" or "failed" starts now:
//!   "failed" is Entry A's path, where begin_take dismisses
//!   the failure and starts — it is never queued.
//! - Any other phase passes through to begin_take, whose own
//!   guard (now logged) decides.
//! - At each state tick, a pending intent resolves against
//!   the phase the tick observes:
//!     * "ready": a queued hands-free intent fires. A queued
//!       PTT intent fires only if the key is STILL HELD — a
//!       hold take is never started on a released key; the
//!       released case drops, and the caller logs the drop.
//!     * "working" / "delivered": still waiting, no outcome.
//!     * anything else ("failed", "listening", ...): the
//!       window the intent was queued for has closed without
//!       a ready tick — the intent is stale and drops (the
//!       caller logs it). A failure pose in particular starts
//!       a new context: only a FRESH intent dismisses it.
//! - An immediate start supersedes any pending intent: the
//!   queue is cleared whenever an intent starts now or
//!   passes through, so a stale slot can never fire later.

/// Which chord an initiation intent came from.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum IntentKind {
    /// Alt+S push-to-talk (hold, or the double-tap latch).
    Ptt,
    /// Alt+D hands-free toggle.
    HandsFree,
}

impl IntentKind {
    /// The kind's name in the engine's initiation log lines.
    #[must_use]
    pub fn label(self) -> &'static str {
        match self {
            IntentKind::Ptt => "ptt",
            IntentKind::HandsFree => "handsfree",
        }
    }
}

/// What the caller should do with an intent that just arrived.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Arrive {
    /// Start the take now (phase "ready" or "failed").
    StartNow,
    /// The intent was queued. `replaced` names the queued
    /// intent it displaced, if any, so the caller can log it.
    Queued { replaced: Option<IntentKind> },
    /// The phase neither starts nor queues (e.g. "loading",
    /// "listening"): fall through to begin_take, whose guard
    /// decides — and logs — as before.
    PassThrough,
}

/// What a state tick should do with the pending intent.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Tick {
    /// Nothing queued, or still waiting out the window.
    None,
    /// Fire the queued PTT intent as a hold take: the engine
    /// is ready and the key is still held.
    StartPtt,
    /// Fire the queued hands-free intent.
    StartHandsFree,
    /// Drop the queued PTT intent: the engine is ready but
    /// the key was released before it got there.
    DropPttReleased,
    /// Drop the queued intent: its window closed without a
    /// ready tick (the take failed, or a take is running).
    DropStale(IntentKind),
}

/// The single pending initiation slot and its decisions.
#[derive(Debug, Default)]
pub struct InitQueue {
    pending: Option<IntentKind>,
}

impl InitQueue {
    #[must_use]
    pub fn new() -> Self {
        Self { pending: None }
    }

    /// The currently queued intent, if any.
    #[must_use]
    pub fn pending(&self) -> Option<IntentKind> {
        self.pending
    }

    /// An initiation intent arrives while the engine is in
    /// `phase`. See the module docs for the rules.
    pub fn arrive(&mut self, phase: &str, kind: IntentKind) -> Arrive {
        match phase {
            "working" | "delivered" => {
                let replaced = self.pending.replace(kind);
                Arrive::Queued { replaced }
            }
            "ready" | "failed" => {
                self.pending = None;
                Arrive::StartNow
            }
            _ => {
                self.pending = None;
                Arrive::PassThrough
            }
        }
    }

    /// One state tick observes `phase`; `ptt_held` is whether
    /// the PTT key is down right now (the engine's ptt_active
    /// flag). Resolves the pending intent per the rules.
    pub fn on_tick(&mut self, phase: &str, ptt_held: bool) -> Tick {
        match phase {
            "ready" => match self.pending.take() {
                None => Tick::None,
                Some(IntentKind::HandsFree) => Tick::StartHandsFree,
                Some(IntentKind::Ptt) => {
                    if ptt_held {
                        Tick::StartPtt
                    } else {
                        Tick::DropPttReleased
                    }
                }
            },
            "working" | "delivered" => Tick::None,
            _ => match self.pending.take() {
                None => Tick::None,
                Some(kind) => Tick::DropStale(kind),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queues_during_working() {
        let mut q = InitQueue::new();
        assert_eq!(
            q.arrive("working", IntentKind::Ptt),
            Arrive::Queued { replaced: None }
        );
        assert_eq!(q.pending(), Some(IntentKind::Ptt));
    }

    #[test]
    fn queues_during_delivered() {
        let mut q = InitQueue::new();
        assert_eq!(
            q.arrive("delivered", IntentKind::HandsFree),
            Arrive::Queued { replaced: None }
        );
        assert_eq!(q.pending(), Some(IntentKind::HandsFree));
    }

    #[test]
    fn fires_on_ready_while_held() {
        let mut q = InitQueue::new();
        q.arrive("working", IntentKind::Ptt);
        assert_eq!(q.on_tick("ready", true), Tick::StartPtt);
        assert_eq!(q.pending(), None);
    }

    #[test]
    fn drops_on_ready_when_released() {
        let mut q = InitQueue::new();
        q.arrive("delivered", IntentKind::Ptt);
        assert_eq!(q.on_tick("ready", false), Tick::DropPttReleased);
        assert_eq!(q.pending(), None);
    }

    #[test]
    fn handsfree_fires_on_ready_regardless_of_ptt_key() {
        let mut held = InitQueue::new();
        held.arrive("working", IntentKind::HandsFree);
        assert_eq!(held.on_tick("ready", true), Tick::StartHandsFree);
        let mut released = InitQueue::new();
        released.arrive("working", IntentKind::HandsFree);
        assert_eq!(released.on_tick("ready", false), Tick::StartHandsFree);
    }

    #[test]
    fn failed_phase_is_not_queued() {
        // Entry A: an intent at the failure pose starts now —
        // begin_take dismisses the failure itself.
        let mut q = InitQueue::new();
        assert_eq!(q.arrive("failed", IntentKind::Ptt), Arrive::StartNow);
        assert_eq!(q.pending(), None);
        assert_eq!(q.arrive("ready", IntentKind::HandsFree), Arrive::StartNow);
        assert_eq!(q.pending(), None);
    }

    #[test]
    fn newer_intent_replaces_pending() {
        let mut q = InitQueue::new();
        assert_eq!(
            q.arrive("working", IntentKind::Ptt),
            Arrive::Queued { replaced: None }
        );
        assert_eq!(
            q.arrive("delivered", IntentKind::HandsFree),
            Arrive::Queued {
                replaced: Some(IntentKind::Ptt)
            }
        );
        assert_eq!(q.pending(), Some(IntentKind::HandsFree));
        assert_eq!(q.on_tick("ready", false), Tick::StartHandsFree);
    }

    #[test]
    fn tick_during_window_keeps_pending() {
        let mut q = InitQueue::new();
        q.arrive("working", IntentKind::Ptt);
        assert_eq!(q.on_tick("working", true), Tick::None);
        assert_eq!(q.on_tick("delivered", true), Tick::None);
        assert_eq!(q.pending(), Some(IntentKind::Ptt));
        assert_eq!(q.on_tick("ready", true), Tick::StartPtt);
    }

    #[test]
    fn pending_drops_stale_when_take_fails() {
        let mut q = InitQueue::new();
        q.arrive("working", IntentKind::Ptt);
        assert_eq!(q.on_tick("failed", true), Tick::DropStale(IntentKind::Ptt));
        assert_eq!(q.pending(), None);
    }

    #[test]
    fn other_phases_pass_through() {
        let mut q = InitQueue::new();
        assert_eq!(q.arrive("loading", IntentKind::Ptt), Arrive::PassThrough);
        assert_eq!(
            q.arrive("listening", IntentKind::HandsFree),
            Arrive::PassThrough
        );
        assert_eq!(q.pending(), None);
    }

    #[test]
    fn immediate_start_supersedes_pending() {
        // The ready tick had not run yet when a fresh intent
        // arrived at "ready": it starts now, and the stale
        // slot must not fire a second take afterwards.
        let mut q = InitQueue::new();
        q.arrive("working", IntentKind::Ptt);
        assert_eq!(q.arrive("ready", IntentKind::HandsFree), Arrive::StartNow);
        assert_eq!(q.pending(), None);
        assert_eq!(q.on_tick("ready", true), Tick::None);
    }

    #[test]
    fn empty_queue_ticks_quietly() {
        let mut q = InitQueue::new();
        assert_eq!(q.on_tick("ready", true), Tick::None);
        assert_eq!(q.on_tick("failed", false), Tick::None);
        assert_eq!(q.on_tick("working", false), Tick::None);
    }
}
