package io.github.sirbughunter.agenticwear.ui

/** Show the selected chat immediately; loading its history must not affect a separate call. */
internal fun beginOpeningChat(state: WearUiState, threadId: String): WearUiState = state.copy(
    screen = WearScreen.CHAT,
    selectedThreadId = threadId,
    chat = state.chat?.takeIf { it.threadId == threadId },
    pending = true,
    openingChatThreadId = threadId,
    error = null,
    chatOpeningError = null,
    failedOpenThreadId = state.failedOpenThreadId?.takeIf { it != threadId },
)

/** Release the opening screen and publish its acknowledged history together. */
internal fun finishOpeningChat(state: WearUiState, ready: io.github.sirbughunter.agenticwear.model.ChatSnapshot?): WearUiState {
    val received = ready?.takeIf { it.threadId == state.selectedThreadId && it.hasReadyHistory }
    val current = state.chat
    val chat = if (received != null && (current?.threadId != received.threadId ||
        !current.hasReadyHistory || current.generatedAtMillis < received.generatedAtMillis)) received else current
    return state.copy(chat = chat, pending = false, openingChatThreadId = null)
}

/** A failed history read must leave voice, recording and any preserved submission alone. */
internal fun chatReadFailureState(state: WearUiState, threadId: String, message: String): WearUiState =
    if (state.screen == WearScreen.CHAT && state.selectedThreadId == threadId) {
        state.copy(error = message, chatOpeningError = message, failedOpenThreadId = threadId, showErrorDetails = false)
    } else state

/** The chat could not be opened: its own read failed, and that failure is what the chat shows now. */
internal fun chatOpeningFailed(state: WearUiState): Boolean =
    state.selectedThreadId != null && state.error != null && state.error == state.chatOpeningError && !sendInFlight(state)

/**
 * A message to the selected chat is on its way. Its own outcome (sent, not sent, unconfirmed) is what the chat shows;
 * a background refresh that fails meanwhile waits until the send has settled instead of stacking a second error on it.
 */
internal fun sendInFlight(state: WearUiState): Boolean =
    state.selectedThreadId != null && (state.sendingDraft?.threadId == state.selectedThreadId ||
        state.submittedTurns.any { it.threadId == state.selectedThreadId &&
            it.phase == io.github.sirbughunter.agenticwear.model.SubmissionPhase.SENDING })

/**
 * The chat list shows a failed open in red while the bridge still reports the chat as unavailable; once the bridge
 * sees it again (ready or working), that newer fact wins.
 */
internal fun chatOpenFailedInList(state: WearUiState, session: io.github.sirbughunter.agenticwear.model.AgentSession): Boolean =
    session.openFailed || session.id == state.failedOpenThreadId &&
        session.status in setOf(io.github.sirbughunter.agenticwear.model.SessionStatus.NOT_LOADED, io.github.sirbughunter.agenticwear.model.SessionStatus.ERROR)

/** A blocked review is informational: it must not cancel a send, a question, or a voice session. */
internal fun draftReviewFailureState(state: WearUiState, message: String): WearUiState =
    state.copy(error = message, showErrorDetails = false)

internal fun draftReviewBlockedMessage(state: WearUiState): String = when {
    state.recording -> "Finish the recording before reviewing a saved draft. Your drafts are kept."
    state.transcribing -> "Wait for transcription to finish before reviewing a saved draft. Your drafts are kept."
    state.cloudSelectionRefreshing -> "Wait for the chat settings check to finish before reviewing a saved draft. Your drafts are kept."
    state.pendingQuestionReply != null -> "Finish or cancel your question reply before reviewing a saved draft. Your drafts are kept."
    else -> "Wait for the current message or chat action to finish before reviewing a saved draft. Your drafts are kept."
}

/** The provisional echo belongs to one draft only, including when preparation fails. */
internal fun clearProvisionalDraft(state: WearUiState, draftId: String): WearUiState =
    if (state.sendingDraft?.requestId == draftId) state.copy(sendingDraft = null) else state

