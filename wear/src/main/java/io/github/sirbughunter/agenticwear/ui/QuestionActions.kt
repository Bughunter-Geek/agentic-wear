package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*

/** An in-app option tap sends only an option from the current, actionable question. */
internal fun questionChoiceForSend(state: WearUiState, message: ChatMessage, answer: String): QuestionAnswer? {
    if (state.pending || isChatHistoryLoading(state)) return null
    val chat = state.chat?.takeIf { it.threadId == state.selectedThreadId } ?: return null
    val current = chat.messages.firstOrNull { it.id == message.id && it.questionItemId == message.questionItemId } ?: return null
    if (!current.needsAnswer || current.isAnsweredLocally(state.answeredQuestionItems)) return null
    val option = current.questions.first().options.firstOrNull { it == answer && it.isNotBlank() } ?: return null
    return QuestionAnswer(chat.threadId, current.questionItemId!!, 0, current.questions.first().title, option)
}

/** Echo the answer immediately; only the draft being submitted may be cleared. */
internal fun beginQuestionAnswer(state: WearUiState, answer: QuestionAnswer, requestId: String, nowMillis: Long): WearUiState =
    state.copy(
        screen = WearScreen.CHAT, selectedThreadId = answer.threadId, pending = true, error = null, sendNotice = null,
        answeredQuestionItems = state.answeredQuestionItems + answer.questionItemId,
        pendingQuestionReply = state.pendingQuestionReply?.takeUnless {
            it.threadId == answer.threadId && it.questionItemId == answer.questionItemId
        },
        transcript = state.transcript?.takeUnless { it.requestId == requestId }, replyingFromChat = false,
        sendingDraft = SubmittedTurn(requestId, answer.threadId,
            optimisticQuestionReplyText(answer.question, answer.answer), nowMillis),
    )
