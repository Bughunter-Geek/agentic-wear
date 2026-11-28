package io.github.sirbughunter.agenticwear.model

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentActivityTest {
    private fun agent(status: AgentActivityStatus = AgentActivityStatus.RUNNING, at: Long = 100) =
        AgentActivity("child-1", "Pasteur", "Checking activity", status, at)
    private fun chat(agents: List<AgentActivity>? = listOf(agent()), at: Long = 100) =
        ChatSnapshot("parent", "Chat", SessionStatus.ACTIVE, emptyList(), at, agents = agents)
    private fun wire() = JSONObject(PayloadCodec.chatSnapshotToJson(chat()))
        .put("version", 1).put("kind", "chat.snapshot").put("status", "active")

    @Test fun `agent cards survive wire and cached history without becoming chat messages`() {
        val decoded = requireNotNull(PayloadCodec.decodeChatSnapshot(wire()))
        assertEquals(chat().agents, decoded.agents)
        val stored = requireNotNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded)))
        assertEquals(decoded.agents, stored.agents)
        assertTrue(stored.messages.isEmpty())
    }

    @Test fun `old payload omission keeps status while explicit empty observation clears it`() {
        assertNull(PayloadCodec.decodeChatSnapshot(wire().apply { remove("agents") })?.agents)
        assertEquals(chat().agents, mergeChatSnapshot(chat(), chat(null, 200)).agents)
        assertEquals(emptyList<AgentActivity>(), mergeChatSnapshot(chat(), chat(emptyList(), 200)).agents)
    }

    @Test fun `delayed full history cannot revive a finished agent`() {
        val finished = chat(listOf(agent(AgentActivityStatus.COMPLETED, 300)), 300).copy(partial = true)
        assertEquals(finished.agents, mergeChatSnapshot(finished, chat(at = 100)).agents)
    }

    @Test fun `new envelope with older child observation cannot roll status back`() {
        val finished = chat(listOf(agent(AgentActivityStatus.COMPLETED, 300)), 300)
        assertEquals(finished.agents, mergeChatSnapshot(finished, chat(at = 400)).agents)
    }

    @Test fun `new verified work can resume a finished child`() {
        val finished = chat(listOf(agent(AgentActivityStatus.COMPLETED, 300)), 300)
        val resumed = chat(listOf(agent(AgentActivityStatus.RUNNING, 400)), 400)
        assertEquals(resumed.agents, mergeChatSnapshot(finished, resumed).agents)
    }

    @Test fun `switching chats never borrows another chats agents`() {
        assertNull(mergeChatSnapshot(chat(), chat(null, 200).copy(threadId = "other")).agents)
    }

    @Test fun `invalid duplicate and oversized metadata is bounded and never shown as raw text`() {
        val rows = JSONArray().put(JSONObject().put("id", "bad id").put("updatedAt", 1))
        rows.put(JSONObject().put("id", "child-1").put("updatedAt", 100).put("status", "new-native-state")
            .put("name", JSONObject().put("prompt", "internal")).put("task", "<internal>raw</internal>"))
        rows.put(JSONObject().put("id", "child-1").put("updatedAt", 200).put("status", "running"))
        repeat(60) { i -> rows.put(JSONObject().put("id", "child-$i").put("updatedAt", 100)
            .put("name", "a".repeat(200)).put("task", "file:///private/metadata")) }
        val decoded = requireNotNull(PayloadCodec.decodeChatSnapshot(wire().put("agents", rows))).agents!!
        assertTrue(decoded.size <= MAX_CHAT_AGENTS)
        assertEquals(decoded.size, decoded.map { it.id }.distinct().size)
        assertTrue(decoded.all { it.name == "Subagent" && it.task == "Delegated task" })
        assertEquals(AgentActivityStatus.UNKNOWN, decoded.first().status)
    }

    @Test fun `complete observation replaces membership without retaining removed children`() {
        val initial = chat(listOf(agent(), agent().copy(id = "old-child")))
        val current = chat(listOf(agent(AgentActivityStatus.WAITING, 200)), 200)
        assertEquals(current.agents, mergeChatSnapshot(initial, current).agents)
    }
}