internal fun preparedChatSend(state: WearUiState, draftId: String, deliveryId: String,
    submissions: List<io.github.sirbughunter.agenticwear.model.SubmittedTurn>): WearUiState {
    if (state.sendingDraft?.requestId != draftId) return state.copy(submittedTurns = submissions)
    val liveIds = submissions.mapTo(mutableSetOf()) { it.requestId }
    val aliases = state.outgoingBubbleIds.filterKeys { it in liveIds }
    return state.copy(sendingDraft = null, submittedTurns = submissions,
        outgoingBubbleIds = aliases + (deliveryId to (aliases[deliveryId] ?: draftId)))
}

/** A completed submission or queued handoff releases its foreground lock only when no newer action owns it. */
internal fun finishForegroundSubmission(state: WearUiState, originalThreadId: String?, acceptedThreadId: String,
    repositoryPending: Boolean): WearUiState {
    val sameChat = state.selectedThreadId == originalThreadId ||
        originalThreadId == null && state.selectedThreadId == acceptedThreadId
    return if (!repositoryPending && sameChat && state.screen == WearScreen.CHAT && state.sendingDraft == null &&
        !state.cloudSelectionRefreshing && state.openingChatThreadId == null && !state.recording && !state.transcribing &&
        state.pendingQuestionReply == null && state.voiceLoop == io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase.IDLE)
        state.copy(pending = false) else state
}

/** Merge a completed preference read without resurrecting a transient action that finished meanwhile. */
internal fun mergeReloadState(before: WearUiState, latest: WearUiState, restored: WearUiState,
    effectiveScreen: WearScreen, transcriptReady: Boolean, transcriptionFailed: Boolean, elapsedMillis: Long?): WearUiState {
    if (latest.screen != before.screen || latest.selectedThreadId != before.selectedThreadId || latest.transcript != before.transcript)
        return latest
    val actionChanged = latest.pending != before.pending || latest.sendingDraft != before.sendingDraft ||
        latest.cloudSelectionRefreshing != before.cloudSelectionRefreshing || latest.openingChatThreadId != before.openingChatThreadId ||
        latest.recording != before.recording || latest.transcribing != before.transcribing || latest.pendingQuestionReply != before.pendingQuestionReply
    val timerChanged = latest.recording != before.recording || latest.transcribing != before.transcribing ||
        latest.transcriptionElapsedMillis != before.transcriptionElapsedMillis
    // A preference read can start on a preview and finish after the foreground read opened the full history.
    val visible = latest.chat
    val read = restored.chat
    val historyChanged = latest.chat !== before.chat || latest.openingChatThreadId != before.openingChatThreadId
    val keepNewer = historyChanged && visible != null && visible.threadId == restored.selectedThreadId &&
        (read?.threadId != visible.threadId || read.generatedAtMillis < visible.generatedAtMillis ||
            read.generatedAtMillis == visible.generatedAtMillis && visible.hasReadyHistory && !read.hasReadyHistory)
    return restored.copy(
        chat = if (keepNewer) visible else read,
        dismissedBrowserDrafts = if (latest.dismissedBrowserDrafts != before.dismissedBrowserDrafts)
            latest.dismissedBrowserDrafts else restored.dismissedBrowserDrafts,
        draftLeaveConfirmation = latest.draftLeaveConfirmation?.takeIf {
            effectiveScreen == WearScreen.TRANSCRIPT && restored.transcript == it.draft
        },
        pending = if (actionChanged) latest.pending else restored.pending,
        openingChatThreadId = latest.openingChatThreadId?.takeIf { it == restored.selectedThreadId },
        cloudSelectionRefreshing = latest.cloudSelectionRefreshing,
        checkingTurnRequestId = latest.checkingTurnRequestId,
        sessionsRefreshing = latest.sessionsRefreshing,
        sessionsRefreshError = latest.sessionsRefreshError,
        alertReadOnly = latest.alertReadOnly && effectiveScreen == WearScreen.ALERT,
        latestAlert = if (latest.alertReadOnly && effectiveScreen == WearScreen.ALERT) latest.latestAlert else restored.latestAlert,
        appUpdate = latest.appUpdate.copy(enabled = restored.appUpdate.enabled),
        sendingDraft = latest.sendingDraft,
        outgoingBubbleIds = latest.outgoingBubbleIds,
        submittedTurns = if (latest.submittedTurns != before.submittedTurns) latest.submittedTurns else restored.submittedTurns,
        answeredQuestionItems = latest.answeredQuestionItems,
        pendingQuestionReply = latest.pendingQuestionReply,
        showInstallPermissionPrompt = latest.showInstallPermissionPrompt,
        feedbackPendingMessageId = latest.feedbackPendingMessageId,
        error = if (latest.error != before.error) latest.error else restored.error,
        // The opening failure is recorded with the chat's error, whichever of the two states saw it first.
        chatOpeningError = restored.chatOpeningError ?: latest.chatOpeningError,
        failedOpenThreadId = if (latest.failedOpenThreadId != before.failedOpenThreadId) latest.failedOpenThreadId else restored.failedOpenThreadId,
        showErrorDetails = if (latest.error != before.error) latest.showErrorDetails else restored.error != null && latest.showErrorDetails,
        recording = latest.recording && !transcriptReady,
        transcribing = latest.transcribing && !transcriptReady && !transcriptionFailed,
        transcriptionElapsedMillis = if (timerChanged) latest.transcriptionElapsedMillis else elapsedMillis,
        voiceLevel = if (transcriptReady || transcriptionFailed) 0f else latest.voiceLevel,
        voiceMeter = if (transcriptReady || transcriptionFailed) 0f else latest.voiceMeter,
        voiceLoop = latest.voiceLoop,
        speakingMessageId = latest.speakingMessageId,
        readAloudStatus = latest.readAloudStatus,
        readAloudSpeed = latest.readAloudSpeed,
        readAloudVolume = latest.readAloudVolume,
        showReadAloudVolumeButtons = latest.showReadAloudVolumeButtons,
        screen = if (latest.voiceLoop != io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase.IDLE) latest.screen else restored.screen,
    )
}

