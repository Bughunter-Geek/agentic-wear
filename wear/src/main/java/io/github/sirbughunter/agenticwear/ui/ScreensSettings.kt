package io.github.sirbughunter.agenticwear.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Science
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import io.github.sirbughunter.agenticwear.data.WatchDeliveryMetrics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.live.LiveVoiceColour
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.update.UpdateOrigin
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Formats raw version strings like "2.0-private", "2.0.1-private" or "2.0-alpha.1" into "2.0 Private", "2.0.1 Private" or "2.0 Alpha 1". */
internal fun displayVersionLabel(
    versionName: String,
    releaseChannel: String = BuildConfig.RELEASE_CHANNEL,
    isPrivate: Boolean = BuildConfig.ALLOW_PRIVATE_UPDATES,
): String {
    val trimmed = versionName.trim()
    if (trimmed.isEmpty()) return releaseChannel.ifBlank { "Private" }
    val preview = Regex("^([0-9]+(?:\\.[0-9]+)*)-(alpha|beta)[.-]?([0-9]+)$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
    if (preview != null) {
        val channel = if (preview.groupValues[2].equals("beta", ignoreCase = true)) "Beta" else "Alpha"
        return "${preview.groupValues[1]} $channel ${preview.groupValues[3]}"
    }
    val privateMatch = Regex("^([0-9]+(?:\\.[0-9]+)*)-(?:private|tester.*)$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
    if (privateMatch != null) return "${privateMatch.groupValues[1]} Private"
    if (trimmed.contains("Private", ignoreCase = true) || trimmed.contains("Alpha", ignoreCase = true) || trimmed.contains("Beta", ignoreCase = true)) return trimmed
    return when {
        isPrivate || releaseChannel.equals("Private", ignoreCase = true) -> "$trimmed Private"
        releaseChannel.equals("Beta", ignoreCase = true) -> "$trimmed Beta 1"
        releaseChannel.equals("Alpha", ignoreCase = true) -> "$trimmed Alpha 1"
        releaseChannel.isNotBlank() -> "$trimmed $releaseChannel"
        else -> trimmed
    }
}

/**
 * Settings: a root page of six groups, each showing its current value, and one page per group. Every option from the
 * single list it replaced is kept; only the Live conversation row went (calls start from the orb on Home).
 */
@Composable
internal fun SettingsScreen(
    state: WearUiState,
    page: WearScreen = WearScreen.SETTINGS,
    onOpenPage: (WearScreen) -> Unit = {},
    onEngine: (TranscriptionEngine) -> Unit,
    onApprovalMode: (ApprovalMode) -> Unit,
    onCollapseUpdates: (Boolean) -> Unit,
    onPrivateTestUpdates: (Boolean) -> Unit,
    onPopSound: (Boolean) -> Unit,
    onReadRepliesAloud: (Boolean) -> Unit = {},
    onShowReadAloudVolumeButtons: (Boolean) -> Unit = {},
    onReadTurnUpdates: (Boolean) -> Unit = {},
    onPolishDictation: (Boolean) -> Unit = {},
    onWatchCaptureEnabled: (Boolean) -> Unit = {},
    onWatchCapturePrivacyMask: (Boolean) -> Unit = {},
    onWatchCaptureFallbackThread: (String?, String?) -> Unit = { _, _ -> },
    feedbackNote: String = "",
    onFeedbackNoteChanged: (String) -> Unit = {},
    feedbackAttachment: CapturedWatchMedia? = null,
    feedbackAttachmentScreen: String? = null,
    onStartFeedbackCapture: () -> Unit = {},
    onRemoveFeedbackAttachment: () -> Unit = {},
    onPrepareFeedbackVoiceNote: () -> Unit = {},
    onSaveFeedbackToMac: suspend (CapturedWatchMedia, String, String) -> Result<Unit> = { _, _, _ -> Result.failure(IllegalStateException("Unavailable")) },
    onSubmitPublicFeedback: suspend (String, String, Boolean, CapturedWatchMedia?) -> Result<io.github.sirbughunter.agenticwear.data.FeedbackSubmissionResult> = { _, _, _, _ -> Result.failure(IllegalStateException("Unavailable")) },
    onUpdate: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember { AppPreferences(context) }
    var colour by remember { mutableStateOf(LiveVoiceColour.fromLabel(preferences.liveVoiceColour)) }
    var dotAvatar by remember { mutableStateOf(DotAvatar.fromLabel(preferences.dotAvatar)) }
    var dotCallVisual by remember { mutableStateOf(preferences.dotCallVisual) }
    var pickingCaptureFallback by remember { mutableStateOf(false) }
    val installedVersion = displayVersionLabel(BuildConfig.VERSION_NAME, BuildConfig.RELEASE_CHANNEL, BuildConfig.ALLOW_PRIVATE_UPDATES)
    val textSize = LocalTextSize.current
    val privateControls = BuildConfig.ALLOW_PRIVATE_UPDATES && state.isPaired
    // The Dot's own name (e.g. "Lumen"), from its chat; the figure name is only the fallback.
    val dotName = dotDisplayName(state.sessions)
    if (page == WearScreen.SETTINGS_FEEDBACK) {
        FeedbackScreen(
            state = state,
            noteText = feedbackNote,
            onNoteChanged = onFeedbackNoteChanged,
            attachment = feedbackAttachment,
            attachmentScreenLabel = feedbackAttachmentScreen,
            onStartCapture = onStartFeedbackCapture,
            onRemoveAttachment = onRemoveFeedbackAttachment,
            onPrivacyMaskChanged = onWatchCapturePrivacyMask,
            onPrepareVoiceNote = onPrepareFeedbackVoiceNote,
            onSaveToMac = onSaveFeedbackToMac,
            onSubmit = onSubmitPublicFeedback,
            onDone = { onOpenPage(WearScreen.SETTINGS) },
        )
        return
    }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwScrollColumn(bottomPadding = 40.dp) {
            when (page) {
                WearScreen.SETTINGS_APPEARANCE -> {
                    AwScreenTitle("Appearance")
                    AwSectionLabel("Theme")
                    AwThemeId.entries.forEach { theme ->
                        ThemeOption(theme, AwTheme.theme == theme) { AwTheme.choose(preferences, theme = theme) }
                    }
                    AwToggleRow("Light mode", "Light version of the chosen theme", AwTheme.light) { AwTheme.choose(preferences, light = it) }
                    if (!AwTheme.light) {
                        AwToggleRow("AMOLED black", "Pure black background · saves battery", AwTheme.amoled) { AwTheme.choose(preferences, amoled = it) }
                    }
                    AwSectionLabel("Orb colour")
                    AwToggleRow("Match theme", "The orb takes the theme's colour", AwTheme.orbMatchesTheme) { AwTheme.choose(preferences, orbMatchesTheme = it) }
                    if (!AwTheme.orbMatchesTheme) OrbSwatches(colour) { choice ->
                        colour = choice
                        preferences.liveVoiceColour = choice.label
                    }
                    if (textSize != null) {
                        AwSectionLabel("Text size")
                        TextSize.entries.forEach { choice ->
                            AwOption(choice.label, choice.description, textSize.current == choice, onClick = { textSize.choose(choice) })
                        }
                    }
                }
                WearScreen.SETTINGS_VOICE -> {
                    AwScreenTitle("Voice & dictation")
                    AwSectionLabel("Dictation")
                    AwOption("Fluid Speech Pro", "25 languages · Local API also lets Mac apps read saved dictations and meetings", state.transcriptionEngine == TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO,
                        onClick = { onEngine(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO) })
                    if (state.transcriptionEngine == TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO) {
                        AwToggleRow("Polish dictation",
                            if (state.draftPolishSupported) "Cleaner wording and lists · uses the model selected on your Mac" else "Needs the latest Mac bridge",
                            state.polishDictation, onPolishDictation)
                    }
                    AwOption("Phonon-2", "English only · runs on your Mac · experimental", state.transcriptionEngine == TranscriptionEngine.BRIDGE_PHONON,
                        onClick = { onEngine(TranscriptionEngine.BRIDGE_PHONON) })
                    AwOption("Bark Clean", "English only · built-in cleanup · experimental", state.transcriptionEngine == TranscriptionEngine.BRIDGE_BARK_CLEAN,
                        onClick = { onEngine(TranscriptionEngine.BRIDGE_BARK_CLEAN) })
                    AwOption("Device speech", "Faster · limited language switching", state.transcriptionEngine == TranscriptionEngine.DEVICE_SPEECH,
                        onClick = { onEngine(TranscriptionEngine.DEVICE_SPEECH) })
                    AwSectionLabel("Replies")
                    AwToggleRow("Read replies aloud", "New replies in the open chat", state.readRepliesAloud, onReadRepliesAloud)
                    AwToggleRow("Volume buttons", "Show − and + in Read Aloud",
                        state.showReadAloudVolumeButtons, onShowReadAloudVolumeButtons)
                    if (state.readRepliesAloud) {
                        AwToggleRow("Read updates during a turn", "T3 chats · each finished message, not only the last",
                            state.readTurnUpdates, onReadTurnUpdates)
                    }
                }
                WearScreen.SETTINGS_ALERTS -> {
                    AwScreenTitle("Chats & alerts")
                    var shareDelivery by remember { mutableStateOf(WatchDeliveryMetrics.enabled(context)) }
                    AwToggleRow("Share delivery counts", "Send anonymous totals to Agentic Wear automatically", shareDelivery) {
                        WatchDeliveryMetrics.setEnabled(context, it)
                        shareDelivery = WatchDeliveryMetrics.enabled(context)
                    }
                    Text("Counts sends, host confirmations and new replies. Chat text stays private. Turning this off clears unsent counts.",
                        style = AwType.Micro, textAlign = TextAlign.Center)
                    AwToggleRow("Sounds in app", "Send beep, reply pop and error tone", state.popSoundEnabled, onPopSound)
                    AwSectionLabel("Approvals")
                    ApprovalMode.entries.forEach { mode ->
                        AwOption(mode.label, mode.description, state.approvalMode == mode, onClick = { onApprovalMode(mode) })
                    }
                    if (state.isPaired) {
                        AwSectionLabel("Screen capture")
                        AwToggleRow("Screen capture dot", "Tap shot · hold up to 60s clip", state.watchCaptureEnabled, onWatchCaptureEnabled)
                        AwToggleRow(
                            "Hide private text",
                            if (state.watchCapturePrivacyMask) "Shows sample text & mutes clip audio" else "Real text visible in captures",
                            state.watchCapturePrivacyMask,
                            onWatchCapturePrivacyMask,
                        )
                        if (state.watchCaptureEnabled) {
                            val fallbackLabel = state.watchCaptureDefaultThreadTitle?.takeIf(String::isNotBlank)
                                ?: state.watchCaptureDefaultThreadId?.let { id -> state.sessions.firstOrNull { it.id == id }?.title }
                                ?: "Auto (newest chat)"
                            AwRowCard(onClick = { pickingCaptureFallback = true }, minHeight = 46.dp) {
                                AwRowText("Capture fallback chat", fallbackLabel, Modifier.weight(1f))
                                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
                WearScreen.SETTINGS_DOT -> {
                    AwScreenTitle(dotName ?: "Your Dot")
                    Text("Pick the figure that matches ${dotName ?: "your Dot"}", style = AwType.Micro, textAlign = TextAlign.Center)
                    DotAvatarPicker(dotAvatar) { choice ->
                        dotAvatar = choice
                        preferences.dotAvatar = choice.label
                    }
                    DotCustomizeCard()
                    AwSectionLabel("In calls")
                    AwOption("Dot in calls", "Your Dot reacts to both voices", dotCallVisual != "Orb",
                        onClick = { dotCallVisual = "Avatar"; preferences.dotCallVisual = "Avatar" })
                    AwOption("Orb in calls", "The cloud orb instead", dotCallVisual == "Orb",
                        onClick = { dotCallVisual = "Orb"; preferences.dotCallVisual = "Orb" })
                }
                WearScreen.SETTINGS_UPDATES -> {
                    AwScreenTitle("Updates")
                    Text("Installed $installedVersion · build ${BuildConfig.VERSION_CODE}",
                        style = AwType.Micro, textAlign = TextAlign.Center)
                    UpdateRow(state.appUpdate, state.privateTestUpdates, onUpdate)
                    val coming = pendingReleases(state.appUpdate, BuildConfig.VERSION_CODE)
                    if (coming.isNotEmpty()) UpdateNotesCard(coming)
                    if (privateControls) AwToggleRow("Private channel", privateChannelSummary(state.privateTestUpdates), state.privateTestUpdates, onPrivateTestUpdates)
                    SettingsGroupRow(Icons.Rounded.AutoAwesome, "What's new", "See recent improvements ✨") { onOpenPage(WearScreen.SETTINGS_CHANGELOG) }
                }
                WearScreen.SETTINGS_ABOUT -> {
                    AwScreenTitle("About")
                    AwRowCard(onClick = {}, enabled = false, minHeight = 46.dp) {
                        Icon(Icons.Rounded.Science, contentDescription = null, tint = Aw.Attention, modifier = Modifier.size(16.dp))
                        AwRowText("$installedVersion · build ${BuildConfig.VERSION_CODE}", "Testing build · not stable", Modifier.weight(1f), subtitleColor = Aw.Attention)
                    }
                    Spacer(Modifier.height(4.dp))
                    AwConfirmRow("Disconnect bridge", "Tap again to disconnect", onConfirm = onDisconnect)
                    Text(
                        "Unofficial open-source companion. Not affiliated with or endorsed by OpenAI.",
                        style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
                else -> {
                    AwScreenTitle("Settings")
                    val appearance = buildString {
                        append(AwTheme.theme.label)
                        if (AwTheme.light) append(" · Light")
                        else if (AwTheme.amoled && AwTheme.theme != AwThemeId.GRAPHITE) append(" · AMOLED")
                        textSize?.let { append(" · ").append(it.current.label).append(" text") }
                    }
                    SettingsGroupRow(Icons.Rounded.Palette, "Appearance", appearance) { onOpenPage(WearScreen.SETTINGS_APPEARANCE) }
                    SettingsGroupRow(Icons.Rounded.Mic, "Voice & dictation", engineName(state.transcriptionEngine)) { onOpenPage(WearScreen.SETTINGS_VOICE) }
                    SettingsGroupRow(Icons.Rounded.NotificationsNone, "Chats & alerts",
                        "Sounds ${if (state.popSoundEnabled) "on" else "off"} · ${state.approvalMode.label}") { onOpenPage(WearScreen.SETTINGS_ALERTS) }
                    SettingsGroupRow(Icons.Rounded.Face, "Your Dot",
                        "${dotName ?: dotAvatar.label} · ${if (dotCallVisual == "Orb") "Orb in calls" else "Dot in calls"}") { onOpenPage(WearScreen.SETTINGS_DOT) }
                    val (updates, updatesColour) = updatesSummary(state.appUpdate)
                    SettingsGroupRow(Icons.Rounded.Download, "Updates", updates, updatesColour) { onOpenPage(WearScreen.SETTINGS_UPDATES) }
                    SettingsGroupRow(Icons.Rounded.AutoAwesome, "What's new", "Highlights & improvements ✨") { onOpenPage(WearScreen.SETTINGS_CHANGELOG) }
                    val feedbackDraft = hasUnsentFeedback(feedbackNote, feedbackAttachment != null)
                    SettingsGroupRow(Icons.Outlined.QuestionAnswer, "Leave feedback",
                        if (feedbackDraft) "Draft saved · tap to finish" else "Posts publicly on GitHub",
                        if (feedbackDraft) Aw.Working else null) { onOpenPage(WearScreen.SETTINGS_FEEDBACK) }
                    SettingsGroupRow(Icons.Rounded.Info, "About", installedVersion) { onOpenPage(WearScreen.SETTINGS_ABOUT) }
                }
            }
        }
        AwDialog(visible = pickingCaptureFallback, onDismiss = { pickingCaptureFallback = false }) {
            AwScrollColumn(topPadding = 28.dp, bottomPadding = 32.dp) {
                AwScreenTitle("Capture fallback")
                Text("Used when snapping outside a chat or swapping target", style = AwType.Micro, textAlign = TextAlign.Center)
                AwOption(
                    title = "Auto (newest chat)",
                    subtitle = "Newest active thread on your Mac",
                    selected = state.watchCaptureDefaultThreadId == null,
                    onClick = {
                        onWatchCaptureFallbackThread(null, null)
                        pickingCaptureFallback = false
                    },
                )
                // Most recently used first (on this watch or by activity), not the bridge's inventory order.
                val activity = remember { preferences.chatActivity() }
                newestSessions(state.sessions, activity.lastOpened, System.currentTimeMillis(), activity.interactions).take(15).forEach { session ->
                    AwOption(
                        title = session.title.ifBlank { session.id },
                        subtitle = if (session.source == "t3") "T3 Code" else (session.source ?: "Chat").ifBlank { "Chat" },
                        selected = state.watchCaptureDefaultThreadId == session.id,
                        onClick = {
                            onWatchCaptureFallbackThread(session.id, session.title.ifBlank { session.id })
                            pickingCaptureFallback = false
                        },
                    )
                }
            }
        }
    }
}

/** The settings pages under the Settings root; Back and swipe return to the root. */
internal val SettingsPages = setOf(
    WearScreen.SETTINGS_APPEARANCE, WearScreen.SETTINGS_VOICE, WearScreen.SETTINGS_ALERTS,
    WearScreen.SETTINGS_DOT, WearScreen.SETTINGS_UPDATES, WearScreen.SETTINGS_CHANGELOG,
    WearScreen.SETTINGS_CHANGELOG_RELEASE, WearScreen.SETTINGS_FEEDBACK, WearScreen.SETTINGS_ABOUT,
)

/** The paired Dot's name from its chat title (same rule as the chat screen: short, non-blank); null when unknown. */
internal fun dotDisplayName(sessions: List<io.github.sirbughunter.agenticwear.model.AgentSession>): String? =
    sessions.firstOrNull { it.source == "dot" || it.id.startsWith("dot:") }?.title?.trim()?.takeIf { it.isNotBlank() && it.length <= 14 }

internal fun engineName(engine: TranscriptionEngine): String = when (engine) {
    TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO -> "Fluid Speech Pro"
    TranscriptionEngine.BRIDGE_PHONON -> "Phonon-2"
    TranscriptionEngine.BRIDGE_BARK_CLEAN -> "Bark Clean"
    TranscriptionEngine.DEVICE_SPEECH -> "Device speech"
}

/** The Updates row's value: what the updater is doing now, or the installed build. */
internal fun updatesSummary(update: UpdateUiState): Pair<String, Color?> = when {
    !update.enabled -> "Not configured for this build" to null
    update.stage == UpdateStage.AVAILABLE -> "Update available" to Aw.ReadyText
    update.stage == UpdateStage.READY -> "Ready to install" to Aw.ReadyText
    update.stage == UpdateStage.DOWNLOADING -> (if (update.progress > 0) "Downloading · ${update.progress}%" else "Downloading…") to null
    update.stage == UpdateStage.CHECKING -> "Checking…" to null
    update.stage == UpdateStage.ERROR -> "Couldn't check" to Aw.ErrorText
    else -> "Build ${BuildConfig.VERSION_CODE}" to null
}

@Composable
private fun SettingsGroupRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, value: String, valueColour: Color? = null, onClick: () -> Unit) {
    AwRowCard(onClick = onClick) {
        Icon(icon, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(17.dp))
        AwRowText(title, value, Modifier.weight(1f), subtitleColor = valueColour ?: Aw.TextSecondary)
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun ThemeOption(theme: AwThemeId, selected: Boolean, onClick: () -> Unit) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val look = awPalette(theme, AwTheme.amoled, AwTheme.light)
    AwRowCard(
        onClick = { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn); onClick() },
        selected = selected,
        container = if (selected) Aw.SurfaceRaised else Aw.Surface,
        minHeight = 48.dp,
        modifier = Modifier.semantics(mergeDescendants = true) { this.selected = selected },
    ) {
        val swatchColors = listOf(look.accentText, look.primary, look.surface)
        Box(
            Modifier.size(22.dp).clip(CircleShape)
                .background(Brush.radialGradient(swatchColors))
                .border(1.dp, Aw.LineStrong, CircleShape),
        )
        AwRowText(theme.label, null, Modifier.weight(1f))
        RadioDot(selected)
    }
}

@Composable
private fun DotAvatarPicker(selected: DotAvatar, onPick: (DotAvatar) -> Unit) {
    val paused = LocalMotionPaused.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        DotAvatar.entries.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                row.forEach { avatar ->
                    val on = avatar == selected
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.RadioButton) { onPick(avatar) }
                            .semantics { this.selected = on; contentDescription = "${avatar.label} dot" }
                            .border(2.dp, if (on) Aw.Text else Color.Transparent, CircleShape)
                            .padding(5.dp),
                    ) {
                        CompositionLocalProvider(LocalMotionPaused provides (paused || !on)) {
                            DotFigure(avatar, if (on) DotMood.RESPONDING else DotMood.IDLE, Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbSwatches(selected: LiveVoiceColour, onPick: (LiveVoiceColour) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        LiveVoiceColour.entries.chunked(5).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                row.forEach { colour ->
                    val palette = colour.orbPalette()
                    val on = colour == selected
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.RadioButton) { onPick(colour) }
                            .semantics { this.selected = on; contentDescription = "${colour.label} orb" }
                            .border(2.dp, if (on) Aw.Text else Color.Transparent, CircleShape)
                            .padding(4.dp)
                            .clip(CircleShape)
                            .background(Brush.radialGradient(listOf(palette.light, palette.base, palette.deep))),
                    )
                }
            }
        }
    }
}

/** Names the offered build wherever one is known, so an update is never a surprise. */
internal fun updateRowTitle(stage: UpdateStage, offeredBuild: Int?): String = when (stage) {
    UpdateStage.IDLE -> "Check for updates"
    UpdateStage.CHECKING -> "Checking for updates…"
    UpdateStage.AVAILABLE -> offeredBuild?.let { "Build $it available" } ?: "Update available"
    UpdateStage.DOWNLOADING -> offeredBuild?.let { "Downloading build $it" } ?: "Downloading update…"
    UpdateStage.READY -> offeredBuild?.let { "Install build $it" } ?: "Install update"
    UpdateStage.CURRENT -> "You're up to date"
    UpdateStage.ERROR -> "Update unavailable"
}

@Composable
private fun UpdateRow(update: UpdateUiState, privateSelected: Boolean, onClick: () -> Unit) {
    if (!update.enabled) {
        AwRowCard(onClick = {}, enabled = false) {
            Icon(Icons.Rounded.Download, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(16.dp))
            AwRowText("Updates unavailable", "Updates are not configured for this build", Modifier.weight(1f))
        }
        return
    }
    val channel = if (BuildConfig.ALLOW_PRIVATE_UPDATES) {
        if (privateSelected) "Private" else "Beta"
    } else BuildConfig.RELEASE_CHANNEL
    val release = update.release?.versionName?.takeIf { it.isNotBlank() }?.let {
        displayVersionLabel(it, channel, isPrivate = BuildConfig.ALLOW_PRIVATE_UPDATES && privateSelected)
    } ?: channel
    val offered = update.release?.versionCode
    val title = updateRowTitle(update.stage, offered)
    val subtitle = when (update.stage) {
        UpdateStage.IDLE -> if (BuildConfig.ALLOW_PRIVATE_UPDATES) "Signed updates · switching stays available"
            else "Signed ${BuildConfig.RELEASE_CHANNEL.lowercase()} builds · public updates only"
        UpdateStage.CHECKING -> "Checking enabled sources · tap to restart"
        UpdateStage.AVAILABLE -> "$release · tap to download and install"
        UpdateStage.DOWNLOADING -> if (update.progress > 0) "${update.progress}% · tap to cancel" else "Starting download · tap to cancel"
        UpdateStage.READY -> "$release · ${update.message ?: "Tap to open the system installer"}"
        UpdateStage.CURRENT -> "Build ${BuildConfig.VERSION_CODE} is the newest${if (BuildConfig.ALLOW_PRIVATE_UPDATES) " $channel build" else ""} · tap to check again"
        UpdateStage.ERROR -> "${update.message ?: "Could not check"} · tap to retry"
    }
    val (icon, tint) = when (update.stage) {
        UpdateStage.CURRENT -> Icons.Rounded.Check to Aw.ReadyText
        UpdateStage.ERROR -> Icons.Rounded.ErrorOutline to Aw.ErrorText
        else -> Icons.Rounded.Download to Aw.Text
    }
    AwRowCard(onClick = onClick) {
        if (update.stage == UpdateStage.CHECKING || update.stage == UpdateStage.DOWNLOADING) StatusIndicator(StatusKind.Working)
        else Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        AwRowText(title, subtitle, Modifier.weight(1f))
    }
}

// ─────────────────────────────── Pairing ───────────────────────────────

@Composable
internal fun PairScreen(
    relayDefault: String,
    codeDefault: String,
    pending: Boolean,
    error: String?,
    onPair: (String, String) -> Unit,
) {
    var code by rememberSaveable(codeDefault) { mutableStateOf(sanitizePairingCodeInput(codeDefault)) }
    var relay by rememberSaveable(relayDefault) { mutableStateOf(relayDefault) }
    var editRelay by rememberSaveable { mutableStateOf(relayDefault.isBlank()) }
    val normalized = normalizePairingCodeInput(code)
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = remember { appOrbPalette(AppPreferences(context)) }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwScrollColumn(topPadding = 28.dp, bottomPadding = 76.dp, spacing = 5.dp) {
            CloudOrb(palette, OrbMode.Idle, 0f, 0f, Modifier.size(24.dp))
            Text("Connect your Mac", style = AwType.Title, textAlign = TextAlign.Center)
            Text("Run pair on your bridge, then enter its code.", style = AwType.Caption, textAlign = TextAlign.Center)
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .clip(Aw.PillShape)
                    .background(Aw.Surface)
                    .border(1.dp, Aw.SurfaceHigh, Aw.PillShape)
                    .padding(start = 16.dp, end = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = code,
                    onValueChange = { code = sanitizePairingCodeInput(it) },
                    singleLine = true,
                    textStyle = TextStyle(color = Aw.Text, fontSize = 15.sp, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp, textAlign = TextAlign.Center),
                    cursorBrush = SolidColor(Aw.Text),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    modifier = Modifier.fillMaxWidth().padding(end = 40.dp).semantics { contentDescription = "Eight-character pairing code" },
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.Center) {
                            if (code.isEmpty()) Text("XXXX-XXXX", color = Aw.TextTertiary, fontSize = 15.sp, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp)
                            inner()
                        }
                    },
                )
                AwCircleButton(
                    Icons.Rounded.ContentPaste, "Paste pairing code",
                    onClick = {
                        scope.launch {
                            clipboard.getClipEntry()?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                                ?.coerceToText(context)?.toString()?.let(::extractPairingCode)?.let { code = it }
                        }
                    },
                    size = 36.dp, container = Aw.SurfaceHigh, bordered = false,
                    modifier = Modifier.align(Alignment.CenterEnd).offset(x = 6.dp),
                )
            }
            if (editRelay) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clip(Aw.PillShape)
                        .background(Aw.Surface)
                        .border(1.dp, Aw.SurfaceHigh, Aw.PillShape)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicTextField(
                        value = relay,
                        onValueChange = { relay = it.take(240) },
                        singleLine = true,
                        textStyle = TextStyle(color = Aw.Text, fontSize = 11.5.sp),
                        cursorBrush = SolidColor(Aw.Text),
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Relay URL" },
                        decorationBox = { inner -> if (relay.isEmpty()) Text("https://your-relay.example", color = Aw.TextTertiary, fontSize = 11.5.sp); inner() },
                    )
                }
            } else {
                AwRowCard(onClick = { editRelay = true }, container = Color.Transparent, minHeight = 40.dp) {
                    Icon(Icons.Rounded.Link, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(14.dp))
                    Text("Relay: Default", style = AwType.Caption, modifier = Modifier.weight(1f))
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(15.dp))
                }
            }
            error?.let { InlineError(it, initiallyOpen = false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(11.dp))
                Text("End-to-end encrypted · unofficial", style = AwType.Micro)
            }
        }
        AwEdgeButton(
            label = if (pending) "Connecting…" else if (normalized.length != 8) "Enter code" else "Connect",
            enabled = !pending && normalized.length == 8 && relay.isNotBlank(),
            onClick = { onPair(normalized, relay) },
        )
    }
}

