# Flow Android 1.5.0

Feature preview from `codex/android-1-4-1` (`74f5854`), version **1.5.0**,
version code **8**. The package remains `com.flowdictation.android.preview`.

## Floating button

The permanent adjustment handle is removed. By default, triple-tap the button
when it is ready to enter resize mode, then pinch in or out. A completed pinch
saves the size and leaves resize mode; canceling restores the prior size. Tap
the button again or wait five seconds to leave without resizing. The visible button supports **32–160**
with an invisible touch target of at least 48 density-independent pixels.

**Settings → Floating button controls** provides the size slider and separate
long-press, double-tap and triple-tap choices. Double and triple taps operate
while idle. A single tap while listening stops immediately, and the rest of a
rapid tap burst cannot restart dictation. A single idle tap waits up to 300 ms
to distinguish it from a multi-tap gesture.

Long press defaults to hold-to-talk: hold to start and release to finish; during
an ongoing take, hold to pause and release to resume. Its optional pause/resume
choice toggles pause until the next long press. Discard, resize, opening Flow,
opening Settings and doing nothing are also available where appropriate.

## Listening and processing feedback

The waveform uses microphone PCM measured **before** quiet-voice amplification.
Logarithmic scaling and separate attack/release smoothing make quiet speech
visible. It renders at approximately 30 frames per second while active and stops
its frame callbacks when hidden or idle. The signal monitor makes one bounded
pass per frame without per-frame allocations.

The label can show Listening, Speak a little louder, Background may be noisy or
Microphone is too loud. Noise is a conservative signal estimate, not a diagnosis
or a speech-quality score. Paused capture stays visibly paused.

After Stop, the button and recording screen show **Transcribing…** with an
indeterminate indicator. The recording screen shows elapsed processing time.
There is no fabricated completion percentage.

Parakeet now recognizes completed pause-separated phrases while recording,
using the same Silero windows, thresholds and model settings as before. Stop
finishes the remaining phrase instead of starting the whole recording from
scratch. Audio stays in memory until the take finishes so a failed early pass
can safely retry from the complete take. Pausing still excludes paused audio;
discarding clears partial recognition. Whisper and Moonshine keep their existing
whole-recording path. This moves recognition work earlier; it does not reduce
the model's total work or guarantee instant results on every phone.

History is saved after the text is delivered. The debug line in Settings records
the last Stop-to-text duration and separates speech processing, microphone
shutdown, cleanup and typing/display time. History time is reported separately.
These measurements contain no dictated words or target-app details. Typing time
ends when Android's insertion check returns; it cannot measure another app's
next rendered frame.

If automatic typing fails or cannot be confirmed, Flow copies the text to the
clipboard and keeps it recoverable in Flow, including when history is off.
Successful confirmed insertion leaves the clipboard unchanged. An unconfirmed
insertion warns you to check the field before pasting to avoid duplicates.
Clipboard copies are marked sensitive and cleared after 60 seconds only if
Flow's copy is still current. If Android refuses a clipboard write, the message
directs you to Flow instead of claiming the copy succeeded.

## Appearance and accessibility

New installs default to Light. Settings retains explicit Light, Dark and System
choices across launches. The recording screen uses a restrained light surface,
forest-green actions, clearer text hierarchy and fewer enclosing panels.
Existing controls retain their roles and scroll with enlarged text.

## Import from Wispr Flow

Import covers personal custom words and dictionary corrections. It does not
import dictation history, snippets, account information or team dictionaries.

1. On the Windows PC with Wispr Flow, run
   [Export-Wispr-Dictionary.cmd](../../scripts/Export-Wispr-Dictionary.cmd).
2. Move the generated JSON transfer file from Downloads to the Android phone.
3. Open **Settings → Custom vocabulary → Import from Wispr Flow**.
4. Choose the file, review the counts and examples, then confirm.

