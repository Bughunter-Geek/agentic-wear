package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.hasNewerStoppedActivity
import io.github.sirbughunter.agenticwear.model.isAnsweredLocally
import io.github.sirbughunter.agenticwear.model.submissionStatusLabel

internal data class ChatStatusObservation(val status: SessionStatus, val observedAtMillis: Long, val compacting: Boolean = false) {
    val workingLabel: String get() = if (status == SessionStatus.ACTIVE && compacting) "Compacting session" else "Thinking"
}

/** Compare host observations for this exact chat, never activity age or Watch receipt time. */
internal fun chatStatusObservation(state: WearUiState): ChatStatusObservation? {
    val chat = state.chat?.takeIf { it.threadId == state.selectedThreadId }
    val session = state.sessions.firstOrNull { it.id == state.selectedThreadId }
    val inventoryAt = state.sessionsGeneratedAtMillis
    val observation = when {
        session != null && inventoryAt > 0L && (chat == null || inventoryAt > chat.generatedAtMillis) ->
            ChatStatusObservation(session.status, inventoryAt, session.status == SessionStatus.ACTIVE && session.compacting)
        chat != null -> ChatStatusObservation(chat.status, chat.generatedAtMillis, chat.status == SessionStatus.ACTIVE && chat.compacting)
        else -> null
    }
    // A delayed inventory must not label a newer authenticated running event idle.
    val running = io.github.sirbughunter.agenticwear.model.visibleSubmissions(state.submittedTurns
        .filter { it.threadId == state.selectedThreadId })
        .filter { it.phase == io.github.sirbughunter.agenticwear.model.SubmissionPhase.RUNNING }
        .maxByOrNull { it.statusObservedAtMillis }
    return if (running != null && running.statusObservedAtMillis > (observation?.observedAtMillis ?: 0L))
        ChatStatusObservation(SessionStatus.ACTIVE, running.statusObservedAtMillis, observation?.compacting == true)
    else observation
}


/** How long a Dot may stay quiet before the Watch says its reply did not arrive. */
internal const val DOT_REPLY_GRACE_MILLIS = 3 * 60 * 1000L

internal data class ChatWorkingPresentation(
    val loading: Boolean,
    val questionPending: Boolean,
    val permissionPending: Boolean,
    val isDot: Boolean,
    val showWorking: Boolean,
    val compacting: Boolean,
    val deliveryLabel: String?,
) {
    val workingLabel: String get() = if (compacting) "Compacting session" else "Thinking"
    val showActivity: Boolean get() = showWorking || questionPending || permissionPending
    val waitingLabel: String? get() = when {
        permissionPending -> "Waiting for approval"
        questionPending -> "Waiting for your reply"
        else -> null
    }

}

/** One decision drives both the activity label and its visual indicator. Delivery state is separate. */
internal fun chatWorkingPresentation(
    state: WearUiState,
    messages: List<ChatMessage>,
    submission: SubmittedTurn?,
    activity: ChatStatusObservation?,
): ChatWorkingPresentation {
    val chat = state.chat?.takeIf { it.threadId == state.selectedThreadId }
    val loading = isChatHistoryLoading(state)
    val knownQuestion = messages.any { it.needsAnswer && !it.isAnsweredLocally(state.answeredQuestionItems) }
    val knownPermission = messages.any { it.kind == ChatMessageKind.PERMISSION && !it.resolved && it.lastOfferedControls == null }
    val question = !loading && knownQuestion
    val permission = !loading && knownPermission
    val isDot = state.selectedSession?.source == "dot" || chat?.threadId?.startsWith("dot:") == true
    val phase = submission?.phase
    val browserAwaitingReply = isDot && (submission?.let {
        it.phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING) &&
            (!it.hasNewerStoppedActivity(activity?.status, activity?.observedAtMillis ?: 0L) ||
                // A Dot page exposes no running state, so idle right after sending says nothing about
                // its reply. A reported error still ends the wait at once.
                (activity?.status == SessionStatus.IDLE &&
                    (activity.observedAtMillis) - it.createdAtMillis < DOT_REPLY_GRACE_MILLIS))
    } == true)
    // Final-answer content is not a terminal activity event. It may precede
    // completion or belong to earlier history while the host starts more work.
    val replyArrived = submission != null && hasVisibleReply(submission, messages, isDot)
    // Partial inline history can carry a fresh ACTIVE state while its full
    // window is still arriving. Keep work visible, but do not make incomplete
    // question/permission controls actionable or treat a missing history as activity.
    val activePartial = loading && chat?.partial == true && !chat.historyLoading &&
        state.openingChatThreadId == null && activity?.status == SessionStatus.ACTIVE
    val working = (!loading || activePartial) && !knownQuestion && !knownPermission &&
        (activity?.status == SessionStatus.ACTIVE || (!loading && browserAwaitingReply && !replyArrived))
    val compacting = working && activity?.compacting == true
    val localOnly = phase == SubmissionPhase.SENDING || phase == SubmissionPhase.QUEUED
    // A message this watch holds (not confirmed, or not sent) is known here, not read from the chat: it shows even
    // while the chat cannot be read, and is never hidden behind a question or approval.
    val held = phase == SubmissionPhase.UNCERTAIN || phase == SubmissionPhase.FAILED
    val delivery = if (submission == null || (!held && (question || permission || (loading && !localOnly)))) null else {
        val label = submissionStatusLabel(
            submission, state.checkingTurnRequestId == submission.requestId, chat,
            activity?.status, activity?.observedAtMillis ?: 0L,
        )
        when {
            replyArrived && phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING, SubmissionPhase.COMPLETED) -> null
            label == "Reply received" -> null
            working && phase in setOf(SubmissionPhase.ACCEPTED,
                SubmissionPhase.RUNNING,
                SubmissionPhase.COMPLETED) -> null
            isDot && label == "Sent · syncing reply" -> "Still waiting · check status"
            label == "Thinking" -> "Sent · awaiting response"
            else -> label
        }
    }
    return ChatWorkingPresentation(loading, question, permission, isDot, working, compacting, delivery)
}

/** Receipt, history and inventory can reach the Watch in any order. Match visible content to this send. */
private fun hasVisibleReply(send: SubmittedTurn, messages: List<ChatMessage>, isDot: Boolean): Boolean {
    val userIndex = messages.indexOfLast { it.role == ChatRole.USER &&
        (it.watchRequestId == send.requestId || it.id == send.requestId || it.id == send.nativeMessageId) }
    val turn = send.nativeTurnId ?: messages.getOrNull(userIndex)?.turnId
    return messages.indices.any { index ->
        val row = messages[index]
        row.role == ChatRole.ASSISTANT && row.kind == ChatMessageKind.MESSAGE && row.questions.isEmpty() &&
            (row.phase == ChatPhase.FINAL_ANSWER || row.liveAnswer) &&
            (row.text.isNotBlank() || row.images.isNotEmpty()) &&
            index > userIndex && (row.turnId == turn || (isDot && userIndex >= 0))
    }
}
