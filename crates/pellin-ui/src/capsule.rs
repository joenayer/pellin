//! Logo-free floating capsule state machine and render specification (ADR-002).

use serde::{Deserialize, Serialize};

use crate::vocab::{ACTION_PASTE, ACTION_TRY_AGAIN, CAPSULE_HAS_LOGO};

/// Interactive action exposed on the floating capsule.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum CapsuleAction {
    /// Retry decoding an orphaned or failed take whose WAV audio is intact.
    TryAgain { take_id: String },
    /// Dismiss the current capsule notification.
    Dismiss,
}

/// Lifecycle phase rendered by the floating capsule.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub enum CapsulePhase {
    Hidden,
    Listening { level: f32, hands_free: bool },
    Working { step: u8 },
    Pasted { preview: String },
    RecoverableFailure { take_id: String, message: String },
    NonRecoverableFailure { message: String },
}

/// Platform-agnostic render specification consumed by thin Win32 Direct2D / Linux GTK4 adapters.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CapsuleRenderSpec {
    pub visible: bool,
    /// Invariant: always `false` (`CAPSULE_HAS_LOGO`).
    pub has_logo: bool,
    /// Invariant: always `true` (`WS_EX_NOACTIVATE` on Windows, non-focusing layer on Wayland).
    pub no_activate: bool,
    /// Invariant: always `true` (`WS_EX_TOPMOST` / overlay layer).
    pub topmost: bool,
    pub width_dp: u32,
    pub height_dp: u32,
    pub corner_radius_dp: u32,
    pub primary_label: String,
    pub detail_label: Option<String>,
    pub secondary_action: Option<CapsuleAction>,
    pub meter_bars: [f32; 5],
}

/// Pure-Rust floating capsule view-model.
#[derive(Debug, Clone)]
pub struct CapsuleModel {
    phase: CapsulePhase,
}

impl Default for CapsuleModel {
    fn default() -> Self {
        Self::new()
    }
}

impl CapsuleModel {
    /// Creates a new hidden floating capsule model.
    pub fn new() -> Self {
        Self {
            phase: CapsulePhase::Hidden,
        }
    }

    /// Returns the current capsule phase.
    pub fn phase(&self) -> &CapsulePhase {
        &self.phase
    }

