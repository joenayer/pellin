# Android 2.3.0 (Wren Preview)

Version **2.3.0**, Android version code **11**, released October 17, 2026
(America/New_York). This preview combines the approved 2.2 controls and colour
schemes with 2.3 local formatting.

Release: [android-v2.3.0](https://github.com/joenayer/flow-releases/releases/tag/android-v2.3.0).
The APK names are:

- `Flow-Dictation-2.3.0-arm64-v8a.apk`
- `Flow-Dictation-2.3.0-universal.apk`

Both require Android 8 or newer and download speech models separately. See
[phone setup](../INSTALL.md) for installation and update instructions.

## Compact floating controls

The Android bubble uses the compact H3 layout: Discard, a check above a permanent
**Done** label, and the listening disc. At the standard size the live row is
200 × 56 dp. The disc shows microphone input levels while listening.

With default hold-to-talk controls:

- Tap the idle disc to start hands-free recording. Holding the idle disc and
  releasing finishes that take.
- Hold an already-listening disc to pause. Releasing keeps it paused. Tap the
  paused disc to resume.
- Tap **Done** to finish. A short tap on the listening disc also finishes.
- Tap the cross to discard. Undo restores a discarded take paused, never live.

There are no double- or triple-tap actions. Settings retains the size slider
and a configurable touch-and-hold action; choosing another action changes the
default hold behavior. Pinch resizing is available in resize mode.

Done closes capture before transcription. In a supported destination, Wren
rechecks the field before inserting. Without a safe destination, review and
copy remain available. Wren never presses Send. Password and protected fields
remain excluded.

After verified insertion, Undo checks the same field and unchanged text before
removing exactly the inserted words. If the destination changed, Undo preserves
the words and offers review instead. This is a guarded offer, not a promise
that every host app supports Undo.

The [H3 design study](../../design/2.2/bubble-options-3/HYBRID.md) explains the
layout. Its gallery measurements and simulations are design evidence, not
physical-phone validation.

## Eight colour schemes

Android and desktop offer Wren, Kingfisher, Ink, Linen, Indigo, Iris, Slate and
Pine. The default Wren scheme uses Mist with a red accent. Light remains the
default appearance, with Dark and System choices. Wallpaper does not determine
the colours. Done can use the accent while paused; the live disc's listening
state has its own visual cues.

## Formatting and app styles

Formatting runs locally using rules and is on by default. It arranges supported
spoken numbers, spacing and explicit structure for the destination. It does
not infer lists from ordinary conversation. Spoken punctuation, breaks and list
commands obey the existing spoken-command preference. Existing filler-cleanup
preferences remain in effect. Turning Formatting off restores the earlier
processing path, subject to field safety checks.

Supported unambiguous spoken numbers become digits, including counts, amounts,
dates and times under their defined rules. Ambiguous phrases and protected
text remain unchanged. Wren does not invent missing years, currencies or AM/PM.
Quoted words, code, addresses and approved vocabulary have protective rules.

Automatic style considers the writing destination. **App styles** saves a
local choice for an app; selecting Automatic removes that override. Browsers
allow Gentle or Leave as spoken as saved choices. When Android can establish
the site, supported sites can receive their automatic style; unknown sites
use Gentle. A saved browser choice applies across that browser.

Android checks field information before using multiline formatting. Search
and single-line fields retain their guarded path, and unsafe multiline output
is held for review rather than inserted. A review-only result does not write
to the clipboard. Original recognition text remains available in the app and
history, subject to history settings.

Desktop shares the formatting rules and app styles but can identify only the
app, not whether its field safely supports multiple lines. Spoken breaks and
lists therefore stay literal in other apps; actual line breaks are held for
review. No newline is typed as Enter. Wren's own note is the multiline
exception. See [formatting integration](../../design/2.3/formatting/INTEGRATION.md)
for the implemented boundaries.

Automatic Polish, grammar correction and flow rewriting are excluded. The
offline polishing work remains an unfinished study and is not a shipping
feature in 2.3.0.

## Updates and signing

The package remains `com.flowdictation.android.preview`. Both signed APKs were
verified against the established Preview certificate. A seeded emulator upgrade
from the public 2.1.0 universal APK preserved history, dark appearance, the
spoken-command preference and the cleanup preference. This check did not
exercise downloaded-model preservation. The certificate SHA-256 is:

```text
55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b
```

Keep the installed app and its storage if Android rejects an update. An APK
signed with a temporary development key cannot update an official Preview
in place. Each APK on the release page has a checksum and build record.

## Release verification

The APKs were built from production revision
`160720730bae8a1fa9f2b8050912b2e2017504f6`. Later commits through `033cf18`
changed only documentation, test isolation and CI coverage, not app runtime
code. The exact signed universal APK was used for the native and upgrade checks.

| Check | Result |
| --- | --- |
| Android JVM tests | 228 passed; no failures, errors or skips |
| Android lint | 0 errors, 242 warnings |
| Linux desktop suite | 1,627 passed, 11 skipped, 1 live-capture test deselected; Ruff passed |
| Windows CI subset plus formatting | 1,279 passed, 4 skipped, with Qt in an offscreen Python 3.12 environment |
| Android native tests | 25 passed: 12 insertion, 5 screen/permission, 1 rapid pause/resume, 4 Parakeet, 3 formatting |
| Phone screen capture workflow | Passed, including model download, light/dark appearance and enlarged text |
| Tablet formatting screens | 1 test passed; 15 captures at 1600 by 2560 px, 240 dpi, including 200% text |
| Signed 2.1.0 to 2.3.0 upgrade | Passed for seeded history and preferences described above |
| Packaging and tooling | Desktop wheel built; emulator preparation 16, native orchestration 6, Wispr helper 5, repository helpers 15 and signing safety 9 checks passed; shell dependency/packaging fixtures passed |

The pause/resume test deliberately blocks the old recorder while it is retired
and repeats 8 immediate pause/resume cycles. It failed against the previous
capture code and passed against the fix, checking fresh recorders and retained
audio. An independent review found no remaining concrete blocker in that fix.

The first native run exposed interference between the new microphone test and
the existing fresh-install permission tests. The runner now keeps them in
separate instrumentation processes, granting microphone permission only for
the microphone test. The isolated rerun passed all 6 tests. The original
failure log is retained alongside the passing rerun. Initial Windows collection
failed in an environment without Qt; the documented Python 3.12 setup passed.

Local evidence is retained under `.scratch-wren/release-2.3/`: `native/`,
`native-recheck/`, `tablet/`, `upgrade/`, `desktop/`, build/signature logs and
the negative pause/resume regression log. Release screenshots are also copied
to `android/dist/screens/2.3.0/`; these generated files are not source commits.

The source-publication audit still flags existing design/research binaries,
machine paths and historical metadata. That CI check is not green and has not
been weakened. The source repository remains private; this release publishes
only the signed APKs, checksums and build records. Desktop CI passed; Android
CI was still running when these local release results were recorded.

| APK | Bytes | SHA-256 |
| --- | ---: | --- |
| ARM64 | 40,527,459 | `9415b7828c678510579757d5c433dbfa4524745555620c35988f997e16fc3d2a` |
| Universal | 99,022,435 | `e7508084b3bc2186555266caa97c8db9f3b64aed1fe0984c742a24050f0eaf14` |

Physical Samsung testing, real-world microphone accuracy, real-host keyboard
behavior, native accessibility review, phone timing and live Windows integration
remain unverified. Emulator coverage does not establish those results. No
recognition-quality or speed improvement is claimed by these notes.
