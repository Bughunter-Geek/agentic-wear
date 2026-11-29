package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.ui.text.withStyle
import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.outlined.VerifiedUser
import io.github.sirbughunter.agenticwear.model.ActivityIcon
import io.github.sirbughunter.agenticwear.model.ActivityStep
import io.github.sirbughunter.agenticwear.model.ActivityState
import io.github.sirbughunter.agenticwear.model.ActivityHeadline
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.wear.compose.foundation.LocalScreenIsActive
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.BrowserQueueItem
import io.github.sirbughunter.agenticwear.model.BrowserQueueState
import io.github.sirbughunter.agenticwear.model.SavedBrowserDraft
import io.github.sirbughunter.agenticwear.model.FeedbackRating
import io.github.sirbughunter.agenticwear.model.isAnsweredLocally
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.currentSubmission
import io.github.sirbughunter.agenticwear.model.visibleSubmissions
import io.github.sirbughunter.agenticwear.model.submittedChatMessages
import io.github.sirbughunter.agenticwear.model.submissionStatusLabel
import io.github.sirbughunter.agenticwear.model.hasNewerStoppedActivity
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.voice.ReadAloudScript
import io.github.sirbughunter.agenticwear.voice.ReadAloudSentence
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun ChatScreen(
    state: WearUiState,
    onReply: () -> Unit,
    onRetry: () -> Unit,
    onReviewFailed: () -> Unit = {},
    onReviewUnconfirmed: (String) -> Unit = {},
    onDismissSubmission: (String) -> Unit = {},
    onDismissNotice: () -> Unit = {},
    onReviewSavedDraft: (String) -> Unit = {},
    onReviewLocalDraft: (String) -> Unit = {},
    onReadAloud: (String, ReadAloudScript, Int) -> Unit = { _, _, _ -> },
    loadVideo: suspend (String, String, java.io.File) -> Unit = { _, _, _ -> error("Video unavailable") },
    loadImage: suspend (String, String, Boolean) -> ByteArray = { _, _, _ -> error("Image unavailable") },
    onToggleReadAloud: () -> Unit = {},
    onStopReadAloud: () -> Unit = {},
    readAloudPlayback: State<ReadAloudPlayback?> = remember { mutableStateOf(null) },
    readAloudControls: ReadAloudControls = ReadAloudControls(),
    onRateMessage: (ChatMessage, FeedbackRating) -> Unit,
    onPermissionResponse: (ChatMessage, Boolean, String?) -> Unit,
    palette: OrbPalette,
    onAnswerQuestion: (ChatMessage, String) -> Unit = { _, _ -> },
    onReplyToQuestion: (ChatMessage) -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    activityNavigation: ChatActivityNavigation = remember(state.selectedThreadId) { ChatActivityNavigation() },
    clockActivityVisible: Boolean = false,
) {
    val awaitingOpen = state.openingChatThreadId != null && state.openingChatThreadId == state.selectedThreadId
    val savedAtOpen = remember(state.selectedThreadId, awaitingOpen) {
        state.chat?.takeIf { awaitingOpen && it.threadId == state.selectedThreadId && it.hasReadyHistory }
    }
    var showSaved by remember(state.selectedThreadId, awaitingOpen) { mutableStateOf(false) }
    // Keep the chat list and its entrance alive while the correlated full history is in flight.
    val waitingForHistory = awaitingOpen && !showSaved && !chatOpeningFailed(state)
    var offerSaved by remember(state.selectedThreadId, awaitingOpen) { mutableStateOf(false) }
    LaunchedEffect(state.selectedThreadId, waitingForHistory, savedAtOpen != null) {
        if (waitingForHistory && savedAtOpen != null) {
            delay(5_000)
            offerSaved = true
        }
    }
    // The player sheet; reading itself starts in place, from the sentence that was held.
    var readAloudMessage by remember(state.selectedThreadId) { mutableStateOf<ChatMessage?>(null) }
    // The options of a message that is not confirmed or was not sent (tap its bubble).
    var heldOptions by remember(state.selectedThreadId) { mutableStateOf<io.github.sirbughunter.agenticwear.model.SubmittedTurn?>(null) }
    var selectedImage by remember(state.selectedThreadId) {
        mutableStateOf<io.github.sirbughunter.agenticwear.model.ChatImage?>(null)
    }
    val historyFocus = remember { FocusRequester() }
    val crown = LocalCrownFocus.current
    if (LocalScreenIsActive.current && state.screen == WearScreen.CHAT && readAloudMessage == null && selectedImage == null) {
        DisposableEffect(crown, historyFocus) {
            crown.chatHistory = historyFocus
            onDispose { if (crown.chatHistory === historyFocus) crown.chatHistory = null }
        }
    }
    val mediaThread = state.selectedThreadId
    if (mediaThread != null) selectedImage?.let { image ->
        if (LocalPrivacyMask.current) MaskedMediaPlaceholder()
        else if (image.video) ChatVideoViewer(mediaThread, image.id, loadVideo) { selectedImage = null }
        else WatchImageViewer(mediaThread, image, loadImage) { selectedImage = null }
    }
    val scope = rememberCoroutineScope()
    val initialDraft = remember { state.sendingDraft?.takeIf { state.selectedThreadId == null }?.requestId }
    val chat = when {
        waitingForHistory -> null
        awaitingOpen && showSaved -> savedAtOpen
        else -> state.chat
    }?.takeIf { it.threadId == state.selectedThreadId ||
        (state.selectedThreadId == null && state.sendingDraft == null && initialDraft == null) }
    val activity = chatStatusObservation(state)
    val chatStatus = activity?.status
    val submissions = if (waitingForHistory) emptyList() else chatSubmissions(state)
    val submission = currentSubmission(chat, submissions)
    val latestSend = submissions.lastOrNull()
    val draftKey = latestSend?.let { state.outgoingBubbleIds[it.requestId] ?: it.requestId }
    val awaitingRow = remember(state.selectedThreadId, draftKey) {
        booleanArrayOf(latestSend != null && latestSend.phase in setOf(SubmissionPhase.SENDING, SubmissionPhase.QUEUED))
    }
    val awaitingRequest = latestSend?.requestId?.takeIf { awaitingRow[0] }
    if (awaitingRequest != null && chat?.hasReadyHistory == true && chat.messages.any {
        it.role == ChatRole.USER && (it.watchRequestId == awaitingRequest || it.id == awaitingRequest || it.id == latestSend.nativeMessageId)
    }) SideEffect { awaitingRow[0] = false }
    val messages = remember(chat, submissions, awaitingRequest) {
        if (submissions.isEmpty()) chat?.messages.orEmpty() else submittedChatMessages(chat, submissions, awaitingRequest)
    }
    val outgoingKeys = remember(messages, submissions, state.outgoingBubbleIds) {
        io.github.sirbughunter.agenticwear.model.outgoingRowKeys(messages, submissions, state.outgoingBubbleIds)
    }
    // Desktop composer observations are separate from verified chat history and Watch outbox.
    val browserQueue = chat?.browserQueue.orEmpty()
    val localDrafts = if (waitingForHistory) emptyList() else state.parkedLocalDrafts.filter { it.selectedThreadId == state.selectedThreadId || it.submitAsNewSession }
    val savedBrowserDrafts = visibleBrowserDrafts(chat?.savedBrowserDrafts.orEmpty(), localDrafts, state.selectedThreadId, state.dismissedBrowserDrafts)
    var showSavedDrafts by rememberSaveable(state.selectedThreadId) { mutableStateOf(false) }
    val agents = chat?.agents.orEmpty()
    val work = chatWorkingPresentation(state, messages, submission, activity)
    val historyLoading = work.loading
    val hasPendingQuestion = work.questionPending
    val hasPendingPermission = work.permissionPending
    // Keep the Reply layout steady during a refresh. Once idle, a cached card cannot block a new message.
    val holdApprovalSpace = historyLoading || chatStatus == SessionStatus.ACTIVE
    val hasActionablePermission = messages.any {
        it.kind == ChatMessageKind.PERMISSION && (it.canControl || (holdApprovalSpace && it.lastOfferedControls == true)) &&
            !it.resolved && state.approvalMode == ApprovalMode.ALLOW_CONTROLS
    }
    val isDot = work.isDot
    val dotThinking = isDot && work.showWorking
    val agentThinking = work.showWorking
    val activitySteps = chat?.activitySteps.orEmpty()
    val activityTimeline = remember(messages, activitySteps, work.showWorking) {
        activityTimeline(messages, activitySteps, work.showWorking)
    }
    // A finished turn folds its progress (commentary and tool steps) into one Steps chip above its final reply.
    // Presentation only: folded messages stay in the list as empty rows, so positions, quotes and speech are unchanged.
    // A turn folds once its final reply exists (while it runs, its progress is commentary), so a new turn that has no
    // step yet never reopens the previous turn just because that turn owns the newest step.
    val turnFolds = remember(messages, activityTimeline) { finishedTurnFolds(messages, activityTimeline) }
    val openFolds = remember(state.selectedThreadId) { mutableStateMapOf<String, Boolean>() }
    val hasRunningSteps = activityTimeline.hasRunningSteps
    // A clipped refresh disables decision controls. Keep its previously visible waiting caption until a complete read.
    val lastQuestion = remember(state.selectedThreadId) { arrayOfNulls<ChatMessage>(1) }
    if (!historyLoading) SideEffect {
        lastQuestion[0] = messages.lastOrNull { it.needsAnswer && !it.isAnsweredLocally(state.answeredQuestionItems) }
    }
    val waitingLabel = work.waitingLabel ?: if (historyLoading && !waitingForHistory &&
        lastQuestion[0]?.isAnsweredLocally(state.answeredQuestionItems) == false) "Waiting for your reply" else null
    // With Steps beside the clock, the current turn's steps wait behind it and a Thinking bubble stands where the reply
    // will land, from the first moment of work to the reply.
    val stepsOnClock = clockActivityVisible && !isDot
    val showStandaloneActivity = (work.showActivity || waitingLabel != null) && (stepsOnClock || !hasRunningSteps &&
        (!clockActivityVisible || isDot || waitingLabel != null || work.compacting || chat?.activityHeadline != null))
    // The bubble sits where the reply will land: on the left, right under the newest message, above drafts and side rows.
    val thinkingBubble = showStandaloneActivity && stepsOnClock && waitingLabel == null
    val workingLabel = work.workingLabel
    // T3 chats report the provider and model they run on; every other chat keeps the orb.
    val thinkingMark = thinkingMarkFor(state.sessions.firstOrNull { it.id == state.selectedThreadId }, state.sentT3Switch)
    val submissionLabel = work.deliveryLabel
    val lastUser = messages.lastOrNull()?.takeIf { it.role == ChatRole.USER }
    val nativeDelivery = userDeliveryLabel(lastUser?.delivery)
    val compactReceipt = clockActivityVisible && !waitingForHistory && !hasPendingPermission &&
        lastUser != null && (submission == null || (submission.matches(lastUser) &&
            submission.phase in setOf(SubmissionPhase.SENDING, SubmissionPhase.QUEUED, SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING)))
    // The receipt follows the same bubble from the local echo through native queueing and steering.
    val receipt = when {
        !compactReceipt -> submissionLabel
        nativeDelivery != null -> nativeDelivery
        submission?.phase == SubmissionPhase.SENDING -> "Sending…"
        submissionLabel == null && submission?.phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING) -> "Sent"
        submission?.phase == SubmissionPhase.QUEUED -> "Queued"
        submissionLabel == "Sent · syncing reply" -> "Syncing reply"
        submissionLabel == "Sent · awaiting response" || (submissionLabel == null && work.showWorking && submission != null) -> "Sent"
        else -> submissionLabel
    }
    // "Sending…" and "Sent" need no words here: a spinner or check beside the newest bubble's last line.
    val sideReceipt = when {
        !compactReceipt -> null
        receipt == "Sending…" -> StatusKind.Working
        receipt == "Sent" -> StatusKind.Ready
        else -> null
    }

    val context = LocalContext.current
    val dotAvatar = remember { DotAvatar.fromLabel(AppPreferences(context).dotAvatar) }
    val dotName = (chat?.title ?: state.selectedSession?.title)?.takeIf { it.isNotBlank() && it.length <= 14 } ?: "Your dot"
    // A newly arrived Dot reply plays the response bounce for a moment.
    val lastAnswerId = messages.lastOrNull { it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER }?.id
    var dotResponding by remember { mutableStateOf(false) }
    val seenAnswer = remember(state.selectedThreadId) { arrayOfNulls<String>(1) }
    LaunchedEffect(state.selectedThreadId, lastAnswerId) {
        val first = seenAnswer[0] == null
        val changed = seenAnswer[0] != lastAnswerId
        seenAnswer[0] = lastAnswerId ?: ""
        if (isDot && !first && changed && lastAnswerId != null) {
            dotResponding = true
            delay(2600)
            dotResponding = false
        }
    }
    // Greets once when the chat opens; celebrates a reply that took over 20 s to a watch message.
    var dotGreeting by remember { mutableStateOf(false) }
    val greeted = remember { booleanArrayOf(false) }
    LaunchedEffect(isDot) {
        if (isDot && !greeted[0]) {
            greeted[0] = true
            dotGreeting = true
            delay(1800)
            dotGreeting = false
        }
    }
    var dotCelebrating by remember { mutableStateOf(false) }
    val submittedAt = remember(state.selectedThreadId) { longArrayOf(0L) }
    LaunchedEffect(submission != null) {
        if (submission != null && submittedAt[0] == 0L) submittedAt[0] = System.currentTimeMillis()
    }
    LaunchedEffect(state.selectedThreadId, lastAnswerId) {
        if (dotResponding && submittedAt[0] > 0L && System.currentTimeMillis() - submittedAt[0] > 20_000L) {
            submittedAt[0] = 0L
            dotCelebrating = true
            delay(2200)
            dotCelebrating = false
        } else if (dotResponding) submittedAt[0] = 0L
    }
    // A Dot whose chat has been quiet for over half an hour dozes off.
    val lastActiveMillis = state.selectedSession?.updatedAtMillis ?: 0L
    val dotSleeping = remember(lastActiveMillis, state.selectedThreadId) {
        lastActiveMillis > 0L && System.currentTimeMillis() - lastActiveMillis > 30 * 60_000L
    } && submission == null && !state.pending
    val dotMood = when {
        hasPendingPermission -> DotMood.NEEDS
        dotThinking -> dotActivity(messages)
        dotCelebrating -> DotMood.CELEBRATING
        dotResponding -> DotMood.RESPONDING
        dotGreeting -> DotMood.GREETING
        dotSleeping -> DotMood.SLEEPING
        else -> DotMood.IDLE
    }
    var dotExpression by remember { mutableStateOf<String?>(null) }
    val followRevision = ChatFollowRevision(messages, work.showActivity, state.error, state.sendNotice, submissionLabel, browserQueue, agents, savedBrowserDrafts, localDrafts, chat?.activitySteps)
    // Re-entering a chat must position its current content again.
    // Preparation clears sendingDraft before the host assigns a new thread. Keep the first send's scroll state.
    val assignedThread = remember(initialDraft) { arrayOfNulls<String>(1) }
    if (initialDraft != null && assignedThread[0] == null && state.selectedThreadId != null &&
        submissions.any { state.outgoingBubbleIds[it.requestId] == initialDraft }) assignedThread[0] = state.selectedThreadId
    val displayThreadId = if (initialDraft != null && state.selectedThreadId == assignedThread[0]) "new-chat-$initialDraft"
        else state.selectedThreadId ?: "new-chat"
    // The reader's intent, not post-layout geometry: only a user scroll can change it (or the jump button).
    val scrollIntent = remember(displayThreadId, waitingForHistory) { ChatScrollIntent() }
    val latestJump = remember(displayThreadId) { LatestChatJump() }
    val followLatest = scrollIntent.followLatest
    val userScrollObserver = remember(scrollIntent) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) scrollIntent.userInput(-available.y)
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(listState, scrollIntent) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) scrollIntent.settled(atLatest = !listState.canScrollForward)
        }
    }
    // Follow new content in its first measure only when the reader has not taken
    // control. Never cancel an active gesture or crown animation to follow a revision.
    val followState = remember { ChatFollowMemory() }
    if (followState.threadId != displayThreadId) {
        followState.threadId = displayThreadId
        followState.previous = null
        followState.positioned = false
        followState.settled = false
        followState.replyKey = null
    }
    val speakingId = state.speakingMessageId
    val speakingRaw = messages.firstOrNull { it.id == speakingId }
    val speakingAnsweredLocally = speakingRaw?.isAnsweredLocally(state.answeredQuestionItems) == true
    val speakingMessage = remember(speakingRaw, speakingAnsweredLocally) {
        speakingRaw?.let { if (speakingAnsweredLocally) it.copy(answered = true) else it }
    }
    val speakingDisplay = remember(speakingMessage?.id, speakingMessage?.text, speakingAnsweredLocally) {
        speakingMessage?.let { msg ->
            val body = questionMessageBody(msg)
            if (body.isBlank()) null
            else {
                val rendered = markdownToAnnotatedString(body)
                scriptFor(rendered) to rendered.length
            }
        }
    }
    val activeReading by remember(readAloudPlayback, speakingId, speakingDisplay) {
        derivedStateOf(structuralEqualityPolicy()) {
            readAloudPlayback.value?.takeIf { it.messageId == speakingId }?.let { pb ->
                val focusSentence = speakingDisplay?.let { (script, len) ->
                    resolveHighlightedSentence(pb, pb.messageId, script, len)
                } ?: pb.script.sentences.getOrNull(pb.progress.sentence)
                ReadingFocus(pb.messageId, pb.progress.sentence, focusSentence)
            }
        }
    }
    val readingFollow = remember(displayThreadId) { ReadAloudFollow() }
    var readingFocusEpoch by remember(displayThreadId) { mutableIntStateOf(0) }
    fun readFrom(id: String, script: ReadAloudScript, sentence: Int) {
        readingFocusEpoch++
        onReadAloud(id, script, sentence)
    }
    // A finger can take over a running automatic glide before its coroutine finishes cancelling.
    val fingerDragging by listState.interactionSource.collectIsDraggedAsState()
    val footerChanged = followState.previous?.let {
        it.agentThinking != followRevision.agentThinking || it.activitySteps != followRevision.activitySteps ||
            it.submissionStatus != followRevision.submissionStatus
    } == true
    val activityDetailsOpen = activityNavigation.target != null
    val skeletonShowing = historyLoading && messages.isEmpty() && !isChatHistoryEmpty(state)
    val skeletonWasShowing = remember(displayThreadId) { booleanArrayOf(false) }
    val historyArrived = skeletonWasShowing[0] && !skeletonShowing
    val shouldFollow = !activityDetailsOpen && !fingerDragging && activeReading == null && !latestJump.running && shouldFollowChatRevision(
        firstPosition = !followState.positioned || historyArrived,
        nearLatest = followLatest,
        previous = followState.previous,
        current = followRevision,
    ) && (historyArrived || followState.gliding || !listState.isScrollInProgress)
    val priorMessages = followState.previous?.messages
    // A final answer from the preceding turn can arrive above the message just sent and fold a tall
    // progress row. Compose normally anchors to the first visible row, which may now be empty.
    // If the outgoing bubble was in view, keep its place in this same measure before following new work.
    val outgoingAnchor = if (shouldFollow && priorMessages?.lastOrNull()?.role == ChatRole.USER &&
        priorMessages != messages && messages.lastOrNull()?.role == ChatRole.USER) {
        val key = outgoingKeys[messages.last().id]
        key?.let { outgoingKey -> listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == outgoingKey } }
    } else null
    if (!latestJump.running) followState.previous = followRevision
    // Opening a chat places it at its end at once. Content that arrives while the reader watches glides in,
    // so a new message is seen arriving instead of simply being there.
    val glideEnabled = !(LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled())
    // Grown out of a chat row, the chat's title and messages settle in one after another once it fills the screen.
    val grownFromRow = LocalChatEntrance.current && glideEnabled
    val entrance = remember { ChatReveal(grownFromRow, delayMillis = Aw.MotionDuration + 80, stepMillis = 50, offset = 6.dp) }
    LaunchedEffect(entrance) { entrance.run() }
    // Reveal the rows at the settled bottom when complete history replaces the skeleton.
    val departingSkeletonTop = remember(displayThreadId, skeletonShowing) {
        if (historyArrived) listState.layoutInfo.let { layout ->
            layout.visibleItemsInfo.firstOrNull { it.key == "empty" }?.let { it.offset - layout.viewportStartOffset }
        } else null
    }
    val arrival = remember(displayThreadId, skeletonShowing) {
        ChatReveal(departingSkeletonTop != null && messages.isNotEmpty() && glideEnabled,
            delayMillis = 160, stepMillis = 70, offset = (-4).dp)
    }
    skeletonWasShowing[0] = skeletonShowing
    LaunchedEffect(arrival) { arrival.run() }
    val replyStartInset = with(LocalDensity.current) { CHAT_REPLY_START_INSET.toPx() }
    val glideToLatest = shouldFollow && followState.positioned && !historyArrived && glideEnabled
    if (shouldFollow) {
        if (outgoingAnchor != null) {
            val index = 1 + (if (state.sendNotice != null) 1 else 0) + messages.lastIndex
            listState.requestScrollToItem(index, -outgoingAnchor.offset)
        } else if (!glideToLatest) {
            // The lazy list clamps to its final anchor during the new measure, including collapsed or expanded draft rows.
            listState.requestScrollToItem(Int.MAX_VALUE)
        }
        followState.positioned = true
    }
    // A reply is read from its first word: the glide never carries the start of the newest reply past the top.
    val newestReplyKey = messages.lastOrNull()?.takeIf { it.role == ChatRole.ASSISTANT }?.id
    // History that loads in while the chat opens belongs to the opening, which goes to the end; only a reply that
    // arrives afterwards is shown from its first line.
    val opening = !followState.settled
    if (!historyLoading && followState.positioned) followState.settled = true
    val keepStartOf = if (opening) null else newestReplyKey
    // A reply that is new since the last positioning lands on its first line even when finished progress folding
    // above it pushed that line up; a reply that only grows is followed forward only, never pulled back.
    val newReply = keepStartOf != null && keepStartOf != followState.replyKey
    if (shouldFollow) followState.replyKey = newestReplyKey
    LaunchedEffect(displayThreadId, followRevision, activeReading?.messageId, activityDetailsOpen) {
        if (glideToLatest) listState.glideToLatest(followState, keepStartOf, replyStartInset, newReply,
            settleFooter = footerChanged, canFollow = { scrollIntent.followLatest && activityNavigation.target == null })
    }

    val density = LocalDensity.current
    val readingTop = with(density) { 42.dp.toPx() } // AwLazyColumn's top fade/time region
    val readingBottom = with(density) { CHAT_PLAYER_CLEARANCE.toPx() } // Reply + pill + breathing room
    // The reader's scroll count when the current sentence was brought into view.
    val readingFocusInputs = remember(displayThreadId) { intArrayOf(0) }
    LaunchedEffect(displayThreadId, activeReading,
        readingFocusEpoch, readAloudMessage?.id, glideEnabled) {
        readingFocusInputs[0] = scrollIntent.inputs
        val reading = activeReading ?: return@LaunchedEffect
        if (readAloudMessage != null) return@LaunchedEffect
        val sentence = reading.sentence ?: return@LaunchedEffect
        val messageIndex = messages.indexOfFirst { it.id == reading.messageId }
        if (messageIndex >= 0) {
            // Error is a trailing row; only header and optional notice precede message rows.
            val row = 1 + (if (state.sendNotice != null) 1 else 0) + messageIndex
            readingFollow.focus(listState, reading.messageId, row, sentence, readingTop, readingBottom, animate = glideEnabled)
        }
    }
    // New or longer messages, a folding turn and the Thinking bubble all move the spoken sentence. Once the chat has
    // settled, bring it back, unless you have scrolled since it was last shown; a finger or crown always wins.
    LaunchedEffect(displayThreadId, messages, work.showActivity, activeReading?.messageId) {
        val reading = activeReading ?: return@LaunchedEffect
        val sentence = reading.sentence ?: return@LaunchedEffect
        val messageIndex = messages.indexOfFirst { it.id == reading.messageId }
        if (readAloudMessage != null || messageIndex < 0) return@LaunchedEffect
        val row = 1 + (if (state.sendNotice != null) 1 else 0) + messageIndex
        for (settle in longArrayOf(120L, 360L, 520L)) {
            delay(settle)
            if (scrollIntent.inputs != readingFocusInputs[0]) return@LaunchedEffect
            if (listState.isScrollInProgress) continue
            val hidden = listState.layoutInfo.visibleItemsInfo.none { it.index == row } ||
                readingFollow.isHidden(reading.messageId, sentence, readingTop, readingBottom) == true
            if (hidden) readingFollow.focus(listState, reading.messageId, row, sentence, readingTop, readingBottom, animate = glideEnabled)
        }
    }

    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        val replyClearance = awEdgeButtonHeight() + 5.dp
        val listBottom by animateDpAsState(if (activeReading != null) CHAT_PLAYER_CLEARANCE else if (hasActionablePermission) 40.dp else replyClearance,
            tween(if (glideEnabled) 320 else 0, easing = AwEase), label = "chat bottom")
        val markdownCache = remember(displayThreadId) { ChatMarkdownCache() }
        val chatBackdrop = rememberChatBackdrop()
        CompositionLocalProvider(LocalReadAloudFollow provides readingFollow, LocalChatMarkdownCache provides markdownCache) {
        AwLazyColumn(state = listState, focus = historyFocus, topPadding = 30.dp, bottomPadding = listBottom, spacing = 0.dp,
            contentAlpha = latestJump::opacity,
            modifier = Modifier.recordBackdrop(chatBackdrop).onGloballyPositioned { readingFollow.viewport = it }.nestedScroll(userScrollObserver).onPreRotaryScrollEvent {
                // Runs before the rotary animation starts; a simultaneous message update
                // must not cancel the first crown event while following was still enabled.
                scrollIntent.userInput(it.verticalScrollPixels)
                false
            }) {
            item(key = "header") {
                Column(Modifier.revealRow(listState, "header", entrance).fillMaxWidth().padding(bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (isDot) {
                        DotFigure(dotAvatar, dotMood, Modifier.padding(top = 6.dp, bottom = 4.dp).size(46.dp), onExpression = { dotExpression = it })
                    }
                    val headerTitle = chat?.title ?: state.selectedSession?.title ?: "Codex chat"
                    if (LocalPrivacyMask.current && (chat?.title != null || state.selectedSession?.title != null)) {
                        MaskedTextBlock(headerTitle, maxLines = 2, lineHeight = 11.dp, centered = true, modifier = Modifier.padding(horizontal = 14.dp))
                    } else {
                        Text(
                            headerTitle,
                            style = AwType.Title.copy(fontSize = 13.5.sp),
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    // Keyed by which status shows, so the old label fades out with its own text and the new one fades in.
                    val headerStatus = when {
                        // A failed open is red at once, even over cached history or a retry that is still running.
                        chatOpeningFailed(state) -> "unavailable"
                        historyLoading -> "loading"
                        hasPendingPermission -> "approval"
                        hasPendingQuestion -> "answer"
                        work.compacting -> "compacting"
                        dotThinking -> "dot:" + dotMood.activityLabel()
                        state.pending && chat == null -> "recent"
                        agentThinking -> "thinking"
                        chatStatus == SessionStatus.ERROR -> "error"
                        chatStatus == SessionStatus.NOT_LOADED -> "offline"
                        chat != null -> "ready"
                        else -> "waiting"
                    }
                    // Ready draws its check when the chat finishes work while open, not when it merely finishes loading.
                    val previousHeader = remember(displayThreadId) { arrayOfNulls<String>(1) }
                    // Error shakes once when the chat turns to it while open, also straight after a failed open.
                    val (readyArrived, errorArrived) = remember(displayThreadId, headerStatus) {
                        val was = previousHeader[0]
                        previousHeader[0] = headerStatus
                        val changed = was != null && was != headerStatus
                        (headerStatus == "ready" && changed && was != "loading" && was != "recent" && was != "waiting") to changed
                    }
                    AnimatedContent(
                        targetState = headerStatus,
                        transitionSpec = { fadeIn(tween(260, delayMillis = 60)) togetherWith fadeOut(tween(160)) },
                        contentAlignment = Alignment.Center,
                        label = "chat status",
                    ) { status ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            when {
                                status == "loading" -> { StatusIndicator(StatusKind.Working); ShimmerText("Loading chat", fontSize = 11.sp) }
                                status == "approval" -> { StatusIndicator(StatusKind.Approval); Text("Needs approval", color = Aw.Attention, fontSize = 11.sp) }
                                status == "answer" -> Text("Answer needed", style = AwType.Caption.copy(color = Aw.Working))
                                status.startsWith("dot:") -> ShimmerText(status.removePrefix("dot:"), fontSize = 11.sp)
                                status == "recent" -> { StatusIndicator(StatusKind.Working); ShimmerText("Loading recent replies", fontSize = 11.sp) }
                                status == "compacting" || status == "thinking" -> {
                                    if (!isDot) ThinkingMark(palette, thinkingMark, Modifier.size(12.dp))
                                    ShimmerText(if (status == "compacting") "Compacting session" else "Thinking", fontSize = 11.sp)
                                }
                                status == "error" -> { StatusIndicator(StatusKind.Error, drawIn = errorArrived); Text("Needs attention", color = Aw.ErrorText, fontSize = 11.sp) }
                                status == "unavailable" -> { StatusIndicator(StatusKind.Error, drawIn = errorArrived); Text("Couldn't open", color = Aw.ErrorText, fontSize = 11.sp) }
                                status == "offline" -> { StatusIndicator(StatusKind.Attention); Text("Not connected", style = AwType.Caption) }
                                status == "ready" -> { StatusIndicator(StatusKind.Ready, drawIn = readyArrived); Text("Ready", style = AwType.Caption) }
                                else -> Text("Waiting for the private bridge", style = AwType.Caption)
                            }
                        }
                    }
                    if (isDot) AnimatedContent(
                        targetState = if (dotMood.prop() != null) "" else dotExpression?.let(::dotReactionLabel).orEmpty(),
                        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                        modifier = Modifier.padding(top = 2.dp).heightIn(min = 12.dp),
                        label = "dot reaction label",
                    ) { label -> if (label.isNotEmpty()) Text(label, style = AwType.Micro, textAlign = TextAlign.Center) }
                }
            }
            state.sendNotice?.let { message ->
                item(key = "notice") {
                    LaunchedEffect(message) { delay(8_000); onDismissNotice() }
                    Text(
                        if (LocalPrivacyMask.current) captureSampleText(message) else message,
                        style = AwType.Caption.copy(color = Aw.Text),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = tween(160))
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(role = Role.Button, onClickLabel = "Dismiss", onClick = onDismissNotice)
                            .background(Aw.Surface)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            if (messages.isEmpty()) {
                item(key = "empty") {
                    // Keep the stable row/anchor count while the title shows loading.
                    // While history loads, soft placeholder lines shimmer in the shape of a conversation; they fade out as it arrives.
                    Box(Modifier.revealRow(listState, "empty", entrance).fillMaxWidth()) {
                    if (skeletonShowing) ChatSkeleton(displayThreadId)
                    if (isChatHistoryEmpty(state)) Column(Modifier.fillMaxWidth().padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No conversation yet", style = AwType.Row)
                        Spacer(Modifier.height(4.dp))
                        Text("Tap Reply to start or continue this chat.", style = AwType.Caption, textAlign = TextAlign.Center)
                    }
                    }
                }
            } else {
                val lastAnswerId = messages.lastOrNull {
                    it.kind != ChatMessageKind.PERMISSION && it.role != ChatRole.USER &&
                        (it.phase != ChatPhase.COMMENTARY || it.showsPendingQuestion || it.id == speakingId || it.liveAnswer)
                }?.id
                itemsIndexed(messages, key = { _, m -> outgoingKeys[m.id] ?: m.id }) { index, message ->
                    val rowKey = outgoingKeys[message.id] ?: message.id
                    val outgoingEntrance = rememberSaveable(rowKey) { message.id.startsWith("watch-local-") }
                    val stableCard = message.kind == ChatMessageKind.PERMISSION || message.showsPendingQuestion
                    val next = messages.getOrNull(index + 1)
                    val sameCluster = next != null && next.turnId == message.turnId && next.role == message.role && next.kind == message.kind
                    val fold = turnFolds[message.turnId]
                    val folded = fold != null && openFolds[fold.turnId] != true
                    if (fold != null && fold.afterId == null && fold.beforeId == message.id) TurnFoldChip(fold, !folded, opensDetails = fold.updates == 0) {
                        if (fold.updates == 0) activityNavigation.open(fold.steps, wholeTurn = true) else openFolds[fold.turnId] = folded
                    }
                    // A folded turn's progress slides open and closed under its chip instead of popping in and out.
                    activityTimeline.before[message.id]?.forEach { batch ->
                        if (fold != null) StepsReveal(!folded) { OpenedFoldSteps(batch.steps) }
                        else if (!(stepsOnClock && batch.working)) ActivityHistoryGroup(batch.steps, batch.working, batch.current) { activityNavigation.open(it) }
                    }
                    val inFold = fold != null && message.id in fold.hiddenIds
                    // The newest reply's read-aloud row already leaves room below its icon.
                    val readAloudRow = message.id == lastAnswerId && !(message.text.isBlank() && message.images.isNotEmpty())
                    val messageItem: @Composable () -> Unit = { ChatMessageItem(
                        message = if (message.isAnsweredLocally(state.answeredQuestionItems)) message.copy(answered = true) else message,
                        showFeedback = message.id == lastAnswerId,
                        deliveryInReceipt = compactReceipt && message.id == lastUser?.id,
                        sideReceipt = sideReceipt.takeIf { message.id == lastUser?.id },
                        // Like / dislike are left out of the design (they only ever worked for Codex chats); read aloud stays.
                        feedbackSupported = false,
                        feedback = state.chatFeedback[message.id],
                        feedbackPending = state.feedbackPendingMessageId == message.id,
                        feedbackEnabled = state.feedbackPendingMessageId == null,
                        approvalMode = state.approvalMode,
                        permissionPending = state.pending || historyLoading,
                        onRateMessage = onRateMessage,
                        onPermissionResponse = onPermissionResponse,
                        readAloudPlayback = readAloudPlayback,
                        onReadAloud = { target, script, sentence -> readFrom(target.id, script, sentence) },
                        questionVisible = message.showsPendingQuestion && !message.isAnsweredLocally(state.answeredQuestionItems),
                        questionsEnabled = !state.pending && !historyLoading && message.needsAnswer,
                        asker = if (isDot) dotName else "Codex",
                        onAnswerQuestion = onAnswerQuestion,
                        onReplyToQuestion = onReplyToQuestion,
                        onOpenQuote = { quote ->
                            // The quoted reply must be loaded in this chat; the glide moves away from the latest message.
                            val target = io.github.sirbughunter.agenticwear.model.t3ItemIdOf(quote.messageId)
                            val targetIndex = messages.indexOfFirst { it.id == target }
                            if (quote.messageId.isEmpty() || targetIndex < 0) false else {
                                // A quote of folded progress opens its turn first, so the glide lands on visible text.
                                turnFolds.values.firstOrNull { target in it.hiddenIds }?.let { openFolds[it.turnId] = true }
                                scrollIntent.userInput(-1f)
                                val row = 1 + (if (state.sendNotice != null) 1 else 0) + targetIndex
                                scope.launch { readingFollow.glideToQuote(listState, target, row, quote.quote, readingTop, readingBottom, glideEnabled, latestJump) }
                                true
                            }
                        },
                        // Rows that arrive while the chat settles in are revealed in turn instead of fading in on their own.
                        modifier = when {
                            stableCard -> Modifier
                            outgoingEntrance -> Modifier.riseOnce(rowKey)
                            else -> Modifier.animateItem(fadeInSpec = if (!glideEnabled || entrance.settling || arrival.settling) null else if (message.id == speakingId || message.settled || message.liveAnswer || message.phase == ChatPhase.FINAL_ANSWER)
                                    tween(220) else tween(260, delayMillis = 120),
                                placementSpec = null, fadeOutSpec = null).revealRow(listState, rowKey, entrance, arrival)
                        }.padding(bottom = if (readAloudRow) 0.dp else if (sameCluster) 4.dp else 11.dp),
                    ) }
                    if (inFold) StepsReveal(!folded) { messageItem() } else messageItem()
                    if (mediaThread != null && !(folded && inFold)) for (image in message.images) {
                        if (LocalPrivacyMask.current) MaskedMediaPlaceholder()
                        else WatchImageThumbnail(mediaThread, image, loadImage) { selectedImage = image }
                    }
                    if (fold != null && fold.afterId == message.id) TurnFoldChip(fold, !folded, opensDetails = fold.updates == 0) {
                        if (fold.updates == 0) activityNavigation.open(fold.steps, wholeTurn = true) else openFolds[fold.turnId] = folded
                    }
                    activityTimeline.after[message.id]?.forEach { batch ->
                        if (fold != null) StepsReveal(!folded) { OpenedFoldSteps(batch.steps) }
                        else if (!(stepsOnClock && batch.working)) ActivityHistoryGroup(batch.steps, batch.working, batch.current) { activityNavigation.open(it) }
                    }
                }
            }
            for (batch in activityTimeline.tail) if (!(stepsOnClock && batch.working)) {
                item(key = "activity-${batch.key}") { ActivityHistoryGroup(batch.steps, batch.working, batch.current) { activityNavigation.open(it) } }
            }
            item(key = "submission-status") {
                val held = submission?.takeIf { it.phase == SubmissionPhase.UNCERTAIN || it.phase == SubmissionPhase.FAILED }
                if (held != null && submissionLabel != null) {
                    HeldMessage(held, checking = state.checkingTurnRequestId == held.requestId,
                        canCheck = !state.pending && state.checkingTurnRequestId == null, onCheck = onRetry,
                        onOpen = { heldOptions = held },
                        modifier = Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = tween(160)))
                    return@item
                }
                // Keep the last passive label while its space closes. Held-message actions leave immediately.
                val current = receipt?.takeIf { sideReceipt == null }?.let { it to submission?.phase }
                val previous = remember(displayThreadId) { arrayOf(current) }
                SideEffect { if (current != null) previous[0] = current }
                StepsReveal(current != null, animateInitial = !opening) {
                    val (label, phase) = current ?: previous[0] ?: return@StepsReveal
                    val shimmer = label == "Thinking" || label == "Compacting session"
                    // "Delivery unconfirmed · check status" -> title + hint on its own line.
                    val title = if (shimmer) label else label.substringBefore(" · ")
                    val hint = if (shimmer || " · " !in label) null else label.substringAfter(" · ").replaceFirstChar { it.uppercase() }
                    Column(Modifier.fillMaxWidth().padding(bottom = 11.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (label == "Queued" || label == "Steering") {
                                Icon(if (label == "Queued") Icons.Rounded.Schedule else Icons.AutoMirrored.Rounded.Redo,
                                    contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(12.dp))
                            } else if (!shimmer) StatusIndicator(when (phase) {
                                // "Sending…" spins; once the message is sent, a green check draws itself beside "Sent".
                                SubmissionPhase.SENDING -> StatusKind.Working
                                SubmissionPhase.RUNNING -> if (label == "Sent") StatusKind.Ready else StatusKind.Working
                                SubmissionPhase.ACCEPTED, SubmissionPhase.COMPLETED -> StatusKind.Ready
                                else -> StatusKind.Attention
                            })
                            if (shimmer) ShimmerText(label)
                            else Text(title, style = AwType.Caption.copy(color = Aw.Text.copy(alpha = .9f)), textAlign = TextAlign.Center, maxLines = 2)
                        }
                        if (hint != null) Text(hint, style = AwType.Caption.copy(color = Aw.TextSecondary), textAlign = TextAlign.Center, maxLines = 2,
                            modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
            item(key = "agent-bubble") {
                // When the reply takes the bubble's place, the bubble leaves at once so nothing below jumps and the
                // reply fades in where it stood. Otherwise (work stopped, an answer is needed) it folds away.
                val newest = messages.lastOrNull()
                val bubbleAbove = remember(displayThreadId) { arrayOfNulls<String>(1) }
                if (thinkingBubble) bubbleAbove[0] = newest?.id
                val replaced = !thinkingBubble && newest != null && newest.role != ChatRole.USER &&
                    newest.kind != ChatMessageKind.PERMISSION && newest.id != bubbleAbove[0]
                if (!skeletonShowing) StepsReveal(thinkingBubble, animateInitial = !opening, instantExit = replaced) {
                    Box(Modifier.fillMaxWidth().padding(bottom = 11.dp)) { ThinkingBubble(palette, thinkingMark, workingLabel) }
                }
            }
            itemsIndexed(agents, key = { _, agent -> "subagent:${agent.id}" }) { _, agent ->
                AgentActivityRow(agent, Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = null))
            }
            itemsIndexed(browserQueue, key = { _, item -> "browser-queue:${item.id}" }) { _, item ->
                Column(Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = null)
                    .fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(16.dp))
                    .background(Aw.Surface).padding(horizontal = 10.dp, vertical = 8.dp)
                    .semantics { stateDescription = "Desktop queue: ${item.statusLabel}" }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusIndicator(when (item.state) {
                            BrowserQueueState.SENDING -> StatusKind.Working
                            BrowserQueueState.BLOCKED -> StatusKind.Error
                            else -> StatusKind.Attention
                        })
                        Text(item.statusLabel, style = AwType.Caption)
                    }
                    if (item.text.isNotBlank()) {
                        if (LocalPrivacyMask.current) MaskedTextBlock(item.text, maxLines = 4, lineHeight = 9.dp)
                        else Text(item.text, style = AwType.Caption, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (savedBrowserDrafts.isNotEmpty() || localDrafts.isNotEmpty()) {
                item(key = "saved-drafts-toggle") {
                    // A clearly tappable chip (it was plain caption text): pencil, count, chevron.
                    val count = savedBrowserDrafts.size + localDrafts.size
                    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(16.dp)).background(Aw.Surface)
                            .clickable(role = Role.Button) { showSavedDrafts = !showSavedDrafts }
                            .semantics { stateDescription = if (showSavedDrafts) "Expanded" else "Collapsed" }
                            .heightIn(min = 44.dp).padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp))
                        Text(if (count == 1) "1 saved draft" else "$count saved drafts", style = AwType.Caption.copy(color = Aw.Text, fontWeight = FontWeight.Medium),
                            modifier = Modifier.weight(1f))
                        Icon(if (showSavedDrafts) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.ChevronRight, contentDescription = null,
                            tint = Aw.TextTertiary, modifier = Modifier.size(15.dp))
                    }
                }
            }
            if (showSavedDrafts) {
                itemsIndexed(localDrafts, key = { _, draft -> "local-draft:${draft.transcript.requestId}" }) { _, draft ->
                    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(16.dp))
                        .background(Aw.Surface).padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(if (draft.submitAsNewSession) "Saved on Watch · New chat" else if (draft.transcript.savedBrowserDraftId != null) "Review saved on Watch" else "Saved on Watch", style = AwType.Caption)
                        if (draft.transcript.savedBrowserDraftId != null) {
                            Text("Delivery unconfirmed. Check the chat before sending again.", style = AwType.Caption, color = Aw.ErrorText)
                            Spacer(Modifier.height(8.dp))
                        }
                        if (LocalPrivacyMask.current) MaskedTextBlock(draft.transcript.text, maxLines = 4, lineHeight = 9.dp)
                        else Text(draft.transcript.text, style = AwType.Caption, color = Aw.Text)
                        Text("Review draft", style = AwType.Caption,
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { onReviewLocalDraft(draft.transcript.requestId) }.padding(12.dp))
                    }
                }
                itemsIndexed(savedBrowserDrafts, key = { _, draft -> "saved-browser-draft:${draft.id}" }) { _, draft ->
                    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(16.dp))
                        .background(Aw.Surface).padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text("Delivery unconfirmed", style = AwType.Caption, color = Aw.ErrorText, fontWeight = FontWeight.SemiBold)
                        Text("This message may already have been sent. Review the chat before sending it again.", style = AwType.Caption, color = Aw.ErrorText)
                        Spacer(Modifier.height(8.dp))
                        if (LocalPrivacyMask.current) MaskedTextBlock(draft.text, maxLines = 4, lineHeight = 9.dp)
                        else Text(draft.text, style = AwType.Caption, color = Aw.Text)
                        Text("Review draft", style = AwType.Caption,
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { onReviewSavedDraft(draft.id) }.padding(12.dp))
                    }
                }
            }
            item(key = "agent-thinking") {
                val lastWaiting = remember(displayThreadId) { arrayOfNulls<String>(1) }
                if (waitingLabel != null) lastWaiting[0] = waitingLabel
                // With Steps on the clock this row only waits on the user; it keeps that caption while it folds away.
                val waitingShown = waitingLabel ?: lastWaiting[0]?.takeIf { stepsOnClock }
                if (!skeletonShowing) StepsReveal(showStandaloneActivity && !thinkingBubble, animateInitial = !opening) {
                    if (waitingShown != null) WaitingActivityRow(waitingShown, work.permissionPending, Modifier.padding(bottom = 11.dp))
                    else if (isDot) DotThinkingRow(dotAvatar, dotMood, if (work.compacting) workingLabel else "$dotName is ${dotMood.activityLabel().lowercase()}", Modifier.padding(bottom = 11.dp))
                    else if (work.compacting) ThinkingRow(palette, thinkingMark, workingLabel, modifier = Modifier.padding(bottom = 11.dp))
                    else {
                        val headline = chat?.activityHeadline
                        val currentSteps = currentChatActivitySteps(messages, activitySteps)
                        StepsChip(headline?.icon ?: ActivityIcon.THINKING, headline?.title ?: workingLabel,
                            shimmer = work.showWorking, expanded = false, description = "Open activity details",
                            opensDetails = true) { activityNavigation.open(currentSteps, wholeTurn = true, turnId = currentChatActivityTurn(messages, activitySteps)) }
                    }
                }
            }
            // A failed refresh while a message is on its way waits for the send's own outcome (see sendInFlight).
            state.error?.takeUnless { it == state.chatOpeningError && sendInFlight(state) }?.let { message ->
                item(key = "error") { Box(Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = tween(160)).padding(bottom = 10.dp)) { InlineError(if (LocalPrivacyMask.current) captureSampleText(message) else message, state.showErrorDetails) } }
            }
            item(key = "chat-bottom") { Spacer(Modifier.height(0.dp)) }
        }
        }

        // Moving straight to the last row can evict the skeleton from the lazy list. Finish
        // its fade at its previous on-screen position, independent of the new history height.
        if (departingSkeletonTop != null && arrival.settling) {
            Box(Modifier.fillMaxSize().clearAndSetSemantics {}.fadeEdges(contentAlpha = { 1f - arrival.rowProgress(0) })) {
                Box(Modifier.fillMaxWidth().offset { IntOffset(0, departingSkeletonTop) }
                    .padding(horizontal = roundHorizontalPadding()).wrapContentHeight(Alignment.Top, unbounded = true)) {
                    ChatSkeleton(displayThreadId)
                }
            }
        }

        ChatJumpAffordance(listState, scrollIntent, latestJump, displayThreadId, activeReading == null,
            Modifier.align(Alignment.BottomCenter).padding(bottom = if (hasActionablePermission) 14.dp else if (state.speakingMessageId != null) 96.dp else 56.dp))

        val speaking = messages.firstOrNull { it.id == state.speakingMessageId }?.takeUnless { hasActionablePermission }
        SideEffect { chatBackdrop.active = speaking != null }
        key(displayThreadId) {
            // Let the conversation make room before drawing the player over the outgoing bubble.
            ReadAloudPill(readAloudPlayback, readAloudControls.speed, messageId = speaking?.id?.takeIf { listBottom >= CHAT_PLAYER_CLEARANCE },
                messages = messages, onOpen = { readAloudMessage = speaking },
                onSkip = { readFrom(it.messageId, it.script, it.sentence) },
                onRestart = {
                    readAloudPlayback.value?.let { pb ->
                        val fresh = (speakingMessage ?: speaking)?.let(::readAloudScriptOf)?.takeIf { it.size > 0 } ?: pb.script
                        readFrom(pb.messageId, fresh, 0)
                    }
                },
                onStop = onStopReadAloud,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 58.dp - CHIP_SHADOW_ROOM), backdrop = chatBackdrop)
        }

        // The Reply action steps aside (rather than vanishing) while a permission waits for a decision.
        AnimatedVisibility(
            visible = !hasActionablePermission,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(tween(220, delayMillis = 80)) + slideInVertically(tween(320, easing = AwEase)) { it / 6 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(260, easing = AwEase)) { it / 6 },
        ) { Box(Modifier.fillMaxSize()) {
            val checkDelivery = canCheckDeliveryHere(state.canCheckTurnConfirmation, state.pendingTurnThreadId, state.selectedThreadId) || submission?.phase == SubmissionPhase.UNCERTAIN
            // Delivery checks remain on their status row; a prior ambiguous send must not trap Reply.
            val retrying = state.error != null && !checkDelivery
            val reviewFailed = submission?.phase == SubmissionPhase.FAILED && !checkDelivery
            val primaryAction = chatPrimaryAction(reviewFailed, retrying)
            if (waitingForHistory && offerSaved) {
                AwEdgeButton("View saved chat", onClick = { showSaved = true })
            } else AwEdgeButton(
                label = when (primaryAction) { ChatPrimaryAction.REVIEW_FAILED -> "Review"; ChatPrimaryAction.RETRY -> "Retry"; ChatPrimaryAction.REPLY -> "Reply" },
                icon = when (primaryAction) { ChatPrimaryAction.REVIEW_FAILED -> Icons.Rounded.Edit; ChatPrimaryAction.RETRY -> Icons.Rounded.Refresh; ChatPrimaryAction.REPLY -> Icons.Rounded.Mic },
                enabled = !state.pending,
                fadeExtra = if (activeReading != null) 26.dp else 6.dp,
                onClick = when (primaryAction) { ChatPrimaryAction.REVIEW_FAILED -> onReviewFailed; ChatPrimaryAction.RETRY -> onRetry; ChatPrimaryAction.REPLY -> onReply },
            )
        } }
        // An open sheet stays with the reading when it moves on to the reply's next block.
        var sheetSpeaking by remember(state.selectedThreadId) { mutableStateOf(state.speakingMessageId) }
        LaunchedEffect(state.speakingMessageId) {
            val next = state.speakingMessageId
            if (next != null && sheetSpeaking != null && next != sheetSpeaking && readAloudMessage?.id == sheetSpeaking)
                messages.firstOrNull { it.id == next }?.let { readAloudMessage = it }
            sheetSpeaking = next
        }
        readAloudMessage?.let { selected ->
            val current = messages.firstOrNull { it.id == selected.id } ?: selected
            ReadAloudSheet(
                message = current,
                playback = readAloudPlayback,
                status = state.readAloudStatus.takeIf { state.speakingMessageId == current.id },
                controls = readAloudControls,
                onReadFrom = { script, sentence -> readFrom(current.id, script, sentence) },
                onTogglePause = onToggleReadAloud,
                onDismiss = { readAloudMessage = null },
            )
        }
        // Keeps the message on screen while the sheet fades out.
        val lastHeld = remember { arrayOfNulls<io.github.sirbughunter.agenticwear.model.SubmittedTurn>(1) }
        heldOptions?.let { lastHeld[0] = it }
        AwDialog(visible = heldOptions != null, onDismiss = { heldOptions = null }) {
            lastHeld[0]?.let { held -> HeldMessageOptions(held, canEdit = canSwitchReviewDraft(state),
                onEdit = { heldOptions = null; if (held.phase == SubmissionPhase.UNCERTAIN) onReviewUnconfirmed(held.requestId) else onReviewFailed() },
                onRemove = { heldOptions = null; onDismissSubmission(held.requestId) }) }
        }
        ChatActivityDetails(activityNavigation, messages, activitySteps, work.showWorking)
    }
}

