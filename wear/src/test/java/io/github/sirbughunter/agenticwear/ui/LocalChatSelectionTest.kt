package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalChatSelectionTest {
    private val terra = ModelOption("terra", "Terra", "gpt-6.1-terra", "medium", listOf("low", "medium", "high"))
    private val sol = ModelOption("sol", "Sol", "gpt-6.1-sol", "high", listOf("high", "xhigh"))
    // The Watch defaults (for NEW chats) are Terra + medium. They must never be pushed onto an existing chat.
    private val state = WearUiState(models = listOf(terra, sol), selectedModel = "gpt-6.1-terra", reasoningEffort = "medium")
    private fun draft(chat: String?, model: String? = null, effort: String? = null) =
        Transcript("req-1", "Hello", chat, chosenModel = model, chosenEffort = effort)

    @Test fun `an existing chat sends nothing unless a choice was made for its draft`() {
        assertEquals(LocalSelection(null, null), localSelectionFor(state, "chat-1"))
        assertEquals(LocalSelection(null, null), localSelectionFor(state.copy(transcript = draft("chat-1")), "chat-1"))
    }

    @Test fun `a new chat starts from the Watch defaults`() {
        assertEquals(LocalSelection("gpt-6.1-terra", "medium"), localSelectionFor(state, null))
    }

    @Test fun `a choice applies only to the chat its draft is addressed to`() {
        val chosen = state.copy(transcript = draft("chat-1", effort = "high"))
        assertEquals(LocalSelection(null, "high"), localSelectionFor(chosen, "chat-1"))
        assertEquals(LocalSelection(null, null), localSelectionFor(chosen, "chat-2"))
        assertEquals(LocalSelection("gpt-6.1-terra", "medium"), localSelectionFor(chosen, null))
        // A draft without a destination never carries its choice anywhere.
        assertEquals(LocalSelection(null, null), localSelectionFor(state.copy(transcript = draft(null, effort = "high")), "chat-1"))
    }

    @Test fun `a choice can name only a model, only an effort, or both`() {
        assertEquals(LocalSelection("gpt-6.1-sol", null), localSelectionFor(state.copy(transcript = draft("c", model = "gpt-6.1-sol")), "c"))
        assertEquals(LocalSelection(null, "low"), localSelectionFor(state.copy(transcript = draft("c", effort = "low")), "c"))
        assertEquals(LocalSelection("gpt-6.1-sol", "xhigh"), localSelectionFor(state.copy(transcript = draft("c", "gpt-6.1-sol", "xhigh")), "c"))
    }

    @Test fun `a selection is a problem only when the bridge does not offer what it names`() {
        val models = listOf(terra, sol)
        assertFalse(localSelectionProblem(models, LocalSelection(null, null)))
        assertFalse(localSelectionProblem(models, LocalSelection(null, "high")))
        assertFalse(localSelectionProblem(models, LocalSelection("gpt-6.1-terra", "high")))
        assertFalse(localSelectionProblem(models, LocalSelection("gpt-6.1-sol", null)))
        assertTrue(localSelectionProblem(models, LocalSelection("gpt-6.1-terra", "xhigh")))
        assertTrue(localSelectionProblem(models, LocalSelection("unknown-model", "low")))
    }

    private val saved = SavedChatSettings("gpt-6.1-terra", "low")
    private fun chatOf(id: String, settings: SavedChatSettings?) = ChatSnapshot(id, "Chat", SessionStatus.IDLE, emptyList(), 200, savedSettings = settings)

    @Test fun `the chips show what the chat has saved and a choice for this message wins field by field`() {
        val shown = state.copy(chat = chatOf("chat-1", saved))
        assertEquals(LocalSelection("gpt-6.1-terra", "low"), localDisplayFor(shown, "chat-1"))
        assertEquals(LocalSelection("gpt-6.1-terra", "high"), localDisplayFor(shown.copy(transcript = draft("chat-1", effort = "high")), "chat-1"))
        assertEquals(LocalSelection("gpt-6.1-sol", "low"), localDisplayFor(shown.copy(transcript = draft("chat-1", model = "gpt-6.1-sol")), "chat-1"))
        // Unknown (an older bridge) falls back to Auto, another chat's saved settings never show, and a new chat shows the defaults.
        assertEquals(LocalSelection(null, null), localDisplayFor(state.copy(chat = chatOf("chat-1", null)), "chat-1"))
        assertEquals(LocalSelection(null, null), localDisplayFor(shown, "chat-2"))
        assertEquals(LocalSelection("gpt-6.1-terra", "medium"), localDisplayFor(shown, null))
    }

    @Test fun `what the chat has saved is shown but never sent`() {
        val shown = state.copy(chat = chatOf("chat-1", saved))
        assertEquals(LocalSelection(null, null), localSelectionFor(shown, "chat-1"))
        assertTrue(keepCannotBeSent(shown, localSelectionFor(shown, "chat-1"), "chat-1"))
        assertFalse(keepCannotBeSent(shown.copy(bridgeKeepsChatSettings = true), localSelectionFor(shown, "chat-1"), "chat-1"))
    }

    @Test fun `an older bridge never receives a null effort`() {
        val older = state
        val current = state.copy(bridgeKeepsChatSettings = true)
        // Keeping the chat's effort is a null effort, even when a model was chosen.
        assertTrue(keepCannotBeSent(older, LocalSelection(null, null), "chat-1"))
        assertTrue(keepCannotBeSent(older, LocalSelection("gpt-6.1-sol", null), "chat-1"))
        // An explicit effort and a new chat's defaults are understood by every bridge.
        assertFalse(keepCannotBeSent(older, LocalSelection(null, "high"), "chat-1"))
        assertFalse(keepCannotBeSent(older, LocalSelection("gpt-6.1-terra", "medium"), null))
        assertFalse(keepCannotBeSent(current, LocalSelection(null, null), "chat-1"))
    }

    @Test fun `keeping the chat's own effort is sent as an explicit null, never omitted`() {
        // The bridge reads an omitted effort as "medium", so keep must be a real JSON null.
        val keep = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r1", "chat-1", "Hi", model = null, effort = null)))
        assertTrue(keep.has("effort"))
        assertTrue(keep.isNull("effort"))
        assertFalse(keep.has("model"))
        val chosen = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r2", "chat-1", "Hi", model = "gpt-6.1-sol", effort = "xhigh")))
        assertEquals("xhigh", chosen.getString("effort"))
        assertEquals("gpt-6.1-sol", chosen.getString("model"))
        // Every other kind of chat still sends the default effort exactly as before.
        assertEquals("medium", JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r3", "chat-1", "Hi"))).getString("effort"))
    }
}
