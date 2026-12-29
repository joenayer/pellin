# Flow Dictation for Android

Flow Dictation is an English speech-to-text app for Android. Recognition runs
on the phone after you install a speech model. Audio and transcripts stay on
the device. Android 2.3.1 is version code 12 and installs as **Wren Preview**.
Download it from the
[release page](https://github.com/joenayer/flow-releases/releases/tag/android-v2.3.1).
Both APK signatures match the established Preview certificate. An emulator
update from 2.3.0 preserved seeded history and preferences.
See [the 2.3.1 release notes](docs/android-2.3.1.md).

## Install on a phone

Download and install the public APK by following [the phone setup guide](INSTALL.md).
The guide covers the current ARM64 and universal APKs, first-run speech setup,
and how to preserve your saved data when updating.

## What it does

- Record in Flow or use the optional floating microphone over other apps.
- Review, edit, copy, share, and save transcripts in history.
- Optionally use Android Accessibility to put text in a supported focused
  field. If insertion fails, Flow keeps the transcript available to copy.
- Download Parakeet, Moonshine Tiny, Whisper Tiny.en, or Whisper Base.en from
  Settings. Speech recognition works offline after a model is installed.
- Add words and “Heard as” aliases under **Settings > Custom vocabulary**.
  Aliases replace matching words after recognition; they do not change what the
  speech model recognizes. A word without an alias and the saved **Boost** value
  do not improve recognition. See [the vocabulary guide](docs/vocabulary.md)
  for details.
- Transfer personal words and corrections from Wispr Flow with the
  [Windows export helper](../scripts/EXPORT-WISPR-DICTIONARY.md).
- Use compact H3 floating controls: Done finishes, a hold on the listening
  disc pauses persistently, and a tap on the paused disc resumes. No double-
  or triple-tap actions. Guarded insertion Undo checks the unchanged destination;
  Discard Undo restores paused audio.
- Choose eight fixed colour schemes, with Mist and a red accent as the Wren
  default. Colours do not come from wallpaper.
- Format locally with rules for the writing destination, saved app styles,
  supported spoken numbers as digits, and explicit spoken list structure.
  Formatting is on by default. Original recognition text remains available.
  Automatic Polish, grammar and flow rewriting are excluded from 2.3.1.

The APK contains a small Silero voice-activity detector (VAD) for pause
detection. It is not a speech-recognition model. The recommended Parakeet model
and other speech models download separately; no speech model is bundled in the
APK. Model setup uses about 483 MB of internet data and up to 1.8 GB of free
phone storage while installing, as shown in the app.

See [the 2.3.1 release notes](docs/android-2.3.1.md) for scope and validation
limits. Physical Samsung verification and fresh microphone-quality or
phone-timing measurements remain unmeasured for this preview.

## Build and contribute

Version 2.3.1 adds [floating-button transparency
settings](docs/floating-controls.md). Soft tint is the default.

Developer setup, dependency fetching, local build commands, packaging, and
signing information are in [Building Android](docs/building.md). Historical
release notes are kept as records of their specific versions.
