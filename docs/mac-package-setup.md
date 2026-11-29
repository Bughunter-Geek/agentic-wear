# Mac companion and Chrome receiver setup

For a new setup, use the Mac ZIP and Watch app from the same published release. If you already use companion 0.4.1, update it to 0.4.2 for several captures per message and the capture model choice. The ZIP’s `versions.json` identifies the matching Watch build. It contains the compiled bridge, Chrome receiver and native helper. Plan on an awake Mac with Node.js 22 or newer, your own relay, and a signed-in Chrome profile for browser chats. Speech models are installed separately.

**2.0 Beta 1 has not been tested end to end on a fresh setup.** Start with one typed message and check its reply on the Watch. Your own agent can help you work through the instructions. [First conversation and recommended speech models](alpha-preview-status.md)

## Existing paired installation

1. Back up the installed receiver/bridge files privately. Keep `.env.local`, private target configuration, Keychain credentials, Chrome storage, existing extension key/ID and watch signing/pairing. Never include these in public reports or packages.
2. End every active call before replacing files, restarting the bridge or reloading Chrome's extension. This release is not silently activated by download.
3. Update the bridge `dist`, its matching runtime dependencies/workers/scripts, and the receiver code in their existing permanent installation paths. Do not remove the working extension or create a second identity. Preserve private files rather than copying a different user's configuration. Update the Mac side before the Watch.
4. The bundled `scripts/register-receiver-host.mjs` previews registration when run with no arguments. Run with `--apply` only when intentionally registering this package at its permanent path and calls are idle. It checks the existing host name/extension origin, backs up an existing matching manifest and does not restart/reload or change pairing. It refuses a different existing identity.
5. Reload the existing extension after its files are updated. Keep the existing helper registration or perform the explicit matching registration above. Restart the established bridge service only when idle; for new installations the bridge CLI supports `service install`.
6. Enable **Agentic Wear Cloud Receiver (Relay)**, open your Dot, then choose **Connect this Dot** if no matching selection is already saved. The companion's private target must match the same Dot. Selection does not automatically provision a new target on the Mac. A new tester must complete that configuration with the deployment owner before Dot calls.
7. Open the chosen supported cloud chat in Chrome for ordinary-cloud voice. Use Settings → App updates on the Watch for the signed Watch APK; the system installer requires the owner's confirmation.

## New developer/tester setup

Use the matching release tag or compiled package. Set up your own relay, then pair the Watch and bridge. Background notifications also need matching Firebase settings. Browser chats require the receiver and native-host registration. For Dot calls, choose your Dot in Chrome and set the matching private target on the Mac. Load the extension directory on first installation and update it in place afterwards. [Self-hosted setup](self-hosted-setup.md)

From the extracted package root, run `npm --prefix bridge ci --omit=dev` to install the locked runtime dependencies. Keep the package in its permanent location. Preview native-host registration with the following command.

```sh
node scripts/register-receiver-host.mjs
```

After choosing the permanent path and ending calls, `node scripts/register-receiver-host.mjs --apply` is the explicit registration action. A mismatched registration requires review rather than automatic replacement.

Approval cards can be answered on the Watch when **Settings → Approvals** allows controls; alert-only cards are decided in the desktop app. During an ordinary cloud call, completed spoken user turns can be written into the selected cloud chat, including casual remarks. In the Chrome popup, **Leave feedback** lets you post a note with an optional screenshot or review a text draft on GitHub. Select **Open GitHub Issues** to see existing reports. Read PRIVACY.md and the release's known availability issues before testing.

Opening or refreshing a Dot leaves call placement under your control. Tap **Call** to start. End an active call before reloading the receiver or restarting the companion.

## After setup

Keep the Mac awake and plugged in, keep Chrome open with your Dot tab, and open the Codex desktop app after a restart. `node bridge/dist/cli.js doctor` and `service status` are the first checks when the Watch cannot refresh. Symptom-by-symptom fixes are in the [FAQ](FAQ.md).

## Optional Phonon-2 dictation

Phonon-2 is an optional English dictation model. The Mac ZIP includes its Python worker. Install the English model and runtime separately to use it. Start with Fluid Speech Pro or the Watch’s Device speech option for dictation and Paradee for spoken replies. [Speech setup](alpha-preview-status.md) · [Phonon prerequisites](phonon-setup.md)
