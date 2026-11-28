# Self-hosted setup for the 2.0 preview

Use the Watch app, Mac companion and source from the same published release. The upcoming 2.0 release has not been tested end to end from a fresh setup. Let your own coding agent help with your first conversation. Your sign-ins, pairing secrets, Firebase files and signing keys stay under your control. [Start here](alpha-preview-status.md)

## Prerequisites

- macOS host running Codex CLI 0.147.0 or newer.
- Node.js 22 or newer. To build the Watch app yourself, also install JDK 17 and Android SDK 37.
- A Wear OS watch running at least Android API 31. The maintainer tested on a Pixel Watch 3.
- A stable HTTPS address for your [local relay](../local-relay/README.md). Add a Firebase project if you want alerts when the Watch app is closed.
- An Apple-silicon Mac is the tested host for local speech. Availability of speech models depends on your Mac. [Recommended speech setup](alpha-preview-status.md)

## 1. Choose whether you need background alerts

For a first foreground conversation, skip Firebase and continue to the local relay in step 2. For background alerts, configure Firebase in the relay and build the Watch app with the same project.

Create a Firebase Android app with package name `io.github.sirbughunter.agenticwear`. Create a service-account key for the relay, then keep the downloaded client config outside the repository and point the uncommitted `local.properties` file to it:

```properties
AGENTIC_WEAR_FIREBASE_CONFIG_FILE=/absolute/path/to/google-services.json
```

Alternatively, provide the four client values individually through uncommitted `local.properties`, Gradle properties, or environment variables:

```properties
AGENTIC_WEAR_FIREBASE_APPLICATION_ID=1:123456789:android:example
AGENTIC_WEAR_FIREBASE_PROJECT_ID=your-project-id
AGENTIC_WEAR_FIREBASE_API_KEY=your-android-api-key
AGENTIC_WEAR_FIREBASE_SENDER_ID=123456789
AGENTIC_WEAR_RELAY_URL=https://agentic-wear-relay.example.workers.dev
```

The app initializes Firebase programmatically, so `google-services.json` never needs to be copied into the repository. Pairing still works when these values are absent, but background push alerts do not; the watch can only sync while the app is active until Firebase is configured.

The general-public 2.0 build has an empty default relay address. Enter the HTTPS address of your own relay during pairing.

## 2. Deploy your relay

For this preview, use the [local relay](../local-relay/README.md) on an awake Mac with a fixed HTTPS tunnel. Start with `--without-push` for foreground-only sync or configure matching Firebase for alerts. Then continue with step 3. The alternative Cloudflare Worker in this checkout still needs the device-revocation route before it can offer the same lost-watch recovery.

## 3. Build and pair the bridge

Copy `.env.example` to `.env.local` at the repository root. Use your own relay address and bootstrap secret. For a text-first setup, set `AGENTIC_WEAR_TRANSCRIPTION_PROVIDER=fluidvoice`. The bridge checks this speech engine on a dictation request, so you can test text before setting up the model. You can omit the example OpenAI API key for this route.

```bash
npm --prefix bridge ci
npm --prefix bridge run build
node bridge/dist/cli.js pair --relay https://your-relay.example.workers.dev --cwd /path/to/default/project
```

For dictation, choose Fluid Speech Pro in FluidVoice on the Mac and in the Watch's **Voice & dictation** settings, or try **Device speech** on the Watch. The bridge's older default (`local`) requires the MLX Whisper runtime at startup, even for text. On Apple silicon, `node bridge/dist/cli.js transcription setup` installs that runtime and Whisper Large v3 Turbo. The current Watch picker has no Whisper or GPT Transcribe entry. Native live calls have their own provider route.

The bridge creates and displays an eight-character code locally. Enter it with the relay URL on the watch. The command waits until the watch and bridge have mutually authenticated both public keys; the relay only forwards their proofs and never receives the code. Finish with:

```bash
node bridge/dist/cli.js doctor
node bridge/dist/cli.js service install
node bridge/dist/cli.js service status
```

The background service reads `.env.local`, stores its relay credential and ECDH private key in macOS Keychain, and reconnects after login or a crash. The pairing bootstrap credential may also be kept in Keychain under `relay-bootstrap-v1`; an explicit `AGENTIC_WEAR_BOOTSTRAP_SECRET` still takes precedence. The service does not place secrets in the launchd property list. If you work across multiple worktrees or lanes, `service status` warns if the running launchd service points to another checkout, and `service install` migrates the launchd job to the current checkout without modifying pairing or Keychain data.


## Receiver and Dot setup

Follow mac-package-setup.md. Register the same receiver native host, enable Agentic Wear Cloud Receiver (Relay), open your own Dot with no active call and choose Connect this Dot. The Mac private target configuration must independently match the selected Dot. Neither a receiver ZIP nor the popup alone establishes pairing/target authorization.

For ordinary cloud voice keep the selected supported cloud page open in Chrome; the matching Mac voice companion forwards requests to it. Local voice uses Codex App Server. Dictation is separate. Approval cards can be answered on the Watch when **Settings → Approvals** allows controls; alert-only cards are decided in the desktop app. See README.md and PRIVACY.md for limitations and data flows.

## Keep it reliable

These points come from running the Alpha daily.

- **Keep the Mac awake, online and plugged in.** The companion, the relay connection and Chrome all stop when the Mac sleeps.
- **Open the Codex desktop app after a restart.** Without it, local chats may refuse sends from the Watch.
- **Update the Mac companion before the Watch,** and restart or reload nothing while a call is running.
- **Check the relay by its public address,** not by its process. `https://your-relay.example/health` must answer with a short JSON line. If you put a tunnel in front of a relay on your own machine, the tunnel can lose its session while its program keeps running; the address then returns the provider's error page. Supervise the tunnel with a check of the public address and restart it when the address fails while the local relay still answers.
- **Reserved tunnel addresses can stay busy after an unclean restart.** Retry with a pause of a minute or more instead of in a tight loop, and cap the tunnel's log size.
- **Background alerts need matching Firebase.** The relay can only push to a Watch build made with the same Firebase project as the relay's service account. A published APK paired with a relay that uses a different Firebase project syncs only while the app is open.
- **A Dot belongs to one browser profile and one Mac configuration.** After changing account, address or Dot, connect the Dot again in the Receiver popup and update the Mac's private target to match.

Troubleshooting by symptom: [FAQ](FAQ.md).

## Optional Phonon-2 dictation

Phonon-2 is an optional English dictation route. Check for its matching worker before setting the bridge to Phonon. The available Mac ZIP lacks it. [Phonon prerequisites](phonon-setup.md)
