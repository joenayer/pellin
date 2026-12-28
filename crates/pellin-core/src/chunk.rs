//! Pause-aligned chunk splitting for long takes.
//!
//! The first-principles design study's length-cliff evidence
//! (DESIGN.md, Nov 2026): whole-buffer decodes fall off a cliff past
//! ~83 s of prepared audio (recall 0.93 → 0.45), while pause-aligned
//! chunking holds 1.000 recall and is faster. This module chooses the
//! split points; the caller decodes each span and joins the texts.
//!
//! Rule: prepared audio at or under [`CHUNK_THRESHOLD_SAMPLES`] is
//! never split. Above it, nominal boundaries every
//! [`CHUNK_TARGET_SAMPLES`] are each moved to the quietest
//! 512-sample window within ±[`SEARCH_SAMPLES`], so chunks end in
//! pauses, not mid-word. Boundaries are strictly increasing and at
//! least [`MIN_CHUNK_SAMPLES`] apart.

use crate::prep::window_rms;

/// Above this prepared length, splitting applies (~80 s at 16 kHz).
pub const CHUNK_THRESHOLD_SAMPLES: usize = 80 * 16_000;
/// Nominal chunk length (~40 s at 16 kHz).
pub const CHUNK_TARGET_SAMPLES: usize = 40 * 16_000;
/// How far a boundary may wander to find a pause (±8 s).
pub const SEARCH_SAMPLES: usize = 8 * 16_000;
/// No chunk shorter than this (~10 s).
pub const MIN_CHUNK_SAMPLES: usize = 10 * 16_000;

/// Split points (sample indices, excluding 0 and `samples.len()`)
/// for a prepared buffer. Empty when no split is needed.
#[must_use]
pub fn split_points(samples: &[i16]) -> Vec<usize> {
    let n = samples.len();
    if n <= CHUNK_THRESHOLD_SAMPLES {
        return Vec::new();
    }
    let rms = window_rms(samples); // 512-sample windows
    let frame = 512usize;
    let mut points: Vec<usize> = Vec::new();
    let mut nominal = CHUNK_TARGET_SAMPLES;
    while nominal + MIN_CHUNK_SAMPLES < n {
        let lo = nominal.saturating_sub(SEARCH_SAMPLES);
        let hi = (nominal + SEARCH_SAMPLES).min(n - MIN_CHUNK_SAMPLES);
        let lo_f = lo / frame;
        let hi_f = (hi / frame).min(rms.len());
        let mut best_f = lo_f;
        let mut best_r = f64::INFINITY;
        for (f, &r) in rms.iter().enumerate().take(hi_f).skip(lo_f) {
            if r < best_r {
                best_r = r;
                best_f = f;
            }
        }
        let point = (best_f * frame).clamp(lo, hi.max(lo));
        let prev = points.last().copied().unwrap_or(0);
        if point >= prev + MIN_CHUNK_SAMPLES && point + MIN_CHUNK_SAMPLES <= n {
            points.push(point);
        }
        nominal += CHUNK_TARGET_SAMPLES;
    }
    points
}

/// The spans `[start, end)` covering the whole buffer, in order.
#[must_use]
pub fn spans(samples: &[i16]) -> Vec<(usize, usize)> {
    let pts = split_points(samples);
    let mut out = Vec::with_capacity(pts.len() + 1);
    let mut prev = 0;
    for &p in &pts {
        out.push((prev, p));
        prev = p;
    }
    out.push((prev, samples.len()));
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tone(len: usize, amp: i16) -> Vec<i16> {
        (0..len)
            .map(|i| if i % 97 < 48 { amp } else { -amp })
            .collect()
    }

    #[test]
    fn short_input_never_splits() {
        let s = tone(CHUNK_THRESHOLD_SAMPLES, 5_000);
        assert!(split_points(&s).is_empty());
        assert_eq!(spans(&s), vec![(0, CHUNK_THRESHOLD_SAMPLES)]);
    }

    #[test]
    fn boundary_lands_in_the_silence_gap() {
        // 90 s of loud tone with a 2 s silence gap centred at 40 s.
        let mut s = tone(90 * 16_000, 6_000);
        let gap_start = 39 * 16_000;
        for x in &mut s[gap_start..gap_start + 2 * 16_000] {
            *x = 0;
        }
        let pts = split_points(&s);
        assert_eq!(pts.len(), 1, "expected one split, got {pts:?}");
        let p = pts[0];
        assert!(
            p >= gap_start && p <= gap_start + 2 * 16_000,
            "split {p} not inside the silence gap at {gap_start}"
        );
    }

    #[test]
    fn spans_cover_and_are_monotone() {
        // 200 s: expects splits near 40/80/120/160 s.
        let s = tone(200 * 16_000, 4_000);
        let sp = spans(&s);
        assert!(sp.len() >= 4, "expected >=4 spans, got {}", sp.len());
        assert_eq!(sp.first().unwrap().0, 0);
        assert_eq!(sp.last().unwrap().1, s.len());
        for w in sp.windows(2) {
            assert_eq!(w[0].1, w[1].0, "spans must be contiguous");
            assert!(w[1].1 - w[1].0 >= MIN_CHUNK_SAMPLES);
        }
    }
}
