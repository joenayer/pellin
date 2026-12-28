//! Plausibility guard — the production guard measure, ported.
//!
//! The measure itself is production's, copied verbatim into the
//! nightly replay from the Lane 3 bakeoff / flowd: speech-active
//! seconds from 30 ms frames (480 samples at 16 kHz), a frame
//! counting as speech when its RMS, normalised by 32768, reaches
//! 0.004 — with a whole-duration fallback when no frame qualifies
//! (a fully silent or sub-frame take measures as its full length,
//! so its density comes out low rather than undefined). A decode
//! is plausible when its word density reaches
//! [`DENSITY_FLOOR`] words per speech-active second.
//!
//! The rescue selection mirrors the nightly replay's candidate
//! logic: when the primary decode is implausible, the densest
//! *acceptable* alternative (one that itself clears the floor)
//! takes its place; when nothing clears the floor, the primary
//! stands and the outcome is flagged implausible. At a fixed
//! speech-active denominator, densest == most words.
//!
//! Word counting is whitespace splitting, like Python's
//! `len(text.split())` in the replay (Unicode whitespace classes
//! differ at the margins; immaterial for a density measure).

/// Speech frame: 30 ms at 16 kHz (production `_SPEECH_FRAME_SAMPLES`).
const SPEECH_FRAME_SAMPLES: usize = 480;
/// Normalised-RMS speech threshold (production `_SPEECH_FRAME_RMS`).
const SPEECH_FRAME_RMS: f64 = 0.004;
const SAMPLE_RATE: f64 = 16000.0;

/// The density floor, words per speech-active second.
pub const DENSITY_FLOOR: f64 = 0.8;

/// Speech-active seconds of a take, exactly as production
/// measures it (float64 frame RMS over full frames only; the
/// sub-frame remainder is ignored unless no frame qualifies).
pub fn speech_active_seconds(samples: &[i16]) -> f64 {
    let n = samples.len();
    if n == 0 {
        return 0.0;
    }
    let frames = n / SPEECH_FRAME_SAMPLES;
    if frames == 0 {
        return n as f64 / SAMPLE_RATE;
    }
    let mut active = 0usize;
    for f in 0..frames {
        let seg = &samples[f * SPEECH_FRAME_SAMPLES..(f + 1) * SPEECH_FRAME_SAMPLES];
        let mean: f64 =
            seg.iter().map(|&x| (x as f64) * (x as f64)).sum::<f64>() / seg.len() as f64;
        if mean.sqrt() / 32768.0 >= SPEECH_FRAME_RMS {
            active += 1;
        }
    }
    let seconds = active as f64 * (SPEECH_FRAME_SAMPLES as f64 / SAMPLE_RATE);
    if seconds <= 0.0 {
        return n as f64 / SAMPLE_RATE;
    }
    seconds
}

/// Words per speech-active second; 0 when there is no measurable
/// speech (the replay's definition).
pub fn word_density(words: usize, speech_s: f64) -> f64 {
    if speech_s > 0.0 {
        words as f64 / speech_s
    } else {
        0.0
    }
}

/// Whether a decode of `words` words over `speech_s`
/// speech-active seconds clears the density floor.
pub fn is_plausible(words: usize, speech_s: f64) -> bool {
    word_density(words, speech_s) >= DENSITY_FLOOR
}

/// Acoustic shape of a take, from the same 30 ms frames the
/// speech measure counts: how many frames clear the speech
/// threshold, the longest run of them, and the loudest frame.
/// Real speech at a laptop microphone peaks far above the
/// 0.004 counting threshold; room noise that barely trips the
/// counter does not — that gap is what the scored rule below
/// uses (defect pass F3: near-silence hallucinations, a word or
/// two decoded from a sub-second noise window, cleared the
/// density floor because the window was short).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SpeechFeatures {
    /// Speech-active seconds — identical to
    /// [`speech_active_seconds`], fallback included.
    pub speech_s: f64,
    /// Frames that cleared the speech RMS threshold.
    pub active_frames: usize,
    /// Longest run of consecutive active frames.
    pub longest_run_frames: usize,
    /// Loudest frame, normalised RMS (peak over the take).
    pub peak_rms: f64,
}

