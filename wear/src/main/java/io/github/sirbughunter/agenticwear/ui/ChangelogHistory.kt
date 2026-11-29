package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.update.MAX_NOTE_BUILDS
import io.github.sirbughunter.agenticwear.update.UpdateBuildNotes
import io.github.sirbughunter.agenticwear.update.UpdateNote
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState

internal enum class ChangelogKind(val emoji: String) {
    BIG("🎉"),
    COOL("🔥"),
    POLISH("✨"),
}

internal data class ChangelogItem(
    val kind: ChangelogKind,
    val title: String,
    val detail: String,
)

internal data class ChangelogRelease(
    val items: List<ChangelogItem>,
    val versionName: String? = null,
    val buildCode: Int? = null,
) {
    val label: String = listOfNotNull(versionName, buildCode?.let { "Build $it" }).joinToString(" · ")

    val headlineItems: List<ChangelogItem>
        get() = items.filterNot { it.kind == ChangelogKind.POLISH }.ifEmpty { items }

    fun matchesInstalled(version: String, build: Int): Boolean =
        buildCode?.let { it == build } ?: (versionName == version)
}

internal data class ChangelogSection(
    val title: String,
    val releases: List<ChangelogRelease>,
)

/** What an offered update adds to the installed build, newest first. Empty when its manifest carries no notes. */
internal fun pendingReleases(update: UpdateUiState, installedBuild: Int): List<ChangelogRelease> =
    update.release?.takeIf { it.versionCode > installedBuild }?.notes.orEmpty()
        .filter { it.build > installedBuild }
        .map { release ->
            ChangelogRelease(release.items.map { note ->
                ChangelogItem(ChangelogKind.entries.firstOrNull { it.name == note.kind } ?: ChangelogKind.POLISH,
                    note.title, note.detail)
            }, buildCode = release.build)
        }

/** Whether this is the newest build, in words; null where updates are not configured. */
internal fun updateStatusLine(update: UpdateUiState): String? {
    if (!update.enabled) return null
    val offered = update.release?.versionCode
    return when (update.stage) {
        UpdateStage.CURRENT -> "You’re on the newest build"
        UpdateStage.AVAILABLE, UpdateStage.DOWNLOADING, UpdateStage.READY ->
            offered?.let { "Build $it is available" } ?: "An update is available"
        UpdateStage.CHECKING -> "Checking for a newer build…"
        UpdateStage.IDLE -> "Tap to check for a newer build"
        UpdateStage.ERROR -> "Couldn’t check · tap to retry"
    }
}

/** The history an update manifest carries for [build]: the private history for the owner's track, else the public Beta's. */
internal fun releaseNotesForUpdate(build: Int, owner: Boolean): List<UpdateBuildNotes> =
    (if (owner) ownerChangelogSections().flatMap { it.releases } else PUBLIC_BETA_CHANGELOG)
        .filter { release -> release.buildCode?.let { it <= build } == true }
        .sortedByDescending { it.buildCode }
        .distinctBy { it.buildCode }
        .take(MAX_NOTE_BUILDS)
        .map { release ->
            UpdateBuildNotes(release.buildCode!!, release.items.map { UpdateNote(it.kind.name, it.title, it.detail) })
        }

internal fun watchChangelogSections(isPaired: Boolean): List<ChangelogSection> = buildList {
    if (isPaired) addAll(ownerChangelogSections())
    add(ChangelogSection("Public Beta releases", PUBLIC_BETA_CHANGELOG))
    add(ChangelogSection("Public Alpha releases", PUBLIC_CHANGELOG))
}

private fun publicRelease(version: String, kind: ChangelogKind, title: String, detail: String) =
    publicRelease(version, ChangelogItem(kind, title, detail))

private fun publicRelease(version: String, vararg items: ChangelogItem) =
    ChangelogRelease(items.toList(), versionName = version)

