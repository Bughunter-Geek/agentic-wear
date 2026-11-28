package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.ModelOption
import io.github.sirbughunter.agenticwear.model.ChatDisplayPolicy
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.CloudCapabilities
import io.github.sirbughunter.agenticwear.model.CloudCapabilityRef
import io.github.sirbughunter.agenticwear.model.CloudEffortChoice
import io.github.sirbughunter.agenticwear.model.CloudModelInfo
import io.github.sirbughunter.agenticwear.model.CloudPickerScope
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class PayloadCodecPolicyTest {
    @Test
    fun `cloud picker capabilities survive chat snapshot serialization and wire decoding`() {
        val scope = CloudPickerScope("cloud-chat", "chatgpt.com", null,
            "00000000-0000-4000-8000-000000000002", "Fixture model")
        val capabilities = CloudCapabilities(CloudCapabilityRef("revision-2", scope),
            1_800_000_000_000L, 1_800_000_000_000L, 1_800_000_000_000L,
            true, true, listOf("Fixture model"), listOf(CloudEffortChoice("high", "High", 3)))
        val info = CloudModelInfo("Fixture model", capabilities.models, 3, "High", listOf("High"), capabilities)
        val original = ChatSnapshot("cloud-chat", "Cloud chat", SessionStatus.IDLE, emptyList(),
            1_800_000_000_000L, requestId = "picker-refresh", cloud = info)
        val stored = requireNotNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(original)))
        assertEquals(info, stored.cloud)
        val wire = org.json.JSONObject(PayloadCodec.chatSnapshotToJson(original))
            .put("version", 1).put("kind", "chat.snapshot").put("status", "idle")
        val decoded = requireNotNull(PayloadCodec.decodeChatSnapshot(wire))
        assertEquals(info, decoded.cloud)
        assertEquals(info, PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))?.cloud)
    }

    @Test
    fun `full history decodes and persists messages beyond the old twelve message window`() {
        val messages = org.json.JSONArray()
        for (i in 0 until 130) messages.put(org.json.JSONObject()
            .put("id", "m$i").put("turnId", "t$i").put("role", "assistant")
            .put("kind", "message").put("text", "History $i").put("phase", "final_answer"))
        val wire = org.json.JSONObject().put("version", 1).put("kind", "chat.snapshot")
            .put("threadId", "history").put("title", "History").put("status", "idle")
            .put("generatedAt", 100).put("messages", messages)
        val snapshot = requireNotNull(PayloadCodec.decodeChatSnapshot(wire))
        assertEquals(120, snapshot.messages.size)
        assertEquals("m10", snapshot.messages.first().id)
        assertEquals("m129", snapshot.messages.last().id)
        val stored = requireNotNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(snapshot)))
        assertEquals(snapshot.messages, stored.messages)
    }

    @Test
    fun `new chat encoding omits nullable target on Android wire`() {
        val encoded = org.json.JSONObject(PayloadCodec.encode(
            io.github.sirbughunter.agenticwear.model.BridgePayload.SubmitTurn(
                requestId = "new-chat", threadId = null, text = "Synthetic test", effort = "medium"
            )
        ))
        assertFalse(encoded.has("threadId"))
        assertEquals("turn.submit", encoded.getString("kind"))
        assertEquals("Synthetic test", encoded.getString("text"))
    }

    @Test
    fun `turn check carries new query UUID exact original ID nullable owner and nested original envelope`() {
        val original = """{"version":1,"messageId":"original-envelope","sender":"watch","recipient":"bridge","sentAt":100,"nonce":"abc=","ciphertext":"unchanged-ciphertext"}"""
        val check = org.json.JSONObject(PayloadCodec.encode(
            io.github.sirbughunter.agenticwear.model.BridgePayload.CheckTurnDelivery(
                "fresh-query-id", "original-request-id", null, original)))
        assertEquals(1, check.getInt("version"))
        assertEquals("turn.check", check.getString("kind"))
        assertEquals("fresh-query-id", check.getString("requestId"))
        assertEquals("original-request-id", check.getString("originalRequestId"))
        assertTrue(check.has("threadId"))
        assertTrue(check.isNull("threadId"))
        assertEquals(org.json.JSONObject(original).toString(), check.getJSONObject("originalEnvelope").toString())
        assertEquals("chat-known", org.json.JSONObject(PayloadCodec.encode(
            io.github.sirbughunter.agenticwear.model.BridgePayload.CheckTurnDelivery(
                "query-2", "original-request-id", "chat-known", original))).getString("threadId"))
    }

    @Test
    fun `turn payload keeps normal send backward compatible and encodes one-shot overrides`() {
        assertEquals(null, FollowUpAction.DEFAULT.wireOverride())
        assertEquals("queue", FollowUpAction.QUEUE.wireOverride())
        assertEquals("steer", FollowUpAction.STEER.wireOverride())
    }

    @Test
    fun `completion requires an explicit top-level turn scope`() {
        assertTrue(acceptsAlertEnvelope("terminal.completed", "topLevel"))
        assertFalse(acceptsAlertEnvelope("terminal.completed", ""))
        assertFalse(acceptsAlertEnvelope("terminal.completed", "nested"))
    }

    @Test
    fun `permission alerts remain independent of turn completion scope`() {
        assertTrue(acceptsAlertEnvelope("approval.request", ""))
    }

    @Test
    fun `request failures are explicit red alert kinds`() {
        assertTrue(isRequestErrorKind("transcription.error"))
        assertTrue(isRequestErrorKind("turn.error"))
        assertTrue(isRequestErrorKind("approval.error"))
        assertTrue(isRequestErrorKind("bridge.error"))
        assertFalse(isRequestErrorKind("chat.error"))
        assertFalse(isRequestErrorKind("turn.accepted"))
        assertFalse(isRequestErrorKind("item.completed"))
        assertFalse(isRequestErrorKind("turn.check.error"))
    }

    @Test
    fun `long safe request errors survive decoding without presentation truncation`() {
        val detail = "The complete safe bridge diagnostic remains available. " + "detail ".repeat(120)
        assertEquals(detail.trim(), fullAlertDetail(detail))
    }

    @Test
    fun `reasoning effort values normalize to safe labels`() {
        assertEquals("xhigh", ReasoningEffortPolicy.normalize(" XHIGH "))
        assertEquals("medium", ReasoningEffortPolicy.normalize("not supported"))
        assertEquals("Extra High", ReasoningEffortPolicy.label("xhigh"))
        assertEquals("Ultra", ReasoningEffortPolicy.label("ultra"))
    }

    @Test
    fun `model catalog keeps advertised reasoning options`() {
        val model = ModelOption("gpt-5.6-terra", "GPT-5.6-Terra", "gpt-5.6-terra", "high", listOf("low", "high"))
        assertEquals(
            listOf("low", "high"),
            ReasoningEffortPolicy.options(model),
        )
        assertEquals(listOf("low", "medium", "high", "xhigh"), ReasoningEffortPolicy.FALLBACK_OPTIONS)
    }

    @Test
    fun `changing model always selects that model's advertised default effort`() {
        val model = ModelOption(
            "gpt-5.6-sol",
            "GPT-5.6-Sol",
            "gpt-5.6-sol",
            "high",
            listOf("low", "high", "max"),
        )

        assertEquals("high", ReasoningEffortPolicy.defaultFor(model))
        assertEquals("medium", ReasoningEffortPolicy.defaultFor(null))
        assertEquals(
            "low",
            ReasoningEffortPolicy.defaultFor(model.copy(defaultReasoningEffort = "unsupported value")),
        )
    }

    @Test
    fun `only ordinary assistant updates auto-collapse`() {
        val update = ChatMessage(
            id = "message-1",
            turnId = "turn-1",
            role = ChatRole.ASSISTANT,
            text = "Working",
            phase = ChatPhase.COMMENTARY,
        )

        assertTrue(ChatDisplayPolicy.startsCollapsed(update, collapseUpdates = true))
        assertFalse(ChatDisplayPolicy.startsCollapsed(update, collapseUpdates = false))
        assertFalse(ChatDisplayPolicy.startsCollapsed(update.copy(phase = ChatPhase.FINAL_ANSWER), true))
        assertFalse(ChatDisplayPolicy.startsCollapsed(update.copy(role = ChatRole.USER), true))
        assertFalse(ChatDisplayPolicy.startsCollapsed(update.copy(kind = ChatMessageKind.PERMISSION), true))
        assertFalse(ChatDisplayPolicy.startsCollapsed(update.copy(questionItemId = "pending-question",
            questions = listOf(io.github.sirbughunter.agenticwear.model.ChatQuestion("Choose", listOf("One", "Two")))), true))
    }

    @Test fun `scope aware watch advertises support and sends explicit conversation decisions`() {
        val payload = io.github.sirbughunter.agenticwear.model.BridgePayload.ApprovalResponse("r", "chat", "a", "accept", "conversation")
        assertEquals("conversation", org.json.JSONObject(PayloadCodec.encode(payload)).getString("approvalScope"))
        assertFalse(org.json.JSONObject(PayloadCodec.encode(payload.copy(approvalScope = null))).has("approvalScope"))
        val watch = io.github.sirbughunter.agenticwear.model.BridgePayload.WatchChat("r", "chat")
        assertEquals(2, org.json.JSONObject(PayloadCodec.encode(watch)).getInt("approvalProtocol"))
    }
    @Test fun `native approval scope survives storage and unknown scopes remain display only`() {
        fun snapshot(scope: String) = PayloadCodec.decodeChatSnapshot(org.json.JSONObject("""
            {"version":1,"kind":"chat.snapshot","threadId":"chat","title":"Test","status":"active","messages":[
            {"id":"a","turnId":"turn","role":"assistant","kind":"permission","text":"App access for this conversation",
             "approvalId":"a","approvalScope":"$scope","canControl":true,"resolved":false}]}
        """))!!
        val native = snapshot("conversation")
        assertEquals("conversation", native.messages.single().approvalScope)
        assertTrue(native.messages.single().canControl)
        val restored = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(native))!!
        assertEquals("conversation", restored.messages.single().approvalScope)
        assertFalse(snapshot("always").messages.single().canControl)
    }
}
