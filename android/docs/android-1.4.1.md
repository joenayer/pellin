# Flow Android 1.4.1

Fix release from `codex/android-1-4` (`5631b54`), version name **1.4.1**,
version code **7**, application ID `com.flowdictation.android.preview`.

## Downloads and installation

Public downloads and future in-app updates use
[Flow releases](https://github.com/joenayer/flow-releases/releases/tag/android-v1.4.1).
The private source repository also retains a copy of the same release assets.

- **Samsung and other modern ARM64 phones:** `Flow-Dictation-1.4.1-arm64-v8a.apk`.
- **Other supported phones or an x86_64 emulator:** `Flow-Dictation-1.4.1-universal.apk`.

Each file is a complete standalone APK; no split-package installer is needed.
Both have the same version code and signing certificate. Only one is needed.
The minimum Android version remains Android 8 (API 26); target SDK remains 34,
compatible with installation on Android 14/15. Samsung device installation
still requires testing on the actual phone; an emulator cannot prove Samsung
policy or the certificate of an already installed app.

The APK excludes all speech model assets, including the former bundled
Moonshine. It retains the small Silero fallback and vocabulary dictionary.
On first launch without a working model, the setup card offers Parakeet TDT
0.6B v2 int8 plus Silero, with progress, pause/resume and retry. Downloads are
explicit and checksum-verified. Partial files survive process death. History
and Settings remain accessible during setup. Already installed downloaded
models remain available.

Open the APK in My Files or Chrome and allow that app to install unknown apps
when Android asks. If installation fails, keep the current app and its data.
Record the exact Samsung message before changing settings or removing an app.

## Signing and updates

This release uses the existing local Android debug keystore specified by Joel.
Its certificate SHA-256 is:

`55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b`

The existing 1.4.0 APK has the same certificate. Later versions must retain
this key and package ID and increase the version code to update in place.
An older app signed with a different temporary Actions key cannot be updated
by this APK. Never generate a replacement key as an installation workaround.

The updater reads `android-v*` releases from public `joenayer/flow-releases`
without authentication, selects ARM64 when supported and universal otherwise,
and retains package, increasing version, release version, digest and certificate
checks before Android's PackageInstaller consent. The browser fallback remains.
Neither public source code nor the private signing key is uploaded.

## Reproduce the build on Windows

The SDK is already configured in `android/local.properties`. With JDK 17 in
`JAVA_HOME`, run from the repository root:

```powershell
.\android\scripts\build-preview.ps1
```

This checks the existing key fingerprint, temporarily shortens this process's
PATH, runs all unit tests and lint, builds both APKs, verifies signatures and
manifest/ABI/model contents, and writes SHA-256 files and build reports to
`android/dist`. It restores the environment and the universal emulator build
afterwards. It does not alter GitHub billing or Actions secrets.

For other build environments, `-PflowAbi=arm64-v8a` builds the Samsung APK;
the default `-PflowAbi=universal` includes arm64-v8a, armeabi-v7a and x86_64.
Both remain version code 7. CI builds and packages both, then uses universal
for its emulator checks. `fetch-deps.sh runtime-only` fetches the runtime and
small VAD without a speech model.

Native ELF and APK alignment checks follow
[Android's page-size verification guidance](https://developer.android.com/guide/practices/page-sizes).
The existing 1.4.0 APK already passed signature, package, ABI and ARM64 ELF
alignment inspection, so its Samsung rejection is not yet attributed to a
specific cause. This release reduces download size and improves first setup;
it does not claim that a physical Samsung installation was observed.

## Verification

Local verification on 2026-10-15:

- All **110 unit tests** passed across 18 suites, including update asset
  selection, first-run policy and interrupted-download resume/retry fixtures.
- Lint: **0 errors, 134 warnings**. App and instrumentation APKs compiled.
- `apksigner verify --verbose --print-certs` and `aapt dump badging` passed
  for both delivery APKs, including package, version, certificate and ABI checks.
- ARM64 and x86_64 native ELF load segments and uncompressed native ZIP data
  are aligned to at least 16 KB. No speech model is bundled.
- Dependency fetching (including runtime-only), package regression fixtures,
  workflow/actionlint, Bash and PowerShell syntax checks passed.
- Independent **Android 14 and 15** x86_64 emulators installed and launched
  the universal APK. The Android 14 update from 1.4.0 retained a saved preference
  marker. Android 15 first launch left microphone access off and waited for an
  explicit download tap.
- Actual recommended setup on Android 14 downloaded Parakeet, paused with a
  284,816,369-byte partial, survived a force-stop, resumed and completed
  Parakeet/Silero installation. The selected model and completed setup state
  persisted, and Settings stayed usable during installation. Silero's stored
  SHA-256 matched its pin. Setup never granted microphone access.
- Native Flow checks: **3 tests passed**, including real Parakeet speech/VAD
  decoding and Settings at 200% font size. Automatic input: **7 tests passed**.
  The app reopened normally after tests and its crash buffer was empty.
- The original shell-owned external WAV fixture was unreadable to the app.
  CI now stages fixtures through `/data/local/tmp` and copies them as the app
  user into private storage. The verified WAV and updated native runner passed;
  no broad storage permission was added. A truncated stdin transfer was
  discarded in favor of byte-verified file copying.
- Physical Samsung installation and real microphone behavior remain unverified.

| APK | Exact bytes | SHA-256 |
| --- | ---: | --- |
| arm64-v8a | 39,979,839 | `1697d62b32e3f35af8234656e637e795eb26abc1e19f0966b7d4beecd954cc1d` |
| universal | 98,474,815 | `dcbf8fc0ec2e523a314c230a986d54adb8b4de7bcb29f31bbdb682b3484832db` |

The ARM64 installer is about 82% smaller than the 222,226,094-byte 1.4.0 APK.
Raw build, alignment and independent emulator evidence is retained locally in
`.scratch-1.4.1/`. GitHub billing and Actions secrets were not changed.
The Windows helper writes LF checksum files; GNU `sha256sum -c` verified both.