/// Measure a take's acoustic shape. Frame-for-frame the same
/// counting as [`speech_active_seconds`]; that function is kept
/// verbatim for the nightly replay's parity with production.
pub fn speech_features(samples: &[i16]) -> SpeechFeatures {
    let n = samples.len();
    let mut features = SpeechFeatures {
        speech_s: 0.0,
        active_frames: 0,
        longest_run_frames: 0,
        peak_rms: 0.0,
    };
    if n == 0 {
        return features;
    }
    let frames = n / SPEECH_FRAME_SAMPLES;
    if frames == 0 {
        features.speech_s = n as f64 / SAMPLE_RATE;
        return features;
    }
    let mut run = 0usize;
    for f in 0..frames {
        let seg = &samples[f * SPEECH_FRAME_SAMPLES..(f + 1) * SPEECH_FRAME_SAMPLES];
        let mean: f64 =
            seg.iter().map(|&x| (x as f64) * (x as f64)).sum::<f64>() / seg.len() as f64;
        let rms = mean.sqrt() / 32768.0;
        if rms > features.peak_rms {
            features.peak_rms = rms;
        }
        if rms >= SPEECH_FRAME_RMS {
            features.active_frames += 1;
            run += 1;
            if run > features.longest_run_frames {
                features.longest_run_frames = run;
            }
        } else {
            run = 0;
        }
    }
    let seconds = features.active_frames as f64 * (SPEECH_FRAME_SAMPLES as f64 / SAMPLE_RATE);
    features.speech_s = if seconds <= 0.0 {
        n as f64 / SAMPLE_RATE
    } else {
        seconds
    };
    features
}

/// The peak-RMS floor of the scored rule: a take shorter than
/// [`SHORT_TAKE_SPEECH_S`] must at some point actually sound
/// like speech. Corpus calibration (Nov 8, 2026, C1): genuine
/// short takes peak at 0.038–0.143 normalised RMS; the noise
/// windows behind the field hallucinations peak under 0.007.
/// 0.02 sits between them with a 2x margin on both sides.
pub const PEAK_FLOOR: f64 = 0.02;

/// The scored rule applies its peak condition only to takes
/// under this much measured speech — the short-window habitat
/// of the hallucination hole. Longer takes keep the shipped
/// density rule exactly.
pub const SHORT_TAKE_SPEECH_S: f64 = 3.0;

/// The engine's plausibility test (defect pass F3): the shipped
/// density floor, plus — for short takes — a minimum-speech
/// energy condition. A one- or two-word decode from a fraction
/// of a second of near-silence is not speech, however dense it
/// scores against its tiny window.
pub fn is_plausible_scored(words: usize, speech_s: f64, peak_rms: f64) -> bool {
    is_plausible(words, speech_s) && (speech_s >= SHORT_TAKE_SPEECH_S || peak_rms >= PEAK_FLOOR)
}

fn word_count(text: &str) -> usize {
    text.split_whitespace().count()
}

/// The outcome of running the guard over a primary decode and
/// its alternatives.
#[derive(Debug, Clone, PartialEq)]
pub struct GuardOutcome<'a> {
    /// The text that stands after the guard.
    pub text: &'a str,
    /// True when an alternative replaced the primary.
    pub rescued: bool,
    /// True when the standing text clears the density floor.
    pub plausible: bool,
}