// Public Beta releases, summarised from the public changelog. Add each public build here before releasing it.
internal val PUBLIC_BETA_CHANGELOG = listOf(
    ChangelogRelease(
        items = listOf(
            ChangelogItem(ChangelogKind.BIG, "Several captures in one message",
                "Tap + beside a screenshot or clip to take more. Up to 15 arrive together. Needs Mac companion 0.4.2."),
            ChangelogItem(ChangelogKind.BIG, "See what’s new before updating",
                "Offered updates list their changes under Settings → Updates and in What’s new."),
            ChangelogItem(ChangelogKind.COOL, "Glass read-aloud chip",
                "A floating see-through chip, tinted to each theme, with the chat softly blurred behind it."),
            ChangelogItem(ChangelogKind.COOL, "Skip from the chip",
                "⏮ and ⏭ move by paragraph and list point, also into earlier messages. Hold ⏮ to restart the message."),
            ChangelogItem(ChangelogKind.COOL, "Change model from a capture",
                "Pick the model and effort for a T3 chat before sending. Needs Mac companion 0.4.2."),
            ChangelogItem(ChangelogKind.COOL, "Speed meter vibrations",
                "Feel a tick as you drag through reading speeds, stronger at 0.5×, 1×, 1.5×, 2× and 3×."),
            ChangelogItem(ChangelogKind.POLISH, "Reading stays with you",
                "The chat follows the spoken sentence. Swiping the chip away keeps the rest of that turn quiet."),
            ChangelogItem(ChangelogKind.POLISH, "Build numbers on updates",
                "The update row names the build being offered."),
        ),
        versionName = "2.0 Beta 2 pre-release",
        buildCode = 423,
    ),
    ChangelogRelease(
        items = listOf(
            ChangelogItem(ChangelogKind.COOL, "Thinking bubble",
                "While your agent works, its animated mark and a shimmering Thinking label appear where the reply will land."),
            ChangelogItem(ChangelogKind.COOL, "Steps beside the clock",
                "A live step count by the time opens what the agent is doing."),
            ChangelogItem(ChangelogKind.POLISH, "Smaller sent receipt",
                "A spinner and then a check sit beside your message."),
            ChangelogItem(ChangelogKind.POLISH, "Replies closer to Reply",
                "The newest answer sits lower, with less empty space above Reply."),
        ),
        versionName = "2.0 Beta 1 hotfix 2",
        buildCode = 404,
    ),
    ChangelogRelease(
        items = listOf(
            ChangelogItem(ChangelogKind.POLISH, "Readable light themes",
                "The clock, Working label and feedback capture banner are readable in light themes."),
            ChangelogItem(ChangelogKind.COOL, "Optional delivery reports",
                "Share delivery counts under Settings → Chats & alerts. Sharing starts off."),
        ),
        versionName = "2.0 Beta 1 hotfix 1",
        buildCode = 399,
    ),
    ChangelogRelease(
        items = listOf(
            ChangelogItem(ChangelogKind.BIG, "A redesigned Watch app",
                "Every screen was reworked for round displays, with edge buttons and a grouped Settings menu."),
            ChangelogItem(ChangelogKind.BIG, "Themes, Light mode and text size",
                "Eight themes with Light mode, optional AMOLED black and global text sizing."),
            ChangelogItem(ChangelogKind.BIG, "T3 Code and more agents",
                "Use T3 Code chats with Codex, Claude and Gemini models, and answer approvals in chat."),
            ChangelogItem(ChangelogKind.BIG, "Read-aloud player",
                "Hold a sentence to listen from there, with highlighting, speed control and a Mac voice."),
            ChangelogItem(ChangelogKind.COOL, "Dictation and spoken edits",
                "Dictate through your Mac or the Watch, then revise drafts by voice."),
            ChangelogItem(ChangelogKind.COOL, "Screenshots, clips and feedback",
                "Capture the screen, add a voice note and share it to a chat or GitHub."),
            ChangelogItem(ChangelogKind.POLISH, "Smoother and lighter",
                "Steadier scrolling, faster lists, safer draft routing and fewer wake-ups."),
        ),
        versionName = "2.0 Beta 1",
        buildCode = 394,
    ),
)

