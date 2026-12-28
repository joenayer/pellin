//! Frame gate for the companion's capsule — the render-loop fix
//! (Nov 8, 2026). The companion used to repaint its capsule on
//! every 16 ms animation tick for as long as the capsule was
//! visible: a full GDI repaint, a fresh window region, and a
//! window reposition ~62 times a second, including for the whole
//! lifetime of a static failure capsule. The load was worst
//! exactly during a take, when the decoder wants the processor.
//!
//! The rule now: **repaint only when the frame would actually
//! change.** The companion's glue reduces everything its paint
//! can draw to a [`FrameSig`] — phase, current width, opacity,
//! the 25 meter ticks as a bitmask, a quantized animation stage
//! for the brief time-based transitions, the failure line, the
//! theme — and this gate compares it with the last rendered
//! frame. Identical means skip: no paint, no region, no window
//! calls at all. The window region is re-allocated only when the
//! capsule's size actually changes. After [`SETTLE_STREAK`]
//! consecutive unchanged frames the gate reports `settled`, and
//! the glue stops the 16 ms timer outright; static states —
//! above all a waiting failure capsule — then cost exactly
//! nothing until new state arrives.
//!
//! The pure logic lives here so the counts are provable
//! off-device (see the tests): the same sequences the on-device
//! fixture mode would drive.

/// Consecutive unchanged frames after which the frame is
/// considered settled and the animation timer may stop.
pub const SETTLE_STREAK: u32 = 3;

/// Everything the capsule's paint can vary with, reduced to
/// comparable values. The glue computes this from the same
/// inputs paint draws from, so the signature can never disagree
/// with the drawing.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FrameSig {
    /// Glue-mapped phase bucket (incl. placement as its own).
    pub phase: u8,
    /// Current (possibly mid-animation) capsule width, logical px.
    pub width: i32,
    /// Current opacity byte.
    pub opacity: u8,
    /// The 25 meter ticks as a bitmask (0 when not applicable).
    pub ticks: u32,
    /// Quantized stage for the brief time-based animations: the
    /// delivered check/pulse timeline, or the hands-free ring
    /// pulse (which carries meaning and keeps animating, at a
    /// quantized rate far below the old 62 fps).
    pub aux_stage: i32,
    /// Hash of the failure line + failure kind.
    pub line_hash: u64,
    /// Dark theme.
    pub dark: bool,
}

/// The gate's verdict for one candidate frame.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Decision {
    /// Paint this frame.
    pub render: bool,
    /// The capsule size changed: re-allocate the window region.
    pub region: bool,
    /// Nothing has changed for SETTLE_STREAK frames: the glue
    /// may stop the animation timer until new state arrives.
    pub settled: bool,
}

/// Stateful frame gate: remembers the last rendered frame.
pub struct Gate {
    last: Option<FrameSig>,
    last_size: (i32, i32),
    stable: u32,
}

impl Gate {
    pub const fn new() -> Self {
        Gate {
            last: None,
            last_size: (0, 0),
            stable: 0,
        }
    }

    /// Forget the last frame (the capsule was hidden): the next
    /// frame always renders.
    pub fn reset(&mut self) {
        self.last = None;
        self.last_size = (0, 0);
        self.stable = 0;
    }

    /// Decide whether the candidate frame must be painted.
    /// `size` is the capsule's physical size for this frame.
    pub fn decide(&mut self, sig: FrameSig, size: (i32, i32)) -> Decision {
        let region = size != self.last_size;
        if self.last == Some(sig) && !region {
            self.stable = self.stable.saturating_add(1);
            Decision {
                render: false,
                region: false,
                settled: self.stable >= SETTLE_STREAK,
            }
        } else {
            self.last = Some(sig);
            self.last_size = size;
            self.stable = 0;
            Decision {
                render: true,
                region,
                settled: false,
            }
        }
    }
}

impl Default for Gate {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sig(phase: u8) -> FrameSig {
        FrameSig {
            phase,
            width: 192,
            opacity: 255,
            ticks: 0,
            aux_stage: 0,
            line_hash: 0,
            dark: false,
        }
    }

    const FAILED: u8 = 4;
    const LISTENING: u8 = 1;
    const WORKING: u8 = 2;
    const DELIVERED: u8 = 3;

    /// Drive the gate with `n` identical frames (a 16 ms tick
    /// plus a 60 ms poll both land here); count actual renders.
    fn drive(g: &mut Gate, s: FrameSig, size: (i32, i32), n: usize) -> usize {
        let mut renders = 0;
        for _ in 0..n {
            if g.decide(s, size).render {
                renders += 1;
            }
        }
        renders
    }

    #[test]
    fn waiting_failure_capsule_repaints_zero_times() {
        // The headline scenario: a failure capsule sitting on
        // screen, unchanged, for ten minutes of ticks and polls.
        let mut g = Gate::new();
        let mut s = sig(FAILED);
        s.width = 388;
        s.line_hash = 42;
        let renders = drive(&mut g, s, (776, 96), 37_500);
        assert_eq!(renders, 1, "only the first appearance paints");
        // And it reports settled, so the timer stops.
        assert!(g.decide(s, (776, 96)).settled);
    }

