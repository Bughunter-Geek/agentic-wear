# Agentic Wear changelog

## 2.0 Beta 2 pre-release · Watch build 423

A pre-release for trying new features before they reach everyone. The Watch updater keeps offering build 404.

- **Several captures in one message.** Tap **+** beside a screenshot or clip to take more. Up to 15 arrive together in local and T3 Code chats. Dot and browser chats still take one. Needs Mac companion 0.4.2.
- **Change model from a capture.** Pick the model and effort for a T3 Code chat before you send. Needs Mac companion 0.4.2.
- **Glass read-aloud chip.** It floats over the chat, tinted to match each theme, with the text behind it softly blurred.
- **Skip from the chip.** **⏮** and **⏭** move by paragraph and list point, and **⏮** also reaches earlier messages in the same reply. Hold **⏮** to restart the message.
- **Reading stays with you.** The chat follows the sentence being read, and swiping the chip away keeps the rest of that turn quiet.
- **Speed meter vibrations.** Feel a tick as you drag through the reading speeds, with a stronger one at 0.5×, 1×, 1.5×, 2× and 3×.
- **Updates describe themselves.** The update row names the build on offer, and updates that include notes list them before you install.

## 2.0 Beta 1 hotfix 2 · Watch build 404

I was a bit too in love with my own app, so I didn't notice how unintuitive it felt to have no clear sign that your agent is working on a reply. That sign is back, and it looks better than before.

- **Thinking bubble.** While your agent works, a bubble with its animated mark and a shimmering “Thinking” appears right under your message, where the reply will land. The reply then fades in in its place.
- **Steps beside the clock.** The label next to the time now reads **Steps** with a live count. Tap it to see what your agent is doing, or “No steps yet”.
- **Smaller sent receipt.** A spinner and then a green check sit next to your message instead of taking a line under it.
- **Replies closer to Reply.** The newest answer sits lower, with less empty space above the Reply button.

This Watch update works with Mac companion and Chrome receiver 0.4.1. If you already use them, update just the Watch.

## 2.0 Beta 1 hotfix 1 · Watch build 399

- The clock, “Working” label and feedback capture banner are readable in light themes, including Gold.
- You can opt in to automatic delivery reports under **Settings → Chats & alerts → Share delivery counts**. Sharing starts off. Turning it off clears unsent counts. [What gets shared](https://github.com/Bughunter-Geek/agentic-wear/blob/v2.0.0-beta.1.hotfix.1/delivery-metrics/hosted/README.md)

This Watch update works with Mac companion and Chrome receiver 0.4.1. If you already use them, update just the Watch.

## 2.0 Beta 1

These changes are relative to the last public download, Watch 0.6.38 and Mac companion 0.3.17. Use **Watch 2.0.0-beta.1 (build 394)** with **Mac companion and Chrome receiver 0.4.1**.

Agentic Wear 2.0 Beta 1 is a ground-up redesign of the Watch app alongside major upgrades to the Mac companion and Chrome receiver.

### Design

- **A full Watch app redesign:** Every screen has been reworked for round displays — curved, bezel-hugging edge buttons, larger touch targets, cleaner two-line chat rows, a grouped Settings menu, and a decluttered Draft Review screen (`To` destination chip, inline **Undo**, and a collapsible **More** drawer).
- **8 full-app themes, Light mode & text size:** Go beyond pure black with **Graphite, Pacific Dusk, Crimson, Ember, Rose, Sage, Iris, and Gold** — each with its own **Light mode**, optional **AMOLED black** background, theme-matching orb colours, and global text sizing.
- **Redesigned navigation & chat layout:** Replaced the old chat-list views menu with instant **All / Priority / Pinned** filter pills under **Search**, moved **Settings** to the Chats header beside **Refresh**, added a theme-colored **Working** shortcut beside the clock, folded finished tool steps into a compact expandable **Steps** chip, and removed unused like/dislike clutter under replies.
- **Smoother animations everywhere:** Chats grow smoothly out of the Home chip or tapped list row, shimmering conversation skeletons replace blank loading screens, fast scrolling gets subtle motion blur, buttons respond with spring physics, and **Claude** and **Gemini** show their own animated marks while thinking.

### Features

- **T3 Code & multi-provider chats:** Open or start T3 Code threads from your wrist, switch between supported **Codex, Claude, and Gemini/Antigravity** models without losing history, pick reasoning effort and Fast mode, view images (with crown zoom) and clips, and handle questions and approvals right in chat.
- **Built-in Read-Aloud player & Paradee Mac voice:** Hold any sentence in a reply to listen from that spot with live sentence highlighting and automatic chat follow. Open the player to morph Play/Pause, skip by paragraph, drag a frosted-blur **Tempo Meter (0.5×–3×)** with haptic stops, or adjust volume smoothly with the crown (or optional fine **− / +** buttons).
- **Dictation & spoken edits:** Dictate with a responsive 7-bar waveform using **Fluid Speech Pro** on your Mac (with optional automatic draft polish) or **Device speech** on the Watch, then revise drafts or capture notes by voice before sending.
- **Watch screenshots, clips & in-app feedback:** Snap a screenshot or record up to a 60-second clip from **Settings → Leave feedback** or the optional **Screen capture dot**, preview it full-screen, add a voice note, and share to a chat or GitHub issue. Public Beta starts with the capture dot off and **Hide private text** on.

### Refinements

- **Steadier crown scrolling:** Turning the crown scrolls chat history reliably again after focus changes or closing dialogs, while open dialogs keep their own crown controls.
- **Safer draft routing & delivery recovery:** Leaving a draft or switching chats lets you keep or discard it first and keeps every draft locked to its intended chat. Unconfirmed sends stay clearly marked without automatic duplicate resends, and Chrome receiver **0.4.1** fixes cases where Chrome answered while the Watch still reported *"Reply not received."*
- **Smarter reading & audio polish:** Reopening a chat keeps already-spoken replies quiet, Read-Aloud handles interruptions and falls back to the Watch voice if the Mac stays unreachable, and opening or refreshing a browser page always keeps the microphone idle until you choose to call.
- **In-app release history & easier first setup:** Browse signed updates and **What's new** directly in Settings, or start with foreground text chat on your own local relay (`--without-push`) before configuring Firebase push.

### Performance

- **Smoother scrolling & faster lists:** Chat history formatting, search indexing, and orb drawing reuse work instead of redoing it on every frame, reducing hitches while scrolling older messages with the crown or finger.
- **Faster Read-Aloud startup:** Streaming playback starts sooner and stays steadier at higher speeds (up to 3×), even when buffering on slower connections.

### Battery

- **Quieter idle time & fewer wake-ups:** Refreshes slow down automatically when chats are quiet, idle animations run on a lighter shared ~30 fps clock and pause in ambient mode, and unnecessary background wake-ups and repeated tile updates have been cut back.
- **AMOLED black & smarter screen-on hold:** Pure-black **AMOLED** mode saves display power on dark themes, and the open-chat reading window keeps the screen awake while you read or wait without staying on after you lower your wrist.

The [setup notes](docs/alpha-preview-status.md) explain what has been tested, the speech options, and how to report a message that goes missing. Earlier public versions are in [GitHub Releases](https://github.com/Bughunter-Geek/agentic-wear/releases).
