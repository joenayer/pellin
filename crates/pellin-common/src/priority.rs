//! Working-phase priority lift — the pure decision logic
//! (Proposal 1, Nov 23, 2026).
//!
//! Step 0 of the priority-lift job measured the live engine's
//! scheduler class directly (job4/PRIORITYFIX-REPORT.md):
//! BelowNormal (0x4000), inherited at launch — Task Scheduler
//! roots its task trees at BelowNormal and the identical binary
//! reads Normal under a Normal parent — while its
//! power-throttling state was already opted out by the
//! placement fix. The class is a separate, untouched lever, and
//! under the Nov 23 saturation the BelowNormal decode starved
//! 10–13x. This module decides, from a read priority class,
//! whether the engine lifts for a take's working phase and what
//! it restores afterwards. It makes no OS calls; the engine's
//! glue reads the current class, asks here, applies
//! SetPriorityClass, and restores on scope exit.
//!
//! The doctrine, in one paragraph: lift only a class that ranks
//! BELOW Normal, only ever TO Normal — never above it (the
//! engine must never be able to starve the user's own
//! foreground apps or the companion) — and never touch a class
//! at or above Normal, or one we do not recognise. The restore
//! target is the class read at engage time, held by the book
//! until restore, so what was found is exactly what is put
//! back.

/// Priority class values (Win32). Declared here so the decision
/// logic is testable off-Windows; the engine's glue passes the
/// same values to SetPriorityClass.
pub const IDLE_PRIORITY_CLASS: u32 = 0x40;
pub const BELOW_NORMAL_PRIORITY_CLASS: u32 = 0x4000;
pub const NORMAL_PRIORITY_CLASS: u32 = 0x20;
pub const ABOVE_NORMAL_PRIORITY_CLASS: u32 = 0x8000;
pub const HIGH_PRIORITY_CLASS: u32 = 0x80;
pub const REALTIME_PRIORITY_CLASS: u32 = 0x100;

/// Human label for a priority class value, for the engine log.
pub fn class_label(class: u32) -> &'static str {
    match class {
        IDLE_PRIORITY_CLASS => "IDLE",
        BELOW_NORMAL_PRIORITY_CLASS => "BELOW_NORMAL",
        NORMAL_PRIORITY_CLASS => "NORMAL",
        ABOVE_NORMAL_PRIORITY_CLASS => "ABOVE_NORMAL",
        HIGH_PRIORITY_CLASS => "HIGH",
        REALTIME_PRIORITY_CLASS => "REALTIME",
        _ => "UNKNOWN",
    }
}

/// True when `class` ranks below Normal in scheduling rank.
/// Only Idle and BelowNormal qualify — the two classes a lift
/// may touch. An unrecognised value is not "below Normal"; it
/// is unknown, and unknown classes are left alone.
pub fn ranks_below_normal(class: u32) -> bool {
    matches!(class, IDLE_PRIORITY_CLASS | BELOW_NORMAL_PRIORITY_CLASS)
}

/// What the glue should do with the process class for one
/// working phase.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LiftPlan {
    /// Set the class to `to` now; restore `from` at phase end.
    Lift { from: u32, to: u32 },
    /// Leave the class exactly as found (at/above Normal, or
    /// unrecognised); nothing to restore.
    Leave { current: u32 },
}

/// The lift decision for a class read at working-phase entry.
pub fn plan_lift(current: u32) -> LiftPlan {
    if ranks_below_normal(current) {
        LiftPlan::Lift {
            from: current,
            to: NORMAL_PRIORITY_CLASS,
        }
    } else {
        LiftPlan::Leave { current }
    }
}

/// Engage/restore bookkeeping for one working phase. The
/// engine's scope guard holds one of these: `engage` decides
/// and records the restore target; `restore_target` hands it
/// back exactly once.
#[derive(Clone, Copy, Debug, Default)]
pub struct LiftBook {
    restore_to: Option<u32>,
}

impl LiftBook {
    pub fn new() -> Self {
        Self { restore_to: None }
    }

    /// Decide the plan for `current` and record the restore
    /// target. A second engage while one is outstanding keeps
    /// the FIRST target — the class the process actually came
    /// from — so nested phases can never restore to a lifted
    /// class by mistake.
    pub fn engage(&mut self, current: u32) -> LiftPlan {
        let plan = plan_lift(current);
        if self.restore_to.is_none() {
            if let LiftPlan::Lift { from, .. } = plan {
                self.restore_to = Some(from);
            }
        }
        plan
    }

    /// The class to restore at phase end, if a lift is
    /// outstanding. Consumes the target: a second call returns
    /// None.
    pub fn restore_target(&mut self) -> Option<u32> {
        self.restore_to.take()
    }

