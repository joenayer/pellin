//! Decode preparation — a direct port of production
//! `flow/stt_base.py`'s `with_decode_padding` and the tail rule
//! behind it (`trimmed_end`, `_legacy_speech_end`, `_window_rms`).
//!
//! The production docstrings carry the measurements; the shape of
//! the rule, in brief: the end is trimmed ONLY for a trailing run
//! of digital silence (windows at RMS <= 2.0 — a live room never
//! produces one) on ordinary takes, and on very long takes the
//! end is capped near 82.5 s of prepared length while never
//! landing before the legacy speech-end estimate nor more than
//! 10 s past it. Then 200 ms of silence is padded at the head and
//! 300 ms at the tail so edge words don't decode at the buffer
//! boundary. An empty take stays empty.
//!
//! Everything is exact integer/f64 arithmetic mirroring the numpy
//! original operation for operation (window RMS in float64, the
//! legacy estimator's quartile reference, its median-of-below
//! voiced-run rescue). Parity is pinned by
//! `tests/prep_port.rs` against fixtures generated from the
//! Python tree's own `tests/test_r4_clip.py` constructions run
//! through the production functions.
//!
//! Production takes `np.ndarray` and casts to int16; the app's
//! pipeline is int16 end to end, so the port takes `&[i16]`
//! directly (the cast is a no-op there).

/// OpenPhraseSplitter.WINDOW_SAMPLES in production.
const TRIM_WINDOW_SAMPLES: usize = 512;
const TRIM_PAD_MS: usize = 150;
/// Legacy estimator only: ~14 dB below the reference level.
const TRIM_FLOOR_RATIO: f64 = 0.2;
/// Legacy estimator only.
const TRIM_VOICED_RATIO: f64 = 4.0;
/// Legacy estimator only.
const TRIM_MIN_VOICED_RUN: usize = 2;
/// Windows at or below this RMS are digital silence, not room tone.
const TRIM_SILENCE_RMS: f64 = 2.0;
/// Only a trailing silent run at least this long is trimmed at all.
const TRIM_MIN_SILENT_RUN_S: f64 = 0.5;
/// End cap: end + the 0.5 s of decode pads stays at/under the
/// longest prepared length measured to decode cleanly (~83 s).
const TRIM_END_CAP_S: f64 = 82.5;
/// How far past the legacy estimate the cap may reach.
const TRIM_EST_GRACE_S: f64 = 10.0;

pub const DECODE_HEAD_PAD_MS: usize = 200;
pub const DECODE_TAIL_PAD_MS: usize = 300;

/// Per-window RMS (float64) over 512-sample windows. The final
/// partial window divides by its true sample count, exactly like
/// the padded-reshape form in production.
pub fn window_rms(samples: &[i16]) -> Vec<f64> {
    let n = samples.len();
    let count = n.div_ceil(TRIM_WINDOW_SAMPLES);
    if count == 0 {
        return Vec::new();
    }
    (0..count)
        .map(|w| {
            let start = w * TRIM_WINDOW_SAMPLES;
            let end = (start + TRIM_WINDOW_SAMPLES).min(n);
            let seg = &samples[start..end];
            let sumsq: f64 = seg.iter().map(|&x| (x as f64) * (x as f64)).sum();
            (sumsq / seg.len() as f64).sqrt()
        })
        .collect()
}