    /// Transitions the capsule to active listening with clamped audio level.
    pub fn start_listening(&mut self, level: f32, hands_free: bool) {
        let clamped = if level.is_finite() {
            level.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.phase = CapsulePhase::Listening {
            level: clamped,
            hands_free,
        };
    }

    /// Transitions the capsule to decoding/working state.
    pub fn set_working(&mut self, step: u8) {
        self.phase = CapsulePhase::Working { step };
    }

    /// Transitions the capsule to brief pasted confirmation.
    pub fn mark_pasted(&mut self, preview: impl Into<String>) {
        self.phase = CapsulePhase::Pasted {
            preview: preview.into(),
        };
    }

    /// Transitions the capsule to a recoverable failure offering one-click `Try again`.
    pub fn mark_recoverable_failure(
        &mut self,
        take_id: impl Into<String>,
        message: impl Into<String>,
    ) {
        self.phase = CapsulePhase::RecoverableFailure {
            take_id: take_id.into(),
            message: message.into(),
        };
    }

    /// Transitions the capsule to a non-recoverable failure (no audio to replay),
    /// offering only `Dismiss` instead of a dead `Try again` action.
    pub fn mark_non_recoverable_failure(&mut self, message: impl Into<String>) {
        self.phase = CapsulePhase::NonRecoverableFailure {
            message: message.into(),
        };
    }

    /// Hides the floating capsule.
    pub fn dismiss(&mut self) {
        self.phase = CapsulePhase::Hidden;
    }

    /// Hides the floating capsule if it is currently showing a `RecoverableFailure`
    /// for `take_id`, preventing a dead `Try again` action after take deletion/pruning.
    pub fn dismiss_if_take(&mut self, take_id: &str) -> bool {
        let matches_take = matches!(
            &self.phase,
            CapsulePhase::RecoverableFailure {
                take_id: active_id,
                ..
            } if active_id == take_id
        );
        if matches_take {
            self.dismiss();
        }
        matches_take
    }

    /// Produces the immutable render specification for the OS surface adapter.
    pub fn render_spec(&self) -> CapsuleRenderSpec {
        match &self.phase {
            CapsulePhase::Hidden => CapsuleRenderSpec {
                visible: false,
                has_logo: CAPSULE_HAS_LOGO,
                no_activate: true,
                topmost: true,
                width_dp: 120,
                height_dp: 36,
                corner_radius_dp: 18,
                primary_label: String::new(),
                detail_label: None,
                secondary_action: None,
                meter_bars: [0.0; 5],
            },
            CapsulePhase::Listening { level, hands_free } => {
                let l = if level.is_finite() {
                    level.clamp(0.0, 1.0)
                } else {
                    0.0
                };
                let bars = [
                    (l * 0.55).clamp(0.0, 1.0),
                    (l * 0.85).clamp(0.0, 1.0),
                    l,
                    (l * 0.85).clamp(0.0, 1.0),
                    (l * 0.55).clamp(0.0, 1.0),
                ];
                CapsuleRenderSpec {
                    visible: true,
                    has_logo: CAPSULE_HAS_LOGO,
                    no_activate: true,
                    topmost: true,
                    width_dp: 136,
                    height_dp: 36,
                    corner_radius_dp: 18,
                    primary_label: if *hands_free {
                        "Hands-free".to_string()
                    } else {
                        "Listening".to_string()
                    },
                    detail_label: None,
                    secondary_action: None,
                    meter_bars: bars,
                }
            }
            CapsulePhase::Working { step } => CapsuleRenderSpec {
                visible: true,
                has_logo: CAPSULE_HAS_LOGO,
                no_activate: true,
                topmost: true,
                width_dp: 128,
                height_dp: 36,
                corner_radius_dp: 18,
                primary_label: format!("Working ({})", step % 4),
                detail_label: None,
                secondary_action: None,
                meter_bars: [0.0; 5],
            },
            CapsulePhase::Pasted { preview } => CapsuleRenderSpec {
                visible: true,
                has_logo: CAPSULE_HAS_LOGO,
                no_activate: true,
                topmost: true,
                width_dp: 180,
                height_dp: 36,
                corner_radius_dp: 18,
                primary_label: ACTION_PASTE.to_string(),
                detail_label: Some(truncate_preview(preview, 40)),
                secondary_action: Some(CapsuleAction::Dismiss),
                meter_bars: [0.0; 5],
            },
            CapsulePhase::RecoverableFailure { take_id, message } => CapsuleRenderSpec {
                visible: true,
                has_logo: CAPSULE_HAS_LOGO,
                no_activate: true,
                topmost: true,
                width_dp: 224,
                height_dp: 40,
                corner_radius_dp: 20,
                primary_label: ACTION_TRY_AGAIN.to_string(),
                detail_label: Some(truncate_preview(message, 48)),
                secondary_action: Some(CapsuleAction::TryAgain {
                    take_id: take_id.clone(),
                }),
                meter_bars: [0.0; 5],
            },
            CapsulePhase::NonRecoverableFailure { message } => CapsuleRenderSpec {
                visible: true,
                has_logo: CAPSULE_HAS_LOGO,
                no_activate: true,
                topmost: true,
                width_dp: 224,
                height_dp: 40,
                corner_radius_dp: 20,
                primary_label: "Couldn't complete".to_string(),
                detail_label: Some(truncate_preview(message, 48)),
                secondary_action: Some(CapsuleAction::Dismiss),
                meter_bars: [0.0; 5],
            },
        }
    }
}

fn truncate_preview(text: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (idx, ch) in text.chars().enumerate() {
        if idx >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}