/// The scored guard (defect pass F3): [`guard_rescue`] with
/// the scored plausibility test applied to the primary and to
/// every rescue candidate alike.
pub fn guard_rescue_scored<'a>(
    primary: &'a str,
    alternatives: &[&'a str],
    speech_s: f64,
    peak_rms: f64,
) -> GuardOutcome<'a> {
    let scored = |text: &str| is_plausible_scored(word_count(text), speech_s, peak_rms);
    if scored(primary) {
        return GuardOutcome {
            text: primary,
            rescued: false,
            plausible: true,
        };
    }
    let best = alternatives
        .iter()
        .copied()
        .filter(|t| scored(t))
        .max_by_key(|t| word_count(t));
    match best {
        Some(text) => GuardOutcome {
            text,
            rescued: true,
            plausible: true,
        },
        None => GuardOutcome {
            text: primary,
            rescued: false,
            plausible: false,
        },
    }
}

/// Run the guard: keep a plausible primary; otherwise take the
/// densest acceptable alternative; otherwise keep the primary,
/// flagged implausible.
pub fn guard_rescue<'a>(
    primary: &'a str,
    alternatives: &[&'a str],
    speech_s: f64,
) -> GuardOutcome<'a> {
    if is_plausible(word_count(primary), speech_s) {
        return GuardOutcome {
            text: primary,
            rescued: false,
            plausible: true,
        };
    }
    let best = alternatives
        .iter()
        .copied()
        .filter(|t| is_plausible(word_count(t), speech_s))
        .max_by_key(|t| word_count(t));
    match best {
        Some(text) => GuardOutcome {
            text,
            rescued: true,
            plausible: true,
        },
        None => GuardOutcome {
            text: primary,
            rescued: false,
            plausible: false,
        },
    }
}

#[cfg(test)]
mod scored_tests {
    use super::*;

    fn loud_take(seconds: f64, peak: f64) -> Vec<i16> {
        // Silence, plus one 30 ms frame at the requested peak.
        let total = (seconds * 16000.0) as usize;
        let mut v = vec![0i16; total.max(480)];
        let amp = (peak * 32768.0) as i16;
        for s in v.iter_mut().take(480) {
            *s = amp;
        }
        v
    }

    #[test]
    fn features_match_the_shipped_measure() {
        let v = loud_take(2.0, 0.05);
        let f = speech_features(&v);
        assert_eq!(f.speech_s, speech_active_seconds(&v));
        assert_eq!(f.active_frames, 1);
        assert_eq!(f.longest_run_frames, 1);
        assert!(f.peak_rms > 0.049 && f.peak_rms < 0.051);
    }

    #[test]
    fn features_fallback_is_full_duration() {
        let v = vec![0i16; 8000];
        let f = speech_features(&v);
        assert_eq!(f.speech_s, 0.5);
        assert_eq!(f.active_frames, 0);
    }

    #[test]
    fn short_quiet_decode_is_implausible_however_dense() {
        // The field hole: 2 words scored against 0.15 s of
        // "speech" (density 13.3) from a window peaking at 0.006.
        assert!(is_plausible(2, 0.15));
        assert!(!is_plausible_scored(2, 0.15, 0.006));
        assert!(!is_plausible_scored(1, 0.62, 0.006));
    }

    #[test]
    fn short_loud_decode_stays_plausible() {
        // The corpus's genuine shorts peak at 0.038 and up:
        // "Bundles" (0.48 s, 0.080), "The A P I." (0.78 s, 0.042).
        assert!(is_plausible_scored(1, 0.48, 0.080));
        assert!(is_plausible_scored(4, 0.78, 0.042));
    }

    #[test]
    fn long_takes_keep_the_shipped_rule() {
        assert!(is_plausible_scored(10, 3.63, 0.001));
        assert!(!is_plausible_scored(1, 3.63, 0.001));
    }

    #[test]
    fn scored_rescue_demands_the_same_bar_from_candidates() {
        let outcome = guard_rescue_scored("Yeah.", &["Yes indeed."], 0.62, 0.006);
        assert!(!outcome.plausible);
        let outcome = guard_rescue_scored("Yeah.", &["Yes indeed."], 0.62, 0.08);
        assert!(outcome.plausible);
        assert!(!outcome.rescued);
    }
}
