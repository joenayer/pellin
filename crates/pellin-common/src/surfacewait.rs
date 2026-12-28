//! Bounded waiting for WebView2 surface creation.
//!
//! The companion creates its WebView2 surfaces — the shared
//! environment, the capsule's composition controller, the
//! sheet's composition controller — through async completion
//! handlers. The previous wait, webview2-com's
//! `wait_for_async_operation`, pumps messages until the
//! callback fires and has NO timeout: when WebView2 answers
//! slowly, the calling thread is hostage for as long as the
//! runtime takes, and the companion's own `recv_timeout`
//! sat after that wait where it could never fire first.
//!
//! Field evidence (Nov 23, 2026, Pellin.log): on a degraded
//! surface (a composition controller failure minutes
//! earlier), a sheet controller creation took 28,633 ms —
//! the healthy population is ~100 ms, worst sample 456 ms —
//! the page then took 103,445 ms to ready, and the face's
//! UI thread never logged again; Windows terminated the
//! process as hung during the next shutdown (Winsrv 10002,
//! Nov 24 01:03:05). The capsule's surface creation shows
//! the same shape once: 35,263 ms (Nov 23, 18:00).
//!
//! The rule: surface creation waits are bounded. The
//! companion pumps messages while it waits (the face stays
//! alive) and consults `wait_step` each pass; at the
//! deadline the wait aborts and the caller takes its
//! existing fallback (the down surface, the caretaker GDI
//! sheet). A completion that arrives after the deadline is
//! dropped harmlessly — the handler's send simply finds no
//! receiver.
//!
//! The deadline is 10 s: more than 20x the worst healthy
//! field sample (456 ms), so no healthy-but-loaded creation
//! is cut off, and about a third of the field failure, so a
//! wedged runtime costs seconds and a fallback, not the
//! face.

/// The hard bound on any single WebView2 creation wait,
/// in milliseconds.
pub const CONTROLLER_WAIT_DEADLINE_MS: u64 = 10_000;

/// What a surface-creation wait should do next.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WaitStep {
    /// No completion yet and the deadline has not passed:
    /// keep pumping.
    Pending,
    /// The completion arrived: use it.
    Done,
    /// The deadline passed with no completion: abort the
    /// wait and fall back.
    TimedOut,
}

/// The wait decision, pure. A received completion always
/// wins — even at the deadline, the wait ends because the
/// work finished, not because time ran out. Otherwise the
/// deadline decides.
pub fn wait_step(received: bool, elapsed_ms: u64, deadline_ms: u64) -> WaitStep {
    if received {
        return WaitStep::Done;
    }
    if elapsed_ms >= deadline_ms {
        return WaitStep::TimedOut;
    }
    WaitStep::Pending
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_received_completion_is_done_at_once() {
        assert_eq!(
            wait_step(true, 0, CONTROLLER_WAIT_DEADLINE_MS),
            WaitStep::Done
        );
        assert_eq!(
            wait_step(true, 3, CONTROLLER_WAIT_DEADLINE_MS),
            WaitStep::Done
        );
    }

    #[test]
    fn a_received_completion_wins_even_at_the_deadline() {
        assert_eq!(
            wait_step(
                true,
                CONTROLLER_WAIT_DEADLINE_MS,
                CONTROLLER_WAIT_DEADLINE_MS
            ),
            WaitStep::Done
        );
        assert_eq!(
            wait_step(
                true,
                CONTROLLER_WAIT_DEADLINE_MS + 5_000,
                CONTROLLER_WAIT_DEADLINE_MS
            ),
            WaitStep::Done
        );
    }

    #[test]
    fn no_completion_before_the_deadline_is_pending() {
        assert_eq!(
            wait_step(false, 0, CONTROLLER_WAIT_DEADLINE_MS),
            WaitStep::Pending
        );
        assert_eq!(
            wait_step(
                false,
                CONTROLLER_WAIT_DEADLINE_MS - 1,
                CONTROLLER_WAIT_DEADLINE_MS
            ),
            WaitStep::Pending
        );
    }

    #[test]
    fn no_completion_at_the_deadline_times_out() {
        assert_eq!(
            wait_step(
                false,
                CONTROLLER_WAIT_DEADLINE_MS,
                CONTROLLER_WAIT_DEADLINE_MS
            ),
            WaitStep::TimedOut
        );
    }

    #[test]
    fn no_completion_past_the_deadline_times_out() {
        assert_eq!(
            wait_step(
                false,
                CONTROLLER_WAIT_DEADLINE_MS + 1,
                CONTROLLER_WAIT_DEADLINE_MS
            ),
            WaitStep::TimedOut
        );
        assert_eq!(
            wait_step(false, 28_633, CONTROLLER_WAIT_DEADLINE_MS),
            WaitStep::TimedOut
        );
    }

    #[test]
    fn the_deadline_is_the_field_chosen_bound() {
        // 10 s: >20x the worst healthy field sample (456 ms),
        // so a loaded-but-healthy creation is never cut off;
        // ~1/3 of the Nov 23 field failure (28,633 ms), so a
        // wedged runtime is cut short.
        assert_eq!(CONTROLLER_WAIT_DEADLINE_MS, 10_000);
        const { assert!(CONTROLLER_WAIT_DEADLINE_MS > 20 * 456) };
        const { assert!(CONTROLLER_WAIT_DEADLINE_MS < 28_633) };
    }
}