// ─────────────────────────────── Dialogs ───────────────────────────────

@Composable
internal fun InstallPermissionPrompt(onContinue: () -> Unit, onDismiss: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Aw.Bg.copy(alpha = .97f))
            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {},
    ) {
        AwScrollColumn(bottomPadding = 76.dp) {
            Box(Modifier.size(42.dp).clip(CircleShape).background(Aw.Working.copy(alpha = .14f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Download, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(20.dp))
            }
            Text("One-time permission", style = AwType.Title, textAlign = TextAlign.Center)
            Text("Android’s installer opens next. If it blocks the update, tap Settings there and allow Agentic Wear. Your data stays intact.",
                style = AwType.Caption, textAlign = TextAlign.Center)
            AwRowCard(onClick = onDismiss, container = Color.Transparent, minHeight = 40.dp) {
                Spacer(Modifier.weight(1f)); Text("Not now", style = AwType.Label); Spacer(Modifier.weight(1f))
            }
        }
        AwEdgeButton("Continue", onClick = onContinue)
    }
}

/** Full-screen, crown-scrollable detail text (error details). */
@Composable
internal fun ErrorDetailDialog(title: String, message: String, onDismiss: () -> Unit) {
    // Fades and settles in, and out again before it is removed; the platform's own dim and window animation are off.
    val shown = remember { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
    var closing by remember { mutableStateOf(false) }
    val close: () -> Unit = { closing = true; shown.targetState = false }
    if (closing && shown.isIdle && !shown.currentState) LaunchedEffect(Unit) { onDismiss() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(0f); window?.setWindowAnimations(0) }
        androidx.compose.animation.AnimatedVisibility(
            visibleState = shown,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(320, easing = AwEase), initialScale = 1.05f),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)) +
                androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(200), targetScale = 1.03f),
        ) {
            Box(Modifier.fillMaxSize().background(Aw.Bg).semantics { contentDescription = "$title. Full-screen dialog." }) {
                AwScrollColumn(bottomPadding = 76.dp) {
                    ErrorGlyph(26.dp)
                    Text(title, color = Aw.ErrorText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    Text(message, style = AwType.Body.copy(fontSize = 12.5.sp, lineHeight = 17.sp), textAlign = TextAlign.Center)
                }
                AwEdgeButton("Close", onClick = close)
            }
        }
    }
}

