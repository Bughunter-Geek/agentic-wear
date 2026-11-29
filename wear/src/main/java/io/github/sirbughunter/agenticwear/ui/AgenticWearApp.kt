package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.data.showsEditStage
import io.github.sirbughunter.agenticwear.data.EditStage
import io.github.sirbughunter.agenticwear.data.EditModelStatus
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.LocalScreenIsActive
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.live.LiveVoiceActivity
import io.github.sirbughunter.agenticwear.live.LiveVoiceColour
import io.github.sirbughunter.agenticwear.live.LiveVoiceService
import io.github.sirbughunter.agenticwear.live.LiveVoiceState
import io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import io.github.sirbughunter.agenticwear.voice.voiceLoopLabel
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val AwEase = CubicBezierEasing(0.22f, 0.9f, 0.25f, 1f)

/** Opens the live call screen; [autoConnect] starts the call immediately. */
internal fun Context.openLiveCall(autoConnect: Boolean) {
    if (autoConnect) io.github.sirbughunter.agenticwear.live.DotVoicePreparation.openingCall()
    startActivity(Intent(this, LiveVoiceActivity::class.java).putExtra(LiveVoiceActivity.EXTRA_AUTO_CONNECT, autoConnect))
    // Cross-fade instead of sliding, so a selected Dot appears to stay in place. API 34+ sets this in the activity itself.
    @Suppress("DEPRECATION")
    if (android.os.Build.VERSION.SDK_INT < 34) (this as? android.app.Activity)?.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
}

internal fun LiveVoiceState.callActive(): Boolean = phase in setOf("creating", "connecting", "live", "reconnecting")

internal fun LiveVoiceState.orbMode(): OrbMode = when {
    phase in setOf("creating", "connecting") -> OrbMode.Connecting
    phase == "reconnecting" -> OrbMode.Reconnecting
    phase != "live" -> OrbMode.Idle
    audioSuspended -> OrbMode.Muted
    approvalId != null -> OrbMode.Approval
    outputLevel > 0.01f || mediaActivity == "speaking" -> OrbMode.Speaking
    muted -> OrbMode.Muted
    inputLevel > 0.01f || mediaActivity == "listening" -> OrbMode.Listening
    taskPhase in setOf("handoff", "working") || mediaActivity == "thinking" -> OrbMode.Thinking
    else -> OrbMode.Listening
}

@Composable
fun AgenticWearApp(
    viewModel: AgenticWearViewModel,
    onPushToTalk: () -> Unit,
    pairingCodePrefill: String = "",
) {
    // Static local: ambient flips a few times a day, and everything animated has to re-evaluate anyway.
    val ambientManager = androidx.wear.compose.foundation.LocalAmbientModeManager.current
    val ambient = ambientManager?.currentAmbientMode is androidx.wear.compose.foundation.AmbientMode.Ambient
    LaunchedEffect(ambient) { viewModel.setAmbient(ambient) }
    CompositionLocalProvider(LocalMotionPaused provides ambient) {
        WithTextSize { AgenticWearAppContent(viewModel, onPushToTalk, pairingCodePrefill) }
    }
}

