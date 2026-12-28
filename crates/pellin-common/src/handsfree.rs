//! The hands-free toggle key (Alt+D) as a pure decision, so the
//! behaviour is testable off the hook (Job 2 phase 2, F2; design in
//! job2/altd.md).
//!
//! The engine's hook glue turns a chord press into a posted
//! message; the window proc asks this function what the press
//! means. The rules, from the design:
//!
//! - Idle: the press starts a hands-free take. It must neither
//!   arm nor consume the Alt+S double-tap gesture — that
//!   bookkeeping belongs to the PTT chord alone, so this decision
//!   is made without reading it and the caller must not write it.
//! - A hands-free take is open: the press finishes it.
//! - A hold take is open: the press is ignored — a toggle key
//!   never hijacks a take the user is holding open with Alt+S.

/// What one hands-free chord press should do.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ToggleAction {
    /// Start a hands-free take.
    Start,
    /// Finish the open hands-free take.
    Stop,
    /// Do nothing (a hold take owns the microphone right now).
    Ignore,
}

/// Decide one hands-free toggle press from the take state alone.
#[must_use]
pub fn toggle_action(in_take: bool, handsfree: bool) -> ToggleAction {
    match (in_take, handsfree) {
        (false, _) => ToggleAction::Start,
        (true, true) => ToggleAction::Stop,
        (true, false) => ToggleAction::Ignore,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn idle_press_starts() {
        assert_eq!(toggle_action(false, false), ToggleAction::Start);
        // The handsfree flag is meaningless while idle; start wins.
        assert_eq!(toggle_action(false, true), ToggleAction::Start);
    }

    #[test]
    fn press_during_handsfree_stops() {
        assert_eq!(toggle_action(true, true), ToggleAction::Stop);
    }

    #[test]
    fn press_during_hold_is_ignored() {
        assert_eq!(toggle_action(true, false), ToggleAction::Ignore);
    }
}
