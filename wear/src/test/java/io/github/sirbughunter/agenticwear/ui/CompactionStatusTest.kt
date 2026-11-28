package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CompactionStatusTest {
    private val chat = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 100L, compacting = true)
    private val session = AgentSession("chat", "Chat", 1L, SessionStatus.ACTIVE, false, true, compacting = true)

    @Test fun `fresh compaction is named consistently in chat and session lists`() {
        val state = WearUiState(selectedThreadId = "chat", chat = chat)
        assertEquals("Compacting session", chatStatusObservation(state)!!.workingLabel)
        assertEquals("Compacting session", sessionActivityLabel(session))
        assertEquals("Thinking", sessionActivityLabel(session.copy(compacting = false)))
        assertEquals("Idle", sessionActivityLabel(session.copy(status = SessionStatus.IDLE)))
    }
    @Test fun `newer ordinary activity clears compaction without a timer`() {
        val state = WearUiState(selectedThreadId = "chat", chat = chat, sessions = listOf(session.copy(compacting = false)), sessionsGeneratedAtMillis = 200)
        assertFalse(chatStatusObservation(state)!!.compacting)
        assertEquals("Thinking", chatStatusObservation(state)!!.workingLabel)
        assertTrue(chatStatusObservation(state.copy(sessionsGeneratedAtMillis = 99))!!.compacting)
        assertFalse(chatStatusObservation(state.copy(sessions = listOf(session.copy(status = SessionStatus.IDLE))))!!.compacting)
    }
    @Test fun `compaction cannot leak from another chat or an inactive snapshot`() {
        assertNull(chatStatusObservation(WearUiState(selectedThreadId = "other", chat = chat, sessions = listOf(session))))
        assertFalse(chatStatusObservation(WearUiState(selectedThreadId = "chat", chat = chat.copy(status = SessionStatus.IDLE)))!!.compacting)
    }
    @Test fun `compaction survives chat wire and persisted cache while old hosts stay compatible`() {
        val wire = JSONObject().put("version", 1).put("kind", "chat.snapshot").put("threadId", "chat").put("status", "active")
            .put("generatedAt", 100).put("compacting", true).put("messages", JSONArray())
        val decoded = PayloadCodec.decodeChatSnapshot(wire)!!
        assertTrue(decoded.compacting)
        assertTrue(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!.compacting)
        wire.remove("compacting")
        assertFalse(PayloadCodec.decodeChatSnapshot(wire)!!.compacting)
    }
    @Test fun `session compaction survives wire and storage`() {
        val row = JSONObject().put("id", "chat").put("status", "active").put("compacting", true)
        val wire = JSONObject().put("version", 1).put("kind", "sessions.snapshot").put("sessions", JSONArray().put(row))
        val decoded = PayloadCodec.decodeSessions(wire)
        assertTrue(decoded.single().compacting)
        assertTrue(PayloadCodec.sessionsFromJson(PayloadCodec.sessionsToJson(decoded)).single().compacting)
        row.put("status", "idle")
        assertFalse(PayloadCodec.decodeSessions(wire).single().compacting)
    }
    @Test fun `late history cannot roll back the current compaction phase`() {
        val current = chat.copy(partial = true)
        val old = chat.copy(generatedAtMillis = 90, compacting = false)
        assertTrue(mergeChatSnapshot(current, old).compacting)
        assertFalse(mergeChatSnapshot(current, old.copy(generatedAtMillis = 200)).compacting)
    }
}
