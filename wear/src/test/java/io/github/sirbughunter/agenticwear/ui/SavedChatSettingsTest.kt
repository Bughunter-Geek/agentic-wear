package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SavedChatSettingsTest {
    private val chat = ChatSnapshot("chat-1", "Chat", SessionStatus.IDLE, emptyList(), 200)
    private val saved = SavedChatSettings("gpt-6.1-terra", "low")
    private fun wire(extra: (JSONObject) -> Unit) = JSONObject(PayloadCodec.chatSnapshotToJson(chat))
        .put("version", 1).put("kind", "chat.snapshot").put("status", "idle").also(extra)

    @Test fun `what Codex saved for a chat is decoded from the wire and survives the cache`() {
        val decoded = PayloadCodec.decodeChatSnapshot(wire { it.put("savedSettings", JSONObject().put("model", "gpt-6.1-terra").put("effort", "low")) })!!
        assertEquals(saved, decoded.savedSettings)
        assertEquals(saved, PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!.savedSettings)
        // An older bridge sends nothing: unknown, not an error.
        assertNull(PayloadCodec.decodeChatSnapshot(wire { })!!.savedSettings)
        assertNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(chat))!!.savedSettings)
    }

    @Test fun `unsafe, empty or null saved values read as unknown`() {
        val partly = PayloadCodec.decodeChatSnapshot(wire { it.put("savedSettings", JSONObject().put("model", "bad model!!").put("effort", "high")) })!!
        assertEquals(SavedChatSettings(null, "high"), partly.savedSettings)
        assertNull(PayloadCodec.decodeChatSnapshot(wire { it.put("savedSettings", JSONObject().put("model", "bad model!!").put("effort", "no good!")) })!!.savedSettings)
        assertNull(PayloadCodec.decodeChatSnapshot(wire { it.put("savedSettings", JSONObject()) })!!.savedSettings)
        assertNull(PayloadCodec.decodeChatSnapshot(wire { it.put("savedSettings", JSONObject().put("model", JSONObject.NULL).put("effort", JSONObject.NULL)) })!!.savedSettings)
    }

    @Test fun `a push without the field keeps the last known saved settings and a newer value replaces them`() {
        val known = chat.copy(savedSettings = saved)
        assertEquals(saved, mergeChatSnapshot(known, chat.copy(generatedAtMillis = 300, savedSettings = null)).savedSettings)
        assertEquals(SavedChatSettings("gpt-6.1-terra", "high"),
            mergeChatSnapshot(known, chat.copy(generatedAtMillis = 300, savedSettings = SavedChatSettings("gpt-6.1-terra", "high"))).savedSettings)
        // An older update cannot roll it back, and another chat never inherits it.
        assertEquals(saved, mergeChatSnapshot(known, chat.copy(generatedAtMillis = 100, savedSettings = SavedChatSettings("x", "high"))).savedSettings)
        assertNull(mergeChatSnapshot(known, chat.copy(threadId = "other", generatedAtMillis = 300)).savedSettings)
    }
}
