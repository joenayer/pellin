# Android 2.3.1 (Wren Preview)

Version **2.3.1**, Android version code **12**, October 18, 2026.

[Release and APKs](https://github.com/joenayer/flow-releases/releases/tag/android-v2.3.1).
Published at 05:38:53 UTC on October 18, 2026. Both APKs were downloaded
without authentication from the public release and matched their local
SHA-256 hashes. The public update feed includes 2.3.1.

This patch adds Soft tint as the floating microphone's default appearance.
**Settings > Floating microphone > Transparency** offers Solid, Soft tint,
Clear and Auto fade, with a preview and a saved choice. Only the fills are
translucent; symbols, labels and outlines remain opaque. It also shortens app
wording and removes repeated explanations.

Speech recognition, formatting rules, models, package identity and signing
remain unchanged. The recognition, punctuation and currency-formatting errors
seen in comparison samples are not fixed by this release.

## Verification

- Reused the completed [copy-cleanup checks](../../design/2.3/copy-cleanup/CHANGES.md)
  and [4 policy tests plus 1 native transparency check](../../design/2.3/transparency-options/NATIVE.md).
  The full app suites were not rerun for this patch.
- A focused review of the Android changes found no release-blocking defect.
- Both signed APKs passed package/version, Android compatibility, certificate,
  native-library and bundled-asset checks. No speech model is bundled.
- The exact signed universal APK installed over the hash-verified public
  2.3.0 APK on Android 14 `flow-native-ci`. The app launched and preserved
  seeded history, appearance, spoken-command and cleanup settings.
- Downloaded-model preservation and physical-phone testing were not separately
  exercised. No recognition-quality or performance improvement is claimed.

Built from `3c88c30d2d4f3b1d012b30db15e0cd79618a37d4`.
Local packaging and upgrade evidence is in `.scratch-wren/release-2.3.1/`.
Publication contains APKs, checksums and build records only; source stays private.

| APK | Bytes | SHA-256 |
| --- | ---: | --- |
| ARM64 | 40,525,663 | `469fe62970f4477bc2b1d55bd0ba0223c13955f7d3d298a50dbbb612680ad4eb` |
| Universal | 99,020,639 | `1eee43bfe730e8399183fb6c091592b5a053162318bd8923a0a5aa399dcb9a5c` |

Both retain the established Preview certificate:
`55d12445242c1cdcc248f6bc5026aba624e73de2f47496f328d8affb7222126b`.
Install over the official Preview without uninstalling; see [phone setup](../INSTALL.md).
