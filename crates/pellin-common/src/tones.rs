//! Sound feedback (earcons) as pure rendering (Job 2 phase 2,
//! F5; inventory item #8).
//!
//! The old app played a short tone at take start, at stop, on
//! delivery, and on failure — the eyes-free "it landed"
//! confirmation — with the style set to soft and the volume
//! raised to 100. The pair had no tones. This module renders the
//! four tones to in-memory WAV bytes; the companion plays them
//! through PlaySoundW (SND_MEMORY) on the matching phase
//! transitions. Rendering here, in shared code, keeps the tones
//! testable off Windows: shape, duration, and volume behaviour
//! are pinned by the tests below.
//!
//! The tones are simple synthesized sine figures — a soft
//! two-note rise for start, a single falling note for stop, a
//! warm decaying ding for delivered, a low double pulse for
//! failed. They are tones, not music; nothing is sampled or
//! copied from anywhere.

/// Sample rate of the rendered WAVs (Hz). PlaySoundW handles it
/// natively; 22050 keeps the buffers small.
pub const SAMPLE_RATE: u32 = 22_050;

/// Which earcon to render.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Tone {
    /// Recording started (hands-free or hold).
    Start,
    /// Recording stopped; decode begins.
    Stop,
    /// The take was delivered.
    Delivered,
    /// The take failed.
    Failed,
}

/// One segment of a tone figure: a sine at `freq` Hz for `ms`
/// milliseconds. `decay` shapes an exponential fall across the
/// segment (1.0 = steady); every segment also gets short
/// raised-cosine attack/release edges so nothing clicks.
struct Seg {
    freq: f32,
    ms: u32,
    decay: f32,
    gap_after_ms: u32,
}

fn figure(tone: Tone) -> Vec<Seg> {
    match tone {
        Tone::Start => vec![
            Seg {
                freq: 660.0,
                ms: 80,
                decay: 1.0,
                gap_after_ms: 20,
            },
            Seg {
                freq: 880.0,
                ms: 100,
                decay: 1.0,
                gap_after_ms: 0,
            },
        ],
        Tone::Stop => vec![Seg {
            freq: 494.0,
            ms: 120,
            decay: 1.6,
            gap_after_ms: 0,
        }],
        Tone::Delivered => vec![Seg {
            freq: 880.0,
            ms: 260,
            decay: 3.2,
            gap_after_ms: 0,
        }],
        Tone::Failed => vec![
            Seg {
                freq: 185.0,
                ms: 90,
                decay: 1.0,
                gap_after_ms: 60,
            },
            Seg {
                freq: 185.0,
                ms: 90,
                decay: 1.0,
                gap_after_ms: 0,
            },
        ],
    }
}

/// Total duration of a tone in milliseconds (segments + gaps).
#[must_use]
pub fn duration_ms(tone: Tone) -> u32 {
    figure(tone).iter().map(|s| s.ms + s.gap_after_ms).sum()
}

/// Render a tone to a complete 16-bit mono WAV file in memory.
/// `volume` is the old app's 0..=100 scale (Joel's setting: 100);
/// it scales the peak amplitude linearly, with full volume
/// peaking at half of full scale — soft, never harsh.
#[must_use]
pub fn render(tone: Tone, volume: u32) -> Vec<u8> {
    let gain = (volume.min(100) as f32 / 100.0) * 0.5;
    let mut samples: Vec<i16> = Vec::new();
    for seg in figure(tone) {
        let n = (SAMPLE_RATE * seg.ms / 1000) as usize;
        let edge = ((SAMPLE_RATE as f32 * 0.008) as usize).max(1);
        for i in 0..n {
            let t = i as f32 / SAMPLE_RATE as f32;
            let frac = i as f32 / n.max(1) as f32;
            let mut env = (-frac * seg.decay).exp();
            if i < edge {
                let x = i as f32 / edge as f32;
                env *= 0.5 - 0.5 * (std::f32::consts::PI * x).cos();
            }
            if n - i <= edge {
                let x = (n - i) as f32 / edge as f32;
                env *= 0.5 - 0.5 * (std::f32::consts::PI * x).cos();
            }
            let mut v = (2.0 * std::f32::consts::PI * seg.freq * t).sin();
            if tone == Tone::Delivered {
                // A touch of second harmonic is what makes it a ding.
                v = v * 0.85 + (2.0 * std::f32::consts::PI * seg.freq * 2.0 * t).sin() * 0.15;
            }
            let s = (v * env * gain * 32767.0).clamp(-32767.0, 32767.0);
            samples.push(s as i16);
        }
        let gap = (SAMPLE_RATE * seg.gap_after_ms / 1000) as usize;
        samples.extend(std::iter::repeat_n(0i16, gap));
    }
    wav_bytes(&samples)
}