The Windows helper opens Wispr's local SQLite database read-only and reads only
the dictionary columns it needs. It never changes Wispr data. Android reads a
bounded, versioned transfer file through the system document picker. Existing
words, boosts and aliases survive; new non-conflicting aliases can be added.
Duplicates and conflicts are counted. Applying a second time adds nothing.
Import is rechecked and saved atomically against the current vocabulary.

This is a tested Windows-to-Android transfer format. It does not claim to parse
Wispr's undocumented support-export archives or access another Android app's
private files. See [the helper instructions](../../scripts/EXPORT-WISPR-DICTIONARY.md)
for its requirements and supporting Wispr documentation. Transfer files contain
private words; none are included in the APK or repository.

## Builds and compatibility

Run `android/scripts/build-preview.ps1` with JDK 17. It builds the standalone
ARM64 and universal APKs, checks version/package/signatures and model exclusion,
and writes checksum files. No speech model is bundled; the small Silero VAD
fallback remains. The recommended model continues to download separately.

The persistent signing certificate is unchanged:
`55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b`.
This allows an in-place update over the matching 1.4.1 build. Previews made with
a different temporary GitHub Actions key still require a matching key; never
uninstall or clear app data to work around an unexplained installation error.

CI includes the JVM rules, Python exporter tests, four native UX tests,
ten automatic-input/clipboard tests, and actual Parakeet decoding and incremental
equivalence checks.

## Verification

Local verification on 2026-10-15, against the final delivery APK:

- **144 JVM tests passed** across 23 suites, including streaming-window/tail
  reconciliation, clipboard fallback, timing attribution, sizing/gesture rules,
  microphone signal analysis, dictionary parsing/merge rules and existing idle
  unload, cleanup, update and archive regressions.
- **Five Python exporter tests passed**, including read-only filtering,
  non-overwrite behavior, empty dictionaries and size limits.
- Lint: **0 errors, 151 warnings**. App and Android test APKs compiled.
- **Four native Android 15 UX tests passed**: light/dark/system persistence,
  processing feedback and reachable controls at 200% text size, real injected
  overlay taps/pinches and synthetic-level waveform changes, and the actual
  Vocabulary → Wispr import → Android picker → preview → confirm route.
- **Ten native automatic-input/clipboard tests passed** independently. Confirmed
  typing preserved the existing clipboard; changed targets and disconnected
  typing copied the transcript to Android's clipboard without changing the other
  app's fields. Native checks used the signed delivery APK and paired test APK.
- An independent agent verified the final APK hash and passed **four native
  Parakeet/setup/settings/incremental tests**. The official
  reference WAV decoded through the native recognizer and Silero path. No Flow
  crash records were found. Models were staged separately, outside the APK.
- The CI follow-up independently passed **all 18 native tests on Android 14**
  with the unchanged signed delivery APK. The clipboard-preservation test now
  proves its starting value while Flow is focused and waits for window focus
  before reading the final value. Its intermittent CI failure did not reproduce
  with the old test locally; the stricter test passed too. Compilation and lint
  passed with the revised test APK. No Flow crash or ANR was found.
- CI runs all four groups on one booted Android 14 Pixel 5 emulator with 4 GB
  RAM. Each group starts with a verified fresh Flow installation; display,
  accessibility and animation settings reset between groups and after failures.
  Group failures remain failures while later groups still collect evidence.
  The named disposable emulator is removed afterward, with disk usage recorded.
- The previous CI run passed all ten automatic-input/clipboard checks, but
  stopped in Android's document picker and encountered a recurring launcher ANR
  during another cold boot. The import test now taps the actual filename with
  an explicit finger tool type, matching Android's picker gesture handling,
  verifies that the selected file opens through Android's picker, and saves
  picker diagnostics on failure. Preview and imported-count assertions remain.
  Only the first pre-install startup can use the existing single, recorded Wait;
  later startup checks fail on any ANR. No app import code changed. The focused
  Android 14 import test passed at 200% text size with exact preview counts and
  confirmed saved entries. Sixteen startup and six orchestration/workflow
  regression checks also passed.
