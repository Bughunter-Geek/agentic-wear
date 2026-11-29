# Agentic Wear

Talk to your coding agents from a Wear OS watch. Send a message, hear the reply and see when an agent needs a decision.

## Agentic Wear 2.0 Beta 2 pre-release

This tag is a pre-release: Watch 2.0.0-beta.2 (build 423) with Mac companion and Chrome receiver 0.4.2. [What’s new](CHANGELOG.md) · [Download the pre-release](https://github.com/Bughunter-Geek/agentic-wear/releases/tag/v2.0.0-beta.2.pre.1) · [Stable release](https://github.com/Bughunter-Geek/agentic-wear/releases/tag/v2.0.0-beta.1.hotfix.2)

## Agentic Wear 2.0 Beta 1

Beta 1 brings T3 Code provider switching, spoken draft editing, a read-aloud player, screenshots and clips, new themes, and improvements to message delivery and battery use. Match Watch 2.0.0-beta.1 (build 404) with Mac companion and Chrome receiver 0.4.1. [Full changelog](CHANGELOG.md) · [Download the Beta 1 hotfix](https://github.com/Bughunter-Geek/agentic-wear/releases/tag/v2.0.0-beta.1.hotfix.2)

I’ve tested these changes daily over several weeks on my Mac and Pixel Watch 3. **The full 2.0 setup has not been tested from scratch.** Pairing takes a little more work than installing a typical app. Ask your own coding agent to walk through setup with you. The first time you send a question from your wrist and feel your agent’s reply arrive, it feels a little like magic. [Setup notes and recommended speech models](docs/alpha-preview-status.md)

## Set up your Mac and Watch

1. Start with an awake Apple-silicon Mac, your own agent and a Wear OS watch. Use the Watch app, Mac companion and source from the same release. For cloud chats, the Chrome receiver uses your signed-in browser. [Mac companion guide](docs/mac-package-setup.md)
2. Give the Watch and Mac a way to reach each other. For the simplest first conversation, use the local relay with a fixed HTTPS tunnel and run it with `--without-push`. Enter your relay address and pairing code on the Watch. To get alerts with the app closed, use your own Firebase project on the relay and in a matching Watch build. [Local relay](local-relay/README.md) · [Self-hosted setup](docs/self-hosted-setup.md)
3. Open the Watch app, send “Please reply with **hello from my agent**” in a scratch chat, and look for the reply on your wrist. If it stalls, tell me whether the desktop saw the message and whether the Watch showed the answer. Setup snags, odd behavior and reports from other hardware are welcome. [Report an issue](https://github.com/Bughunter-Geek/agentic-wear/issues) · [Private security reports](SECURITY.md)

## More guides

- [Preview setup notes](docs/alpha-preview-status.md) · [Testing and reporting](docs/alpha-testing.md) · [Troubleshooting](docs/FAQ.md)
- [Read-aloud and Paradee](docs/read-aloud.md) · [Live voice](docs/cloud-native-voice.md) · [Optional Phonon dictation](docs/phonon-setup.md)
- [Architecture](docs/architecture.md) · [Protocol](docs/protocol.md) · [Privacy](PRIVACY.md) · [Feedback service](feedback-worker/README.md)

Windows companion support is still in development. Agentic Wear is an independent community project. OpenAI distribution permission remains unconfirmed. Project code is licensed under [Apache 2.0](LICENSE). The Mac release ZIP includes third-party dependency notices.
