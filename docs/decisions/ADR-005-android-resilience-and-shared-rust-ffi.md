# ADR-005: Android Always-Alive Resilience & Shared Rust FFI Core

## Status
Accepted

## Date
2026-12-28

## Context
Joel's existing Android Pellin application (`v2.3.27`, 422 Kotlin/Java source files, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`, `sherpa-onnx-1.13.8.aar`, built on Linux Mini at `/home/joelmayer/pellin-mobile/dist-tree-2327/android/`) already works well for on-device dictation via `DictationService` (`microphone|specialUse` foreground service), `TypingAccessibilityService`, `BubbleManager`, and `WorkManager`.

An audit of `dist-tree-2327/android/` revealed four structural gaps that prevent it from being class-leading for open-source local Android dictation:
1. **No boot or update auto-start:** `AndroidManifest.xml` lacks `RECEIVE_BOOT_COMPLETED` and has no `BootReceiver` handling `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, or `MY_PACKAGE_REPLACED`.
2. **Process death under Android 14–16 / Samsung One UI:** `DictationService` returns `START_STICKY` when `bubbleEnabled`, but lacks `onTaskRemoved` self-revival, lacks `TypingAccessibilityService.onServiceConnected()` auto-revival of `DictationService`, and has no `PowerManager.isIgnoringBatteryOptimizations` / Samsung One UI "Unrestricted battery & Never auto sleeping apps" health check.
3. **Divergent Kotlin business logic:** Dictionary matching and take-recovery logic are re-implemented in Kotlin rather than sharing `pellin-core` (`Aho-Corasick` `LeftmostLongest` + `ArcSwap` + `Staged -> Active`) and `pellin-common` (atomic `takes/` orphan recovery).
4. **Separate repo lifecycle:** The Android app previously lived outside the canonical `joenayer/pellin` Rust workspace, causing feature drift whenever desktop improved.

## Decision
Make Android a first-class target inside `joenayer/pellin` with two layers:
1. **Shared Rust FFI Core (`crates/pellin-android-ffi`):**
   - Exposes `AndroidDictionaryBridge` (wrapping `pellin_core::dictionary::{DictionaryStore, LiveDictionary}` with transactional `Staged -> Active` approval, `corrections.txt` import/export, and sub-microsecond `Aho-Corasick` post-decode application).
   - Exposes `AndroidTakeBridge` (wrapping `pellin_common::take_lifecycle::TakeStore` for atomic WAV write-before-decode and startup orphan recovery so interrupted Android takes surface `Try again` in `Past dictations`).
   - Exposes `AndroidResiliencePolicy` (pure-Rust, unit-tested decision engine for `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` / `ACCESSIBILITY_CONNECTED` / `TASK_REMOVED` revival and Android 14–16 / Samsung One UI battery-exemption health scoring).
   - Built as `rlib` + `cdylib` (`libpellin_android_ffi.so` for `arm64-v8a` / `x86_64`) via standard JNI/UniFFI bindings with zero `unsafe` in business logic.
2. **Android App Modernization (`android/`):**
   - Adds `PellinBootReceiver` (`RECEIVE_BOOT_COMPLETED` + `BOOT_COMPLETED` + `MY_PACKAGE_REPLACED` with `exported="false"`), relying on post-unlock `BOOT_COMPLETED` (plus a fail-closed `isUserUnlockedFailClosed` guard in `FlowApplication.onCreate()` and `PellinServiceReviver`) so credential-encrypted `Prefs` are never read before unlock, enforcing persisted `bubble_enabled` opt-out, and routing Android 15+ FGS start blocks to a capped `WorkManager` retry (`MAX_REVIVAL_ATTEMPTS = 3`) with a tap-to-resume notification fallback.
   - Splits battery-exemption permissions by distribution flavor: Play-safe shared manifest (`android/app/src/main/AndroidManifest.xml` with `RECEIVE_BOOT_COMPLETED` + `FOREGROUND_SERVICE_SPECIAL_USE` and `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` contract) vs. `github`-flavor-only overlay (`android/app/src/github/AndroidManifest.xml` with `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), paired with flavor-aware `PellinBatteryHealth` (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` on Play).
   - Imports and incrementally modernizes the verified `v2.3.27` Kotlin codebase behind `PellinRustBridge`, keeping the exact same fixed UI vocabulary (`Paste` — never `Deliver` — `Try again`, `Paste again`, `Past dictations`, `My words`; note `TakeStatus::Delivered` is strictly an internal `pellin-common` storage state) and logo-free waveform capsule.

## Consequences
- Desktop and Android share one `dictionary.json` format, one `Aho-Corasick` post-decode pass, one atomic `takes/` recovery contract, and one CI pipeline in `joenayer/pellin`.
- Android auto-starts reliably on boot/unlock/update and resists Samsung One UI / Android 14–16 background kills without draining battery.