- An independent agent then passed the complete revised sequence on a new
  Android 14 Pixel 5 emulator with 4 GB RAM and two CPU cores: setup/download
  screens, ten typing/clipboard tests, four UX/import tests, and four native
  Parakeet tests. All four HOME checks passed without startup recovery. Local
  userdata was 6 GiB to fit the Windows host; CI retains its default partition.
  The screen suite recovered from a transient busy-UI dump within its existing
  bounded retry. Command failures also print captured output in CI, so optional
  artifact upload failures cannot hide the suite's error message.
- GitHub's `b44f255` run passed setup/download, all ten typing/clipboard checks
  and all four Parakeet checks. Its only failing test left the document picker's
  locations drawer open: a global text lookup selected the Downloads breadcrumb
  behind the drawer instead of the drawer row. The test now selects Downloads
  only inside the visible locations list and requires the drawer to close before
  tapping the file. It deliberately reopens the drawer while Downloads is
  already current and asserts both labels exist, covering the failed CI state.
  The exact file, 200% font, preview counts, confirmation and saved-entry checks
  remain in the real picker route. Production code and installer bytes are
  unchanged by this test correction.
- After the scoped-drawer correction, an independent agent passed **all four
  native UX tests** on a fresh Android 14 Pixel 5 test device (4 GB RAM/two
  cores). This included the forced duplicate-label state and the complete
  picker/preview/confirm/save route. The test APK compiled and lint passed.
  This local device used the D: drive because C: lacked emulator startup space;
  existing test-device files were preserved.
- The automatic-input runner uses the CI emulator's zero-animation profile and
  restores prior animation settings afterward. An initial run with animations
  enabled had two field-focus timing failures; both focused cases and the full
  suite passed with the CI profile. Animated transitions need phone testing.
- `adb install -r` updated the matching 1.4.1 installation without clearing data;
  a synthetic app-private sentinel survived. There was no existing user history,
  model or preferences file to establish retention of real user data.
- The actual local Wispr handoff was checked privately: **97 words and two
  corrections**, no unrepresented entries or conflicts, and a second import
  produced no changes. Private dictionary contents were not committed or bundled.
- Both APKs passed package/version/certificate, ABI and speech-model exclusion
  checks. Stored native ZIP entries and ARM64/x86_64 ELF load segments passed
  16 KB alignment checks; basic ZIP alignment checks also passed.
- Workflow syntax and whitespace checks passed. GitHub-hosted CI is separate
  from these local results; this delivery uses the requested local verification.

| Installer | Bytes | SHA-256 |
| --- | ---: | --- |
| ARM64 | 40,037,895 | `2ab6a67a906ec5364b5907a119e8db37c97029e9ea68b511326c53b8658bed6d` |
| Universal | 98,789,846 | `38a7703d850a672dc5238e98aa4d276cfe2498c914ff3a693ed9c27aebd1b3a5` |

On Android 15 x86_64 emulator 5558, loaded Parakeet produced exactly the same
text with batch and incremental input:

| Audio | Full batch after Stop | Work fed before Stop | Remaining Stop flush |
| --- | ---: | ---: | ---: |
| Official 7.435-second WAV | 694 ms | 439 ms | 246 ms |
| 60-second stitch | 4,768 ms | 4,651 ms | 248 ms |
| 180-second stitch | 14,713 ms | 15,290 ms | 287 ms |

These are offline feed/flush measurements, excluding microphone capture,
cleanup and external-app typing. Feed time includes test chunk slicing and is
not real-time microphone timing. Total compute is similar; the improvement is
moving work before Stop. Stitches have one-second gaps and end on a complete
reference phrase. A 511-sample prefix plus full-capture finish recovered the
missing suffix exactly. Cancel/new-take and release/reload checks left no old
speech in a subsequent silent take. The harness initially hit a Windows logcat
text-decoding error after the four tests passed; logs were recovered and the
drivers now explicitly decode Android's UTF-8 output.

Physical Samsung installation, microphone behavior and recognition accuracy
still need checking on the actual phone. Injected level/UI tests and the official
reference WAV do not establish accuracy for the user's voice or background noise.
