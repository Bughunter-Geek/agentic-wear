# Agentic Wear changelog

## 2.0 Beta 1

These changes are relative to the last public download, Watch 0.6.38 and Mac companion 0.3.17. Use Watch 2.0.0-beta.1 (build 394) with Mac companion and Chrome receiver 0.4.1.

### Chat from your wrist

- The crown scrolls chat history again if the window loses input focus. Open dialogs keep their own crown controls.
- If you open another chat while writing a reply, the Watch lets you keep or discard your draft first. The reply shows the chat that will actually receive it.

- Open local Codex sessions, T3 Code threads and supported cloud chats from the Watch. Start a local or T3 thread from your wrist. For an ordinary cloud chat, create it in Chrome first. Search, filter or pin a conversation, or return to a recent chat in Priority.
- In a T3 Code thread, switch between supported Codex, Claude and Antigravity/Gemini models while keeping the conversation. Per-chat settings remember the model and reasoning effort. Compatible Codex models also offer Fast or Default speed.
- See what the agent is working on, expand completed steps and jump to a quoted message. Question cards stay in place while chat refreshes. You can choose or type an answer when the request is live. Approval cards show the action and its scope. You can keep approvals on the desktop or enable eligible decisions on the Watch. A T3 secret request shows that the chat needs your attention.
- Save a draft, dictate a revision, queue a follow-up or steer an active turn where the host supports it. After an interruption, check the original delivery. The Watch preserves an uncertain draft and asks before sending another copy.
- Chat history restores more reliably when you reopen a conversation. The updated Chrome receiver fixes a case where the agent had answered in Chrome and the Watch still said “Reply not received.”

### Speak and listen

- Dictate on the Watch, review the words and ask for an edit by voice before sending. You can also dictate or revise a note on a capture. The Watch offers Fluid Speech Pro on a configured Mac or Device speech through the Watch’s system recognizer. Optional local editing can tidy a draft while you keep the final say.
- Hold a sentence to hear the reply from that point. The player highlights the words as it goes, lets you skip by paragraph, and adjusts from 0.5× to 3×. Turn the crown for volume or enable touch controls. Paradee gives English replies a local Mac voice.
- In supported chats you can listen as replies arrive and optionally hear T3 work updates. Reopening the chat or receiving the same update again keeps previously spoken messages quiet. The player handles interruptions and can continue with the Watch voice if Mac speech stays unavailable.
- Dot and cloud calls have clearer connection, hang-up and recovery states. Opening or refreshing a page keeps the microphone idle. You choose when to call.

### Capture, appearance and battery

- Take an app screenshot or record a clip of up to a minute, preview it full-screen, add a note and send it to a supported chat. Zoom in on images or play supported clips. Upload progress and cancellation make it clearer when to check whether a capture arrived.
- Open **Settings → Leave feedback** to take a screenshot or record an app clip. Preview it, add a note, and choose **Post publicly** to include it in a GitHub issue. For capture anywhere in the app, enable **Screen capture dot** in **Chats & alerts**. Public Beta starts with the dot off and **Hide private text** on. The mask hides chat text and mutes clip audio. You can also save a copy to your paired Mac or attach a screenshot from the Mac receiver. If the feedback service cannot accept attachments, your draft stays on the Watch. On a configured service, removing the attachment from its GitHub issue or deleting the issue removes the stored copy.
- Choose the Dot figure that matches yours. The Watch shows its familiar animations and the provider indicator while your agent works. Themes now extend across the app, with a light variant for each theme, a pure-black option, adjustable text size and revised controls for round screens. Message arrivals, activity changes, dictation and the read-aloud player have smoother transitions.
- Chat scrolling and history previews do less work. Refreshes slow down when things are quiet, and idle animations and background wake-ups have been reduced. Battery life still depends on the Watch, network and how you use voice.
- You can try text chat in the foreground using your own relay without setting up push. For background alerts, build the Watch app against your own Firebase project and use it on the relay too. Settings includes release history and signed updates.

The [setup notes](docs/alpha-preview-status.md) explain what has been tested, the speech options and how to report a message that goes missing. Earlier public versions are in [GitHub Releases](https://github.com/Bughunter-Geek/agentic-wear/releases).