/// Wrap 16-bit mono samples in a RIFF/WAVE container.
fn wav_bytes(samples: &[i16]) -> Vec<u8> {
    let data_len = (samples.len() * 2) as u32;
    let mut out = Vec::with_capacity(44 + samples.len() * 2);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len).to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&SAMPLE_RATE.to_le_bytes());
    out.extend_from_slice(&(SAMPLE_RATE * 2).to_le_bytes()); // byte rate
    out.extend_from_slice(&2u16.to_le_bytes()); // block align
    out.extend_from_slice(&16u16.to_le_bytes()); // bits per sample
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for s in samples {
        out.extend_from_slice(&s.to_le_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn samples_of(wav: &[u8]) -> Vec<i16> {
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(&wav[12..16], b"fmt ");
        assert_eq!(&wav[36..40], b"data");
        let data_len = u32::from_le_bytes(wav[40..44].try_into().unwrap()) as usize;
        assert_eq!(wav.len(), 44 + data_len);
        wav[44..]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|c| i16::from_le_bytes([c[0], c[1]]))
            .collect()
    }

    fn peak(wav: &[u8]) -> i32 {
        samples_of(wav)
            .iter()
            .map(|s| (*s as i32).abs())
            .max()
            .unwrap_or(0)
    }

    #[test]
    fn durations_are_the_designed_ones() {
        assert_eq!(duration_ms(Tone::Start), 200);
        assert_eq!(duration_ms(Tone::Stop), 120);
        assert_eq!(duration_ms(Tone::Delivered), 260);
        assert_eq!(duration_ms(Tone::Failed), 240);
        for tone in [Tone::Start, Tone::Stop, Tone::Delivered, Tone::Failed] {
            let wav = render(tone, 100);
            let got = samples_of(&wav).len() as u32 * 1000 / SAMPLE_RATE;
            assert!((got as i32 - duration_ms(tone) as i32).abs() <= 1);
        }
    }

    #[test]
    fn volume_scales_the_peak() {
        let full = peak(&render(Tone::Delivered, 100));
        // The ding decays (envelope exp(-3.2x)) under an 8 ms
        // attack edge, so its peak lands near 0.4 of full scale
        // rather than the 0.5 gain ceiling.
        assert!((11_500..=15_500).contains(&full), "peak {full}");
        let half = peak(&render(Tone::Delivered, 50));
        assert!((half as f32 - full as f32 * 0.5).abs() <= full as f32 * 0.06);
        let silent = render(Tone::Delivered, 0);
        assert!(samples_of(&silent).iter().all(|s| *s == 0));
        // Over-100 clamps to the 100 rendering.
        assert_eq!(render(Tone::Stop, 250), render(Tone::Stop, 100));
    }

    #[test]
    fn the_four_tones_differ() {
        let all = [
            render(Tone::Start, 100),
            render(Tone::Stop, 100),
            render(Tone::Delivered, 100),
            render(Tone::Failed, 100),
        ];
        for i in 0..all.len() {
            for j in i + 1..all.len() {
                assert_ne!(all[i], all[j]);
            }
        }
    }
}
