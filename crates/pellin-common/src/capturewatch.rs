//! Capture-health verdicts for a live take, as pure logic.
//!
//! The doctrine (desktop port, Nov 8, 2026): a take must never
//! ride silently to an empty verdict when the microphone is
//! delivering nothing, and a microphone that dies mid-take ends
//! the take loudly at once. The engine's tick feeds this the
//! stream's error flag, how long the take has been running, how
//! far the capture head has advanced since the take began, and
//! how long the head has been stalled; the verdict says whether
//! the take may continue.
//!
//! A healthy microphone in a silent room still delivers samples
//! (silence is data), so these rules cannot false-fire on quiet:
//! they fire only when no samples arrive at all.

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Verdict {
    /// The take may continue.
    Ok,
    /// A second in and the stream has delivered essentially
    /// nothing: no audio is arriving.
    NoAudio,
    /// The stream errored, or its head has been stalled for
    /// 1.5 s mid-take: the device died.
    Died,
}

/// Decide the health of a take in progress.
///
/// - `stream_error`: the capture stream's error callback fired.
/// - `elapsed_ms`: time since the take started.
/// - `advanced`: samples the capture head has moved since the
///   take began (at the capture's own rate).
/// - `rate`: the capture rate, samples per second.
/// - `stalled_ms`: time since the head last advanced.
pub fn verdict(
    stream_error: bool,
    elapsed_ms: u64,
    advanced: u64,
    rate: u32,
    stalled_ms: u64,
) -> Verdict {
    if stream_error {
        return Verdict::Died;
    }
    // Dead on arrival: one second in, less than a quarter
    // second of samples has ever arrived.
    if elapsed_ms >= 1_000 && advanced * 4 < rate as u64 {
        return Verdict::NoAudio;
    }
    // Died mid-take: the head has not moved for 1.5 s.
    if elapsed_ms > 1_500 && stalled_ms >= 1_500 {
        return Verdict::Died;
    }
    Verdict::Ok
}

#[cfg(test)]
mod tests {
    use super::{verdict, Verdict};

    const RATE: u32 = 48_000;

    #[test]
    fn a_healthy_take_is_ok() {
        // Flowing samples, no stall.
        assert_eq!(verdict(false, 5_000, 240_000, RATE, 10), Verdict::Ok);
        // A quiet room still flows: samples advance, verdict ok.
        assert_eq!(verdict(false, 60_000, 2_880_000, RATE, 5), Verdict::Ok);
    }

    #[test]
    fn nothing_arriving_is_no_audio_after_one_second() {
        assert_eq!(verdict(false, 999, 0, RATE, 999), Verdict::Ok);
        assert_eq!(verdict(false, 1_000, 0, RATE, 1_000), Verdict::NoAudio);
        // A trickle under a quarter second of samples still counts
        // as nothing arriving.
        assert_eq!(
            verdict(false, 2_000, RATE as u64 / 4 - 1, RATE, 0),
            Verdict::NoAudio
        );
        // Exactly a quarter second of samples is a (barely) live
        // stream.
        assert_eq!(verdict(false, 2_000, RATE as u64 / 4, RATE, 0), Verdict::Ok);
    }

    #[test]
    fn a_stream_error_is_died_at_once() {
        assert_eq!(verdict(true, 10, 0, RATE, 0), Verdict::Died);
        assert_eq!(verdict(true, 30_000, 1_440_000, RATE, 0), Verdict::Died);
    }

    #[test]
    fn a_mid_take_stall_is_died() {
        // Head moved plenty early, then stopped for 1.5 s.
        assert_eq!(verdict(false, 10_000, 480_000, RATE, 1_500), Verdict::Died);
        // 1.49 s of stall is not yet a verdict.
        assert_eq!(verdict(false, 10_000, 480_000, RATE, 1_499), Verdict::Ok);
    }
}
