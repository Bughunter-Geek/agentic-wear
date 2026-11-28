# ❓ Agentic Wear FAQ

Quick fixes for the things that go wrong most often. Every answer is a short checklist: start at step 1 and **stop as soon as it works**.

**Jump to:** [Connection and Dot](#connection-and-dot) · [Voice](#voice) · [Chats and messages](#chats-and-messages) · [Approvals](#approvals) · [Updates](#updates) · [Still stuck?](#still-stuck)

---

## At a glance

| If you see… | Try this first |
|---|---|
| 🔌 Dot chat says *"The receiver could not open this chat"* | Reload your Dot tab in Chrome, then tap **Retry** on the Watch |
| 🔌 *"Your Dot is not showing in Chrome"* | Open your Dot on chatgpt.com and check it is still connected |
| 📡 *"Couldn't refresh. Check connection and tap to retry."* | The Watch cannot reach your Mac. Check the Mac is awake and the companion is running |
| 🔌 A chat says **Not connected** | Open that chat's page in Chrome, with the receiver extension on |
| 🎙️ Voice stops, or nothing answers after a while | Your Mac probably fell asleep. Plug it in or keep it awake |
| 🔊 You want a reply read to you | Hold a sentence in the reply. See [Read replies aloud](read-aloud.md) |
| 🔀 Changing the model says the chat *still has background work running* | Stop that work in T3 Code or wait for it, then send again |
| 🛡️ An approval card says it is **no longer available** | It was answered elsewhere or expired. Check the desktop app |
| 💬 A chat sits at the top of the list and you don't know why | It has new activity, or it is waiting for you |

---

## Connection and Dot

<details>
<summary><b>✅ What has to be running for the Watch to work?</b></summary>

1. **The Mac companion** is running on a Mac that is **awake and online**.
2. **Your Watch is paired** with it.
3. *Dot and cloud chats only:* **Chrome is open** with the **Agentic Wear Cloud Receiver** extension on (it is also called **Relay**).
4. *Dot only:* your Dot is open in Chrome and you pressed **Connect this Dot** once.

Local Codex chats do not need Chrome. Full setup: [Mac package setup](mac-package-setup.md).

</details>

<details>
<summary><b>🔌 My Dot doesn't connect, or I see "The receiver could not open this chat"</b></summary>

Work down this list and retry on the Watch after each step.

1. **Check the tab.** Your Dot must be open in Chrome (an address starting with `chatgpt.com/dots/`), you must be signed in, and the Dot must still be connected.
2. **Check the extension.** Open `chrome://extensions` and make sure **Agentic Wear Cloud Receiver** is switched on.
3. **Reload the Dot tab.** A page can go quiet without any sign of it, most often after the Mac has slept.
4. **Connect it again.** With **no call running**, click the extension icon and choose **Connect this Dot**. It should say *"This tab is that Dot"*.
5. **Restart Chrome.** Quit it fully (⌘Q), reopen it, then reopen the Dot tab. Chrome restarts the helper by itself.
6. On the Watch, tap **Retry**.
7. **Still failing?** The Dot you connected must be the one the Mac companion is set up for. Receiver selection does not change the companion's settings. See [Mac package setup](mac-package-setup.md).

> 💡 **Why this happens:** the Mac companion can only open a Dot chat while the Dot page is open *and* reporting. If the page is silent, the Watch shows this error.

<details>
<summary>Advanced: restart the Chrome helper by hand</summary>

In Terminal run `pkill -f native-host.bundle.mjs`. Chrome starts a fresh helper within a few seconds. Then reload the Dot tab. Do this only when no call is running.

</details>

</details>

<details>
<summary><b>🔌 "Your Dot is not showing in Chrome"</b></summary>

The Dot tab is open, but it no longer shows your Dot. The usual reason is that the Dot was **disconnected on the web**. Chrome being signed out or offline gives the same message.

1. Open your Dot on `chatgpt.com` in Chrome and check it is **still connected**. Reconnect it there if it is not.
2. Check you are **signed in** and Chrome is online.
3. Reload the Dot tab, then tap **Retry** on the Watch.

Older Mac companions showed *"Codex is signed out on the bridge host"* for this case. If you see that text on a Dot chat, do the same three steps and update the Mac companion.

</details>

<details>
<summary><b>📡 The Watch says "Couldn't refresh. Check connection and tap to retry."</b></summary>

The Watch could not reach your Mac companion through the relay.

1. **Check the Watch** has a connection (phone nearby, or Wi-Fi/LTE).
2. **Check the Mac** is awake and online.
3. **Check the companion.** On the Mac run `node bridge/dist/cli.js service status` from the companion folder. If it is not running, start it with `service install`.
4. **Check your relay address.** If your relay sits behind a tunnel, open its `/health` address. A working relay answers with a short `{"ok":true…}` line. An error page from the tunnel provider means the tunnel is down even when its program is still running: restart the tunnel.
5. Tap the message on the Watch to retry.

> 💡 A tunnel can lose its connection while its program keeps running, so "the process is there" is not proof. Check the public address itself.

</details>

<details>
<summary><b>🔁 What do I do after the Mac restarts?</b></summary>

1. Log in and give the companion **about a minute** to reconnect.
2. **Open the Codex desktop app.** Local chats may refuse sends from the Watch until it is open.
3. **Open Chrome** and reload your Dot tab and any cloud chat tabs.
4. If your relay uses a tunnel with a reserved address, check its `/health` address. After an unclean restart the old tunnel session can keep the address busy for a while; the tunnel must be retried until the address is free again.
5. Refresh the chat list on the Watch.

</details>

<details>
<summary><b>🔌 A chat says "Not connected"</b></summary>

1. **Cloud chats:** open that chat's page in Chrome (`chatgpt.com/local/…`) and **keep the tab open**.
2. Make sure the receiver extension is on.
3. Wait a few seconds, then tap the **↻ refresh** button at the top of the chat list.
4. **Local Codex chats** never need Chrome. If one says Not connected, check that the Mac companion is running and the Mac is awake.

</details>

---

## Voice

<details>
<summary><b>😴 Voice drops, or stops working when I'm away from my desk</b></summary>

The Mac companion cannot run while the Mac sleeps. On battery, a Mac often sleeps after only a minute or two of being idle.

1. **Plug the Mac in**, or keep it awake on purpose. Open Terminal, run `caffeinate -i`, and leave the window open. Press **Ctrl+C** to stop.
2. **Keep the lid open.** A closed lid sleeps the Mac even with `caffeinate`.
3. After waking the Mac, give it a few seconds to reconnect.
4. **Dot only:** reload the Dot tab, as in [My Dot doesn't connect](#connection-and-dot).

</details>

<details>
<summary><b>📞 The Call button doesn't start a Dot call</b></summary>

1. Your Dot is open in Chrome and **Connect this Dot** was done (see above).
2. **No call is already running** in that Dot tab. Existing calls are not taken over, so end it first.
3. The receiver extension is on.
4. Be patient on the first tap. Opening a Dot leaves the microphone idle. Tap **Call** to start a connection.

</details>

<details>
<summary><b>🔊 How do I have a reply read aloud?</b></summary>

In the upcoming 2.0 preview, **hold a sentence** in a reply. Reading starts there and continues through the whole reply. Tap the pill above **Reply** for pause, speed and the timeline; turn the crown there for volume. **Settings → Read replies aloud** reads new replies in the open chat by itself.

The voice is created on your Mac. Installing **Paradee** there is recommended; without it the Watch uses its own system voice. Setup and limits are in [Read replies aloud](read-aloud.md).

</details>

<details>
<summary><b>⏳ Reading aloud takes a few seconds to start, or pauses once</b></summary>

Audio travels from the Watch to the Mac and back through the relay. The time to first speech and any buffering depend on your Mac, network and playback speed.

If reading stops with an error, check that the Mac is awake and the companion is running, then hold the sentence again.

</details>

---

## Chats and messages

<details>
<summary><b>📋 How is the chat list ordered?</b></summary>

| View | What it shows |
|---|---|
| **Priority** | Your **10 to 20 most recent** chats. Frequent use on the Watch comes first, then recent activity |
| **All** | Every chat, newest first |
| **Past** | The rest of the last 7 days, so it never repeats Priority |
| **Pinned** | Chats you pinned |

- 🛡️ A chat that **is waiting for you** (an approval or a question) always goes first.
- A chat moves up when it has **new activity** or when you **open it** on the Watch.
- Tap the title at the top to switch views. The Watch **remembers** the view you picked.

*Applies to newer Watch builds.*

</details>

<details>
<summary><b>🛡️ A chat shows "Approval" instead of "Thinking"</b></summary>

The agent has paused and is **waiting for your decision**. Open the chat, answer the approval card, and the status goes back to normal.

*Applies to newer Watch builds.*

</details>

<details>
<summary><b>✏️ How do I edit a message before sending it?</b></summary>

1. In a chat, tap **Reply**, then choose **Talk**, **Dictate** or **Type**.
2. After dictating you land on the **editor**. Tap the text to fix it with the keyboard, or tap **Edit by voice** to say it again.
3. Choosing **Type** opens the keyboard straight away. Reopening a saved or failed draft shows the editor **without** the keyboard.

</details>

<details>
<summary><b>🔀 Changing the model says the chat still has background work running</b></summary>

T3 Code refuses to change a chat's provider while its current session still runs a background command or agent, because the change would end that work. This can be the case after the reply itself has finished. Nothing was sent and your draft is kept.

1. In T3 Code on the Mac, press **Stop** in that chat, or wait for the background work to finish.
2. Send again from the Watch.

Some earlier Watch builds show this as *"T3 Code did not allow this action."*

</details>

<details>
<summary><b>💡 Which model should I pick from the Watch?</b></summary>

For short questions, a small fast model at **low** effort is usually the best fit (for example Claude Haiku, Gemini Flash or GPT Terra): replies arrive in a few seconds and use little quota. You can change the model of a chat at any time; the next message uses the new one. Choose a larger model when the agent has real work to do.

</details>

---

## Approvals

<details>
<summary><b>⌛ An approval card says it is no longer available</b></summary>

This means the request was answered somewhere else, changed, or expired.

1. Open the chat on the Watch and refresh it.
2. If the card is gone, there is nothing left to do.
3. If the agent is still waiting, **decide in the desktop app**.

Nothing is ever replayed. A tap on an old card cannot approve something new. Newer builds keep command cards usable for about an hour.

</details>

<details>
<summary><b>🔒 Why is there no "Always" button for commands?</b></summary>

The Watch only offers the choices the agent app itself offers for that request, and it never invents a stronger one. For shell commands there is no permanent allow rule, so you get **Allow once**, or **for this session** when the app offers it.

Some approval cards are **alert-only**. For those, review and decide in the desktop app.

</details>

---

## Updates

<details>
<summary><b>⬆️ How do I update?</b></summary>

1. **Mac first:** update the Mac companion **before** the Watch. A newer Watch can send things an older companion refuses.
2. **Then the Watch:** open **Settings → App updates**. The app checks the checksum, package, version and signing identity, then asks you to confirm in Android's installer.
3. Keep **matching versions** for the Watch, the Mac companion, the Chrome helper and the extension. Do not mix older parts.
4. End any call before reloading the extension or restarting the companion.

More detail: [distribution](distribution.md).

</details>

---

## Still stuck?

<details>
<summary><b>🆘 What should I include when I report a problem?</b></summary>

1. The **Watch app version** and the **Mac companion version**.
2. What you tapped, and what you expected.
3. The **exact error text**. On the Watch, tap **Details** on the error.
4. A screenshot, and roughly **when** it happened.

🚫 **Never post** pairing codes, relay addresses, keys or unredacted logs. Remove anything that looks like a code, key or address first.

For a **security problem**, do not open a public issue. Follow [SECURITY.md](../SECURITY.md). Questions about data: [PRIVACY.md](../PRIVACY.md).

</details>
