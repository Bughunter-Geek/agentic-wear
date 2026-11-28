package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import org.junit.Assert.*
import org.junit.Test

class ChatInteractionsTest {
    private val now = 1_800_000_000_000L

    @Test fun `only confirmed sends with an identified chat count`() {
        for (phase in SubmissionPhase.entries) {
            val item = SubmittedTurn("request", "chat", "not stored in ranking", now, phase)
            val event = confirmedChatInteraction(item)
            if (phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING, SubmissionPhase.COMPLETED))
                assertEquals(ChatInteraction("send:request", "chat", now), event)
            else assertNull(event)
        }
        assertNull(confirmedChatInteraction(SubmittedTurn("new", null, "text", now, SubmissionPhase.ACCEPTED)))
    }

    @Test fun `replayed acknowledgements and call reconnections remain single use observations`() {
        val first = ChatInteraction("call:1", "chat", now - 1000)
        val recorded = withChatInteraction(emptyList(), first, now)
        assertEquals(recorded, withChatInteraction(recorded, first.copy(occurredAtMillis = now), now))
        assertEquals(2, withChatInteraction(recorded, first.copy(threadId = "another"), now).size)
    }

    @Test fun `rapid reopen or refresh visits coalesce per chat and minute`() {
        val at = now / 60_000 * 60_000
        val first = chatOpenedInteraction("a", at)
        val repeated = chatOpenedInteraction("a", at + 1000)
        val current = withChatInteraction(emptyList(), first, now)
        assertEquals(current, withChatInteraction(current, repeated, now + 1000))
        assertEquals(2, withChatInteraction(current, chatOpenedInteraction("a", at + 60_000), now + 60_000).size)
    }

    @Test fun `history is bounded keeps newest and expires at the seven day boundary`() {
        val entries = (1..MAX_CHAT_INTERACTIONS + 20).map { ChatInteraction("send:$it", "chat", now - it) }
        val result = recentChatInteractions(entries, now)
        assertEquals(MAX_CHAT_INTERACTIONS, result.size)
        assertEquals(now - 1, result.last().occurredAtMillis)
        assertEquals(listOf(ChatInteraction("edge", "chat", now - CHAT_INTERACTION_RETENTION_MS)),
            recentChatInteractions(listOf(ChatInteraction("edge", "chat", now - CHAT_INTERACTION_RETENTION_MS),
                ChatInteraction("old", "chat", now - CHAT_INTERACTION_RETENTION_MS - 1)), now))
    }

    @Test fun `clock changes and malformed values never create invented recent interactions`() {
        assertTrue(recentChatInteractions(listOf(ChatInteraction("", "chat", now), ChatInteraction("x", "", now),
            ChatInteraction("future", "chat", now + 1), ChatInteraction("zero", "chat", 0), ChatInteraction("bad", "chat", -1)), now).isEmpty())
        assertTrue(decodeChatInteractions("broken", now).isEmpty())
        assertTrue(decodeChatInteractions(" ".repeat(256001), now).isEmpty())
    }

    @Test fun `round trip keeps action identities and timestamps without storing message text`() {
        val event = confirmedChatInteraction(SubmittedTurn("request", "chat", "PRIVATE TEXT", now, SubmissionPhase.COMPLETED))!!
        val encoded = encodeChatInteractions(listOf(event))
        assertFalse(encoded.contains("PRIVATE TEXT"))
        assertEquals(listOf(event), decodeChatInteractions(encoded, now))
        assertEquals(listOf(event), decodeChatInteractions(encoded, now + 1))
    }
}
