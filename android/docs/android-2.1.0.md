# Android 2.1.0 (Wren)

Version **2.1.0**, Android version code **10**. Published on 2026-10-16
as a preview: [android-v2.1.0](https://github.com/joenayer/flow-releases/releases/tag/android-v2.1.0).

The design is in [DESIGN.md](../../design/2.0.1/DESIGN.md), the
[gallery](../../design/2.0.1/index.html) and the
[implementation map](../../design/2.0.1/IMPLEMENTATION-MAP.md).

## The name

The display name is now Wren. A separate trademark search is still
pending. The preview build shows as Wren Preview.

The name lives in one place: `APP_NAME` in `flow/brand.py`. The Android
build reads it into `BuildConfig.APP_NAME` and the `app_name` resource.
You change the name in that one place and every platform follows.

Internal names stay as they were. The package id stays
`com.flowdictation.android.preview`. The signing key stays the same.
Update files stay named `Flow-Dictation-<version>-<abi>.apk`. Config
folders stay the same. The desktop command stays `flowd`. Because of
this, 2.1.0 installs over 2.0.0 and 1.5.0 and keeps your history and
settings.

## Look and type on Android

The theme is ink on paper with fixed colours. Your wallpaper does not
change the colours.

Red (#E0330C) appears only while a microphone is open. You see it on the
record disc, on the small dot beside the timer, and as the accent on the
notification while listening. Nothing else is red. Errors and warnings
are written in ink, in words.

Your words are set in Literata. The app text is set in Atkinson
Hyperlegible Next. Figures such as timers and sizes are set in Atkinson
Hyperlegible Mono. All three fonts use the SIL Open Font License. The
licences ship inside the APK.

Light is the default appearance. Dark and Same as phone are in Settings
only.

Tablets keep one centred column of at most 680 dp. The app works at 150
to 200 percent text size.

## Home, Settings and History

On Home you get a 72 dp record disc. Pause and Discard sit beside it
and never move. Your transcript sits on sunk paper in Literata. Copy is
the primary action. History and Settings are in the top bar.

Settings is regrouped under In other apps, Dictation, Sound and touch,
Appearance, History and About. You tap the whole row to use a switch.
When you delete history, the dialog counts what will go. Keep them is
the filled button, so the safe choice is the clear choice.

In History your rows are set in Literata without boxes around them.
You can search your history. You touch and hold a row to copy it.

The launcher icon and the status bar icon use the Wren mark. The mark
is a dot beside an I-beam text cursor. The cursor is where your words
go. The dot is the light.

## Floating microphone

The floating microphone is an ink disc with a white ring and an ink
outline. The ring and outline keep its edge clear on any app behind it.
It turns red only while listening. Status, timer and level read as
white pills. Android shows a level strip under the disc.

Double-tap and triple-tap actions are removed. This was the owner's
decision. A tap now acts at once. It no longer waits 300 ms to see if
more taps follow.

Hold-to-talk is the default. With it on, the microphone opens when your
finger touches down. What happens next is decided when you let go:

- You let go within 300 ms. It was a tap. Listening keeps going.
- You keep holding. It is push-to-talk. Letting go finishes.
- You drag. The audio is discarded and the disc moves with your finger.

The red waits 120 ms before it shows. A drag never flashes red.

If you have not given microphone permission, touch-down stays silent.
In typing mode, if no text field has focus, touch-down stays silent.
Only a real tap explains why nothing happened.

You can still resize the disc. Use the size slider, from 32 to 160 dp,
or pick resize as a touch and hold choice.

## Desktop (Windows and Linux)

The desktop app uses the same language. It has the same theme, the
bundled fonts and the same mark.

The on-screen display is a white pill at the bottom centre of your
screen. It holds a 40 px disc that is red only while recording, with a
level halo around it. After a session you see an outcome message with
an icon and a plain sentence. The tray icon shows a red dot only while
listening.

Appearance is a Light, Dark and System segmented control. Light is the
default.

Shortcuts are unchanged. You still hold Alt+W to talk and use Alt+E for
hands-free, as before.

## Upgrade notes

You install 2.1.0 over 2.0.0 or 1.5.0. You do not need to uninstall
first. Your history and settings stay in place.

One setting does not carry over. If you set double-tap or triple-tap
actions in 1.5 or 2.0, you lose them in 2.1.0, because those actions
are removed. If you used them to resize the floating disc, use the
size slider instead, or set resize as your touch and hold choice.

## Not yet

These items are not in 2.1.0:

- Audio journal and recovery after a crash. Your audio is not yet kept
  for recovery on the next launch.
- Removing the 5-minute recording cap. A single recording still stops
  at 5 minutes.
- Live phrase-by-phrase words while speaking. Your words still appear
  after you finish.
- A level halo around the Android floating disc. Android shows a level
  strip under the disc instead.
- Pause after 30 s of silence. Silence does not yet pause a recording
  on its own.
- Detecting Android's microphone privacy switch. The app does not yet
  tell you when that switch is off.
- The 5-step setup flow. First setup keeps the current screens.
- Per-app hide list, edge snap and lock position for the bubble. The
  bubble keeps its current placement rules.
- Undo after insert and outcome chips. Inserted text has no undo from
  the bubble yet.
- Quick Settings tile and launcher shortcuts. You still open the app
  or use the bubble.
- History as home with day grouping. Home and History stay as separate
  screens, without day groups.
- The Review-and-fix sheet with words to check. You still edit your
  text in the current editor.
- Desktop Ctrl+Win push-to-talk and the Ctrl+Alt+V palette. Desktop
  shortcuts stay as they were.
- Wayland global shortcuts. On Wayland you still use the desktop
  controls, not a global key.

## Builds and compatibility

The package id, signing key and update file names are unchanged, as
listed under The name. No speech model is bundled in the APK. Models
download separately, as before.

Signed APK details (verified with `apksigner verify --verbose
--print-certs`; both report "Verifies", v2 scheme true, all other
schemes false, 1 signer):

- `Flow-Dictation-2.1.0-universal.apk`, 98848783 bytes, SHA-256
  `6de9b1f92ba08e9da190c951874ccf553de9c26ea4808829048179852758f397`.
- `Flow-Dictation-2.1.0-arm64-v8a.apk`, 40353807 bytes, SHA-256
  `1131926be93f56aae9831934e624853cfe43696ddfec5f84beb159b624d034f4`.

Both APKs: package `com.flowdictation.android.preview`, version code
10, version 2.1.0. Signer #1 certificate SHA-256 digest:
55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b.
Each SHA-256 above matches the `.sha256` file shipped beside the APK
and was confirmed again with `Get-FileHash -Algorithm SHA256`.

## Verification

Results:

- Android unit tests: 148 passed, 0 failed, 0 skipped. There were 150
  before. The double- and triple-tap timing tests were replaced by
  touch-down and tap-at-once tests.
- Android lint: 0 errors.
- Desktop Windows CI subset: 260 passed, 0 failed, 4 skipped.
- Desktop Linux full suite (WSL): 594 passed, 0 failed, 11 skipped.
  One live-microphone test was deselected, as in CI.
- ruff: clean.
- Emulator native suites on this build: native-screens PASS;
  auto-input-tests PASS, OK (10 tests); flow15-evidence PASS,
  OK (4 tests); parakeet-evidence PASS, OK (4 tests).
- Three rounds of independent code review fixed: push-to-talk ending
  reliably when the finger drifts, no red flash on a quick drag,
  silent touch-down when no model is installed, a stale-callback race,
  ink (not red) import errors, accessibility labels, and the white
  dialog surface.
