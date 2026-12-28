//! Entry A's failure keyboard contract as a pure state machine,
//! so the behaviour is testable off the hook: while a failure
//! shows, only Enter (retry) and Esc (dismiss) are held, and
//! they are held only until any other key is pressed. The
//! hotkey is the caller's business (a fresh hold takes the
//! failure over — see the engine's begin_take). The engine's
//! hook glue turns actions into posts and swallows held keys.

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Key {
    Enter,
    Esc,
    Other,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Action {
    /// Swallow the key and retry the failed take.
    Retry,
    /// Swallow the key and dismiss the failure.
    Dismiss,
    /// Hold released (or never held): the key passes through.
    Pass,
}

/// Decide one keydown while a failure is showing. `armed` is
/// the hold state carried between keys; the returned bool is
/// the new hold state.
pub fn on_key(armed: bool, key: Key) -> (Action, bool) {
    if !armed {
        return (Action::Pass, false);
    }
    match key {
        Key::Enter => (Action::Retry, true),
        Key::Esc => (Action::Dismiss, true),
        Key::Other => (Action::Pass, false),
    }
}

#[cfg(test)]
mod tests {
    use super::{on_key, Action, Key};

    #[test]
    fn enter_retries_and_esc_dismisses_while_armed() {
        assert_eq!(on_key(true, Key::Enter), (Action::Retry, true));
        assert_eq!(on_key(true, Key::Esc), (Action::Dismiss, true));
    }

    #[test]
    fn any_other_key_releases_the_hold_for_good() {
        let (action, armed) = on_key(true, Key::Other);
        assert_eq!(action, Action::Pass);
        assert!(!armed);
        // After release, Enter and Esc are the user's own again.
        assert_eq!(on_key(armed, Key::Enter), (Action::Pass, false));
        assert_eq!(on_key(armed, Key::Esc), (Action::Pass, false));
    }

    #[test]
    fn disarmed_from_the_start_passes_everything() {
        for key in [Key::Enter, Key::Esc, Key::Other] {
            assert_eq!(on_key(false, key), (Action::Pass, false));
        }
    }
}
