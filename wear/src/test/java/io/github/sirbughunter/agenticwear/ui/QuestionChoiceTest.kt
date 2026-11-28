package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test

class QuestionChoiceTest {
    private val message = ChatMessage("item", "turn", ChatRole.ASSISTANT, "Which?", ChatPhase.FINAL_ANSWER,
        questions = listOf(ChatQuestion("Which?", listOf("A", "B"))), questionItemId = "item")
    private val state = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat",
        chat = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 100, messages = listOf(message)))
    private val answer = QuestionAnswer("chat", "item", 0, "Which?", "B")
    @Test fun `a current suggested answer prepares the exact question payload directly`() {
        assertEquals(answer, questionChoiceForSend(state, message, "B"))
        val sent = beginQuestionAnswer(state, answer, "request", 200)
        assertEquals(WearScreen.CHAT, sent.screen)
        assertTrue(sent.pending)
        assertTrue(sent.answeredQuestionItems.contains("item"))
        val echo = sent.sendingDraft!!
        assertEquals("> Which?\nB", echo.text)
        assertEquals("request", echo.requestId)
    }
    @Test fun `a second tap and an already answered question cannot prepare another send`() {
        assertNull(questionChoiceForSend(state.copy(pending = true), message, "B"))
        assertNull(questionChoiceForSend(state.copy(answeredQuestionItems = setOf("item")), message, "B"))
        assertNull(questionChoiceForSend(state.copy(chat = state.chat!!.copy(messages = listOf(message.copy(answered = true)))), message, "B"))
    }
    @Test fun `a loading canceled or different chat question cannot send`() {
        assertNull(questionChoiceForSend(state.copy(openingChatThreadId = "chat"), message, "B"))
        assertNull(questionChoiceForSend(state.copy(selectedThreadId = "other"), message, "B"))
        assertNull(questionChoiceForSend(state.copy(chat = state.chat!!.copy(messages = emptyList())), message, "B"))
        assertNull(questionChoiceForSend(state, message.copy(questionItemId = "other"), "B"))
    }
    @Test fun `only the canonical displayed option is accepted by the choice path`() {
        assertNull(questionChoiceForSend(state, message, "Unexpected injected answer"))
        assertNull(questionChoiceForSend(state, message, "  "))
        assertEquals(answer, questionChoiceForSend(state, message.copy(questions = listOf(ChatQuestion("Changed title", listOf("B")))), "B"))
    }
    @Test fun `sending a composed answer clears only that matching review draft`() {
        val draft = Transcript("request", "B", "chat")
        val current = state.copy(screen = WearScreen.TRANSCRIPT, transcript = draft,
            pendingQuestionReply = PendingQuestionReply("chat", "item", 0, "Which?"))
        val sent = beginQuestionAnswer(current, answer, "request", 200)
        assertNull(sent.transcript)
        assertNull(sent.pendingQuestionReply)
    }
    @Test fun `an immediate choice preserves unrelated saved drafts and question context`() {
        val draft = Transcript("unrelated", "Preserved draft", "other")
        val pending = PendingQuestionReply("other", "other-question", 0, "Other?")
        val sent = beginQuestionAnswer(state.copy(transcript = draft, pendingQuestionReply = pending), answer, "request", 200)
        assertEquals(draft, sent.transcript)
        assertEquals(pending, sent.pendingQuestionReply)
    }
}
