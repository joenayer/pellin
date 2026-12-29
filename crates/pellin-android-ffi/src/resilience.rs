//! Deterministic Android 14-16 & Samsung One UI always-alive resilience policy (ADR-005).

use serde::{Deserialize, Serialize};

/// System or app lifecycle trigger that can start or revive `DictationService`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LifecycleTrigger {
    /// `android.intent.action.LOCKED_BOOT_COMPLETED` (before first unlock).
    LockedBootCompleted,
    /// `android.intent.action.BOOT_COMPLETED` (after first unlock).
    BootCompleted,
    /// `android.intent.action.MY_PACKAGE_REPLACED` (after APK update).
    PackageReplaced,
    /// `TypingAccessibilityService.onServiceConnected()`.
    AccessibilityConnected,
    /// `DictationService.onTaskRemoved()` (user swiped app from Recents).
    TaskRemoved,
}

/// Current Android runtime state relevant to starting/reviving idle `specialUse` FGS.
///
/// Microphone permission is intentionally excluded here: boot/revival only starts the idle
/// `specialUse` floating-capsule service (never `microphone` FGS on boot) and microphone
/// readiness is evaluated separately in [`evaluate_health`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct TriggerContext {
    pub bubble_enabled: bool,
    pub overlay_granted: bool,
    pub user_unlocked: bool,
    pub foreground_service_running: bool,
}

/// Action the Android host should execute in response to a [`LifecycleTrigger`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LifecycleAction {
    /// Start `DictationService` in `specialUse` foreground mode (never `microphone` while idle).
    StartSpecialUseForegroundService,
    /// Enqueue a `WorkManager` expedited revival request (safe from `onTaskRemoved` on Android 14+).
    ScheduleWorkManagerRevival,
    /// Defer until `USER_UNLOCKED` / `BOOT_COMPLETED` because credential-encrypted prefs are locked.
    WaitForUserUnlock,
    /// Do nothing (bubble disabled, overlay revoked, already unlocked on `LockedBootCompleted`, or service running).
    NoOp,
}

/// Evaluates the exact Android 14-16 safe action for a lifecycle trigger.
pub fn evaluate_lifecycle_trigger(
    trigger: LifecycleTrigger,
    ctx: &TriggerContext,
) -> LifecycleAction {
    if !ctx.bubble_enabled || !ctx.overlay_granted {
        return LifecycleAction::NoOp;
    }

    if !ctx.user_unlocked {
        return match trigger {
            LifecycleTrigger::LockedBootCompleted => LifecycleAction::WaitForUserUnlock,
            _ => LifecycleAction::NoOp,
        };
    }

    match trigger {
        LifecycleTrigger::TaskRemoved => LifecycleAction::ScheduleWorkManagerRevival,
        // Once the user is already unlocked, `BOOT_COMPLETED` is the canonical trigger.
        LifecycleTrigger::LockedBootCompleted => LifecycleAction::NoOp,
        LifecycleTrigger::BootCompleted
        | LifecycleTrigger::PackageReplaced
        | LifecycleTrigger::AccessibilityConnected => {
            if ctx.foreground_service_running {
                LifecycleAction::NoOp
            } else {
                LifecycleAction::StartSpecialUseForegroundService
            }
        }
    }
}

/// Device and permission inputs for the Android always-alive health check.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AndroidHealthInput {
    pub manufacturer: String,
    pub api_level: u32,
    pub ignoring_battery_optimizations: bool,
    pub overlay_granted: bool,
    pub mic_granted: bool,
    pub notifications_granted: bool,
    pub accessibility_enabled: bool,
}

/// Overall health status shown in Pellin's Android setup & Settings screen.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum HealthLevel {
    Healthy,
    Warning,
    ActionRequired,
}

/// Structured report driving Pellin Android's one-tap setup health card.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AndroidHealthReport {
    pub level: HealthLevel,
    pub is_samsung_one_ui: bool,
    pub recommendations: Vec<String>,
}

/// Evaluates Android 14-16 and Samsung One UI always-alive readiness.
pub fn evaluate_health(input: &AndroidHealthInput) -> AndroidHealthReport {
    let is_samsung_one_ui = input.manufacturer.trim().eq_ignore_ascii_case("samsung");

    let mut recommendations = Vec::new();
    let mut action_required = false;

    if !input.mic_granted {
        action_required = true;
        recommendations.push("Grant Microphone permission for local dictation.".to_string());
    }
    if !input.overlay_granted {
        action_required = true;
        recommendations.push(
            "Allow 'Display over other apps' so the floating capsule stays reachable.".to_string(),
        );
    }
    if !input.ignoring_battery_optimizations {
        action_required = true;
        if is_samsung_one_ui {
            recommendations.push(
                "Set Battery to 'Unrestricted' and add Pellin to 'Never auto sleeping apps' in Samsung Device Care."
                    .to_string(),
            );
        } else {
            recommendations.push(
                "Allow Pellin to ignore battery optimizations so Android never kills the service."
                    .to_string(),
            );
        }
    }
    if input.api_level >= 33 && !input.notifications_granted {
        recommendations.push(
            "Allow notifications so the foreground service stays visible and protected."
                .to_string(),
        );
    }
    if !input.accessibility_enabled {
        recommendations.push(
            "Enable Pellin's Accessibility service for automatic Paste and OS-protected keep-alive."
                .to_string(),
        );
    }

    let level = if action_required {
        HealthLevel::ActionRequired
    } else if !recommendations.is_empty() {
        HealthLevel::Warning
    } else {
        HealthLevel::Healthy
    };

    AndroidHealthReport {
        level,
        is_samsung_one_ui,
        recommendations,
    }
}
