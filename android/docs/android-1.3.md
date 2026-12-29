# Flow Android 1.3

Version name **1.3.0**, version code **5**. This branch starts from the Android
1.2 draft (`codex/android-auto-input`) and targets `master` without merging it.

## Speech

Settings offers **NVIDIA Parakeet TDT 0.6B v2 int8 (recommended)** alongside
Moonshine and Whisper. Parakeet is an optional 482,468,385-byte download;
its official archive SHA-256 is pinned. It is not included in the APK.
The existing bundled Moonshine fallback remains. The small Silero pause
detector (643,854 bytes) is fetched with its own checksum during the build.

Parakeet uses sherpa-onnx 1.13.8's offline NeMo transducer configuration,
including the int8 encoder, decoder and joiner. After Stop, Silero divides
the captured audio at 0.5-second pauses, with a 20-second section limit;
Flow decodes each speech section and joins the text. It flushes the final
section, ignores silence and releases native streams. This does not provide
live text while listening. Speech and cleanup remain on-device.

The recognizer loads on demand. A newly visible bubble pre-warms the chosen
model without opening the microphone. Flow releases the recognizer and VAD
after **2 minutes idle** by default, configurable to 1, 2, 5 or 10 minutes.
Recording and transcription suspend the idle deadline. Settings shows the
last measured native model loading time, including VAD when used.

**Clean up into concise prompt** defaults off. It removes clear um/uh/erm
fillers, selected repeated function words, exact short restarts with
cutoff punctuation, and immediate two-to-four-word repeats when the second
copy continues the sentence. It preserves negation, numbers, code examples
and meaningful emphasis. It does not infer intent, summarize or fix grammar.

Model sources:
- [Official archive and download metadata](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models)
- [Pinned Android model configuration](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/kotlin-api/OfflineRecognizer.kt)
- [NVIDIA model card and CC-BY-4.0 license](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2)

## Floating talk button

Settings has a 56–160 dp size slider. The separate 48 dp resize handle also
resizes by dragging up/down, or grows by 8 dp when tapped. The size persists.
Resizing uses its own gesture so it does not start dictation. The mic's
accessible Start/Finish label follows the recording state. The resize icon
is drawn independently of font size; surrounding settings text wraps.

While listening, the bars beneath the mic display microphone RMS loudness.
The smoothed history refreshes every 33 ms, without per-frame allocations.
Animation stops and resets outside recording or when detached.

## Updates and signing

Settings checks GitHub Releases whose tags start with `android-v`, including
prereleases. A newer release offers **Download and install**. Flow checks the
downloaded APK's package ID, increasing version code, release version and
signing certificate before opening Android's PackageInstaller consent flow.
The update check sends no audio or transcript. A 401/404 opens the Releases
page so a user can sign into a private repository in their browser.

The preview application ID remains `com.flowdictation.android.preview` and
the existing signing configuration is unchanged. Compatibility requires the
actual private key used to sign the installed 1.2 APK. At implementation time,
the repository has no persistent preview signing secrets or certificate pin;
1.2's Actions build used an unsaved runner debug key. A newly generated key
cannot update that installation. Do not uninstall or clear data as a fix.
The existing tag-release workflow therefore remains blocked until signing is
resolved. Do not claim that a temporary CI APK is an in-place 1.2 upgrade.

## Verification

CI runs unit tests (including idle deadlines, cleanup and model imports),
Android lint, APK compilation/signature checks, and existing native UI and
automatic-input tests. Parakeet native tests use a separately downloaded model
and its reference WAV, never a model bundled in the delivered APK.
Physical-phone audio quality, memory use, latency and installation still need
phone testing; emulator results do not prove these measurements.

An independent agent verified commit `3e2713ff532656ab8933ed4ed63b43d7948fb956`
locally on 2026-10-14. All 62 JVM tests passed (11 suites, no failures or
skips), lint reported no errors and 123 warnings, and both APKs compiled.
Android build-tools verified the APK signature, package
`com.flowdictation.android.preview`, version 1.3.0 / code 5. APK inspection
confirmed bundled Moonshine and Silero, with no Parakeet model.

On an API 34 x86_64 emulator, all three native suites passed:

- Screen capture: 24 screens, real Whisper Tiny.en download and selection,
  plus large-font settings checks.
- Automatic input: all seven instrumentation tests.
- Flow 1.3: both instrumentation tests, including official Parakeet speech
  decoded through the production transcriber, silence, and settings at 200%
  font size.

Disk limits required reusing the task emulator between suites, with task
data reset between runs; the local run did not use three separate fresh AVDs.
The model archive and staged speech sample checksums matched. A recursive
fixture copy failed for the speech sample; directly copying it succeeded,
and the full Parakeet suite then passed. CI now stages the model files and
sample explicitly using that approach.

Downloader/package regression fixtures and 14 emulator-startup helper tests
also passed locally. The signing shell fixture could not be verified locally
because its mock tools resolved the Windows Store Python alias through Git
Bash; it passed in the earlier hosted Linux run. Real-phone microphone and
waveform behavior, memory/latency measurements, and a same-key upgrade from
the installed 1.2 APK remain unverified.

The local APK is signed with a local debug certificate, not a verified 1.2
upgrade key. It is a test artifact, not the published prerelease:

- APK SHA-256: `c16274103dcd6c2d4b2330f41e9c2d9e40d9d403f76325cd81fa098bfd5d1801`
- Certificate SHA-256: `55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b`

Full raw logs, screenshots and the independent report are retained locally
under `.scratch-1.3/local-independent/`. The latest hosted attempt did not
start: GitHub reported failed account payments or a spending-limit issue.
Local results do not mark the GitHub check as passed. No release was published.

The first hosted run passed tests, lint, building, packaging and model-bundle
inspection, then hit GitHub's artifact storage quota. CI now runs the same APK
through all three native suites in one job, each in a fresh emulator. Saving
the APK and evidence as an Actions artifact is optional and uses seven-day
retention. Results remain in the job log and summary. Trusted tag builds run
the full checks and publish directly to GitHub Releases, without relying on
Actions artifact storage. Signing requirements remain in force.
