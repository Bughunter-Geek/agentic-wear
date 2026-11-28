# Privacy

Agentic Wear is self-hosted software. The deployment owner operates/configures its relay and Firebase project. Tester builds may use the maintainer’s existing deployment; this source repository is not a promise of a turnkey hosted service.

## Data processed

- Session identifiers, titles, status, prompts, transcriptions, completion details, approval summaries, and timestamps pass between the watch and local bridge with end-to-end encryption.
- For dictation, recordings travel encrypted from the Watch to the paired bridge. The selected Mac speech backend processes the audio. Whisper and Paradee run locally after their assets are installed. FluidVoice uses its own selected model and local API settings. Selecting hosted transcription sends audio to the configured provider. The Watch’s device speech option follows the system recognizer’s own privacy settings.
- The relay stores encrypted bridge-to-watch envelopes for up to 24 hours. It does not store watch-to-bridge audio or prompts.
- For background alerts, Firebase Cloud Messaging receives the Watch registration target and an opaque pairing identifier. Small wake messages may carry an encrypted envelope. Larger ones tell the Watch to fetch it from the relay. Firebase does not need the readable prompt or reply.
- The bridge reads Codex session metadata and terminal events from the local managed Codex App Server.

## Live voice and browser receiver

- Local and ordinary-cloud companion calls use native Codex/OpenAI voice endpoints. Dot calls use the signed-in ChatGPT native voice endpoint. Watch microphone/speaker media travels by WebRTC to that endpoint; watch–bridge signaling encryption does not make voice audio local-only. Account/provider processing and retention apply.
- The Chrome receiver and native helper operate with the signed-in browser profile. One selected Dot must match the Mac configuration. If you enable multi-chat, the receiver can discover and act on supported open chat tabs. A separately configured native cloud route uses the local account session to contact its provider. Only enable helpers you trust on the Mac you use for your agents.
- An ordinary cloud companion call can receive the chat title, model and effort, and up to eight recent messages capped at 800 characters each. It uses a temporary voice session with inherited local tools disabled. Completed spoken user turns, including greetings and clarifications, can be forwarded as text into the selected chat and retained there under your provider account.
- Ending a call stops its owned voice session; it does not retract already submitted chat messages or promise deletion from external providers. Uncertain sends are not automatically repeated. Diagnostics must not log raw audio, SDP, credentials or conversation text.

## Local storage

Pairing credentials are protected on the Watch. The app also keeps local state such as recent chats, alerts and saved drafts in its private app storage. The Watch can read that content after decryption. Android app backup is disabled. The bridge stores non-secret configuration in `~/.agentic-wear/config.json`; private credentials are stored in macOS Keychain.

## Public feedback and delivery information

Ordinary chat traffic goes through your own relay. The relay operator can see pairing identifiers, time, message sizes and delivery operations. These are also visible in some operator logs. A successful relay request alone cannot say whether an agent accepted the message or a reply appeared on your Watch.

An optional [delivery-metrics reporter](delivery-metrics/README.md) can summarize a short window of bridge activity or a tester’s two-way check on their Mac. Sharing is a separate, explicit action to a collector the participant chooses. The report contains counts, a UTC day and a random receipt for that batch. The service cannot tell who read a reply. The Watch does not enroll anyone automatically. Builds with **Settings → Chats & alerts → Share delivery counts** can send daily aggregate delivery counts directly to the shared collector after you opt in. Only new observations count. Turning sharing off clears unsent reports and stops future reporting. Counts already received remain in the aggregate.

**Leave feedback** on the Watch lets you review a note, screenshot or clip before choosing **Post publicly**. That sends the selected material and basic Watch, app and screen details to the feedback service for a public GitHub issue. On public builds, **Hide private text** starts on. It masks sensitive app text and mutes clip audio. You can change it before recording. **Save on Mac** keeps a copy with your paired companion without creating an issue. Feedback never includes the separate dictation trace. The Chrome receiver can post a reviewed screenshot or open a text draft on GitHub. Basic receiver status is optional. For a sensitive problem, use the private contact instructions. [Security reporting](SECURITY.md)

## Deletion

Disconnecting in the watch app removes pairing and cached app state. `agentic-wear service uninstall` removes the background service but intentionally preserves Keychain/config data. Relay data disappears automatically when its queue TTL expires; a deployment owner may also delete its Durable Object namespace.

Firebase, Cloudflare, and Codex account retention are governed by the deployment owner’s accounts and policies. OpenAI API retention applies to optional hosted transcription; Codex/ChatGPT account and native voice processing also apply to live voice and companion context. Provider-side retention/deletion is outside this app’s local deletion controls.

The matching 2.0 receiver requires an explicit Call action. Opening a Dot or refreshing its browser tab does not initiate a native call.
