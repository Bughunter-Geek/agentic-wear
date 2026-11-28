# Read replies aloud

The Watch can read an agent's reply to you. Your Mac creates the speech with the **Paradee** voice and the Watch plays it, so the voice is clear and the Watch's battery is not spent on speech synthesis.

> **Upcoming 2.0 preview.** These player controls require a matching 2.0 Watch app and Mac companion. The public 0.6.38 download predates this player.

## Using it

| You do | What happens |
| --- | --- |
| **Hold a sentence** in a reply | Reading starts at that sentence and continues to the end of the reply, through every block the agent wrote, until your next message. |
| Watch the text | The sentence being read is highlighted and the chat follows it. If you scroll away, the chat returns to the reading at the next sentence. |
| **Tap the pill** above Reply | Opens the player. Pause, resume, skip by paragraph, or adjust the tempo from 0.5× to 3×. |
| **Turn the crown** in the player | Changes the volume. Optional touch buttons give you fine adjustments too. |
| Hold another sentence | Reading moves there. Audio that already arrived plays at once. |

The screen stays on while a reply is read. A reading that is left paused ends by itself after five minutes.

**Settings → Read replies aloud** reads a new reply automatically when it finishes while its chat is open and the app is in front. It is off by default. It stays silent during a call, a voice session, dictation and Do Not Disturb.

Code blocks are not spelled out; the voice says "Code omitted." Links, file names and symbols are turned into words that can be spoken.

## Recommended: install Paradee on the Mac

Read-aloud uses Paradee-8M v1.3, a small English text-to-speech model (8.5 MB, Apache 2.0) that runs on your Mac. Nothing is sent to a speech service. On an Apple-silicon Mac it produces speech far faster than it is spoken, so the wait before the first word is mostly the connection between Watch and Mac.

Install it once from the companion's `bridge/paradee-runtime` folder:

```sh
python3 fetch-assets.py --out ~/paradee-assets
python3 install-local.py --python-home <python-3.12-home> --assets ~/paradee-assets
```

The first command is the only step that uses the network and checks every download against a pinned hash. The second works offline, installs into its own environment under `~/.agentic-wear/paradee`, runs a real synthesis test and never replaces an existing install. Details and the list of voices are in [`bridge/paradee-runtime/README.md`](../bridge/paradee-runtime/README.md).

If Paradee is not installed, or the Mac cannot be reached before any audio has arrived, the Watch's own system voice reads the reply instead. That voice depends on the Watch and is usually less clear.

## What to expect

- **The first sentence can take a few seconds.** Your Mac creates the audio and sends it back through the encrypted relay. Startup and buffering depend on the connection.
- **Playback can pause on a slow connection.** The player buffers ahead and can recover across an interruption.
- **English only.** Paradee's voices are English. Replies in other languages are not read well.
- **The Mac must be awake and connected**, as for every other Mac feature. See [Voice drops](FAQ.md#voice) in the FAQ.

## Known limits

- The time shown in the pill and the player is for the block being read, not for the whole reply.
- Automatic reading starts at the last message of a reply, not at its first block.
- Audio is compressed (AAC) for transport. The voice itself is unchanged.