    #[test]
    fn listening_repaints_only_when_the_meter_mask_changes() {
        // Speech: the lit-tick mask changes ~10x a second (new
        // level data), ticks arrive at 62/s. Silence in between
        // must not repaint.
        let mut g = Gate::new();
        let mut renders = 0;
        let mut mask = 0u32;
        for tick in 0..(62 * 3) {
            if tick % 6 == 0 && mask < 25 {
                mask += 1; // a new mask every ~100 ms
            }
            let mut s = sig(LISTENING);
            s.ticks = (1u32 << mask) - 1;
            if g.decide(s, (384, 96)).render {
                renders += 1;
            }
        }
        // 25 distinct masks (1..=25; the loop steps the mask
        // before the first frame — the mask-0 frame belongs to
        // the phase change that enters listening) over 3 s,
        // and nothing else.
        assert_eq!(renders, 25);
        // Then silence: mask frozen, zero further renders.
        let mut s = sig(LISTENING);
        s.ticks = (1u32 << 25) - 1;
        assert_eq!(drive(&mut g, s, (384, 96), 620), 0);
    }

    #[test]
    fn working_repaints_once_per_progress_step() {
        let mut g = Gate::new();
        let mut renders = 0;
        for step in 0..=25u32 {
            let mut s = sig(WORKING);
            s.ticks = if step == 0 { 0 } else { (1u32 << step) - 1 };
            // Each step persists across many ticks.
            renders += drive(&mut g, s, (384, 96), 20);
        }
        assert_eq!(renders, 26);
    }

    #[test]
    fn delivered_transition_renders_its_stages_then_settles() {
        let mut g = Gate::new();
        let mut renders = 0;
        // The delivered beat: aux stages 0..=22 (~0.75 s at 30
        // stages/s: width ease, check draw, pulse, fade).
        for stage in 0..=22i32 {
            let mut s = sig(DELIVERED);
            s.aux_stage = stage;
            if g.decide(s, (384, 96)).render {
                renders += 1;
            }
        }
        assert_eq!(renders, 23);
        // After the beat, the frame is static until the hide:
        // no more renders, and settled is reported.
        let mut s = sig(DELIVERED);
        s.aux_stage = 22;
        assert_eq!(drive(&mut g, s, (384, 96), 100), 0);
        assert!(g.decide(s, (384, 96)).settled);
    }

    #[test]
    fn region_is_reallocated_only_on_size_change() {
        let mut g = Gate::new();
        let s = sig(FAILED);
        let d = g.decide(s, (776, 96));
        assert!(d.render && d.region, "first frame allocates");
        // A content change at the same size: render, no region.
        let mut s2 = s;
        s2.line_hash = 7;
        let d = g.decide(s2, (776, 96));
        assert!(d.render && !d.region);
        // The failure widen animation: width moves, size moves
        // with it — region work only while the size changes.
        let mut s3 = s2;
        s3.width = 290;
        let d = g.decide(s3, (580, 96));
        assert!(d.render && d.region);
        assert_eq!(drive(&mut g, s3, (580, 96), 50), 0);
    }

    #[test]
    fn handsfree_pulse_animates_at_its_quantized_rate_only() {
        // The hands-free ring pulse carries meaning (Entry A), so
        // it keeps animating — but at the quantized 12 stages/s,
        // not the old 62 fps: one render per stage, 72 renders
        // across 6 s of ticks instead of 372.
        let mut g = Gate::new();
        let mut renders = 0;
        for tick in 0..(62 * 6) {
            let mut s = sig(LISTENING);
            s.ticks = 0b111;
            s.aux_stage = tick * 12 / 62;
            if g.decide(s, (384, 96)).render {
                renders += 1;
            }
        }
        assert!((71..=73).contains(&renders), "renders={renders}");
    }

    #[test]
    fn hide_resets_so_the_next_show_always_paints() {
        let mut g = Gate::new();
        let s = sig(FAILED);
        assert_eq!(drive(&mut g, s, (776, 96), 10), 1);
        g.reset();
        // The identical frame after a hide must paint again.
        assert!(g.decide(s, (776, 96)).render);
    }

    #[test]
    fn opacity_and_theme_changes_are_frame_changes() {
        let mut g = Gate::new();
        let s = sig(DELIVERED);
        assert!(g.decide(s, (384, 96)).render);
        let mut faded = s;
        faded.opacity = 128;
        assert!(g.decide(faded, (384, 96)).render);
        let mut dark = faded;
        dark.dark = true;
        assert!(g.decide(dark, (384, 96)).render);
        assert_eq!(drive(&mut g, dark, (384, 96), 100), 0);
    }
}