/** Loading a saved conversation must not claim the model is thinking. */
internal fun isChatHistoryLoading(state: WearUiState): Boolean =
    state.openingChatThreadId == state.selectedThreadId && state.openingChatThreadId != null ||
        state.chat?.takeIf { it.threadId == state.selectedThreadId }?.let { !it.hasReadyHistory } == true ||
        state.chat?.takeIf { it.threadId == state.selectedThreadId } == null && state.pending

/** Only an authoritative ready history can establish that this conversation is empty. */
internal fun isChatHistoryEmpty(state: WearUiState): Boolean = !isChatHistoryLoading(state) &&
    state.chat?.takeIf { it.threadId == state.selectedThreadId }?.let {
        !it.historyLoading && !it.partial && it.messages.isEmpty() && it.paragraphs.isEmpty()
    } == true

/** Receipt lookup never holds the foreground send lock or consumes an editable draft. */
internal fun beginReadOnlyDeliveryCheck(state: WearUiState, requestId: String): WearUiState =
    if (state.checkingTurnRequestId != null || state.pending) state else
        state.copy(checkingTurnRequestId = requestId, error = null)

/** A late failure belongs only to its original visible chat and unchanged review. */
internal fun endReadOnlyDeliveryCheck(
    state: WearUiState, requestId: String, originThreadId: String?,
    originDraft: io.github.sirbughunter.agenticwear.model.Transcript?,
    sameChatGeneration: Boolean, failure: String?,
): WearUiState {
    if (state.checkingTurnRequestId != requestId) return state
    val ownsError = sameChatGeneration && state.screen == WearScreen.CHAT && !state.pending &&
        state.sendingDraft == null && !state.cloudSelectionRefreshing &&
        state.selectedThreadId == originThreadId && state.transcript == originDraft
    return state.copy(checkingTurnRequestId = null,
        error = if (ownsError && failure != null) failure else state.error)
}

/** A send receipt may update its own chat only while the original view/draft still owns it. */
internal fun shouldFollowSubmittedChat(state: WearUiState, generation: Int, currentGeneration: Int,
    originalThreadId: String?, acceptedThreadId: String, originalDraft: io.github.sirbughunter.agenticwear.model.Transcript?): Boolean =
    generation == currentGeneration && state.screen == WearScreen.CHAT &&
        (state.selectedThreadId == originalThreadId || originalThreadId == null && state.selectedThreadId == acceptedThreadId) &&
        (state.transcript == null || state.transcript == originalDraft)