// ─────────────────────────────── Geometry ───────────────────────────────

internal fun roundSafeEndPadding(
    screenWidth: Dp,
    screenHeight: Dp,
    centerY: Dp,
    targetRadius: Dp,
    margin: Dp,
): Dp {
    val displayRadius = min(screenWidth.value, screenHeight.value) / 2f
    val safeCenterRadius = max(0f, displayRadius - targetRadius.value - margin.value)
    val verticalDistance = abs(centerY.value - screenHeight.value / 2f)
    val horizontalDistance = sqrt(max(0f, safeCenterRadius * safeCenterRadius - verticalDistance * verticalDistance))
    val centerX = screenWidth.value / 2f + horizontalDistance
    return max(margin.value, screenWidth.value - centerX - targetRadius.value).dp
}

internal fun isCancelFieldTap(distance: Float, innerRadius: Float, outerRadius: Float): Boolean =
    distance >= innerRadius && distance <= outerRadius

/** The Dot's look is designed in ChatGPT on a computer; the watch explains where, then mirrors it with the figure above. */
@Composable
private fun DotCustomizeCard() {
    var open by rememberSaveable { mutableStateOf(false) }
    val turn by androidx.compose.animation.core.animateFloatAsState(if (open) 90f else 0f, androidx.compose.animation.core.tween(240, easing = AwEase), label = "customize chevron")
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Aw.CardShape)
            .background(Aw.Surface)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (open) "Hide steps" else "Show steps") { open = !open }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.Brush, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Customize your Dot", style = AwType.Row)
                Text("In ChatGPT on your computer", style = AwType.Caption)
            }
            Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.TextTertiary,
                modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = turn })
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = open,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240, delayMillis = 60)) +
                androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(300, easing = AwEase)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150)) +
                androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(260, easing = AwEase)),
        ) { Column {
            Spacer(Modifier.height(9.dp))
            Text("chatgpt.com/dots/home", color = Aw.Working, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(Aw.PillShape).background(Aw.SurfaceHigh).padding(horizontal = 9.dp, vertical = 4.dp))
            Spacer(Modifier.height(7.dp))
            listOf("Open it on your Mac, or open your Dot in the ChatGPT app", "Open your Dot's profile and tap the pencil",
                "Change shape, colour, eyes and accessories", "Then pick the matching figure above").forEachIndexed { i, step ->
                Row(Modifier.padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${i + 1}", color = Aw.TextTertiary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    Text(step, style = AwType.Caption)
                }
            }
        } }
    }
}

/** The Watch follows exactly one update track: the toggle chooses which, so the line says what this state delivers. */
internal fun privateChannelSummary(privateSelected: Boolean): String =
    if (privateSelected) "You get private test builds only" else "You get public releases only"