/**
 * A message from this watch that is not confirmed in the chat, or was not sent: it stays your bubble, with one quiet
 * line under it. "Check" asks again (it never sends); a tap on the bubble offers Edit & resend and Remove.
 */
@Composable
private fun HeldMessage(submission: io.github.sirbughunter.agenticwear.model.SubmittedTurn, checking: Boolean, canCheck: Boolean,
    onCheck: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val uncertain = submission.phase == SubmissionPhase.UNCERTAIN
    Column(modifier.fillMaxWidth().padding(bottom = 11.dp), horizontalAlignment = Alignment.End) {
        UserBubble(ChatMessage("watch-held-${submission.requestId}", "watch-held-${submission.requestId}", ChatRole.USER,
            submission.text, ChatPhase.UNKNOWN), onOpenQuote = { false }, onClick = onOpen)
        Row(Modifier.padding(top = 3.dp, end = 2.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            StatusIndicator(if (uncertain) StatusKind.Attention else StatusKind.Error)
            Text(when { checking -> "Checking…"; uncertain -> "Not confirmed"; else -> "Not sent" },
                style = AwType.Caption.copy(color = Aw.TextSecondary))
            if (uncertain && !checking) {
                Text("·", style = AwType.Caption.copy(color = Aw.TextTertiary))
                Text("Check", style = AwType.Caption.copy(color = if (canCheck) Aw.Text else Aw.TextTertiary, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = canCheck, role = Role.Button, onClickLabel = "Check whether it arrived", onClick = onCheck)
                        .padding(horizontal = 6.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
private fun BoxScope.HeldMessageOptions(submission: io.github.sirbughunter.agenticwear.model.SubmittedTurn, canEdit: Boolean,
    onEdit: () -> Unit, onRemove: () -> Unit) {
    val uncertain = submission.phase == SubmissionPhase.UNCERTAIN
    AwScrollColumn(topPadding = 32.dp, bottomPadding = 76.dp) {
        AwScreenTitle(if (uncertain) "Not confirmed" else "Not sent")
        Text(if (uncertain) "It may already be in the chat. Edit it to send it again, or remove it from this watch."
            else "It didn't reach the chat. Edit it to send it again, or remove it.",
            style = AwType.Caption, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        AwPillButton("Remove", onClick = onRemove, modifier = Modifier.fillMaxWidth())
    }
    AwEdgeButton("Edit & resend", enabled = canEdit, onClick = onEdit)
}

/** Only this transient button needs to recompose when a drag or crown gesture starts or stops. */
@Composable
private fun ChatJumpAffordance(
    listState: LazyListState,
    scrollIntent: ChatScrollIntent,
    latestJump: LatestChatJump,
    threadId: String,
    enabled: Boolean,
    modifier: Modifier,
) {
    var showJumpToLatest by remember(threadId) { mutableStateOf(false) }
    val latestJumpScope = key(threadId) { rememberCoroutineScope() }
    val following = scrollIntent.followLatest
    val scrolling = listState.isScrollInProgress
    LaunchedEffect(threadId, following, scrolling) {
        showJumpToLatest = !following
        if (!following && !scrolling) {
            delay(1_000)
            showJumpToLatest = false
        }
    }
    val motionPaused = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    AnimatedVisibility(
        visible = showJumpToLatest && enabled,
        modifier = modifier,
        enter = if (motionPaused) EnterTransition.None else fadeIn(tween(220, easing = AwEase)) +
            scaleIn(tween(Aw.MotionDuration, easing = AwEase), initialScale = .9f) +
            slideInVertically(tween(Aw.MotionDuration, easing = AwEase)) { it / 6 },
        exit = if (motionPaused) ExitTransition.None else fadeOut(tween(220, easing = AwEase)) +
            scaleOut(tween(220, easing = AwEase), targetScale = .94f),
    ) {
        AwCircleButton(Icons.Rounded.KeyboardArrowDown, "Jump to latest message", onClick = {
            if (!latestJump.running) {
                scrollIntent.jumpToLatest()
                latestJumpScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    latestJump.scrollToBottom(listState, animated = !motionPaused)
                }
            }
        }, size = 34.dp, bordered = false)
    }
}

/** A kept review is the visible version of its exact saved browser draft. */
internal fun visibleBrowserDrafts(
    drafts: List<io.github.sirbughunter.agenticwear.model.SavedBrowserDraft>,
    localDrafts: List<io.github.sirbughunter.agenticwear.model.ParkedLocalDraft>,
    threadId: String?,
    dismissed: Set<Pair<String, String>> = emptySet(),
): List<io.github.sirbughunter.agenticwear.model.SavedBrowserDraft> {
    val reviewed = localDrafts.asSequence().filter { !it.submitAsNewSession && it.selectedThreadId == threadId }
        .mapNotNull { it.transcript.savedBrowserDraftId }.toSet()
    return drafts.filterNot { it.id in reviewed || (threadId != null && (threadId to it.id) in dismissed) }
}

internal enum class ChatPrimaryAction { REVIEW_FAILED, RETRY, REPLY }
internal fun chatPrimaryAction(reviewFailed: Boolean, retrying: Boolean): ChatPrimaryAction = when {
    reviewFailed -> ChatPrimaryAction.REVIEW_FAILED
    retrying -> ChatPrimaryAction.RETRY
    else -> ChatPrimaryAction.REPLY
}

internal data class ChatFollowRevision(
    val messages: List<ChatMessage>,
    val agentThinking: Boolean,
    val error: String?,
    val sendNotice: String?,
    val submissionStatus: String? = null,
    val browserQueue: List<BrowserQueueItem> = emptyList(),
    val agents: List<io.github.sirbughunter.agenticwear.model.AgentActivity> = emptyList(),
    val savedBrowserDrafts: List<SavedBrowserDraft> = emptyList(),
    val parkedLocalDrafts: List<io.github.sirbughunter.agenticwear.model.ParkedLocalDraft> = emptyList(),
    val activitySteps: List<ActivityStep>? = null,
)

private data class ReadingFocus(val messageId: String, val index: Int, val sentence: ReadAloudSentence?)

private class ChatFollowMemory {
    var threadId: String? = null
    var previous: ChatFollowRevision? = null
    var positioned = false
    var gliding = false
    /** The chat finished opening: its history has loaded once. Until then new content aims at the end. */
    var settled = false
    /** The newest reply the view was last positioned for; a different one is a new reply. */
    var replyKey: Any? = null
}

/** The glide closes about two thirds of the remaining distance every [CHAT_GLIDE_TAU_MS]: quick at first, soft at the end. */
private const val CHAT_GLIDE_TAU_MS = 140f
private const val CHAT_GLIDE_MIN_PX_PER_MS = 0.1f
private val CHAT_PLAYER_CLEARANCE = 100.dp
private val CHAT_REPLY_START_INSET = 16.dp

/**
 * Pixels until the newest content is in place, or null when it lies beyond the rows laid out now.
 * In place means at the end of the list, except that the row [keepStartOf] (the newest reply) stops with
 * its first line readable near the top ([startInset] below it): a reply taller than the screen is shown
 * from its start, not from its end.
 */
private fun LazyListState.distanceToLatest(keepStartOf: Any?, startInset: Float): Float? {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return null
    // The final row is a zero-height anchor, so the row before it ends at the same place.
    val toEnd = if (last.index < info.totalItemsCount - 2) null
        else (last.offset + last.size - (info.viewportEndOffset - info.afterContentPadding)).toFloat()
    val toReplyStart = keepStartOf?.let { key -> info.visibleItemsInfo.firstOrNull { it.key == key } }?.let { it.offset - startInset }
    return when {
        toEnd == null -> toReplyStart
        toReplyStart == null -> toEnd
        else -> minOf(toEnd, toReplyStart)
    }
}

/**
 * Moves the history up smoothly until the newest content rests at the end. A newer revision restarts it
 * from the current position, so streamed text is followed in one continuous motion; a touch or crown
 * scroll takes over at once. Content further away than the laid-out rows is reached without animation.
 */
private suspend fun LazyListState.glideToLatest(
    memory: ChatFollowMemory, keepStartOf: Any?, startInset: Float, newReply: Boolean = false,
    settleFooter: Boolean = false, canFollow: () -> Boolean = { true },
) {
    memory.gliding = true
    try {
        var last = androidx.compose.runtime.withFrameNanos { it } // the new rows are measured by now
        if (!canFollow()) return
        val settleUntil = last + if (settleFooter) 340_000_000L else 0L
        if (distanceToLatest(keepStartOf, startInset) == null) {
            val end = layoutInfo.totalItemsCount - 1
            if (end >= 0) scrollToItem(end)
            return
        }
        scroll {
            while (canFollow()) {
                val remaining = distanceToLatest(keepStartOf, startInset) ?: break
                // A live activity row can expand after the first measure. Stay with that brief transition
                // without moving the reader or carrying the start of a tall new answer out of view.
                val now = androidx.compose.runtime.withFrameNanos { it }
                if (!canFollow()) break
                if (remaining < 0.5f && !(newReply && remaining < -0.5f)) {
                    if (now >= settleUntil) break
                    last = now
                    continue
                }
                val elapsed = ((now - last) / 1_000_000f).coerceIn(0f, 64f)
                last = now
                val distance = kotlin.math.abs(remaining)
                val eased = distance * (1f - kotlin.math.exp(-elapsed / CHAT_GLIDE_TAU_MS))
                val step = maxOf(eased, minOf(distance, CHAT_GLIDE_MIN_PX_PER_MS * elapsed)) * kotlin.math.sign(remaining)
                if (step != 0f && scrollBy(step) == 0f) break
            }
        }
    } finally {
        memory.gliding = false
    }
}

/** [nearLatest] is the reader's explicit follow intent, not a proximity threshold. */
internal fun shouldFollowChatRevision(
    firstPosition: Boolean,
    nearLatest: Boolean,
    previous: ChatFollowRevision?,
    current: ChatFollowRevision,
    scrolling: Boolean = false,
): Boolean = !scrolling && nearLatest && (firstPosition || previous != current)

@Composable
private fun DotThinkingRow(avatar: DotAvatar, mood: DotMood, label: String, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .semantics { stateDescription = label; liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DotFigure(avatar, if (mood.prop() != null) mood else DotMood.THINKING, Modifier.padding(top = 4.dp).size(26.dp))
        ShimmerText(label, fontSize = 12.5.sp)
    }
}

@Composable
private fun WaitingActivityRow(label: String, approval: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 2.dp)
        .semantics { stateDescription = label; liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(if (approval) Icons.Outlined.VerifiedUser else Icons.Outlined.QuestionAnswer,
            contentDescription = null, modifier = Modifier.size(18.dp), tint = Aw.TextSecondary)
        Text(label, style = AwType.Caption.copy(color = Aw.TextSecondary, fontWeight = FontWeight.Normal),
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

/** An opened finished turn shows its steps as plain rows in place (no chip inside the chip). */
@Composable
private fun OpenedFoldSteps(steps: List<io.github.sirbughunter.agenticwear.model.ActivityStep>) {
    Column(Modifier.fillMaxWidth().padding(bottom = 11.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        StepRows(steps, working = false, listed = true)
    }
}

/** A finished turn's folded progress; tap to show its updates and steps in place again. */
@Composable
private fun TurnFoldChip(fold: TurnFold, open: Boolean, opensDetails: Boolean, onToggle: () -> Unit) {
    Box(Modifier.padding(bottom = 4.dp)) {
        StepsChip(
            icon = fold.steps.firstOrNull { it.icon != io.github.sirbughunter.agenticwear.model.ActivityIcon.THINKING }?.icon
                ?: io.github.sirbughunter.agenticwear.model.ActivityIcon.THINKING,
            label = fold.summary, shimmer = false, expanded = open, description = "Steps: ${fold.summary}", opensDetails = opensDetails, onToggle = onToggle,
        )
    }
}

/**
 * Where the reply will land while the agent works: its mark and the working label in a bubble that mirrors the
 * user's. Only the mark moves; the label's light crosses it on the mark's own beat, so the two read as one gesture.
 */
@Composable
private fun ThinkingBubble(palette: OrbPalette, mark: ProviderMark?, label: String, modifier: Modifier = Modifier) {
    val clock = rememberGridSeconds()
    val beat = thinkingBeatSeconds(mark)
    val sweepAt = remember(beat) { { seconds: Float -> beatShimmerPosition(seconds, beat) } }
    Row(
        modifier
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomEnd = 16.dp, bottomStart = 5.dp))
            .background(Aw.Surface)
            .padding(start = 9.dp, end = 12.dp, top = 7.dp, bottom = 7.dp)
            .semantics {
                stateDescription = if (label == "Compacting session") label else "Agent is thinking"
                liveRegion = LiveRegionMode.Polite
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (mark == null) CloudOrb(palette, OrbMode.Thinking, 0f, 0f, Modifier.size(16.dp))
        else ProviderMarkFigure(mark, working = true, Modifier.size(16.dp), seconds = clock)
        ShimmerText(label, fontSize = 12.5.sp, fontWeight = FontWeight.Normal, sweepAt = sweepAt)
    }
}

@Composable
private fun ThinkingRow(palette: OrbPalette, mark: ProviderMark?, label: String, modifier: Modifier = Modifier, headline: ActivityHeadline? = null) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp)
            .semantics { stateDescription = if (label == "Compacting session") "Compacting session" else headline?.title ?: "Agent is thinking"; liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (headline == null) {
            ThinkingMark(palette, mark, Modifier.size(16.dp))
            ShimmerText(label, fontSize = 12.5.sp)
        } else {
            ActivityStepIcon(headline.icon, Modifier.size(18.dp))
            if (LocalPrivacyMask.current) MaskedTextBlock(headline.title, maxLines = 2, lineHeight = 10.dp, modifier = Modifier.weight(1f))
            else ShimmerText(headline.title, fontSize = 12.5.sp, fontWeight = FontWeight.Normal,
                maxLines = 2, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun ChatMessageItem(
    message: ChatMessage,
    deliveryInReceipt: Boolean,
    sideReceipt: StatusKind? = null,
    showFeedback: Boolean,
    feedbackSupported: Boolean,
    feedback: FeedbackRating?,
    feedbackPending: Boolean,
    feedbackEnabled: Boolean,
    approvalMode: ApprovalMode,
    permissionPending: Boolean,
    onRateMessage: (ChatMessage, FeedbackRating) -> Unit,
    onPermissionResponse: (ChatMessage, Boolean, String?) -> Unit,
    readAloudPlayback: State<ReadAloudPlayback?>,
    onReadAloud: (ChatMessage, ReadAloudScript, Int) -> Unit,
    questionVisible: Boolean,
    questionsEnabled: Boolean,
    asker: String,
    onAnswerQuestion: (ChatMessage, String) -> Unit,
    onReplyToQuestion: (ChatMessage) -> Unit,
    onOpenQuote: (io.github.sirbughunter.agenticwear.model.UserMessagePart.Quote) -> Boolean = { false },
    modifier: Modifier = Modifier,
) {
    if (message.text.isBlank() && message.images.isNotEmpty()) return
    when {
        message.kind == ChatMessageKind.PERMISSION -> PermissionCard(message, approvalMode, permissionPending, onPermissionResponse, modifier)
        message.role == ChatRole.USER -> UserBubble(message, onOpenQuote, modifier, deliveryInReceipt = deliveryInReceipt, sideReceipt = sideReceipt)
        else -> AnswerBlock(message, showFeedback, feedbackSupported, feedback, feedbackPending, feedbackEnabled, onRateMessage, readAloudPlayback, onReadAloud, questionVisible, questionsEnabled, asker, onAnswerQuestion, onReplyToQuestion, modifier)
    }
}

@Composable
private fun UserBubble(message: ChatMessage, onOpenQuote: (io.github.sirbughunter.agenticwear.model.UserMessagePart.Quote) -> Boolean,
    modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, deliveryInReceipt: Boolean = false, sideReceipt: StatusKind? = null) {
    val maskText = LocalPrivacyMask.current
    val parts = remember(message.text) { io.github.sirbughunter.agenticwear.model.userMessageParts(message.text) }
    val delivery = userDeliveryLabel(message.delivery)
    val still = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    val opacity by animateFloatAsState(if (message.delivery == "queued") 0.6f else 1f,
        tween(if (still) 0 else 180), label = "queued message")
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        // Like T3: how the message entered the chat sits above it. A queued message stays faint until it starts.
        if (delivery != null && !deliveryInReceipt) Row(Modifier.padding(end = 4.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            val steering = message.delivery == "steer"
            val tint = if (steering) Aw.Working else Aw.TextTertiary
            Icon(if (steering) Icons.AutoMirrored.Rounded.Redo else Icons.Rounded.Schedule, contentDescription = null,
                tint = tint, modifier = Modifier.size(11.dp))
            Text(delivery, color = tint, fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.Medium)
        }
        BubbleWithReceipt(sideReceipt) { Column(
            Modifier
                .graphicsLayer { alpha = opacity }
                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomEnd = 5.dp, bottomStart = 16.dp))
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = "Message options", onClick = onClick) else Modifier)
                .background(Aw.SurfaceHigh)
                .padding(horizontal = 11.dp, vertical = 7.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = (delivery?.let { "$it. " } ?: "") +
                        if (maskText) "Sample message" else "You said: ${io.github.sirbughunter.agenticwear.model.userMessageSpokenText(message.text)}"
                },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (LocalPrivacyMask.current) {
                MarkdownMessageText(remember(message.text) { captureSampleText(message.text) }, color = Aw.Text, accent = Aw.Text,
                    codeBackground = Aw.SurfaceRaised, fontSize = 12.5.sp, lineHeight = 17.sp)
            } else {
                parts.forEach { part ->
                    when (part) {
                        is io.github.sirbughunter.agenticwear.model.UserMessagePart.Text ->
                            MarkdownMessageText(part.text, color = Aw.Text, accent = Aw.Text, codeBackground = Aw.SurfaceRaised,
                                fontSize = 12.5.sp, lineHeight = 17.sp)
                        is io.github.sirbughunter.agenticwear.model.UserMessagePart.Quote -> {
                            QuoteCard(part.quote, part.before) { onOpenQuote(part) }
                            if (part.comment.isNotBlank()) MarkdownMessageText(part.comment, color = Aw.Text, accent = Aw.Text,
                                codeBackground = Aw.SurfaceRaised, fontSize = 12.5.sp, lineHeight = 17.sp)
                        }
                    }
                }
            }
        } }
    }
}

/**
 * A sent message's bubble, right-aligned at up to 88 % of the row, with its receipt just left of its last line: a
 * spinner while sending, then a check that draws itself. It fits in the room the bubble already leaves free and fades
 * out when the reply arrives.
 */
@Composable
private fun BubbleWithReceipt(receipt: StatusKind?, bubble: @Composable () -> Unit) {
    val shown = remember { arrayOfNulls<StatusKind>(1) }
    if (receipt != null) shown[0] = receipt
    val still = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    val visibility by animateFloatAsState(if (receipt != null) 1f else 0f, tween(if (still) 0 else 160), label = "bubble receipt")
    val density = LocalDensity.current
    // Centred on the last line: the bubble's 7 dp bottom padding plus half of its 17 sp line.
    val lineCentre = with(density) { 7.dp.roundToPx() + 17.sp.roundToPx() / 2 }
    val gap = with(density) { 6.dp.roundToPx() }
    Layout(content = {
        bubble()
        Box(if (receipt == null) Modifier.graphicsLayer { alpha = visibility }.clearAndSetSemantics {}
            else Modifier.graphicsLayer { alpha = visibility }.semantics {
                contentDescription = if (receipt == StatusKind.Working) "Sending" else "Sent"
                liveRegion = LiveRegionMode.Polite
            }) {
            shown[0]?.let { StatusIndicator(it) }
        }
    }) { measurables, constraints ->
        val width = constraints.maxWidth
        val message = measurables[0].measure(Constraints(maxWidth = (width * .88f).toInt()))
        val mark = measurables[1].measure(Constraints())
        layout(width, message.height) {
            message.place(width - message.width, 0)
            mark.place((width - message.width - gap - mark.width).coerceAtLeast(0), message.height - lineCentre - mark.height / 2)
        }
    }
}

/**
 * Like T3: a darker inset with the words just before the quote dimmed and the quoted words bright, at most three lines.
 * A tap glides to the quoted reply; when that reply is no longer loaded, the card gives a small shake instead.
 */
@Composable
private fun QuoteCard(quote: String, before: String, onOpen: () -> Boolean) {
    val shake = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = rememberCoroutineScope()
    val lead = before.trimEnd().takeLast(28).let { tail -> if (tail.isBlank()) "" else "…" + tail.trimStart() + " " }
    val styled = remember(quote, lead) {
        androidx.compose.ui.text.buildAnnotatedString {
            withStyle(androidx.compose.ui.text.SpanStyle(color = Aw.TextTertiary)) { append(lead) }
            withStyle(androidx.compose.ui.text.SpanStyle(color = Aw.Text, background = Aw.SurfaceHigh)) { append(quote.replace(Regex("\\s+"), " ")) }
        }
    }
    Text(styled, modifier = Modifier.graphicsLayer { translationX = shake.value }
        .clip(RoundedCornerShape(10.dp)).background(Aw.Surface)
        .clickable(role = Role.Button, onClickLabel = "Show quoted reply") {
            if (!onOpen()) scope.launch {
                for (x in listOf(-6f, 5f, -3f, 0f)) shake.animateTo(x, tween(60))
            }
        }
        .padding(horizontal = 8.dp, vertical = 6.dp),
        fontSize = 11.sp, lineHeight = 15.sp, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AnswerBlock(
    message: ChatMessage,
    showFeedback: Boolean,
    feedbackSupported: Boolean,
    feedback: FeedbackRating?,
    feedbackPending: Boolean,
    feedbackEnabled: Boolean,
    onRateMessage: (ChatMessage, FeedbackRating) -> Unit,
    readAloudPlayback: State<ReadAloudPlayback?>,
    onReadAloud: (ChatMessage, ReadAloudScript, Int) -> Unit,
    questionVisible: Boolean,
    questionsEnabled: Boolean,
    asker: String,
    onAnswerQuestion: (ChatMessage, String) -> Unit,
    onReplyToQuestion: (ChatMessage) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
        val body = questionMessageBody(message)
        // Holding a sentence reads from there; the sentence being read is marked in the text itself.
        if (body.isNotBlank()) {
            ReadAloudReplyText(body, message.id, readAloudPlayback,
                onReadFrom = { script, sentence -> onReadAloud(message, script, sentence) }, modifier = Modifier.fillMaxWidth())
        }
        if (message.questions.isNotEmpty()) QuestionPrompt(message, questionVisible, questionsEnabled, asker, onAnswerQuestion, onReplyToQuestion)
        if (showFeedback) {
            Row(Modifier.offset(x = (-4).dp).semantics { if (feedbackSupported && feedbackPending) stateDescription = "Sending feedback" },
                verticalAlignment = Alignment.CenterVertically) {
                if (feedbackSupported) {
                    FeedbackButton(FeedbackRating.LIKED, feedback == FeedbackRating.LIKED, feedbackPending, feedbackEnabled) { onRateMessage(message, FeedbackRating.LIKED) }
                    FeedbackButton(FeedbackRating.DISLIKED, feedback == FeedbackRating.DISLIKED, feedbackPending, feedbackEnabled) { onRateMessage(message, FeedbackRating.DISLIKED) }
                }
                // Reads from the beginning, in place; it never toggles or stops current playback.
                ReadAloudButton(speaking = false, enabled = body.isNotBlank(), status = null) {
                    readAloudScriptOf(message).takeIf { it.size > 0 }?.let { onReadAloud(message, it, 0) }
                }
            }
            if (feedbackSupported && feedbackPending) ShimmerText("Sending", fontSize = 10.sp)
        }
    }
}

@Composable
private fun ReadAloudButton(speaking: Boolean, enabled: Boolean, status: String?, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    Box(
        Modifier
            // 30 dp in the layout keeps the newest reply close to Reply; the 48 dp touch area reaches into the room below.
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, 30.dp.roundToPx()) { placeable.place(0, 0) }
            }
            .size(width = 38.dp, height = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interactions, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn); onClick()
            }
            .semantics { contentDescription = if (speaking) "Stop reading aloud" else "Read aloud"; stateDescription = if (speaking) status ?: "Preparing voice" else "Not speaking" },
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(Modifier.size(30.dp).pressScale(interactions, .9f, CircleShape).clip(CircleShape).background(if (speaking) Aw.SurfaceRaised else androidx.compose.ui.graphics.Color.Transparent), contentAlignment = Alignment.Center) {
            Icon(if (speaking) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null,
                tint = if (speaking) Aw.Text else Aw.TextTertiary, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun FeedbackButton(rating: FeedbackRating, selected: Boolean, pending: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val interactive = enabled && !pending
    val liked = rating == FeedbackRating.LIKED
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(width = 38.dp, height = 48.dp)
            .clickable(enabled = interactive, role = Role.Button, interactionSource = interactions, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn); onClick()
            }
            .semantics {
                this.selected = selected
                contentDescription = if (liked) "Like this response" else "Dislike this response"
                stateDescription = when { pending -> "Feedback sending"; selected -> "Selected"; else -> "Not selected" }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(30.dp).pressScale(interactions, .9f, CircleShape).clip(CircleShape).background(if (selected) Aw.SurfaceRaised else androidx.compose.ui.graphics.Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (liked) (if (selected) Icons.Rounded.ThumbUp else Icons.Outlined.ThumbUp) else (if (selected) Icons.Rounded.ThumbDown else Icons.Outlined.ThumbDown), contentDescription = null,
                tint = if (selected) Aw.Text else Aw.TextTertiary,
                modifier = Modifier.size(16.dp).graphicsLayer { alpha = if (interactive || selected) 1f else .5f },
            )
        }
    }
}


/** Small status pill: 30 dp visual, 44 dp touch, and the layout only reports visual height + 4 dp (touch overflows). */
@Composable
private fun StatusPill(label: String?, enabled: Boolean, icon: Boolean = false, onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(Modifier.layout { m, c ->
        val pl = m.measure(c.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
        val h = 34.dp.roundToPx()
        layout(pl.width, h) { pl.placeRelative(0, (h - pl.height) / 2) }
    }) {
        Box(Modifier.heightIn(min = 44.dp).then(if (icon) Modifier.widthIn(min = 44.dp) else Modifier)
            .clickable(interactionSource = press, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { if (icon) contentDescription = "Dismiss" }, contentAlignment = Alignment.Center) {
            if (icon) Box(Modifier.size(30.dp).pressScale(press, 0.92f, CircleShape).clip(CircleShape).background(Aw.SurfaceHigh), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(16.dp))
            } else Box(Modifier.height(30.dp).pressScale(press, 0.95f, Aw.PillShape).clip(Aw.PillShape).background(Aw.SurfaceHigh).padding(horizontal = 12.dp).graphicsLayer { alpha = if (enabled) 1f else .45f },
                contentAlignment = Alignment.Center) {
                Text(label.orEmpty(), color = Aw.Text, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

/** Centred row of pills with a 6 dp gap. */
@Composable
private fun StatusPillRow(content: @Composable () -> Unit) {
    Layout(content) { measurables, c ->
        val gap = 6.dp.roundToPx()
        val ps = measurables.map { it.measure(c.copy(minWidth = 0, minHeight = 0)) }
        val row = ps.sumOf { it.width } + gap * (ps.size - 1).coerceAtLeast(0)
        layout(row, ps.maxOfOrNull { it.height } ?: 0) { var x = 0; ps.forEach { it.placeRelative(x, 0); x += it.width + gap } }
    }
}

/** The label above a user message sent mid-turn, matching T3's wording. */
internal fun userDeliveryLabel(delivery: String?): String? = when (delivery) {
    "steer" -> "Steering"
    "queued" -> "Queued"
    else -> null
}

/** Placeholder lines while a chat's history loads, in the shape of a conversation. The shimmer uses the shared clock. */
@Composable
private fun ChatSkeleton(chatId: String) {
    val clock = rememberGridSeconds()
    val still = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    val blocks = remember(chatId) { skeletonBlocks(chatId.hashCode()) }
    Column(Modifier.fillMaxWidth().semantics { contentDescription = "Loading conversation" }.padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Each block is laid out like the message it stands for: your prompt sits on the right as one block,
        // its lines start at the same left edge, and the last line is shorter, like text in a bubble.
        blocks.forEach { (mine, blockWidth, lines) ->
            Column(Modifier.fillMaxWidth(blockWidth).align(if (mine) Alignment.End else Alignment.Start),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                lines.forEach { width ->
                    val skelBase = Aw.Surface
                    val skelHighlight = Aw.SurfaceHigh
                    Box(Modifier.fillMaxWidth(width).height(11.dp).clip(RoundedCornerShape(6.dp)).drawBehind {
                        val p = if (still) .5f else clock?.let { (it.value % 1.4f) / 1.4f } ?: .5f
                        drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(
                            0f to skelBase, (p - .2f).coerceIn(0f, 1f) to skelBase, p to skelHighlight,
                            (p + .2f).coerceIn(0f, 1f) to skelBase, 1f to skelBase, startX = -size.width * .3f, endX = size.width * 1.3f))
                    })
                }
            }
        }
    }
}

/**
 * The skeleton's shape, stable per chat: two four-line replies around your two-line prompt, shaped like real wrapped
 * text. Neighbouring lines differ only a little, alternating a bit shorter and a bit longer; the last line is a little
 * shorter still. Widths differ from chat to chat, as real messages would.
 */
internal fun skeletonBlocks(seed: Int): List<Triple<Boolean, Float, List<Float>>> {
    val random = kotlin.random.Random(seed)
    fun between(low: Float, high: Float) = low + random.nextFloat() * (high - low)
    fun reply(): List<Float> {
        val lines = mutableListOf(between(.86f, .97f))
        var shorter = random.nextBoolean()
        repeat(2) {
            val step = between(.03f, .09f)
            lines += (lines.last() + if (shorter) -step else step).coerceIn(.78f, 1f)
            shorter = !shorter
        }
        lines += (lines.last() - between(.08f, .22f)).coerceAtLeast(.5f)   // the paragraph's last line
        return lines
    }
    val prompt = Triple(true, between(.54f, .7f), listOf(1f, between(.7f, .9f)))
    return listOf(Triple(false, 1f, reply()), prompt, Triple(false, 1f, reply()))
}
