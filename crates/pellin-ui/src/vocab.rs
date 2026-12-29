//! Fixed UI vocabulary and non-negotiable product invariants (ADR-004, CONSTRAINTS.md).

/// Primary delivery verb. Never replace with `"Deliver"`.
pub const ACTION_PASTE: &str = "Paste";
/// Recovery action for orphaned or failed takes with intact audio.
pub const ACTION_TRY_AGAIN: &str = "Try again";
/// Replay action for previously pasted takes.
pub const ACTION_PASTE_AGAIN: &str = "Paste again";
/// Title of the take history sheet.
pub const SHEET_PAST_DICTATIONS: &str = "Past dictations";
/// Title of the built-in dictionary manager sheet.
pub const SHEET_MY_WORDS: &str = "My words";
/// Title of the settings sheet.
pub const SHEET_SETTINGS: &str = "Settings";
/// Label for the push-to-talk hotkey control.
pub const LABEL_SHORTCUT_KEY: &str = "Shortcut key";
/// Floating capsule invariant: never renders a logo.
pub const CAPSULE_HAS_LOGO: bool = false;

/// Returns `true` if `text` contains any forbidden `"deliver"` variant (case-insensitive,
/// whole-word check) so UI view-models never regress away from `"Paste"`.
pub fn contains_forbidden_vocabulary(text: &str) -> bool {
    text.split(|c: char| !c.is_alphabetic()).any(|word| {
        word.eq_ignore_ascii_case("deliver")
            || word.eq_ignore_ascii_case("delivered")
            || word.eq_ignore_ascii_case("delivering")
            || word.eq_ignore_ascii_case("delivery")
    })
}
