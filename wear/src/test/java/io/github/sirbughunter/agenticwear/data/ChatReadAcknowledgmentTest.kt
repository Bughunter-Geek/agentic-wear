package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.*
import org.junit.Test
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus

class ChatReadAcknowledgmentTest {
    @Test fun matchingReadSurvivesNewerUncorrelatedStream() {
        assertTrue(isAcknowledgedChatRead("read-new", null, "read-new"))
        assertTrue(isAcknowledgedChatRead("read-new", "read-new", null))
    }
    @Test fun staleReadAndUncorrelatedStreamCannotAcknowledgeNewRequest() {
        assertFalse(isAcknowledgedChatRead("read-new", null, "read-old"))
        assertFalse(isAcknowledgedChatRead("read-new", "read-old", null))
    }
    @Test fun loadingReplyDoesNotCompleteHistoryRead() {
        val loading = ChatSnapshot("chat", "Chat", SessionStatus.IDLE, emptyList(), 1L,
            requestId = "read", historyLoading = true)
        assertFalse(isReadyChatRead("read", "chat", loading, "read"))
        assertTrue(isReadyChatRead("read", "chat", loading.copy(requestId = null, historyLoading = false), "read"))
    }
    @Test fun staleCorrelatedReplyCanAcknowledgeNewerReadyHistoryWithoutReplacingIt() {
        val newer = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 2L)
        assertTrue(isReadyChatRead("read", "chat", newer, "read"))
        assertFalse(isReadyChatRead("read", "another-chat", newer, "read"))
        assertFalse(isReadyChatRead("read", "chat", newer, "older-read"))
    }

    @Test fun partialOrTruncatedHistoryNeverAcknowledgesAReadyRead() {
        val full = ChatSnapshot("chat", "Chat", SessionStatus.IDLE, emptyList(), 1L, requestId = "read")
        assertFalse(isReadyChatRead("read", "chat", full.copy(partial = true), "read"))
        val message = io.github.sirbughunter.agenticwear.model.ChatMessage("answer", "turn",
            io.github.sirbughunter.agenticwear.model.ChatRole.ASSISTANT, "Preview",
            io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER, truncated = true)
        assertFalse(isReadyChatRead("read", "chat", full.copy(messages = listOf(message)), "read"))
    }

}
