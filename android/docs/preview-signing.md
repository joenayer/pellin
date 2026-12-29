# Persistent preview signing

Android installs a downloaded APK over an existing app, retaining local data,
only when the package ID and signing identity match and its version code is
acceptable. Preview stays `com.flowdictation.android.preview`. Each new version
must increase `versionCode`. Sideloaded updates still require downloading the
APK and approving Android's installation prompt.

The old CI builds used a fresh runner's debug key. An APK contains its public
certificate, not the private signing key. Generating a stable key now enables
updates between future builds signed with that key; it cannot update existing
temporary-key installations. Never uninstall or clear data to fix a signature
mismatch. Export history first and keep the existing app until a separate
migration has been agreed.

## Repository administrator setup

Requires Linux, JDK `keytool`, OpenSSL and an authenticated `gh` with Actions
secret and repository-variable write permission. Explicitly run:

```sh
./android/scripts/setup-preview-signing.sh OWNER/REPO /secure/private/flow-preview-key
```

The script checks the repository public-key endpoint **before generating any
key**. A 403 stops setup without creating a private backup. Endpoint access is
necessary but does not prove secret-write permission; later writes can still
fail. If upload fails, retain the backup and rerun with the same directory once
access is fixed. Never generate a replacement key for an established channel.

Before generation, it also reads the remote certificate pin and secret names.
Unknown or denied reads stop setup. Only an explicit 404 for the certificate
variable counts as an absent pin. If a pin or any preview signing secret exists,
an empty/new backup directory is rejected. An existing backup must match the
remote pin before any secret writes. This also protects partially provisioned
setups: keep the original backup and retry, even if the pin upload failed.
Run setup once at a time; it does not provide a distributed administrator lock.

Run `python3 android/scripts/test-preview-signing.py` from the repository root
to verify the denial and retry paths offline. The fixture mocks GitHub and all
cryptographic operations; it generates no real private keys and writes no
repository credentials. CI runs this regression check with the packaging tests.

The backup directory must be outside the checkout. Its directory is mode 0700
and files are 0600. Back up its keystore and passwords in private secure storage.
Do not commit, publicly upload, log or cache private signing material.

The script sets these private Actions secrets:

- `FLOW_PREVIEW_KEYSTORE_BASE64`
- `FLOW_PREVIEW_STORE_PASSWORD`
- `FLOW_PREVIEW_KEY_ALIAS`
- `FLOW_PREVIEW_KEY_PASSWORD`

It also sets the public repository variable `FLOW_PREVIEW_CERT_SHA256`, pinning
the signing certificate's 64-character lowercase SHA-256 fingerprint. This
public fingerprint can be shared; the private key and passwords cannot.

## CI behavior

Trusted push builds use configured signing secrets. Pull-request builds always
use temporary debug signing, with no access to these secrets. Master builds
without configured secrets also use temporary signing and label their build
details accordingly. Partial or invalid configuration fails the build.

`android-v*` tags require the complete persistent signing configuration and
pinned fingerprint. The workflow checks the resulting APK certificate before
uploading it, then waits for native emulator verification before publishing a
GitHub prerelease. No signing private key goes into artifacts or caches. Local
builds can use the same Gradle environment variables, including
`FLOW_PREVIEW_KEYSTORE_PATH`, to sign with a private key outside the checkout.

The current workflow runs building and native checks on one runner. Its four
native groups share one booted emulator with fresh app installs and reset
settings between groups. Actions artifact uploads are optional when storage
is unavailable; the APK never moves between jobs through artifact storage.
A trusted tag build repeats all checks, requires the persistent key and
certificate pin, then publishes its local APK directly to GitHub Releases.

Configuration support does not mean signing has been provisioned, an older
installation is compatible, or a physical phone has been tested. Compare the
actual certificates before delivering an upgrade.

## Public download channel

Public phone releases currently live in
[flow-releases](https://github.com/joenayer/flow-releases/releases). The source
repository's tag workflow publishes to its own repository; it does not mirror
APKs to that public channel. A maintainer must verify the signed APKs, source
commit, checksums, and attached files when preparing a public release. See
[local build and packaging guidance](building.md).
