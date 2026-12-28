//! Hands-free silence auto-stop as pure logic (Job 2 phase 2,
//! F3; inventory item #5).
//!
//! The old app auto-ended a hands-free session after 15 s of
//! continuous silence (Joel's setting: on, 15 s); the pair had
//! none, so a forgotten hands-free take could hold the microphone
//! open indefinitely. The engine's tick feeds this tracker the
//! capture level while a hands-free take is open; when the level
//! has stayed under the silence threshold for the whole limit,
//! the tracker says stop — once — and the engine finishes the
//! take (the words captured so far are decoded and delivered
//! exactly as if the user had pressed the key).
//!
//! The threshold is deliberately near the floor: the level is
//! the capture's RMS meter scaled x5 (see the engine's
//! `Capture::level`), so 0.02 is roughly -48 dBFS — a quiet room,
//! far below any speech. The failure mode this chooses is safe:
//! in a noisy room the stop may never fire, but it can never cut
//! off speech.

/// Capture level under which a take counts as silent.
pub const LEVEL_THRESHOLD: f32 = 0.02;

/// Tracks continuous silence against a limit. Feed it one
/// observation per engine tick while a hands-free take is open;
/// construct or `reset` it when the take begins.
#[derive(Debug, Clone)]
pub struct SilenceStop {
    limit_ms: u64,
    since_ms: Option<u64>,
}

impl SilenceStop {
    /// A tracker with the given limit in seconds. A limit of
    /// zero (or negative) disables the auto-stop entirely.
    #[must_use]
    pub fn new(limit_s: f64) -> Self {
        let limit_ms = if limit_s > 0.0 {
            (limit_s * 1000.0) as u64
        } else {
            0
        };
        SilenceStop {
            limit_ms,
            since_ms: None,
        }
    }

    /// Forget any accumulated silence (a new take begins).
    pub fn reset(&mut self) {
        self.since_ms = None;
    }

    /// Observe the capture level at `now_ms`. Returns true
    /// exactly once — at the first observation where the silence
    /// has lasted the whole limit. Any sound at or above
    /// [`LEVEL_THRESHOLD`] restarts the clock.
    pub fn observe(&mut self, now_ms: u64, level: f32) -> bool {
        if self.limit_ms == 0 {
            return false;
        }
        if level >= LEVEL_THRESHOLD {
            self.since_ms = None;
            return false;
        }
        match self.since_ms {
            None => {
                self.since_ms = Some(now_ms);
                false
            }
            Some(since) => {
                if now_ms.saturating_sub(since) >= self.limit_ms {
                    self.since_ms = None;
                    true
                } else {
                    false
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Feed silence every 100 ms from t0 for `secs` seconds;
    /// return the times at which the stop fired.
    fn run_silence(t: &mut SilenceStop, t0: u64, secs: u64) -> Vec<u64> {
        let mut fired = Vec::new();
        for step in 0..=(secs * 10) {
            let now = t0 + step * 100;
            if t.observe(now, 0.0) {
                fired.push(now);
            }
        }
        fired
    }

    #[test]
    fn fires_once_at_the_limit() {
        let mut t = SilenceStop::new(15.0);
        let fired = run_silence(&mut t, 1_000, 20);
        assert_eq!(fired, vec![16_000]);
    }

    #[test]
    fn speech_restarts_the_clock() {
        let mut t = SilenceStop::new(15.0);
        // 14 s of silence: no fire.
        assert!(run_silence(&mut t, 0, 14).is_empty());
        // One tick of speech at t=14.1 s.
        assert!(!t.observe(14_100, 0.5));
        // Another 14 s of silence: still no fire.
        assert!(run_silence(&mut t, 14_200, 14).is_empty());
        // The full 15 s after the blip: fires at 29.2 s
        // (silence clock restarted at the first silent tick,
        // t=14.2 s, after the speech tick at 14.1 s).
        assert_eq!(run_silence(&mut t, 28_200, 2), vec![29_200]);
    }

    #[test]
    fn disabled_never_fires() {
        let mut t = SilenceStop::new(0.0);
        assert!(run_silence(&mut t, 0, 60).is_empty());
        let mut t = SilenceStop::new(-5.0);
        assert!(run_silence(&mut t, 0, 60).is_empty());
    }

    #[test]
    fn level_at_threshold_counts_as_sound() {
        let mut t = SilenceStop::new(15.0);
        assert!(run_silence(&mut t, 0, 14).is_empty());
        assert!(!t.observe(14_100, LEVEL_THRESHOLD));
        assert!(run_silence(&mut t, 14_200, 14).is_empty());
    }

    #[test]
    fn reset_forgets_accumulated_silence() {
        let mut t = SilenceStop::new(15.0);
        assert!(run_silence(&mut t, 0, 14).is_empty());
        t.reset();
        assert!(run_silence(&mut t, 20_000, 14).is_empty());
        assert_eq!(run_silence(&mut t, 34_100, 2), vec![35_000]);
    }
}
