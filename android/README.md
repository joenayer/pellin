# Pellin Android (`android/`)

This directory houses Pellin's Android always-alive resilience layer and FFI integration contract (see `docs/decisions/ADR-005-android-resilience-and-shared-rust-ffi.md`).

## Verified Baseline Inventory (`v2.3.27`)
- Source baseline audited at `/home/joelmayer/pellin-mobile/dist-tree-2327/android/` (422 Kotlin/Java files, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`, `sherpa-onnx-1.13.8.aar`).
- Existing working pillars: `DictationService` (`microphone|specialUse` foreground service), `TypingAccessibilityService`, `BubbleManager`, `WorkManager`, and `Biometric` app lock.
- Identified gaps addressed in Phase 2:
  1. Auto-start on boot & APK update (`RECEIVE_BOOT_COMPLETED`, `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`).
  2. Never-die resilience on Android 14–16 & Samsung One UI (`onTaskRemoved` WorkManager revival, `TypingAccessibilityService.onServiceConnected()` revival, and one-tap Unrestricted battery / "Never auto sleeping apps" health check).
  3. Shared Rust core via `crates/pellin-android-ffi` (`Aho-Corasick` zero-latency dictionary + atomic `takes/` orphan recovery).

## Drop-In Resilience Components (`android/pellin-resilience/`)
- `PellinBootReceiver.kt`: Boot, unlock, and package-update receiver starting `DictationService` in `specialUse` foreground mode when the floating capsule is enabled.
- `PellinBatteryHealth.kt`: Android Doze + Samsung One UI battery-exemption checker and settings deep-link helper.
- `AndroidManifest.resilience.xml`: Exact permission and receiver declarations required for Android 14–16 auto-start.