@Composable
private fun AgenticWearAppContent(
    viewModel: AgenticWearViewModel,
    onPushToTalk: () -> Unit,
    pairingCodePrefill: String,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val live by LiveVoiceService.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val preferences = remember { AppPreferences(context) }
    LaunchedEffect(state.screen, state.selectedThreadId) {
        if (!state.demo && state.isPaired && state.screen in setOf(WearScreen.HOME, WearScreen.CHAT)) {
            state.selectedThreadId?.let { io.github.sirbughunter.agenticwear.live.DotVoicePreparation.open(context, it) }
        } else io.github.sirbughunter.agenticwear.live.DotVoicePreparation.cancel()
    }
    // Every Talk action uses full-duplex voice. Cloud calls delegate Watch media
    // to their own browser client; dictation remains a separate explicit action.
    val startVoice: () -> Unit = {
        // T3 Code chats are read and answered with text; calls stay with Codex, cloud chats and the Dot.
        // Home and the reply choice offer no call for them, so this guard is only a backstop. A running call is always reachable.
        if (live.callActive()) context.openLiveCall(autoConnect = false)
        else if (state.selectedSession?.source == "t3") viewModel.callsUnavailableForT3()
        else context.openLiveCall(autoConnect = true)
    }
    // A selected Dot tints every orb in its own colour.
    val selectedIsDot = state.selectedSession?.source == "dot" || state.selectedThreadId?.startsWith("dot:") == true
    val orbPalette = remember(state.screen, selectedIsDot, AwTheme.theme, AwTheme.orbMatchesTheme) {
        if (selectedIsDot) DotAvatar.fromLabel(preferences.dotAvatar).orbPalette()
        else appOrbPalette(preferences)
    }

    var navigation by rememberSaveable(stateSaver = listSaver<ScreenNavigation, String>(
        save = { it.path.map(WearScreen::name) },
        restore = { ScreenNavigation(it.map(WearScreen::valueOf)) },
    )) { mutableStateOf(ScreenNavigation(listOf(state.screen))) }
    val changelog = rememberChangelogBrowseState()
    var pendingSwipeFrom by remember { mutableStateOf<WearScreen?>(null) }
    // Update before composing children: AnimatedContent receives an immutable destination,
    // so an outgoing screen never picks up the incoming screen's parent or Back action.
    val chipBounds = remember { ChipBounds() }
    var chipHero by remember { mutableStateOf<GrowOrigin?>(null) }
    var privacyMaskOverlayActive by remember { mutableStateOf(false) }
    var feedbackCaptureArmed by remember { mutableStateOf(false) }
    // Unsent feedback stays on the Watch, across restarts, until it is posted or discarded.
    val feedbackDrafts = remember(state.feedbackPairingBinding) { FeedbackDraftStore(context.applicationContext, state.feedbackPairingBinding) }
    val feedbackScope = rememberCoroutineScope()
    var feedbackAttachment by remember(feedbackDrafts) { mutableStateOf<CapturedWatchMedia?>(null) }
    var feedbackAttachmentScreen by remember(feedbackDrafts) { mutableStateOf<String?>(null) }
    var feedbackNoteDraft by remember(feedbackDrafts) { mutableStateOf("") }
    var feedbackLeavePrompt by remember(feedbackDrafts) { mutableStateOf(false) }
    LaunchedEffect(feedbackDrafts) {
        val (note, capture) = withContext(Dispatchers.IO) { feedbackDrafts.note to feedbackDrafts.restoreCapture() }
        if (feedbackNoteDraft.isEmpty()) feedbackNoteDraft = note
        if (feedbackAttachment == null && capture != null) {
            feedbackAttachment = capture.first
            feedbackAttachmentScreen = capture.second
        }
    }
    fun setFeedbackNote(text: String) {
        feedbackNoteDraft = text
        feedbackDrafts.note = text
    }
    fun setFeedbackCapture(media: CapturedWatchMedia?, screen: String?) {
        feedbackAttachment = null
        feedbackAttachmentScreen = null
        feedbackScope.launch {
            val kept = withContext(Dispatchers.IO) {
                if (media == null) {
                    feedbackDrafts.clearCapture()
                    null
                } else {
                    // If storage fails, the capture still works for this session from the cache.
                    runCatching { feedbackDrafts.adopt(media, screen) }.getOrDefault(media)
                }
            }
            feedbackAttachment = kept
            feedbackAttachmentScreen = screen.takeIf { kept != null }
        }
    }
    val feedbackUnsent = hasUnsentFeedback(feedbackNoteDraft, feedbackAttachment != null)
    if (navigation.screen != state.screen) {
        val from = navigation.screen
        val draft = state.transcript
        navigation = navigation.moveTo(state.screen, swiped = pendingSwipeFrom == navigation.screen,
            composerDone = draft == null || state.sendingDraft?.requestId == draft.requestId)
        val heroMotion = !navigation.fromSwipe && !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
        chipHero = when {
            !heroMotion -> null
            // Home's chip: the chat grows out of it and folds back into it.
            setOf(from, navigation.screen) == setOf(WearScreen.HOME, WearScreen.CHAT) -> chipBounds.rect?.let { GrowOrigin(it) }
            // A chat-list row: the chat grows out of the tapped row (going back slides it away instead).
            from == WearScreen.SESSIONS && navigation.screen == WearScreen.CHAT ->
                chipBounds.row?.takeIf { it.first == state.selectedThreadId }?.let { GrowOrigin(it.second, corner = 22.dp, fromRow = true) }
            else -> null
        }
        chipBounds.row = null   // A tap's origin serves only the opening it started.
        pendingSwipeFrom = null
    }
    val activityNavigation = remember(state.selectedThreadId) { ChatActivityNavigation() }
    LaunchedEffect(state.screen) { if (state.screen != WearScreen.CHAT) activityNavigation.close() }
    val clockAvailable = chatClockAvailable(live.callActive())
    val selectedActivityChat = state.chat?.takeIf { it.threadId == state.selectedThreadId || (state.selectedThreadId == null && state.sendingDraft == null) }
    val clockSubmissions = remember(state.submittedTurns, state.sendingDraft, state.selectedThreadId, selectedActivityChat) {
        chatSubmissions(state)
    }
    val clockMessages = remember(selectedActivityChat, clockSubmissions) {
        if (clockSubmissions.isEmpty()) selectedActivityChat?.messages.orEmpty()
        else io.github.sirbughunter.agenticwear.model.submittedChatMessages(selectedActivityChat, clockSubmissions)
    }
    val clockWork = if (state.screen == WearScreen.CHAT && clockAvailable)
        chatWorkingPresentation(state, clockMessages, io.github.sirbughunter.agenticwear.model.currentSubmission(selectedActivityChat, clockSubmissions),
            chatStatusObservation(state)) else null
    val clockWorking = clockWork?.showWorking == true
    // Agent chats count the current turn's steps beside the clock (what a tap opens); a Dot keeps "Working".
    val clockActivitySteps = selectedActivityChat?.activitySteps.orEmpty()
    val clockStepCount = remember(clockMessages, clockActivitySteps) { currentChatActivitySteps(clockMessages, clockActivitySteps).size }
    val clockSteps = clockStepCount.takeUnless { clockWork?.isDot == true }
    fun goBack(destination: ScreenNavigation) {
        if (destination.screen == WearScreen.CHAT && activityNavigation.target != null) {
            activityNavigation.close()
            return
        }
        when (destination.screen) {
            WearScreen.HOME, WearScreen.PAIR -> Unit
            WearScreen.TRANSCRIPT -> viewModel.leaveDraftReview()
            WearScreen.REPLY -> viewModel.cancelReplyFromChat()
            WearScreen.SETTINGS_FEEDBACK ->
                if (feedbackUnsent) feedbackLeavePrompt = true else viewModel.navigate(destination.parent)
            else -> viewModel.navigate(destination.parent)
        }
    }
    val voiceActive = state.recording || state.transcribing
    BackHandler(enabled = state.screen !in setOf(WearScreen.HOME, WearScreen.PAIR) && !voiceActive) {
        goBack(navigation)
    }
    val motionPaused = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()

    val round = androidx.compose.ui.platform.LocalConfiguration.current.isScreenRound
    Box(Modifier.fillMaxSize().background(Aw.Bg)) { CompositionLocalProvider(
        LocalChipBounds provides chipBounds,
        LocalPrivacyMask provides privacyMaskOverlayActive,
    ) {
        val screenContent: @Composable (WearScreen, Boolean) -> Unit = { screen, isBackground ->
            when (screen) {
                WearScreen.HOME -> HomeScreen(
                    state = state,
                    live = live,
                    palette = orbPalette,
                    onTalk = startVoice,
                    onDictate = onPushToTalk,
                    onOpenTarget = { if (state.selectedSession == null) viewModel.navigate(WearScreen.SESSIONS) else viewModel.openSelectedChat() },
                    onChats = { viewModel.navigate(WearScreen.SESSIONS) },
                    onActivity = { viewModel.navigate(WearScreen.ACTIVITY) },
                    onUpdate = viewModel::onUpdateAction,
                    onDismissError = viewModel::dismissHomeError,
                    onAcknowledgeUnconfirmed = viewModel::acknowledgeHomeUnconfirmed,
                )
                WearScreen.PAIR -> PairScreen(
                    relayDefault = state.relayUrl,
                    codeDefault = pairingCodePrefill,
                    pending = state.pending,
                    error = state.error,
                    onPair = viewModel::pair,
                )
                WearScreen.SESSIONS -> SessionsScreen(
                    state = state,
                    onBack = { viewModel.navigate(WearScreen.HOME) },
                    onSelect = viewModel::openSession,
                    onRefresh = viewModel::refreshInbox,
                    onSettings = { viewModel.navigate(WearScreen.SETTINGS) },
                    onActivity = { viewModel.navigate(WearScreen.ACTIVITY) },
                    palette = orbPalette,
                )
                WearScreen.ACTIVITY -> ActivityScreen(
                    update = state.appUpdate,
                    onUpdate = viewModel::onUpdateAction,
                    onOpen = { alert -> viewModel.openAlert(alert.eventId, readOnly = true) },
                )
                WearScreen.TRANSCRIPT -> TranscriptScreen(
                    state = state,
                    onBack = viewModel::leaveDraftReview,
                    onTextChanged = viewModel::updateTranscript,
                    onSend = viewModel::submitTranscript,
                    onSendSaved = viewModel::submitSavedDraftAfterConfirmation,
                    onRevise = { if (viewModel.reviseTranscript()) onPushToTalk() },
                    onOriginal = viewModel::restoreOriginal,
                    onUndo = viewModel::undoTranscript,
                    onRetry = viewModel::retryTranscript,
                    onModel = viewModel::setModel,
                    onEffort = viewModel::setReasoningEffort,
                    onFastMode = viewModel::setFastMode,
                    onCloudModel = viewModel::setCloudModel,
                    onCloudEffort = viewModel::setCloudEffort,
                    onUseBrowserSettings = viewModel::useBrowserSettings,
                    onT3Choice = viewModel::setT3NewChat,
                    onT3PermissionMode = viewModel::setT3PermissionMode,
                    onApprovalMode = viewModel::setApprovalMode,
                    onRefreshSessions = viewModel::refreshSessionsForRecovery,
                    onStartNewSession = viewModel::startNewSessionForRecovery,
                )
                WearScreen.REPLY -> ReplyChoiceScreen(
                    title = state.chat?.title ?: state.selectedSession?.title.orEmpty(),
                    talkAvailable = state.selectedSession?.source != "t3",
                    onTalk = {
                        viewModel.cancelReplyFromChat()
                        startVoice()
                    },
                    onDictate = {
                        viewModel.replyWithVoiceFromChat()
                        onPushToTalk()
                    },
                    onType = viewModel::replyWithTextFromChat,
                )
                WearScreen.CHAT -> ChatScreen(
                    state = state,
                    onReply = viewModel::replyFromChat,
                    onRetry = viewModel::retryChat,
                    onReviewFailed = viewModel::reviewFailedChatMessage,
                    onReviewUnconfirmed = viewModel::reviewUnconfirmedChatMessage,
                    onDismissSubmission = viewModel::dismissSubmission,
                    onDismissNotice = viewModel::dismissSendNotice,
                    onReviewSavedDraft = viewModel::reviewSavedBrowserDraft,
                    onReviewLocalDraft = viewModel::reviewParkedLocalDraft,
                    onReadAloud = viewModel::readAloud,
                    loadImage = viewModel::loadChatImage,
                    loadVideo = viewModel::loadChatVideo,
                    onToggleReadAloud = viewModel::toggleReadAloudPause,
                    onStopReadAloud = viewModel::dismissReadAloud,
                    readAloudPlayback = viewModel.readAloudPlayback.collectAsState(),
                    readAloudControls = ReadAloudControls(
                        speed = state.readAloudSpeed,
                        setSpeed = viewModel::setReadAloudSpeed,
                        volume = state.readAloudVolume,
                        setVolume = { vol -> viewModel.setReadAloudVolume(vol, preview = state.speakingMessageId == null) },
                        stopPreview = viewModel::stopReadAloudPreview,
                        showVolumeButtons = state.showReadAloudVolumeButtons,
                        mediaVolume = viewModel::readAloudMediaVolume,
                    ),
                    onRateMessage = viewModel::rateChatMessage,
                    onPermissionResponse = viewModel::respondToChatPermission,
                    palette = orbPalette,
                    onAnswerQuestion = viewModel::answerQuestion,
                    onReplyToQuestion = viewModel::replyToQuestionFromChat,
                    activityNavigation = if (isBackground) remember { ChatActivityNavigation() } else activityNavigation,
                    clockActivityVisible = clockAvailable,
                )
                WearScreen.ALERT -> AlertScreen(
                    alert = state.latestAlert,
                    readOnly = state.alertReadOnly,
                    approvalMode = state.approvalMode,
                    pending = state.pending,
                    onBack = { viewModel.navigate(WearScreen.HOME) },
                    onApprove = { viewModel.respondToApproval(true, state.latestAlert?.approvalId) },
                    onDecline = { viewModel.respondToApproval(false, state.latestAlert?.approvalId) },
                    onOpenChat = viewModel::openSession,
                )
                WearScreen.SETTINGS_CHANGELOG -> ChangelogScreen(
                    update = state.appUpdate,
                    onUpdateStatus = {
                        if (state.appUpdate.stage in setOf(UpdateStage.AVAILABLE, UpdateStage.DOWNLOADING, UpdateStage.READY))
                            viewModel.navigate(WearScreen.SETTINGS_UPDATES)
                        else viewModel.refreshUpdateStatus()
                    },
                    versionLabel = displayVersionLabel(BuildConfig.VERSION_NAME),
                    isPaired = state.isPaired && !state.demo,
                    browse = changelog,
                    isSwipeBackground = isBackground,
                    onOpenRelease = { release ->
                        changelog.selectedRelease = release.label
                        viewModel.navigate(WearScreen.SETTINGS_CHANGELOG_RELEASE)
                    },
                    onOpenFeedback = { viewModel.navigate(WearScreen.SETTINGS_FEEDBACK) },
                )
                WearScreen.SETTINGS_CHANGELOG_RELEASE -> ChangelogReleaseScreen(
                    update = state.appUpdate,
                    releaseLabel = changelog.selectedRelease,
                    isPaired = state.isPaired && !state.demo,
                    onBack = { viewModel.navigate(WearScreen.SETTINGS_CHANGELOG) },
                )
                WearScreen.SETTINGS, WearScreen.SETTINGS_APPEARANCE, WearScreen.SETTINGS_VOICE, WearScreen.SETTINGS_ALERTS,
                WearScreen.SETTINGS_DOT, WearScreen.SETTINGS_UPDATES, WearScreen.SETTINGS_FEEDBACK, WearScreen.SETTINGS_ABOUT -> SettingsScreen(
                    state = state,
                    page = screen,
                    onOpenPage = viewModel::navigate,
                    onEngine = viewModel::setTranscriptionEngine,
                    onApprovalMode = viewModel::setApprovalMode,
                    onCollapseUpdates = viewModel::setCollapseUpdates,
                    onPrivateTestUpdates = viewModel::setPrivateTestUpdates,
                    onPopSound = viewModel::setPopSoundEnabled,
                    onReadRepliesAloud = viewModel::setReadRepliesAloud,
                    onShowReadAloudVolumeButtons = viewModel::setShowReadAloudVolumeButtons,
                    onReadTurnUpdates = viewModel::setReadTurnUpdates,
                    onPolishDictation = viewModel::setPolishDictation,
                    onWatchCaptureEnabled = viewModel::setWatchCaptureEnabled,
                    onWatchCapturePrivacyMask = viewModel::setWatchCapturePrivacyMask,
                    onWatchCaptureFallbackThread = viewModel::setWatchCaptureDefaultThread,
                    feedbackNote = feedbackNoteDraft,
                    onFeedbackNoteChanged = ::setFeedbackNote,
                    feedbackAttachment = feedbackAttachment,
                    feedbackAttachmentScreen = feedbackAttachmentScreen,
                    onStartFeedbackCapture = {
                        feedbackCaptureArmed = true
                        val target = navigation.path.lastOrNull {
                            it != WearScreen.SETTINGS && it !in SettingsPages && it != WearScreen.PAIR
                        } ?: WearScreen.HOME
                        viewModel.navigate(target)
                    },
                    onRemoveFeedbackAttachment = {
                        feedbackAttachment?.cleanup()
                        setFeedbackCapture(null, null)
                    },
                    onPrepareFeedbackVoiceNote = viewModel::prepareCaptureVoiceNote,
                    onSaveFeedbackToMac = { media, screen, note ->
                        viewModel.uploadWatchCapture(media, null, screen, note, null,
                            io.github.sirbughunter.agenticwear.model.FollowUpAction.DEFAULT,
                            null, CaptureBundle(), {}, { _, _ -> }).map { Unit }
                    },
                    onSubmitPublicFeedback = { note, screen, masked, media -> viewModel.submitPublicFeedback(note, screen, masked, media) },
                    onUpdate = viewModel::onUpdateAction,
                    onDisconnect = viewModel::disconnect,
                )
            }
        }

        val animated: @Composable () -> Unit = {
            AnimatedContent(
                targetState = navigation,
                contentKey = { it.screen },
                transitionSpec = {
                    if (targetState.fromSwipe || motionPaused) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else if (chipHero != null && setOf(initialState.screen, targetState.screen) == setOf(WearScreen.HOME, WearScreen.CHAT)) {
                        // The chat grows out of the chip (its own clip animates); folding back, it stays on top while Home fades in.
                        if (targetState.screen == WearScreen.CHAT) EnterTransition.None togetherWith fadeOut(tween(260, delayMillis = 140))
                        else (fadeIn(tween(260)) togetherWith ExitTransition.None).apply { targetContentZIndex = -1f }
                    } else if (chipHero?.fromRow == true && initialState.screen == WearScreen.SESSIONS && targetState.screen == WearScreen.CHAT) {
                        // The chat grows out of the tapped row (its own clip animates) while the list recedes behind it.
                        EnterTransition.None togetherWith
                            (fadeOut(tween(360, easing = AwEase)) + scaleOut(tween(360, easing = AwEase), targetScale = .92f))
                    } else if (initialState.screen == WearScreen.CHAT && targetState.screen == WearScreen.SESSIONS && targetState.backwards) {
                        // Back to the list: the chat slides off to the right and the list comes forward again beneath it.
                        ((fadeIn(tween(360, easing = AwEase)) + scaleIn(tween(360, easing = AwEase), initialScale = .92f)) togetherWith
                            (slideOutHorizontally(tween(320, easing = AwEase)) { it * 6 / 10 } +
                                scaleOut(tween(320, easing = AwEase), targetScale = .96f) + fadeOut(tween(320, easing = AwEase))))
                            .apply { targetContentZIndex = -1f }
                    } else {
                        // Shared Z-axis: the new screen grows in from behind while the old one recedes.
                        val forward = !targetState.backwards
                        val distance = if (forward) 1 else -1
                        val enterSpec = tween<Float>(Aw.MotionDuration, easing = AwEase)
                        (fadeIn(enterSpec) +
                            scaleIn(enterSpec, initialScale = if (forward) .92f else 1.06f, transformOrigin = TransformOrigin.Center) +
                            slideInHorizontally(tween(Aw.MotionDuration, easing = AwEase)) { it / 12 * distance }) togetherWith
                            (fadeOut(tween(220, easing = AwEase)) +
                                scaleOut(tween(Aw.MotionDuration, easing = AwEase), targetScale = if (forward) 1.06f else .92f, transformOrigin = TransformOrigin.Center))
                    }
                },
                label = "screen",
            ) { destination ->
                val screen = destination.screen
                // Opened from (or returning to) Home's chip, or opened from a chat row: the chat grows out of it.
                val growFrom = chipHero?.takeIf { screen == WearScreen.CHAT }
                val growth = if (growFrom != null) transition.animateFloat({ tween(Aw.MotionDuration + 80, easing = AwEase) }, label = "chat growth") {
                    if (it == EnterExitState.Visible) 1f else 0f
                } else null
                val active = LocalScreenIsActive.current && screen == state.screen
                val frame = Modifier.fillMaxSize().hierarchicalFocusGroup(active)
                Box(if (growth != null && growFrom != null) frame.growFromChip(growFrom, round) { growth.value } else frame) {
                // Grown from a row, the chat's title and messages settle in one after another once it fills the screen.
                CompositionLocalProvider(LocalScreenIsActive provides active, LocalChatEntrance provides (growFrom?.fromRow == true)) {
                if (screen == WearScreen.HOME || screen == WearScreen.PAIR) screenContent(screen, false)
                else AwSwipeScreen(
                    onDismissed = {
                        // An outgoing swipe box must never dismiss the newly opened screen.
                        if (screen == state.screen && screen == navigation.screen) {
                            pendingSwipeFrom = screen
                            if (screen == WearScreen.TRANSCRIPT) {
                                viewModel.leaveDraftBySwipe().also { if (!it) pendingSwipeFrom = null }
                            } else if (screen == WearScreen.SETTINGS_FEEDBACK && feedbackUnsent) {
                                // A swipe must never silently drop feedback someone may not be able to reproduce.
                                pendingSwipeFrom = null
                                feedbackLeavePrompt = true
                                false
                            } else {
                                goBack(destination)
                                true
                            }
                        } else true
                    },
                    userSwipeEnabled = screen == state.screen && !voiceActive &&
                        (screen != WearScreen.TRANSCRIPT || canSwipeBackFromDraft(state)) &&
                        (screen != WearScreen.CHAT || activityNavigation.target == null),
                ) { isBackground ->
                    val backScreen = if (screen == WearScreen.TRANSCRIPT) draftSwipeDestination(state) else destination.parent
                    if (isBackground) Box(Modifier.fillMaxSize().background(Aw.Bg)) { screenContent(backScreen, true) }
                    else screenContent(screen, false)
                }
                }
                }
            }
        }

        animated()

        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(state.draftLeaveConfirmation) { if (state.draftLeaveConfirmation != null) keyboard?.hide() }
        AwDialog(visible = state.screen == WearScreen.TRANSCRIPT && state.draftLeaveConfirmation != null,
            onDismiss = viewModel::cancelDraftLeaveConfirmation) {
            AwScrollColumn(topPadding = 32.dp, bottomPadding = 76.dp) {
                val question = draftLeaveQuestion(state.draftLeaveConfirmation?.isNew == true)
                AwScreenTitle(question.title)
                Text(question.detail, style = AwType.Caption, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                AwPillButton(question.discard, onClick = { viewModel.resolveDraftLeaveConfirmation(false) },
                    modifier = Modifier.fillMaxWidth())
            }
            AwEdgeButton("Keep draft", onClick = { viewModel.resolveDraftLeaveConfirmation(true) })
        }

        LaunchedEffect(feedbackLeavePrompt) { if (feedbackLeavePrompt) keyboard?.hide() }
        AwDialog(visible = state.screen == WearScreen.SETTINGS_FEEDBACK && feedbackLeavePrompt,
            onDismiss = { feedbackLeavePrompt = false }) {
            AwScrollColumn(topPadding = 32.dp, bottomPadding = 76.dp) {
                AwScreenTitle("Save this feedback?")
                Text("A saved draft waits in Settings → Leave feedback until you post or discard it.",
                    style = AwType.Caption, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                AwPillButton("Discard feedback", destructive = true, modifier = Modifier.fillMaxWidth(), onClick = {
                    feedbackLeavePrompt = false
                    feedbackAttachment?.cleanup()
                    setFeedbackCapture(null, null)
                    setFeedbackNote("")
                    viewModel.navigate(navigation.parent)
                })
            }
            AwEdgeButton("Save draft", onClick = {
                feedbackLeavePrompt = false
                viewModel.navigate(navigation.parent)
            })
        }

        val toastError = state.error?.takeIf {
            state.screen !in setOf(WearScreen.PAIR, WearScreen.CHAT, WearScreen.TRANSCRIPT, WearScreen.HOME) && !voiceActive
        }
        // Keeps the last message while it fades out.
        val lastToast = remember { arrayOfNulls<String>(1) }
        if (toastError != null) lastToast[0] = toastError
        AnimatedVisibility(
            visible = toastError != null,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (state.screen == WearScreen.ALERT) 64.dp else 18.dp),
            enter = fadeIn(tween(220)) + slideInVertically(tween(300, easing = AwEase)) { it / 2 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(220)) { it / 3 },
        ) {
            lastToast[0]?.let { error -> Box(Modifier.maskCaptureContent()) { ErrorToast(error, initiallyOpen = state.showErrorDetails) } }
        }

        AnimatedVisibility(
            visible = voiceActive && state.voiceLoop == VoiceLoopPhase.IDLE,
            enter = fadeIn(tween(220)) + scaleIn(tween(320, easing = AwEase), initialScale = 1.04f),
            exit = fadeOut(tween(180)) + scaleOut(tween(180), targetScale = 1.02f),
        ) {
            val revising = remember(state.recording) { preferences.revisionBase != null }
            DictationScreen(
                recording = state.recording,
                transcribing = state.transcribing,
                level = state.voiceMeter,
                transcriptionElapsedMillis = state.transcriptionElapsedMillis,
                lead = when {
                    revising -> "Edit draft by voice"
                    state.selectedSession == null || state.submitDraftAsNewSession -> "Dictate a new chat"
                    else -> "Dictate to"
                },
                target = if (revising || state.submitDraftAsNewSession) "" else state.selectedSession?.title.orEmpty(),
                engine = state.transcriptionEngine,
                onFinish = onPushToTalk,
                onCancel = viewModel::cancelVoiceRequest,
            )
        }

        AnimatedVisibility(
            visible = state.voiceLoop != VoiceLoopPhase.IDLE,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(180)),
        ) {
            VoiceLoopScreen(
                phase = state.voiceLoop,
                title = state.selectedSession?.title.orEmpty(),
                level = state.voiceLevel,
                palette = orbPalette,
                onFinishListening = viewModel::endPushToTalk,
                onInterruptSpeaking = viewModel::interruptVoiceLoop,
                onStop = viewModel::stopVoiceLoop,
            )
        }

        AnimatedVisibility(
            visible = state.showInstallPermissionPrompt,
            enter = fadeIn(tween(200)) + scaleIn(tween(260, easing = AwEase), initialScale = 1.04f),
            exit = fadeOut(tween(160)),
        ) {
            InstallPermissionPrompt(
                onContinue = viewModel::continueInstallAfterWarning,
                onDismiss = viewModel::dismissInstallPermissionPrompt,
            )
        }

        if (state.screen != WearScreen.PAIR) LiveCallPill(
            live = live,
            onClick = { context.openLiveCall(autoConnect = false) },
            working = clockWorking && activityNavigation.target == null && !voiceActive,
            clockSteps = clockSteps,
            onOpenActivity = {
                val steps = selectedActivityChat?.activitySteps.orEmpty()
                activityNavigation.open(currentChatActivitySteps(clockMessages, steps), wholeTurn = true,
                    turnId = currentChatActivityTurn(clockMessages, steps))
            },
        )
        // Over every screen, also while you dictate. Private builds always show it (troubleshooting).
        if (((state.isPaired && state.watchCaptureEnabled) || feedbackCaptureArmed) &&
            state.screen != WearScreen.PAIR
        ) {
            WatchCaptureOverlay(
                state = state,
                onDotAngleChanged = viewModel::setWatchCaptureDotAngle,
                onPrepareVoiceNote = viewModel::prepareCaptureVoiceNote,
                onUploadCapture = viewModel::uploadWatchCapture,
                privacyMaskEnabled = state.watchCapturePrivacyMask,
                onPrivacyMaskActiveChanged = { privacyMaskOverlayActive = it },
                feedbackCaptureMode = feedbackCaptureArmed,
                onCancelFeedbackCapture = {
                    feedbackCaptureArmed = false
                    viewModel.navigate(WearScreen.SETTINGS_FEEDBACK)
                },
                onFeedbackCaptureReady = { media, screenLabel ->
                    setFeedbackCapture(media, screenLabel)
                    feedbackCaptureArmed = false
                    viewModel.navigate(WearScreen.SETTINGS_FEEDBACK)
                },
                onSubmitFeedback = viewModel::submitPublicFeedback,
            )
        }
    } }
}