// Summarised from GitHub releases and the OTA history, including the withdrawn 0.6.39 bootstrap.
private val PUBLIC_CHANGELOG = listOf(
    publicRelease("0.6.39-alpha", ChangelogKind.COOL, "Paired tester updates",
        "Added opt-in paired testing alongside the public updater. This updater-only build was withdrawn and the public feed returned to 0.6.38."),
    publicRelease(
        "0.6.38-alpha",
        ChangelogItem(ChangelogKind.COOL, "Faster Dot call setup",
            "Prepared a short-lived connection for the selected Dot. Microphone and speaker stayed idle until you pressed Call."),
        ChangelogItem(ChangelogKind.COOL, "Connected-call timer",
            "See how long a Dot call has been connected."),
        ChangelogItem(ChangelogKind.POLISH, "Selected Dot reconnection",
            "Improved recovery when the selected Dot’s browser page reconnects."),
    ),
    publicRelease(
        "0.6.37-alpha",
        ChangelogItem(ChangelogKind.COOL, "Voice-ready status",
            "The ready light follows Dot voice availability. Local chats use a green status dot."),
        ChangelogItem(ChangelogKind.COOL, "Animated Dot call states",
            "The Dot naps beside a ringing phone while connecting and wakes when the call starts."),
    ),
    publicRelease("0.6.36-alpha", ChangelogKind.BIG, "First public Alpha 1 preview",
        "Brought Codex chats, Dot calls, and a matching Mac companion and Chrome Receiver to Wear OS."),
    publicRelease("0.6.35-alpha", ChangelogKind.COOL, "Cloud-chat voice companion",
        "Talk through the Mac companion while keeping the chosen cloud chat, model, and settings."),
    publicRelease("0.6.34-alpha", ChangelogKind.BIG, "Live calls for cloud chats",
        "Talk opens the live call screen and uses the selected cloud chat’s browser voice session."),
    publicRelease("0.6.33-alpha", ChangelogKind.POLISH, "Clearer cloud-call feedback",
        "Cloud calls show a connecting animation and report stalled playback. Speaking over a reply is enabled only after audio starts."),
    publicRelease("0.6.30-alpha", ChangelogKind.POLISH, "Calmer Dot calls and motion",
        "The Dot stays in place while call controls appear. Mood changes, blinks, and reactions fade more gently."),
    publicRelease(
        "0.6.29-alpha",
        ChangelogItem(ChangelogKind.COOL, "Your Dot on the first page",
            "See the selected Dot on the first page with a simpler thinking bulb."),
        ChangelogItem(ChangelogKind.COOL, "Dot-coloured orbs",
            "The orb follows the selected Dot’s colour."),
        ChangelogItem(ChangelogKind.POLISH, "Steadier call transition",
            "Removed flicker when switching from the connecting orb to the Dot."),
    ),
    publicRelease(
        "0.6.28-alpha",
        ChangelogItem(ChangelogKind.COOL, "More Dot moods",
            "Dots can wave, celebrate, sleep, and blink, with short reaction labels."),
        ChangelogItem(ChangelogKind.COOL, "Animated voice orb",
            "Added speaking ripples, a moving highlight, and a transition from orb to Dot on connection."),
        ChangelogItem(ChangelogKind.COOL, "Smoother Watch transitions",
            "Buttons respond with a spring and chats glide into place."),
    ),
    publicRelease(
        "0.6.27-alpha",
        ChangelogItem(ChangelogKind.COOL, "Dot expressions",
            "Dots show when they’re thinking or replying."),
        ChangelogItem(ChangelogKind.COOL, "Dot avatars during calls",
            "The Dot avatar can take the orb’s place during a call."),
    ),
    publicRelease(
        "0.6.26-alpha",
        ChangelogItem(ChangelogKind.BIG, "Dot voice calls on your wrist",
            "Start a native call from the Watch and keep talking with the screen off."),
        ChangelogItem(ChangelogKind.COOL, "Calls over phone mobile data",
            "Use a paired phone’s mobile connection for a call."),
        ChangelogItem(ChangelogKind.COOL, "Audible ringing",
            "Hear when a Dot call is connecting."),
    ),
    publicRelease("0.6.25-alpha", ChangelogKind.POLISH, "Reliable Send after typing",
        "Kept Send visible on round screens and preserved request identity across retries. Shared chats warn when model or effort differs."),
    publicRelease("0.6.24-alpha", ChangelogKind.POLISH, "More room while scrolling",
        "Chat controls slide away while you read and return after scrolling settles."),
    publicRelease("0.6.23-alpha", ChangelogKind.BIG, "Voice or text replies",
        "Added a round-screen reply chooser with the Wear OS keyboard. Interrupted sends retain the draft for a safe retry."),
    publicRelease("0.6.22-alpha", ChangelogKind.COOL, "Clearer chat message roles",
        "User messages, progress updates, and answers use distinct cards and icons. Stale chat indexes get a bounded recovery attempt."),
    publicRelease("0.6.21-alpha", ChangelogKind.POLISH, "Direct steering and live follow",
        "An explicit Steer now reaches the running turn. The chat follows incoming text while you stay near the latest message."),
    publicRelease("0.6.20-alpha", ChangelogKind.POLISH, "Keep replies in order",
        "Watch prompts match their original chat messages so they appear once and before the answer. Thinking stays visible until the reply arrives."),
    publicRelease("0.6.19-alpha", ChangelogKind.POLISH, "Live chat state and scroll",
        "Fixed live session status and where the chat lands when following the latest message."),
    publicRelease("0.6.18-alpha", ChangelogKind.POLISH, "Recover sending on Pixel Watch",
        "Replaced the failing key agreement path. This version required pairing again once."),
    publicRelease("0.6.17-alpha", ChangelogKind.POLISH, "Better security-key recovery",
        "Respects Android’s retry timing and shows clearer guidance when the pairing key needs attention."),
    publicRelease("0.6.16-alpha", ChangelogKind.POLISH, "Reliable sends after restart",
        "Reduced repeated security-key operations and retried temporary failures that could block outgoing messages."),
    publicRelease("0.6.15-alpha", ChangelogKind.POLISH, "Keep chat visible on reconnect",
        "A temporary key or connection problem keeps the cached chat onscreen and retries the same session."),
    publicRelease("0.6.14-alpha", ChangelogKind.COOL, "Jump from an alert to the chat",
        "Notifications open the associated chat. Sending also opens the chat immediately with a pending state."),
    publicRelease("0.6.13-alpha", ChangelogKind.POLISH, "Readable errors and easier recovery",
        "Long errors scroll with the crown. Chat sync errors offer a refreshed session list or a fresh chat."),
    publicRelease("0.6.12-alpha", ChangelogKind.BIG, "Recent Sessions Tile",
        "Open recent Codex sessions from a Wear OS tile. Chats also land closer to the latest content on compact displays."),
    publicRelease("0.6.11-alpha", ChangelogKind.COOL, "Live thinking and clearer voice controls",
        "Added a Thinking indicator and faster live status updates, with a more readable recording control."),
    publicRelease("0.6.10-alpha", ChangelogKind.POLISH, "Cancel dictation outside the orb",
        "Tap outside the voice control to cancel recording or transcription. Late results are ignored after cancellation."),
    publicRelease(
        "0.6.9-alpha",
        ChangelogItem(ChangelogKind.COOL, "Redesigned Home",
            "Added a compact session picker and a round-screen action dock."),
        ChangelogItem(ChangelogKind.COOL, "Update status on Home",
            "See when an update is available, downloading, or ready to install."),
    ),
    publicRelease("0.6.8-alpha", ChangelogKind.COOL, "Faster live chat updates",
        "Accepted Watch prompts appear immediately. Chats open at the latest message and respect intentional scrolling."),
    publicRelease(
        "0.6.7-alpha",
        ChangelogItem(ChangelogKind.COOL, "Queue or steer from Send",
            "Send follows your preference. A long press lets you choose Queue next or Steer now for one message."),
        ChangelogItem(ChangelogKind.COOL, "Change model and effort in the same chat",
            "Apply settings through Codex Desktop without creating a workaround chat."),
        ChangelogItem(ChangelogKind.POLISH, "Restartable update checks",
            "Update checks recover when you return to the app."),
    ),
    publicRelease("0.6.6-alpha", ChangelogKind.POLISH, "Restartable update checks",
        "Update checks recover when you return to the app. Home shows a known available update even during temporary connection loss."),
    publicRelease("0.6.5-alpha", ChangelogKind.POLISH, "Keep model and effort on handoff",
        "Shared-chat prompts retain your selected settings and show when they are waiting for the chat to become available."),
    publicRelease("0.6.4-alpha", ChangelogKind.POLISH, "Keep accepted prompts queued",
        "Retains an accepted prompt when another client still owns the chat and keeps the original queue position."),
    publicRelease("0.6.3-alpha", ChangelogKind.POLISH, "Wake idle chats from the Watch",
        "Watch-queued chats can start with Codex Desktop closed. Images get a short notice directing you to a larger screen."),
    publicRelease("0.6.2-alpha", ChangelogKind.POLISH, "Recover delayed chat sync",
        "Retries temporary sync errors and keeps the selected chat and draft. Replies from stale requests no longer overwrite the current view."),
    publicRelease("0.6.1-alpha", ChangelogKind.POLISH, "Shared Codex queue",
        "Prompts join the original shared session through the supported queue. Long errors are readable on the round screen."),
    publicRelease("0.6-alpha", ChangelogKind.POLISH, "Keep drafts through shared-chat errors",
        "Preserved unsent drafts during chat handoff and made full error and permission messages scrollable."),
    publicRelease(
        "0.4.7-alpha",
        ChangelogItem(ChangelogKind.COOL, "Richer live chats",
            "Added Markdown, distinct message types, and collapsible updates."),
        ChangelogItem(ChangelogKind.COOL, "Rate replies from the Watch",
            "Added response feedback to the conversation."),
        ChangelogItem(ChangelogKind.COOL, "Clearer permission controls",
            "Permission requests have their own cards."),
        ChangelogItem(ChangelogKind.COOL, "Model and effort in shared chats",
            "Apply model and effort to a supported idle shared Codex chat."),
    ),
    publicRelease("0.4.6-alpha", ChangelogKind.POLISH, "Round-screen model picker",
        "Improved model and effort controls with larger touch targets, haptics, and accessibility labels."),
    publicRelease(
        "0.4.5-alpha",
        ChangelogItem(ChangelogKind.BIG, "Choose your model",
            "Pick from available Codex models for compatible turns."),
        ChangelogItem(ChangelogKind.COOL, "Set reasoning effort",
            "Drag the effort control while reviewing a draft."),
    ),
    publicRelease("0.4.4-alpha", ChangelogKind.POLISH, "Public updater test",
        "A small update verified the Alpha discovery, download, signing, and installer path."),
    publicRelease("0.4.3-alpha", ChangelogKind.COOL, "Background alerts",
        "Enabled completion and error notifications while the Watch app is minimized."),
    publicRelease("0.4.2-alpha", ChangelogKind.POLISH, "Queue prompts into open chats",
        "Watch prompts use the shared chat queue, and completion notices stay reliable across devices."),
    publicRelease("0.4.1-alpha", ChangelogKind.POLISH, "Completion alerts across clients",
        "Restored alerts for chats another client is running. Each completed turn produces one alert."),
    publicRelease(
        "0.4.0-alpha",
        ChangelogItem(ChangelogKind.BIG, "Live chats on the Watch",
            "Follow new output as it arrives in the selected session."),
        ChangelogItem(ChangelogKind.BIG, "Voice revisions",
            "Revise a draft by speaking the correction."),
        ChangelogItem(ChangelogKind.COOL, "Voice replies",
            "Record directly from a live chat."),
        ChangelogItem(ChangelogKind.COOL, "Steer supported turns",
            "Send direct input to an active turn when Codex supports it."),
    ),
    publicRelease("0.2.5-alpha", ChangelogKind.COOL, "Keep recording offscreen",
        "Dictation continues through screen sleep or navigation. Tap the recording indicator to return to the app."),
    publicRelease("0.2.4-alpha", ChangelogKind.COOL, "Four-minute dictation",
        "Extended voice capture to four minutes, kept the screen awake while recording, and raised the draft limit."),
    publicRelease("0.2.3-alpha", ChangelogKind.POLISH, "More readable dictation feedback",
        "A larger waveform follows speech. An elapsed timer shows how long transcription takes."),
    publicRelease("0.2.2-alpha", ChangelogKind.POLISH, "Faster transcript feedback",
        "Added a clearer Transcribing state, reset recording state after review, and stopped alerts for previously completed work on launch."),
    publicRelease("0.2.1-alpha", ChangelogKind.POLISH, "Reliable longer recordings",
        "Fixed long recordings that could return empty or invalid audio and stopped old interrupted turns from showing as new alerts."),
    publicRelease(
        "0.2.0-alpha",
        ChangelogItem(ChangelogKind.COOL, "Tap to record and transcribe",
            "Dictation starts and stops with a tap. The waveform responds to speech."),
        ChangelogItem(ChangelogKind.COOL, "Faster local transcription",
            "Local Whisper warms before the bridge starts taking requests."),
        ChangelogItem(ChangelogKind.POLISH, "One vibration for new alerts",
            "Repeated delivery of the same event does not trigger another vibration."),
    ),
    publicRelease("0.1.10-alpha", ChangelogKind.BIG, "Private multilingual transcription",
        "Added local Whisper on Apple silicon with no per-minute charge. Hosted transcription and Watch speech were optional."),
    publicRelease(
        "0.1.9-alpha",
        ChangelogItem(ChangelogKind.BIG, "Dedicated Alpha updates",
            "Introduced a separate Alpha update channel."),
        ChangelogItem(ChangelogKind.BIG, "Background alerts",
            "Get alerts for completed work, permissions, and errors."),
    ),
    publicRelease(
        "0.1.8",
        ChangelogItem(ChangelogKind.COOL, "Crown navigation",
            "Use the crown to scroll. Layouts account for the round screen."),
        ChangelogItem(ChangelogKind.COOL, "Easier update installs",
            "The updater resumes after you grant the Wear OS install permission."),
    ),
    publicRelease("0.1.7", ChangelogKind.POLISH, "Clearer settings and pairing",
        "Added the app version to Settings, better update instructions, and cleared stale relay errors after refresh."),
    publicRelease("0.1.6", ChangelogKind.BIG, "First public test",
        "Pairing codes can be pasted or prefilled. The paired bridge reconnects and successful refreshes clear stale errors."),
)
