package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test

class ChatStatusPolicyTest {
    private val cached = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 100L)
    private fun state(status: SessionStatus, inventoryAt: Long) = WearUiState(selectedThreadId = "chat", chat = cached,
        sessions = listOf(AgentSession("chat", "Chat", 1L, status, false, true)), sessionsGeneratedAtMillis = inventoryAt)

    @Test fun `newer exact chat inventory corrects cached thinking when a chat reopens`() {
        val reopened = beginOpeningChat(state(SessionStatus.IDLE, 200), "chat")
        assertTrue(isChatHistoryLoading(reopened))
        val ready = reopened.copy(openingChatThreadId = null, pending = false)
        assertEquals(SessionStatus.IDLE, chatStatusObservation(ready)!!.status)
        assertEquals(200L, chatStatusObservation(ready)!!.observedAtMillis)
        assertEquals(SessionStatus.ACTIVE, ready.chat!!.status)
    }

    @Test fun `newer chat status beats stale idle inventory including on ties`() {
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(state(SessionStatus.IDLE, 99))!!.status)
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(state(SessionStatus.IDLE, 100))!!.status)
        assertEquals(SessionStatus.IDLE, chatStatusObservation(state(SessionStatus.ACTIVE, 100)
            .copy(chat = cached.copy(status = SessionStatus.IDLE, generatedAtMillis = 200)))!!.status)
    }

    @Test fun `watch receipt times and unrelated sessions are never status evidence`() {
        val value = state(SessionStatus.IDLE, 0).copy(sessionsUpdatedAtMillis = Long.MAX_VALUE)
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(value)!!.status)
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(state(SessionStatus.IDLE, 200)
            .copy(sessions = listOf(AgentSession("other", "Other", 1000, SessionStatus.IDLE, false, true))))!!.status)
    }

    @Test fun `fresh running error and unknown remain distinct without timeout based idle`() {
        for (status in listOf(SessionStatus.ACTIVE, SessionStatus.ERROR, SessionStatus.NOT_LOADED)) {
            assertEquals(status, chatStatusObservation(state(status, 200))!!.status)
        }
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(WearUiState(selectedThreadId = "chat", chat = cached))!!.status)
    }

    @Test fun `incomplete cached previews keep loading semantics and cannot establish emptiness`() {
        val partial = WearUiState(selectedThreadId = "chat", chat = cached.copy(partial = true))
        assertTrue(isChatHistoryLoading(partial))
        assertFalse(isChatHistoryEmpty(partial))
        val message = ChatMessage("answer", "turn", ChatRole.ASSISTANT, "Preview", ChatPhase.FINAL_ANSWER, truncated = true)
        assertTrue(isChatHistoryLoading(partial.copy(chat = cached.copy(messages = listOf(message)))))
    }
    @Test fun `a newer authenticated running event prevents false idle from delayed inventory`() {
        val running = SubmittedTurn("send", "chat", "Original draft", 1L, SubmissionPhase.RUNNING,
            statusObservedAtMillis = 300)
        val current = state(SessionStatus.IDLE, 200).copy(submittedTurns = listOf(running))
        assertEquals(SessionStatus.ACTIVE, chatStatusObservation(current)!!.status)
        assertEquals(300L, chatStatusObservation(current)!!.observedAtMillis)
        assertEquals(SessionStatus.IDLE, chatStatusObservation(current.copy(sessionsGeneratedAtMillis = 400))!!.status)
    }

}
