# Releasing Xfer

Pull requests run the Swift/Kotlin protocol and queue tests, compile both macOS architectures, test and build the Windows app, and run the Android debug unit-test task and release build. The cross-platform tests live in `protocol/test.sh`. The Android unit-test task can report `NO-SOURCE` until tests are added under `android/src/test`.

## One-time setup

Use a dedicated Android release keystore and keep a secure backup. To update an existing installation in place, the signing certificate must match its original certificate. A new key cannot update a previously installed debug APK signed with a different key. Uninstalling clears saved pairings.

In **Settings → Secrets and variables → Actions**, create these repository secrets. Only the Android signing job reads them.

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 of the binary keystore |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Signing entry alias |
| `ANDROID_KEY_PASSWORD` | Signing entry password, often the same as the keystore password |

For example, from a trusted machine with GitHub CLI authenticated, pipe the encoded file directly to the secret and enter the other values at the prompts.

```sh
base64 < /path/to/xfer-release.jks | gh secret set ANDROID_KEYSTORE_BASE64
gh secret set ANDROID_KEYSTORE_PASSWORD
gh secret set ANDROID_KEY_ALIAS
gh secret set ANDROID_KEY_PASSWORD
```

Restrict creation and modification of `v*` tags to trusted maintainers. A release runs the workflow from its tagged commit. Pull requests do not need signing credentials.

## Publish a version

After merging and checking out the commit to release, push a new stable version tag. For example, to release version 2.1.0, run

```sh
git tag -a v2.1.0 -m "Release Xfer 2.1.0"
git push origin v2.1.0
```

Only tags matching `vMAJOR.MINOR.PATCH` trigger publication. Branch pushes and prerelease tags such as `v2.1.0-rc.1` do not. Push one release tag at a time.

The Release workflow reuses CI on the tagged commit. It strips the leading `v` for all app versions. Android uses the Release workflow run number plus two for its version code, so the first release exceeds the previous code of 2. Preserve the workflow's run history when changing the release process.

Once the builds, tests and signing pass, GitHub creates a release with generated notes and four downloads.

- `Xfer-macOS.zip` contains a universal macOS 14+ app for Apple silicon and Intel. It uses the existing ad hoc signature. It has no Developer ID signature or Apple notarization, so Gatekeeper may block it.
- `Xfer-Windows.zip` contains a self-contained x64 executable for Windows 11. It is unsigned, so SmartScreen may warn on first launch.
- `Xfer-Android.apk` is a signed release APK for Android 14+.
- `SHA256SUMS` lists checksums for all downloads. Run `shasum -a 256 -c SHA256SUMS` in the download directory on macOS.

Missing signing secrets fail the signing job before publication. Configure them and rerun failed jobs while the unsigned artifact is available (one day), or rerun the entire workflow. Use a fresh tag for changes to published builds.
