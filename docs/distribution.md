# No-Play distribution

Agentic Wear can update directly on a Wear OS watch without a Google Play developer account. The intended path is:

1. Install one updater-enabled, release-signed APK over ADB.
2. Publish every later APK with the same signing key as GitHub Release assets named `agentic-wear.apk` and `update.json`.
3. On the watch, open **Settings → App updates** and tap the available version.
4. The first time only, Agentic Wear explains the permission and opens its system settings page. Enable **Install unknown apps**, then return to Agentic Wear. Confirm each update in the Wear OS system installer.

The default release manifest URL is:

```text
https://raw.githubusercontent.com/Bughunter-Geek/agentic-wear/ota-alpha/update.json
```

The app falls back to the same file through the GitHub contents API. Publish the release assets first, then advance `update.json` on the `ota-alpha` branch.

Override it at build time with `AGENTIC_WEAR_UPDATE_MANIFEST_URL` if the public repository changes.

## Prepare a release

For a brand-new project identity, run this once. Maintainers preparing an update use the existing production key.

```bash
./scripts/setup-release-signing.sh
```

The keystore is stored under `~/Library/Application Support/Agentic Wear/` and its generated password in macOS Keychain. It is never tracked or printed. Back up both before public release: Android accepts an update only when it is signed by the installed app's trusted key.

For Beta 1, prepare the public-only Watch package from the same source checkout as the Mac package. On macOS the signer can use the existing Keychain entry or a private password file supplied to `--signing-password-file`.

```sh
./scripts/prepare-release.sh --version-code 423 --version-name 2.0.0-beta.2
npm --prefix bridge ci
python3 scripts/package-mac-companion.py --watch-version 2.0.0-beta.2 --watch-version-code 423 --out dist/mac
```

The script refuses unsigned APKs and writes:

- `dist/agentic-wear.apk`
- `dist/update.json`

The matching pre-release Git tag is `v2.0.0-beta.2.pre.1`. Compare the APK and ZIP against their checksums and review the setup notes before approving distribution.

Publishing is deliberately not part of the preparation script, so a local build can never become public accidentally.

## Security boundaries

The updater accepts HTTPS only in release builds. It limits manifest and APK sizes, verifies the SHA-256 digest, checks the package name and version, and requires the downloaded APK to share a signing certificate with the installed app. Wear OS's package installer performs its own signature and user-consent checks as the final authority.

Android does not allow an ordinary third-party app to install updates silently. `REQUEST_INSTALL_PACKAGES` lets Agentic Wear ask the system installer; it does not bypass the system confirmation. Android documents both [per-source install approval](https://developer.android.com/reference/android/content/pm/PackageManager#canRequestPackageInstalls()) and [user intervention for package installation](https://developer.android.com/reference/android/content/pm/PackageInstaller.Session#commit(android.content.IntentSender)).

ADB remains a fallback and Android states that ADB installs do not require developer verification. A fixed `adb tcpip 5555` endpoint can reduce pairing friction temporarily, but it is not the distribution design because a reboot, network change, or debugging reset can invalidate it.

Wear OS 7 targets Android 17 / API 37. Android 17 blocks direct local-network traffic by default for apps targeting API 37 unless they request the broad `ACCESS_LOCAL_NETWORK` runtime permission. Agentic Wear intentionally avoids that permission: production update assets come from public HTTPS GitHub URLs, and the bridge communicates through the public HTTPS relay. Local emulator updater tests use ADB-reversed loopback instead.

## Android developer verification

As of August 2026, Android's first enforcement phase applies outside Google Play only to mobile and tablet form factors in selected regions, not Wear OS. Android also provides ADB and an advanced sideloading flow for unregistered apps. Recheck the official [developer verification FAQ](https://developer.android.com/developer-verification/guides/faq) before broad public distribution because the global rollout is scheduled to expand in 2027.