/** Turn-based voice conversation (Dot and cloud chats): orb, state label and a clear Stop. */
@Composable
private fun VoiceLoopScreen(
    phase: VoiceLoopPhase,
    title: String,
    level: Float,
    palette: OrbPalette,
    onFinishListening: () -> Unit,
    onInterruptSpeaking: () -> Unit,
    onStop: () -> Unit,
) {
    BackHandler(onBack = onStop)
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        Column(
            Modifier.fillMaxSize().padding(top = 26.dp, bottom = 60.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (LocalPrivacyMask.current && title.isNotBlank()) {
                MaskedTextBlock(title, singleLine = true, lineHeight = 9.dp, centered = true, modifier = Modifier.padding(horizontal = 28.dp))
            } else {
                Text(title, style = AwType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 24.dp))
            }
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.size(104.dp).clip(CircleShape)
                    .clickable(enabled = phase == VoiceLoopPhase.LISTENING || phase == VoiceLoopPhase.SPEAKING, role = Role.Button) {
                        if (phase == VoiceLoopPhase.SPEAKING) onInterruptSpeaking() else onFinishListening()
                    }
                    .semantics { contentDescription = when (phase) {
                        VoiceLoopPhase.LISTENING -> "Finish speaking"
                        VoiceLoopPhase.SPEAKING -> "Interrupt reply"
                        else -> voiceLoopLabel(phase)
                    } },
            ) {
                CloudOrb(
                    palette = palette,
                    mode = when (phase) {
                        VoiceLoopPhase.STARTING -> OrbMode.Connecting
                        VoiceLoopPhase.LISTENING -> OrbMode.Listening
                        VoiceLoopPhase.SPEAKING -> OrbMode.Speaking
                        VoiceLoopPhase.IDLE -> OrbMode.Idle
                        else -> OrbMode.Thinking
                    },
                    userLevel = if (phase == VoiceLoopPhase.LISTENING) level else 0f,
                    agentLevel = 0f,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Spacer(Modifier.height(8.dp))
            if (phase == VoiceLoopPhase.STARTING) {
                ShimmerText(voiceLoopLabel(phase), fontSize = 12.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            } else Text(
                voiceLoopLabel(phase),
                style = AwType.Label,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (phase == VoiceLoopPhase.LISTENING) Text("Tap the orb when done", style = AwType.Micro)
            if (phase == VoiceLoopPhase.SPEAKING) Text("Tap the orb to interrupt", style = AwType.Micro)
        }
        AwEdgeButton("Stop", onClick = onStop, primary = false)
    }
}

/** While a live call runs, a pill replaces the time so returning to it is one tap away. */
@Composable
private fun BoxScope.LiveCallPill(live: LiveVoiceState, onClick: () -> Unit, working: Boolean = false, onOpenActivity: () -> Unit = {},
    clockSteps: Int? = null) {
    // The time and the call pill cross-fade when a call starts or ends.
    AnimatedContent(
        targetState = live.callActive(),
        modifier = Modifier.matchParentSize(),
        transitionSpec = { fadeIn(tween(280, delayMillis = 60)) togetherWith fadeOut(tween(180)) },
        label = "time or call",
    ) { active -> Box(Modifier.fillMaxSize()) { LiveCallPillBody(live, active, onClick, working, onOpenActivity, clockSteps) } }
}

@Composable
private fun BoxScope.LiveCallPillBody(live: LiveVoiceState, active: Boolean, onClick: () -> Unit, working: Boolean, onOpenActivity: () -> Unit,
    clockSteps: Int?) {
    if (!active) {
        val motion = !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
        // The label fades in and out with the work only; a new step changes just the number.
        val clockLabel = clockSteps?.let { if (it > 0) "Steps $it" else "Steps" } ?: "Working"
        AnimatedContent(targetState = working, modifier = Modifier.matchParentSize(), label = "chat clock",
            transitionSpec = {
                if (motion) fadeIn(tween(220, delayMillis = 70)) togetherWith fadeOut(tween(170))
                else EnterTransition.None togetherWith ExitTransition.None
            }) { showWorking -> AwTimeText(working = showWorking, label = clockLabel) }
        if (working) Box(Modifier.align(Alignment.TopCenter).width(108.dp).height(30.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                role = Role.Button, onClickLabel = if (clockSteps == null) "Open activity details" else "Open steps", onClick = onOpenActivity)
            .semantics { contentDescription = when (clockSteps) {
                null -> "Working. Open activity details"
                0 -> "Agent working, no steps yet. Open steps"
                1 -> "Agent working, 1 step. Open steps"
                else -> "Agent working, $clockSteps steps. Open steps"
            } })
        return
    }
    val reconnecting = live.phase == "reconnecting"
    val tint = if (reconnecting) Aw.Attention else Aw.ReadyText
    // 48 dp touch target around the 22 dp visual pill, pulled up so the pill keeps its place.
    val callPress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        Modifier
            .align(Alignment.TopCenter)
            .padding(top = 6.dp)
            .offset(y = (-13).dp)
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(interactionSource = callPress, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Return to live call" },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 22.dp)
                .pressScale(callPress, 0.95f, Aw.PillShape)
                .clip(Aw.PillShape)
                .background(tint.copy(alpha = .16f))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            StatusIndicator(if (reconnecting) StatusKind.Attention else StatusKind.Live)
            Text(if (reconnecting) "Reconnecting" else "Live call", color = tint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

internal fun SessionStatus.kind(): StatusKind = when (this) {
    SessionStatus.ACTIVE -> StatusKind.Working
    SessionStatus.IDLE, SessionStatus.NOT_LOADED -> StatusKind.Ready
    SessionStatus.ERROR -> StatusKind.Error
}

/** A Dot is green unless its bridge reports the voice channel as not ready; other chats follow their status. */
private fun AgentSession.dotVoiceOffline(): Boolean =
    source == "dot" && status != SessionStatus.ACTIVE && status != SessionStatus.ERROR && voiceReady == false

internal fun AgentSession.indicatorKind(): StatusKind = when {
    openFailed -> StatusKind.Error
    dotVoiceOffline() || status == SessionStatus.NOT_LOADED -> StatusKind.Idle
    else -> status.kind()
}

internal fun AgentSession.statusLabel(): String = when {
    openFailed -> "Couldn't open"
    dotVoiceOffline() -> "Voice offline"
    else -> status.label
}

internal val SessionStatus.label: String
    get() = when (this) {
        SessionStatus.ACTIVE -> "Working"
        SessionStatus.IDLE -> "Ready"
        SessionStatus.NOT_LOADED -> "Available"
        SessionStatus.ERROR -> "Needs attention"
    }

internal val SessionStatus.textColor
    get() = when (this) {
        SessionStatus.ACTIVE -> Aw.Working
        SessionStatus.ERROR -> Aw.ErrorText
        else -> Aw.TextSecondary
    }

// ─────────────────────────────── Home ───────────────────────────────

@Composable
private fun HomeScreen(
    state: WearUiState,
    live: LiveVoiceState,
    palette: OrbPalette,
    onTalk: () -> Unit,
    onDictate: () -> Unit,
    onOpenTarget: () -> Unit,
    onChats: () -> Unit,
    onActivity: () -> Unit,
    onUpdate: () -> Unit,
    onDismissError: (String) -> Unit,
    onAcknowledgeUnconfirmed: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val callActive = live.callActive()
    val session = state.selectedSession
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = maxWidth
        val h = maxHeight
        val slot = homeFigureSlot(w, h)
        val orbSize = slot.size
        val orbCenterY = slot.centerY
        // On small screens the fixed-height pills under the orb would run into the edge button; lift them just enough.
        val edgeTop = h - 3.dp - awEdgeButtonHeight()
        val labelTop = minOf(orbCenterY + orbSize * .43f + 7.dp, edgeTop - if (LocalConfiguration.current.isScreenRound) 30.dp else homeLabelGap)
        // Target chat chip.
        val chipInteractions = remember { MutableInteractionSource() }
        // The live-call pill occupies 6-28 dp from the top; the chip steps below it while a call runs.
        val chipTop by animateDpAsState(if (callActive) maxOf(awHeaderTop(h), 32.dp) else awHeaderTop(h), tween(220, easing = AwEase), label = "chip top")
        // 48 dp touch area (outer box) around the 30 dp visual chip; bounds are reported from the visual pill.
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .offset { androidx.compose.ui.unit.IntOffset(0, (chipTop - 9.dp).roundToPx()) }
                .widthIn(max = w * 0.68f)
                .heightIn(min = 48.dp)
                .clickable(interactionSource = chipInteractions, indication = null, role = Role.Button, onClick = onOpenTarget)
                .semantics(mergeDescendants = true) {
                    contentDescription = session?.let { "Open ${it.title}, ${it.status.label}" } ?: "Choose a chat"
                },
            contentAlignment = Alignment.Center,
        ) {
        Row(
            Modifier
                .heightIn(min = 30.dp)
                .pressScale(chipInteractions, shape = Aw.PillShape)
                .reportChipBounds(LocalChipBounds.current)
                .clip(Aw.PillShape)
                .background(Aw.Surface)
                .border(1.dp, Aw.Line, Aw.PillShape)
                .padding(start = 10.dp, end = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // The status under the orb signals work; keep the chat title readable and free of redundant shimmer.
            val working = session?.indicatorKind() == StatusKind.Working
            // The chip's indicator returns when its chat stops working; a chat that just finished draws its Ready check.
            val wasWorking = remember(session?.id) { booleanArrayOf(working) }
            val justFinished = remember(session?.id, working) { (wasWorking[0] && !working).also { wasWorking[0] = working } }
            if (session != null && !working) StatusIndicator(session.indicatorKind(), drawIn = justFinished)
            ChipTitle(session?.title ?: "Choose a chat", modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(14.dp))
        }
        }

        // The orb: tap to talk live. During a call it mirrors the call.
        // A T3 Code chat has no calls: its agent's mark stands in for the orb, and a tap opens the chat.
        // A call running on another chat is not mirrored here either; see [homeTap].
        val tap = homeTap(session?.source, session?.id ?: state.selectedThreadId, callActive, live.taskId)
        val callHere = tap == HomeTap.RETURN_TO_CALL
        io.github.sirbughunter.agenticwear.live.ObserveLiveLevelSurface("home_orb", needed = callHere && !LocalMotionPaused.current)
        val orbInteractions = remember { MutableInteractionSource() }
        Box(
            Modifier
                .offset(x = (w - orbSize) / 2, y = orbCenterY - orbSize / 2)
                .size(orbSize)
                .pressScale(orbInteractions, 0.95f, CircleShape)
                .clickable(
                    interactionSource = orbInteractions,
                    indication = null,
                    enabled = state.isPaired,
                    role = Role.Button,
                ) {
                    if (tap == HomeTap.OPEN_CHAT) onOpenTarget() else {
                        haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                        onTalk()
                    }
                }
                .semantics {
                    contentDescription = when (tap) {
                        HomeTap.RETURN_TO_CALL -> "Return to live call"
                        HomeTap.OPEN_CHAT -> "Open ${session?.title.orEmpty()}"
                        HomeTap.CALL -> "Talk live with ${session?.title ?: "Codex"}"
                    }
                },
        ) {
            val context = LocalContext.current
            val prefs = remember { AppPreferences(context) }
            val homeMode = if (callHere) live.orbMode() else if (session?.status == SessionStatus.ACTIVE) OrbMode.Thinking else OrbMode.Idle
            val isDot = session?.source == "dot" || session?.id?.startsWith("dot:") == true
            // The selected Dot sits on the first page itself; the orb is for other chats (or by choice).
            if (session?.source == "t3" && !callHere) {
                val mark = thinkingMarkFor(session, state.sentT3Switch)
                if (mark != null) ProviderMarkFigure(mark, working = session?.status == SessionStatus.ACTIVE, Modifier.fillMaxSize(.66f).align(Alignment.Center))
                // No maker's mark (a Codex chat in T3 Code): the T3 Code glyph on a quiet disc.
                else Box(
                    Modifier.fillMaxSize(.82f).align(Alignment.Center).clip(CircleShape).background(Aw.Surface).border(1.dp, Aw.Line, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.Terminal, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.fillMaxSize(.44f)) }
            } else if (isDot && prefs.dotCallVisual != "Orb") {
                DotFigure(
                    DotAvatar.fromLabel(prefs.dotAvatar),
                    homeMode.toDotMood(),
                    Modifier.fillMaxSize(.86f).align(Alignment.Center),
                    userLevel = if (callHere && !live.muted) live.inputLevel else 0f,
                    agentLevel = if (callHere) live.outputLevel else 0f,
                )
            } else CloudOrb(
                palette = palette,
                mode = homeMode,
                userLevel = if (callHere && !live.muted) live.inputLevel else 0f,
                agentLevel = if (callHere) live.outputLevel else 0f,
                // Drawn a little smaller than its tap area, which stays generous.
                modifier = Modifier.fillMaxSize(.82f).align(Alignment.Center),
            )
            // The Talk glyph marks a figure that starts a call; it stays readable when a pill replaces the label.
            if (tap == HomeTap.CALL && state.isPaired) Box(
                Modifier.align(Alignment.BottomEnd).offset(x = -orbSize * .09f, y = -orbSize * .09f).size(22.dp)
                    .clip(CircleShape).background(Aw.SurfaceHigh).border(1.dp, Aw.Line, CircleShape),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(13.dp)) }
        }

        // Side actions.
        val sideSize = 40.dp
        // Square screens: keep the circles off the edge (round: they follow the bezel).
        val sideX = if (LocalConfiguration.current.isScreenRound) w * 0.135f else maxOf(w * 0.135f, 34.dp)
        AwCircleButton(
            Icons.AutoMirrored.Rounded.FormatListBulleted, "Chats", onChats,
            modifier = Modifier.offset(x = sideX - 24.dp, y = orbCenterY - 24.dp),
            size = sideSize,
        )
        AwCircleButton(
            Icons.Rounded.NotificationsNone,
            if (state.latestAlert != null) "Activity, new event" else if (updateStepLabel(state.appUpdate) != null) "Activity, app update" else "Activity", onActivity,
            modifier = Modifier.offset(x = w - sideX - 24.dp, y = orbCenterY - 24.dp),
            size = sideSize,
            badge = when (state.latestAlert?.kind) {
                // No unseen event: a found update keeps the bell marked, so it stays visible when the label slot is taken.
                null -> if (updateStepLabel(state.appUpdate) != null) Aw.Ready else null
                io.github.sirbughunter.agenticwear.model.AlertKind.COMPLETE -> Aw.Ready
                io.github.sirbughunter.agenticwear.model.AlertKind.PERMISSION -> Aw.Attention
                io.github.sirbughunter.agenticwear.model.AlertKind.ERROR -> Aw.Error
                io.github.sirbughunter.agenticwear.model.AlertKind.QUESTION -> Aw.Attention
            },
        )

        // Label or update status under the orb.
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = labelTop),
        ) {
            // One slot under the orb; whatever replaces the label cross-fades in instead of popping.
            val slot = homeLabelKind(state, tap)
            AnimatedContent(
                targetState = slot,
                transitionSpec = { (fadeIn(tween(260, delayMillis = 60)) + scaleIn(tween(320, easing = AwEase), initialScale = .94f)) togetherWith fadeOut(tween(160)) },
                contentAlignment = Alignment.TopCenter,
                label = "home label",
            ) { shown ->
                when (shown) {
                    HomeLabelKind.ERROR -> state.error?.let { error -> HomeErrorPill(error, state.showErrorDetails) { onDismissError(error) } }
                    HomeLabelKind.UPDATE -> HomeUpdatePill(state.appUpdate, onUpdate)
                    HomeLabelKind.SENDING -> ShimmerText("Sending…", fontSize = 12.sp)
                    HomeLabelKind.CALL -> Text("Tap the orb to return", style = AwType.Label)
                    HomeLabelKind.DELIVERY_UNCONFIRMED -> HomeErrorPill(
                        "Delivery unconfirmed. A message may already have been sent. Check the chat before sending it again.",
                        false, compactLabel = "Delivery unconfirmed", onDismiss = onAcknowledgeUnconfirmed)
                    HomeLabelKind.TALK -> HomeStatusLine(session, "Tap to talk live")
                    HomeLabelKind.OPEN -> HomeStatusLine(session, "Tap to open chat")
                }
            }
        }

        AwEdgeButton(
            label = "Dictate",
            icon = Icons.Rounded.Mic,
            primary = false,
            tonal = true,
            enabled = state.isPaired && (!state.pending || state.openingChatThreadId != null),
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                onDictate()
            },
        )
    }
}

