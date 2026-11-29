# Trying Agentic Wear 2.0 Beta 1

If you’ve ever wanted to walk away from your desk and still hear back from your agent, that’s what I built this for. Setup takes a little more work than most apps. Once you can ask something from your wrist and the answer follows you out of the room, it feels like magic.

**I’ve used and tested Agentic Wear for several weeks on my own Mac and Pixel Watch 3. I haven’t tested this release end to end on a fresh setup.** That time went into getting messages through, recovering drafts, smoothing animations and scrolling, and reducing background battery use. I only have a limited set of hardware. Other watches, Macs and networks may turn up significant issues I haven’t seen yet.

## Get one conversation working first

An awake Mac runs the companion. Your Watch talks to it through your relay. Chrome is needed for browser chats and Dots. Start with the Watch app open. Background notifications are a separate step with your own Firebase project and matching Watch build. For the stable release, use Watch build 404 with Mac companion 0.4.1. For the Beta 2 pre-release, use Watch build 423 with Mac companion 0.4.2. Build 423 also runs with companion 0.4.1, without several captures per message or the capture model choice. Beta 1 targets macOS. Apple silicon is the tested path for local speech.

Your own coding agent can help. Here’s something you can paste into a local chat:

> Help me set up Agentic Wear for my Mac and Watch using the setup guide from the same release. Let’s start with foreground text chat, keep my sign-ins and pairing code private, and check that one message and one reply make it all the way through. We can add voice and background notifications after that.

The maintainer’s setup uses a local relay on the Mac and a reserved **zrok** HTTPS tunnel. Keep the Mac awake and use the same tunnel address each time. With the Watch app open, send a short message in a disposable chat asking for a distinctive reply. Look for the sent message on the desktop, then look for the answer on the Watch. For background alerts, try again with the Watch app closed after configuring Firebase. [Mac setup](mac-package-setup.md) · [Local relay](../local-relay/README.md) · [Push setup](self-hosted-setup.md)

## The speech setup I’d start with

| What you want to do | What to use |
| --- | --- |
| Dictate a message | **FluidVoice with Fluid Speech Pro** runs recognition on the paired Mac when that model is available. Choose the Pro model in FluidVoice and enable its local API only if you’re comfortable allowing other apps on your Mac to access FluidVoice’s saved material. Choose Fluid Speech Pro on the Watch. If Fluid Speech Pro is unavailable, try **Device speech**. Its processing location depends on your Watch and system settings. The Mac companion still supports Whisper, but this Watch version has no Whisper picker entry. Review the words before sending. |
| Hear a written reply | **Paradee-8M v1.3** creates English speech on your Mac and streams it to the Watch. Install its runtime and voice assets separately. The Watch also has a system voice. [Read-aloud setup](read-aloud.md) |
| Have a live two-way conversation | Use **Call** for a supported Dot or the **Talk** action for a supported chat. The live voice service processes microphone audio at the provider. For local speech on the paired Mac, dictate with Fluid Speech Pro and listen to written replies with Paradee. [Live voice and privacy](../PRIVACY.md) |

## If something feels wrong

Please tell me, even if you’re unsure whether it’s the app, your setup or the instructions. **A message that never reaches your agent, or an answer that reaches the desktop but never shows up on your wrist, is a blocker.** A short report like this gives me somewhere to start:

> Pixel Watch 3, macOS [version], Watch build [number], Mac companion [version]. After pairing, I sent one message with the app open. It appeared on the desktop and the agent answered. The Watch still said “Reply not received” after I reopened the chat.

Include the Watch model, versions, what you expected, and the last step that worked. A one-off glitch is welcome too. If delivery looks uncertain, check the destination before sending another copy. GitHub issues and any attachments you submit there are public. A description is usually enough. Please leave out pairing codes, private chats, accounts, relay addresses and logs with personal details. For a suspected security problem, use the private reporting instructions. [Report an issue](https://github.com/Bughunter-Geek/agentic-wear/issues) · [Security reports](../SECURITY.md) · [Full changelog](../CHANGELOG.md)
