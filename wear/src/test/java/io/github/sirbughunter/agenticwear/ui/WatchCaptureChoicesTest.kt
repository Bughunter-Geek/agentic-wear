package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchCaptureChoicesTest {
    private fun chat(id: String, opened: Long = 0) = AgentSession(id, "Chat $id", 1_000L + opened, SessionStatus.IDLE, false, false)

    @Test fun `the open chat comes first, then recently used chats, then the rest on request`() {
        val chats = (1..20).map { chat("c$it") }
        val open = WatchCaptureDestination("c5", "Chat c5", isCurrentChat = true)
        val choices = watchCaptureChoices(open, chats)
        assertEquals(listOf("c5", "c1", "c2", "c3", "c4", "c6", "c7", "c8"), choices.recent.map { it.threadId })
        assertEquals((9..20).map { "c$it" }, choices.more.map { it.threadId })
        assertTrue(choices.recent.first().isCurrentChat)
    }

    @Test fun `without an open chat the recent list is all recently used chats, without duplicates`() {
        val chats = listOf(chat("a"), chat("b"), chat("a"), chat("c"))
        val choices = watchCaptureChoices(null, chats, recentLimit = 2)
        assertEquals(listOf("a", "b"), choices.recent.map { it.threadId })
        assertEquals(listOf("c"), choices.more.map { it.threadId })
    }

    @Test fun `recently used order comes from the watch's own chat history, not only from active chats`() {
        val now = 100_000L
        val idleButJustUsed = chat("used").copy(updatedAtMillis = 1_000L)
        val activeElsewhere = chat("busy").copy(updatedAtMillis = 50_000L, status = SessionStatus.ACTIVE)
        val ordered = newestSessions(listOf(activeElsewhere, idleButJustUsed), lastOpened = mapOf("used" to 99_000L), now = now)
        assertEquals("used", watchCaptureChoices(null, ordered).recent.first().threadId)
    }
}