/** Under the orb: the selected chat's live state while it works or waits for you, otherwise the tap hint. */
@Composable
private fun HomeStatusLine(session: io.github.sirbughunter.agenticwear.model.AgentSession?, hint: String) {
    val waiting = session != null && (session.needsApproval() || session.needsAnswer() || session.needsDesktopSecret())
    val working = session?.indicatorKind() == StatusKind.Working
    when {
        waiting -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            StatusIndicator(StatusKind.Approval)
            Text("Needs you", style = AwType.Label.copy(color = Aw.Attention))
        }
        working -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            StatusIndicator(StatusKind.Working)
            ShimmerText(session!!.statusLabel(), fontSize = 12.sp)
        }
        else -> Text(hint, style = AwType.Label)
    }
}

@Composable
private fun HomeErrorPill(message: String, initiallyOpen: Boolean, compactLabel: String? = null, onDismiss: () -> Unit) {
    var open by rememberSaveable(message, initiallyOpen) { mutableStateOf(initiallyOpen) }
    val presentation = errorDetailPresentation(message)
    // Square screens have no bezel curve beside the pill, so it may run wider there.
    val config = LocalConfiguration.current
    val maxWidth = (config.screenWidthDp * if (config.isScreenRound) 0.62f else 0.8f).dp
    // 48 dp touch target around the 26 dp visual pill, pulled up so the pill keeps its place.
    val errorPress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        Modifier
            .offset(y = (-11).dp)
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(interactionSource = errorPress, indication = null, role = Role.Button) { open = true }
            .semantics { contentDescription = presentation.contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 26.dp)
                .widthIn(max = maxWidth)
                .pressScale(errorPress, 0.95f, Aw.PillShape)
                .errorSurface(Aw.PillShape)
                .padding(start = 4.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            ErrorGlyph(18.dp)
            Text(compactLabel ?: presentation.compactLabel, color = Aw.ErrorSoft, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (open) ErrorDetailDialog(title = "Error details", message = presentation.fullText, onDismiss = { open = false; onDismiss() })
}

@Composable
private fun HomeUpdatePill(update: UpdateUiState, onClick: () -> Unit) {
    val label = updateStepLabel(update) ?: "Update"
    val actionable = update.stage == UpdateStage.AVAILABLE || update.stage == UpdateStage.READY
    val updatePress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        Modifier
            .offset(y = (-11).dp)
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(interactionSource = updatePress, indication = null, enabled = actionable, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 26.dp)
                .pressScale(updatePress, 0.95f, Aw.PillShape)
                .clip(Aw.PillShape)
                .background(Aw.Ready.copy(alpha = .14f))
                .padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(if (update.stage == UpdateStage.READY) Icons.Rounded.Check else Icons.Rounded.Download, null, tint = Aw.ReadyText, modifier = Modifier.size(13.dp))
            Text(label, color = Aw.ReadyText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

// ─────────────────────────────── Dictation ───────────────────────────────

/** What the dictation screen says while it waits for the text. */
private enum class WaitLabel(val title: String, val caption: String? = null) {
    TRANSCRIBING("Transcribing"),
    EDITING("Editing text"),
    PREPARING("Preparing the edit model", "Normal after a break"),
}

@Composable
internal fun DictationScreen(
    recording: Boolean,
    transcribing: Boolean,
    level: Float,
    transcriptionElapsedMillis: Long?,
    lead: String,
    target: String,
    engine: TranscriptionEngine,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
) {
    BackHandler(onBack = onCancel)
    val haptics = LocalHapticFeedback.current
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(recording) {
        if (!recording) return@LaunchedEffect
        seconds = 0
        while (true) { delay(1000); seconds += 1 }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Aw.Bg)
            .pointerInput(onCancel) {
                // Tapping anywhere outside the controls cancels, as before.
                detectTapGestures { haptics.performHapticFeedback(HapticFeedbackType.Reject); onCancel() }
            },
    ) {
        val w = maxWidth
        val h = maxHeight
        Column(
            Modifier.align(Alignment.TopCenter).padding(top = h * 0.115f).padding(horizontal = w * 0.16f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(lead, style = AwType.Micro, textAlign = TextAlign.Center)
            if (target.isNotBlank()) {
                if (LocalPrivacyMask.current) MaskedTextBlock(target, singleLine = true, lineHeight = 9.dp, centered = true)
                else Text(target, style = AwType.Label.copy(color = Aw.Text, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val finishInteractions = remember { MutableInteractionSource() }
        DictationWaveform(
            level = level,
            transcribing = transcribing,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = h * 0.33f)
                .size(w * 0.51f, h * 0.25f)
                .clickable(interactionSource = finishInteractions, indication = null, enabled = recording, role = Role.Button) {
                    haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                    onFinish()
                }
                .semantics { contentDescription = if (recording) "Finish and transcribe" else "Transcribing" },
        )
        Box(Modifier.align(Alignment.TopCenter).padding(top = h * 0.61f).padding(horizontal = w * 0.1f)) {
            // Keep the last waiting label while the screen fades out, instead of flashing the recording timer.
            val lastWait = remember { arrayOf<WaitLabel?>(null) }
            if (recording) lastWait[0] = null
            // This scope recomposes on every elapsed tick, so a notice also ends on its own if its result never arrives.
            val editStage by EditModelStatus.stage.collectAsState()
            if (transcribing) {
                lastWait[0] = when (editStage?.takeIf { showsEditStage(it, android.os.SystemClock.elapsedRealtime()) }?.stage) {
                    EditStage.PREPARING -> WaitLabel.PREPARING
                    EditStage.EDITING -> WaitLabel.EDITING
                    null -> WaitLabel.TRANSCRIBING
                }
            }
            val wait = lastWait[0]
            if (wait != null && !recording) {
                val elapsed = transcriptionElapsedMillis?.let { " · ${formatTranscriptionElapsed(it)}" }.orEmpty()
                // "Transcribing" turns into "Editing text" (or "Preparing the edit model") with a short rise and crossfade.
                AnimatedContent(
                    targetState = wait,
                    transitionSpec = {
                        (fadeIn(tween(260, delayMillis = 80, easing = AwEase)) + slideInVertically(tween(320, easing = AwEase)) { it / 3 })
                            .togetherWith(fadeOut(tween(160)) + slideOutVertically(tween(200)) { -it / 3 })
                    },
                    contentAlignment = Alignment.TopCenter,
                    label = "dictation wait label",
                ) { label ->
                    Column(
                        Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite; contentDescription = label.title },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Tabular digits keep the centred label from shifting as the timer counts.
                        val steady = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
                        if (label.caption == null) Row(verticalAlignment = Alignment.CenterVertically) {
                            ShimmerText(label.title, fontSize = 12.sp)
                            Text(elapsed, style = AwType.Caption.merge(steady))
                        } else {
                            ShimmerText(label.title, fontSize = 12.sp)
                            Text(label.caption + elapsed, style = AwType.Caption.merge(steady), textAlign = TextAlign.Center)
                        }
                    }
                }
            } else {
                val engineName = when (engine) {
                    TranscriptionEngine.BRIDGE_PHONON -> "Phonon"
                    TranscriptionEngine.BRIDGE_BARK_CLEAN -> "Bark Clean"
                    TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO -> "Fluid Speech Pro"
                    TranscriptionEngine.DEVICE_SPEECH -> "Watch"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("%d:%02d".format(seconds / 60, seconds % 60), color = Aw.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                        style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
                    Text("  ·  $engineName", style = AwType.Caption)
                }
            }
        }
        // ✕ sits left of ✓ while recording (centres ±26 dp); when ✓ fades out, ✕ glides to the middle.
        val cancelX by animateDpAsState(if (recording) (-26).dp else 0.dp, tween(260, easing = AwEase), label = "cancel x")
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = h * 0.06f).size(100.dp, 48.dp), contentAlignment = Alignment.Center) {
            AwCircleButton(Icons.Rounded.Close, "Cancel dictation", onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.Reject); onCancel()
            }, modifier = Modifier.offset(x = cancelX), size = 42.dp, container = Aw.SurfaceHigh, bordered = false)
            AnimatedVisibility(
                visible = recording,
                modifier = Modifier.offset(x = 26.dp),
                enter = fadeIn(tween(200)) + scaleIn(tween(200), initialScale = .8f),
                exit = fadeOut(tween(200)) + scaleOut(tween(200), targetScale = .8f),
            ) {
                AwCircleButton(Icons.Rounded.Check, "Finish and transcribe", onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.GestureEnd); onFinish()
                }, size = 42.dp, container = Aw.Primary, content = Aw.OnPrimary, bordered = false)
            }
        }
    }
}

// ─────────────────────────────── Reply ───────────────────────────────

@Composable
private fun ReplyChoiceScreen(
    title: String,
    talkAvailable: Boolean = true,
    onTalk: () -> Unit,
    onDictate: () -> Unit,
    onType: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        // The choice row sits across the widest chord, so only the title takes the round inset.
        val narrow = LocalConfiguration.current.screenWidthDp < 210
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("Reply", style = AwType.Title)
            if (title.isNotBlank()) {
                if (LocalPrivacyMask.current) MaskedTextBlock(title, singleLine = true, lineHeight = 9.dp, centered = true, modifier = Modifier.padding(horizontal = roundHorizontalPadding() + 14.dp))
                else Text(title, style = AwType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = roundHorizontalPadding() + 14.dp))
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(if (narrow) 0.dp else 6.dp)) {
                if (talkAvailable) ReplyChoice("Talk", Icons.Rounded.GraphicEq, primary = true, onClick = onTalk)
                ReplyChoice("Dictate", Icons.Rounded.Mic, primary = !talkAvailable, onClick = onDictate)
                ReplyChoice("Type", Icons.Rounded.Keyboard, primary = false, onClick = onType)
            }
        }
    }
}

