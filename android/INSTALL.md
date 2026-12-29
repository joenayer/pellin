# Install Wren Preview 2.3.1 on Android

Download Wren Preview from the [2.3.1 release page](https://github.com/joenayer/flow-releases/releases/tag/android-v2.3.1). No GitHub sign-in is required.

1. Choose **Flow-Dictation-2.3.1-arm64-v8a.apk** for a modern Samsung phone. Choose **Flow-Dictation-2.3.1-universal.apk** for another supported Android device.
2. Open the downloaded APK from Chrome or My Files. If Android asks, allow that app to install unknown apps, then tap **Install**.
3. Open **Wren Preview** and tap **Download**. It downloads the Parakeet speech model and Silero pause detector. The app reports about 483 MB of download data and up to 1.8 GB of free storage needed while files are installed. Wi-Fi is recommended.
4. If setup is interrupted, reopen the app and tap **Resume download**. Keep the app open until setup finishes. Settings and history remain available while it runs.
5. When setup is complete, tap **Start recording** and allow microphone access when Android asks. Speak, then tap **Finish recording**. Review or edit the result, then copy, share, or save it.

The APK is a complete installer; there is no ZIP or separate split installer. Android 8 or newer is required. The ARM64 APK is smaller because it includes native libraries for one processor type; universal includes several. Neither APK bundles a speech model. You can add or change a model later in **Settings > Speech model > Download a model**. The available choices are Parakeet, Moonshine Tiny, Whisper Tiny.en, and Whisper Base.en. Recognition works offline once a model is installed.

## Install problems and updates

If Samsung names **Auto Blocker**, follow the phone's instructions for allowing an app you trust. Auto Blocker is a phone security setting. If Android reports a signature or update conflict, keep the app installed and its storage intact, and note the exact message before seeking help.

The signed 2.3.1 APKs use the established Preview package and signing certificate. Their package ID is `com.flowdictation.android.preview` and version code is 12. An emulator update from the published 2.3.0 APK preserved seeded history, appearance and dictation preferences. Model-file preservation was not exercised by that check. A Preview signed with a different temporary key cannot be updated in place by this release. A matching filename or checksum cannot resolve a signing-key mismatch.

In **Settings**, tap **Check for updates** to check the public [releases page](https://github.com/joenayer/flow-releases/releases). When an update is available, tap **Download and install**, then approve Android's installation screen. The app checks the package, version, and signing certificate before installation. The release certificate SHA-256 is:

```text
55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b
```

These are preview builds, not Play Store releases. Release APK checksums are listed on the release page.

## Optional features

The floating microphone asks separately for permission to **Appear on top**.
With the default hold-to-talk control, tap the idle disc to start hands-free
recording, or hold it and release to finish. While already listening, hold the
disc to pause; it stays paused when you release. Tap the paused disc to resume.
**Done** finishes the take; a short tap on the listening disc also finishes.
The cross discards. Discard Undo restores the take paused. After a verified
insertion, Undo removes only those inserted words if the same field is still
unchanged and safe; otherwise Wren offers review and keeps the words.
Wren never taps Send for you.

**Settings > Floating microphone** offers transparency choices and a preview, plus the size and
touch-and-hold action. Resize also supports pinch when resize mode is active.
There are no double- or triple-tap actions. A custom touch-and-hold action
replaces the default hold behavior.

For automatic typing in other apps, go to **Settings > In other apps**, turn on **Show microphone with the keyboard**, and tap **Enable in phone settings**. In Android Accessibility settings, enable **Wren Preview**, then return to the app. If Android blocks this setting, tap **Android blocked this setting?** in the app for the device steps. The microphone appears when you tap an empty supported text box. When dictation finishes, it types into the text box that is active then, even if you changed fields or apps. If no text box is active, it copies the words to the clipboard. If an active field cannot accept typing, the app keeps your words for review without changing the clipboard. Password and protected fields are excluded. You can always use **Copy** and paste manually.

New installs start in **Light** appearance. Choose **Light**, **Dark**, or **System** near the top of Settings. Choose from eight fixed colour schemes; the default Wren scheme uses Mist with a red accent. Wallpaper colours are not used.

**Formatting** is on by default and runs locally. It adjusts supported numbers,
spacing and explicit spoken structure for the writing destination. **App styles**
lets you save a style for an app; Automatic removes that choice. Browsers offer
Gentle or Leave as spoken as saved choices. Single-line and search fields stay
on their guarded path; password and protected fields cannot receive automatic
insertion. Original recognition text remains available. Automatic Polish,
grammar and flow rewriting are not included.

This remains a preview. Physical Samsung verification and fresh microphone or
timing measurements for 2.3.1 are unmeasured. See the [release notes](docs/android-2.3.1.md)
for the release's validation status.

To transfer personal custom words and corrections from Wispr Flow, run the Windows helper, move its JSON transfer file to the phone, and open **Settings > Dictation > Custom vocabulary > Import from Wispr Flow**. Review the entries before adding them. The helper requirements and steps are in the [transfer instructions](../scripts/EXPORT-WISPR-DICTIONARY.md). Import does not include snippets, history, or team dictionaries.

For the behavior and limits of custom vocabulary, see [the vocabulary guide](docs/vocabulary.md). For build and developer information, see [Building Android](docs/building.md).
