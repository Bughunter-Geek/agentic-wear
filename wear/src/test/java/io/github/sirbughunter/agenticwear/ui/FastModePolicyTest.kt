package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FastModePolicyTest {
    // selectedModel / reasoningEffort are only the Watch defaults for new chats; an existing chat uses the model chosen in its draft.
    private fun state() = WearUiState(selectedThreadId = "chat-a", selectedModel = "gpt-6.1-terra", reasoningEffort = "high",
        transcript = Transcript("draft", "Keep me", "chat-a", chosenModel = "gpt-6.1-terra"))
    @Test fun `speed choices are scoped to the chat and its chosen model and do not alter model effort or draft`() {
        val a=state(); val fast=a.copy(speedChoices=mapOf(speedChoiceKey(a) to true))
        assertEquals(true, requestedFastMode(fast)); assertEquals(a.transcript, fast.transcript)
        assertEquals(a.selectedModel, fast.selectedModel); assertEquals("high", fast.reasoningEffort)
        assertNull(requestedFastMode(fast.copy(transcript = fast.transcript!!.copy(chosenModel = "gpt-6-luna"))))
        // The Watch-wide default for new chats does not change what an existing chat uses.
        assertEquals(true, requestedFastMode(fast.copy(selectedModel = "gpt-6-luna")))
        assertNull(requestedFastMode(fast.copy(transcript=a.transcript!!.copy(threadId="chat-b"),selectedThreadId="chat-b")))
        assertEquals(false,requestedFastMode(a.copy(speedChoices=mapOf(speedChoiceKey(a) to false))))
    }
    @Test fun `question answers never inherit a speed override`() {
        val a=state();val fast=a.copy(speedChoices=mapOf(speedChoiceKey(a) to true),pendingQuestionReply=PendingQuestionReply("chat-a","question",0,"Choose"))
        assertNull(requestedFastMode(fast))
    }
    @Test fun `wire omission preserves defaults and explicit off remains false`() {
        val p=BridgePayload.SubmitTurn("request","chat-a","message")
        assertFalse(JSONObject(PayloadCodec.encode(p)).has("fastMode"))
        assertTrue(JSONObject(PayloadCodec.encode(p.copy(fastMode=true))).getBoolean("fastMode"))
        assertFalse(JSONObject(PayloadCodec.encode(p.copy(fastMode=false))).getBoolean("fastMode"))
    }
    @Test fun `catalog persistence retains Fast advertisement without guessing from name`() {
        val m=ModelOption("terra","Terra","gpt-6.1-terra","high",listOf("high"),"priority")
        assertEquals(listOf(m),PayloadCodec.modelsFromJson(PayloadCodec.modelsToJson(listOf(m))))
        assertNull(m.copy(fastTier=null).fastTier)
    }
    @Test fun `browser settings clear speed only for this chat and preserve the draft`() {
        val a = state()
        val other = speedChoiceKey(a.copy(selectedThreadId="chat-b", transcript=a.transcript!!.copy(threadId="chat-b")))
        val before = a.copy(speedChoices=mapOf(speedChoiceKey(a) to true, other to false))
        val after = before.withBrowserSettings()
        assertNull(requestedFastMode(after))
        assertEquals(mapOf(other to false), after.speedChoices)
        assertEquals(before.transcript, after.transcript)
        assertEquals(before.reasoningEffort, after.reasoningEffort)
    }
}