    /// True while a lift is outstanding.
    pub fn is_lifted(&self) -> bool {
        self.restore_to.is_some()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn labels_cover_every_class_and_unknown() {
        assert_eq!(class_label(IDLE_PRIORITY_CLASS), "IDLE");
        assert_eq!(class_label(BELOW_NORMAL_PRIORITY_CLASS), "BELOW_NORMAL");
        assert_eq!(class_label(NORMAL_PRIORITY_CLASS), "NORMAL");
        assert_eq!(class_label(ABOVE_NORMAL_PRIORITY_CLASS), "ABOVE_NORMAL");
        assert_eq!(class_label(HIGH_PRIORITY_CLASS), "HIGH");
        assert_eq!(class_label(REALTIME_PRIORITY_CLASS), "REALTIME");
        assert_eq!(class_label(0), "UNKNOWN");
        assert_eq!(class_label(0xdead_beef), "UNKNOWN");
    }

    #[test]
    fn only_idle_and_below_normal_rank_below_normal() {
        assert!(ranks_below_normal(IDLE_PRIORITY_CLASS));
        assert!(ranks_below_normal(BELOW_NORMAL_PRIORITY_CLASS));
        assert!(!ranks_below_normal(NORMAL_PRIORITY_CLASS));
        assert!(!ranks_below_normal(ABOVE_NORMAL_PRIORITY_CLASS));
        assert!(!ranks_below_normal(HIGH_PRIORITY_CLASS));
        assert!(!ranks_below_normal(REALTIME_PRIORITY_CLASS));
        assert!(!ranks_below_normal(0));
    }

    #[test]
    fn below_normal_lifts_to_normal_never_above() {
        assert_eq!(
            plan_lift(BELOW_NORMAL_PRIORITY_CLASS),
            LiftPlan::Lift {
                from: BELOW_NORMAL_PRIORITY_CLASS,
                to: NORMAL_PRIORITY_CLASS
            }
        );
        assert_eq!(
            plan_lift(IDLE_PRIORITY_CLASS),
            LiftPlan::Lift {
                from: IDLE_PRIORITY_CLASS,
                to: NORMAL_PRIORITY_CLASS
            }
        );
    }

    #[test]
    fn at_or_above_normal_is_left_alone() {
        for class in [
            NORMAL_PRIORITY_CLASS,
            ABOVE_NORMAL_PRIORITY_CLASS,
            HIGH_PRIORITY_CLASS,
            REALTIME_PRIORITY_CLASS,
        ] {
            assert_eq!(plan_lift(class), LiftPlan::Leave { current: class });
        }
    }

    #[test]
    fn unrecognised_class_is_left_alone() {
        // GetPriorityClass returns 0 on failure; a failed read
        // must never become a lift or a restore.
        assert_eq!(plan_lift(0), LiftPlan::Leave { current: 0 });
        assert_eq!(plan_lift(0x1234), LiftPlan::Leave { current: 0x1234 });
    }

    #[test]
    fn book_records_and_consumes_the_restore_target() {
        let mut book = LiftBook::new();
        assert!(!book.is_lifted());
        assert_eq!(book.restore_target(), None);
        let plan = book.engage(BELOW_NORMAL_PRIORITY_CLASS);
        assert_eq!(
            plan,
            LiftPlan::Lift {
                from: BELOW_NORMAL_PRIORITY_CLASS,
                to: NORMAL_PRIORITY_CLASS
            }
        );
        assert!(book.is_lifted());
        assert_eq!(book.restore_target(), Some(BELOW_NORMAL_PRIORITY_CLASS));
        assert!(!book.is_lifted());
        assert_eq!(book.restore_target(), None);
    }

    #[test]
    fn book_records_nothing_when_no_lift() {
        let mut book = LiftBook::new();
        assert_eq!(
            book.engage(NORMAL_PRIORITY_CLASS),
            LiftPlan::Leave {
                current: NORMAL_PRIORITY_CLASS
            }
        );
        assert!(!book.is_lifted());
        assert_eq!(book.restore_target(), None);
    }

    #[test]
    fn nested_engage_keeps_the_first_restore_target() {
        let mut book = LiftBook::new();
        let _ = book.engage(BELOW_NORMAL_PRIORITY_CLASS);
        // A nested phase reading the already-lifted class plans
        // no lift and must not overwrite the restore target.
        assert_eq!(
            book.engage(NORMAL_PRIORITY_CLASS),
            LiftPlan::Leave {
                current: NORMAL_PRIORITY_CLASS
            }
        );
        assert_eq!(book.restore_target(), Some(BELOW_NORMAL_PRIORITY_CLASS));
    }
}