@Composable
private fun ReplyChoice(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, primary: Boolean, onClick: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    Column(
        Modifier
            .clip(Aw.CardShape)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (LocalConfiguration.current.screenWidthDp < 210) 2.dp else 4.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = "$label reply" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .pressScale(interactions, 0.92f, CircleShape)
                .clip(CircleShape)
                .background(if (primary) Aw.Primary else Aw.SurfaceRaised),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (primary) Aw.OnPrimary else Aw.Text, modifier = Modifier.size(21.dp))
        }
        Spacer(Modifier.height(5.dp))
        Text(label, style = AwType.Label.copy(color = Aw.Text))
    }
}

// ─────────────────────────────── Errors ───────────────────────────────

@Composable
private fun ErrorToast(message: String, initiallyOpen: Boolean, modifier: Modifier = Modifier) {
    var open by rememberSaveable(message, initiallyOpen) { mutableStateOf(initiallyOpen) }
    val presentation = errorDetailPresentation(message)
    Row(
        modifier
            .padding(horizontal = 36.dp)
            .errorSurface(Aw.PillShape)
            .clickable(role = Role.Button) { open = true }
            .padding(start = 5.dp, end = 10.dp, top = 5.dp, bottom = 5.dp)
            .semantics { contentDescription = presentation.contentDescription },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ErrorGlyph(18.dp)
        Text(presentation.fullText, color = Aw.ErrorSoft, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (open) ErrorDetailDialog(title = "Error details", message = presentation.fullText, onDismiss = { open = false })
}
