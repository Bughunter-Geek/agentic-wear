# Testing 2.0 Beta 1

**The full 2.0 setup has not been tested from scratch.** The checks below are a way to try it on your own hardware. Please prioritize any issue that blocks sending a message or seeing the agent’s answer. [Friendly setup notes](alpha-preview-status.md)

[Project overview](../README.md) · [Published releases and matching source tags](https://github.com/Bughunter-Geek/agentic-wear/releases)

## Before installing

Use a disposable Codex project with synthetic prompts and session names. You need your own compatible Codex installation and an authenticated private macOS bridge. A watch APK alone is not a hosted service. Start with your own local relay. Add matching Firebase configuration when you want background push. [Self-hosted setup](self-hosted-setup.md)

Record the watch model, Wear OS/Android version, app version and versionCode, Mac/macOS, bridge commit, Codex CLI version, transcription provider, and whether this is a fresh installation or an upgrade. Do not include serial numbers, pairing codes, service-account files, private project paths, or credentials in public reports.

Choose a published release, open its source tag and work in a separate directory. The [Beta 1 hotfix release](https://github.com/Bughunter-Geek/agentic-wear/releases/tag/v2.0.0-beta.1.hotfix.2) contains the matching source and downloads.

Follow that checkout's setup instructions. If your Mac companion is older than 0.4.1, update it before the Watch. If you already use 0.4.1, update just the Watch. Rebuilding and reinstalling the bridge service changes which checkout it runs, so inspect its status and do not leave two bridge instances running unintentionally.

## Install or update the watch

For an existing configured, release-signed installation, use **Settings → App updates** and confirm the system installer. For a first installation on a configured deployment, download `agentic-wear.apk` from the matching entry on [GitHub Releases](https://github.com/Bughunter-Geek/agentic-wear/releases). Public builds clear any default relay URL (pair your own relay), unlock **Leave feedback** in Watch Settings and the Chrome receiver popup, and turn Watch capture **Privacy Mode ON by default** so captures for agent chats mask personal text and mute clip audio unless you explicitly turn masking off. In **Leave feedback** on the Watch, review a screenshot or a clip before posting it publicly. You can also save it to your paired Mac. The Chrome receiver accepts an optional screenshot and lets you review a text draft on GitHub.

On macOS, check the downloaded file before installing:

```bash
shasum -a 256 agentic-wear.apk
```

Compare the result with the `sha256` value in the same release's `update.json`. Stop if the digest differs. This comparison detects a mismatch with the inspected release asset; it is not an independent security audit or a replacement for signing checks.

With the intended watch already connected through ADB, identify it and install explicitly to that device:

```bash
adb devices
adb -s WATCH_SERIAL install -r agentic-wear.apk
```

Replace `WATCH_SERIAL` locally with the intended device identifier. Do not post it in an issue. For a self-hosted deployment with different Firebase/relay configuration, build the client from the tag using your own configuration instead of assuming the published APK matches it.

**Do not uninstall an existing app to bypass a signing mismatch.** Uninstalling can erase pairing and local app data. A debug build, a self-signed build, and a published release may use different signing identities. Stop on a signature or downgrade error and resolve the intended upgrade path first. Keep release keystores and their passwords backed up outside the repository.

See the [release distribution guide](distribution.md) for updater verification and system-confirmation boundaries. Disable wireless debugging after the initial install when it is no longer needed.

## Focused acceptance checks

Use harmless prompts such as “Reply with TEST COMPLETE; do not run tools or change files.” Record **pass**, **fail**, or **not tested** for each check rather than implying full coverage.

| Check | Exercise | Expected behavior to verify |
| --- | --- | --- |
| Pairing and session selection | Pair to your private bridge; choose a synthetic session. | Both endpoints authenticate, and the displayed session matches the intended Codex thread. |
| Voice and transcript review | Record, stop, inspect and edit the transcript. | Nothing is sent before confirmation; cancellation returns to a usable state. |
| Text and Send control | Open the keyboard, type, dismiss it, and scroll a long draft. | Send remains reachable on the round display and targets the selected session. |
| Prompt delivery | Send one harmless prompt, including a temporary connection interruption in a disposable session. | Delivery has a clear outcome; recovery does not automatically dispatch a duplicate prompt. |
| Another client's session | Send a follow-up with that session idle, then busy; try differing model/effort settings. | Queue/steer behavior is explicit, and unsupported settings or ownership combinations produce an actionable result instead of silently changing intent. |
| Terminal alerts | Complete a harmless turn with the app foregrounded, then with the wrist down/backgrounded. | Intermediate output does not count as completion; final-state alerts have the right session/time and no duplicate vibration. Record foreground and background results separately. |
| Approval boundaries | Inspect a safe test approval with **Settings → Approvals** set to alert-only, then to controls. | The card shows the command, directory and scope; the Watch offers only the choices the desktop app offers; an answered or expired card says it is no longer available. Do not approve commands with real side effects for this test. |
| Dot and voice | Connect your Dot in Chrome, open it on the Watch and start one call; then disconnect the Dot on the web and retry. | The call starts only after **Call**; with the Dot disconnected the Watch says the Dot is not showing in Chrome and what to check. |
| Recovery | Put the Mac to sleep, wake it, and refresh the chat list. | The Watch reports that it could not refresh while the Mac sleeps and recovers without re-pairing. |
| Update and persistence | When a newer same-key release exists, update through the system installer. | User confirmation is required, the version increases, and pairing survives. Mark not tested when no suitable newer build exists; do not force a downgrade. |

For a brief battery or latency observation, state the duration, network, foreground/background state, transcription mode, and comparison conditions. Do not extrapolate a short observation into an all-day battery or reliability claim.

## Report a result

Search [existing issues](https://github.com/Bughunter-Geek/agentic-wear/issues) first. For a reproducible non-sensitive defect, open an issue with this structure:

```text
Title: [2.0 Beta 1] Brief observable problem

Watch model and OS:
App version / versionCode:
Mac / macOS:
Mac companion version:
Codex CLI version:
Transcription provider:
Fresh install or upgrade:
Network and foreground/background state:

Steps to reproduce:
Expected result:
Actual result:
Frequency (for example, 2 of 5 attempts):
Checks passed / failed / not tested:
Redacted screenshot or short recording, if useful:
```

Use synthetic data and inspect screenshots/logs before sharing them. Do not upload private conversations, session identifiers, tokens, environment files, device identifiers, or signing material. Report security vulnerabilities through the private process in [SECURITY.md](../SECURITY.md), not a public issue.

There is no requirement to star the repository or report a positive result. Concrete setup failures, device observations, and reproducible regressions are useful contributions.