/// The pre-fix EndSilenceTrim estimate of where speech ends.
/// Retained in production ONLY as a floor for the length cap in
/// [`trimmed_end`]; ported exactly, including its quartile
/// reference, below-floor median, and voiced-run rescue.
pub fn legacy_speech_end(rms: &[f64], arr_size: usize, pad: usize) -> usize {
    let top_count = rms.len().div_ceil(4).max(1);
    let mut sorted: Vec<f64> = rms.to_vec();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let loudest = &sorted[sorted.len().saturating_sub(top_count)..];
    let reference = if loudest.is_empty() {
        0.0
    } else {
        (loudest.iter().map(|x| x * x).sum::<f64>() / loudest.len() as f64).sqrt()
    };
    if reference <= 0.0 {
        return arr_size.min(pad);
    }
    let floor = reference * TRIM_FLOOR_RATIO;
    let above: Vec<usize> = (0..rms.len()).filter(|&i| rms[i] >= floor).collect();
    if above.is_empty() {
        return arr_size.min(pad);
    }
    let last_speech = *above.last().unwrap();
    let mut end = (last_speech + 1) * TRIM_WINDOW_SAMPLES + pad;
    let mut below: Vec<f64> = rms.iter().copied().filter(|&x| x < floor).collect();
    if !below.is_empty() {
        below.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
        let silence_floor = below[below.len() / 2];
        let voiced_threshold = silence_floor * TRIM_VOICED_RATIO;
        let mut run = 0usize;
        let mut last_run_end: i64 = -1;
        for (i, &v) in rms.iter().enumerate().skip(last_speech + 1) {
            if v > voiced_threshold {
                run += 1;
                if run >= TRIM_MIN_VOICED_RUN {
                    last_run_end = i as i64;
                }
            } else {
                run = 0;
            }
        }
        if last_run_end >= 0 {
            end = end.max((last_run_end as usize + 1) * TRIM_WINDOW_SAMPLES + pad);
        }
    }
    arr_size.min(end)
}

/// End index the take should be decoded up to. See the module
/// docs; the invariant is that this never removes more than the
/// legacy rule it replaced.
pub fn trimmed_end(samples: &[i16], sample_rate: usize) -> usize {
    let n = samples.len();
    let pad = sample_rate * TRIM_PAD_MS / 1000;
    if n <= pad {
        return n;
    }
    let rms = window_rms(samples);
    let audible: Vec<usize> = (0..rms.len())
        .filter(|&i| rms[i] > TRIM_SILENCE_RMS)
        .collect();
    if audible.is_empty() {
        return n.min(pad);
    }
    let last = *audible.last().unwrap();
    let mut limit = n.min((last + 1) * TRIM_WINDOW_SAMPLES + pad);
    if n - limit < (sample_rate as f64 * TRIM_MIN_SILENT_RUN_S) as usize {
        limit = n;
    }
    let est = legacy_speech_end(&rms, n, pad);
    let cap = (sample_rate as f64 * TRIM_END_CAP_S) as usize;
    let grace = (sample_rate as f64 * TRIM_EST_GRACE_S) as usize;
    let end = limit.min(est.max(cap.min(est + grace)));
    end.max(est.min(limit))
}

/// The take prepared for offline decode: trimmed per
/// [`trimmed_end`], then silence padded at both ends. Empty
/// stays empty.
pub fn with_decode_padding(samples: &[i16], sample_rate: usize) -> Vec<i16> {
    with_pads(samples, sample_rate, DECODE_HEAD_PAD_MS)
}

/// Same trim and tail pad as [`with_decode_padding`], but NO head pad.
///
/// Why this exists (STATUS SS25, Nov 8, 2026): the dictionary-boosted
/// decoder (modified beam search + hotwords) runs away when the decode
/// buffer opens with digital silence - 200 ms of exact zeros in front
/// of a take garbles the whole decode, deterministically, while the
/// greedy decoder is unaffected and the same audio without the head
/// pad decodes cleanly. The boosted path therefore decodes without
/// the head pad; the tail pad (proven harmless there) stays.
pub fn with_decode_padding_no_head(samples: &[i16], sample_rate: usize) -> Vec<i16> {
    with_pads(samples, sample_rate, 0)
}

fn with_pads(samples: &[i16], sample_rate: usize, head_pad_ms: usize) -> Vec<i16> {
    if samples.is_empty() {
        return Vec::new();
    }
    let end = trimmed_end(samples, sample_rate);
    let head = sample_rate * head_pad_ms / 1000;
    let tail = sample_rate * DECODE_TAIL_PAD_MS / 1000;
    let mut out = Vec::with_capacity(head + end + tail);
    out.resize(head, 0);
    out.extend_from_slice(&samples[..end]);
    out.resize(head + end + tail, 0);
    out
}
