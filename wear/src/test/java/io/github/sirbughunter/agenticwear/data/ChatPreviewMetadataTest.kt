package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatPreviewMetadataTest {
    private fun wire(partial: Boolean, truncated: Boolean, text: String = "Preview") = JSONObject()
        .put("version", 1).put("kind", "chat.snapshot").put("threadId", "chat").put("status", "idle")
        .put("generatedAt", 100).put("partial", partial).put("messages", JSONArray().put(JSONObject()
            .put("id", "answer").put("turnId", "turn").put("role", "assistant").put("phase", "final_answer")
            .put("text", text).put("truncated", truncated)))

    @Test fun `preview metadata survives network and cache without inserting a footer`() {
        val decoded = PayloadCodec.decodeChatSnapshot(wire(true, true))!!
        val cached = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!
        assertTrue(cached.partial)
        assertTrue(cached.messages.single().truncated)
        assertEquals("Preview", cached.messages.single().text)
        assertFalse(cached.hasReadyHistory)
    }

    @Test fun `image-only prototype survives the wire and cached chat`() {
        val source = wire(false, false, "")
        val image = ChatImage("t3-image:${"a".repeat(32)}", "Prototype preview", prototype = true)
        source.getJSONArray("messages").getJSONObject(0).put("images", JSONArray()
            .put(JSONObject().put("id", image.id).put("label", image.label).put("prototype", true))
            .put(JSONObject().put("id", "/private/local.png").put("label", "Invalid")))
        val decoded = PayloadCodec.decodeChatSnapshot(source)!!
        assertEquals(listOf(image), decoded.messages.single().images)
        assertEquals("", decoded.messages.single().text)
        val cached = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!
        assertEquals(listOf(image), cached.messages.single().images)
    }

    @Test fun `a clipped message cannot become ready when a sender omits the partial bit`() {
        val decoded = PayloadCodec.decodeChatSnapshot(wire(false, true))!!
        assertTrue(decoded.partial)
        assertFalse(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!.hasReadyHistory)
    }

    @Test fun `a complete literal footer in user content is preserved and ready`() {
        val literal = "The exact example is\n[…continues on desktop]"
        val source = wire(false, false, literal)
        source.getJSONArray("messages").getJSONObject(0).put("role", "user")
        val decoded = PayloadCodec.decodeChatSnapshot(source)!!
        val cached = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!
        assertEquals(literal, cached.messages.single().text)
        assertTrue(cached.hasReadyHistory)
    }

    @Test fun `old cache with a possible transport footer is retained until full history proves its text`() {
        val legacy = PayloadCodec.decodeChatSnapshot(wire(true, false, "Long reply\n[…continues on desktop]"))!!
        val saved = JSONObject(PayloadCodec.chatSnapshotToJson(legacy))
        saved.remove("partial")
        saved.getJSONArray("messages").getJSONObject(0).remove("truncated")
        val cached = PayloadCodec.chatSnapshotFromJson(saved.toString())!!
        assertEquals(legacy.messages.single().text, cached.messages.single().text)
        assertTrue(cached.partial)
        assertFalse(cached.hasReadyHistory)
        val full = PayloadCodec.decodeChatSnapshot(wire(false, false, "Long reply complete"))!!
        val recovered = mergeChatSnapshot(cached, full)
        assertEquals("Long reply complete", recovered.messages.single().text)
        assertTrue(recovered.hasReadyHistory)
        assertFalse(recovered.messages.single().truncated)
    }

    @Test fun `browser queue round trip stays distinct from message history and outbox receipts`() {
        val browserRows = JSONArray()
            .put(JSONObject().put("id", "browser-queue:doc-uuid:1").put("text", "First pending prompt")
                .put("state", "blocked"))
            .put(JSONObject().put("id", "browser-queue:doc-uuid:2").put("text", "Second pending prompt")
                .put("state", "uncertain").put("watchRequestId", "original-watch-uuid"))
        val decoded = PayloadCodec.decodeChatSnapshot(wire(false, false).put("browserQueue", browserRows))!!
        assertEquals(2, decoded.browserQueue?.size)
        assertEquals(BrowserQueueState.BLOCKED, decoded.browserQueue!!.first().state)
        assertEquals("Needs attention", decoded.browserQueue!!.first().statusLabel)
        assertEquals("Delivery unconfirmed", decoded.browserQueue!!.last().statusLabel)
        assertEquals("original-watch-uuid", decoded.browserQueue!!.last().watchRequestId)
        assertEquals(1, decoded.messages.size)
        val restored = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!
        assertEquals(decoded.browserQueue, restored.browserQueue)
        assertEquals(decoded.messages, restored.messages)
        assertNull(PayloadCodec.decodeChatSnapshot(wire(false, false))!!.browserQueue)
        assertEquals(emptyList<BrowserQueueItem>(), PayloadCodec.decodeChatSnapshot(
            wire(false, false).put("browserQueue", JSONArray()))!!.browserQueue)
        assertNull(PayloadCodec.chatSnapshotFromJson(
            JSONObject(PayloadCodec.chatSnapshotToJson(decoded)).apply { remove("browserQueue") }.toString())!!.browserQueue)
    }

    @Test fun `browser queue only accepts bounded safe visible observations`() {
        val rows = JSONArray().put(JSONObject().put("id", "bad/id").put("text", "bad").put("state", "queued"))
            .put(JSONObject().put("id", "good").put("text", "A".repeat(5_000))
                .put("state", "sending").put("watchRequestId", "invalid/id"))
            .put(JSONObject().put("id", "good").put("text", "duplicate").put("state", "queued"))
            .put(JSONObject().put("id", "unknown").put("text", "unsupported").put("state", "accepted"))
        repeat(20) { index -> rows.put(JSONObject().put("id", "row$index").put("text", "next")
            .put("state", "queued")) }
        val parsed = PayloadCodec.decodeChatSnapshot(wire(false, false).put("browserQueue", rows))!!.browserQueue
        assertEquals(13, parsed?.size)
        assertEquals(4_000, parsed!!.first().text.length)
        assertNull(parsed!!.first().watchRequestId)
        assertEquals("Sending", parsed!!.first().statusLabel)
        assertEquals("Queued on desktop", parsed!!.last().statusLabel)
    }

    @Test fun `browser queue can show state without visible text and rejects null ids`() {
        val queue = JSONArray().put(JSONObject().put("id", JSONObject.NULL)
            .put("text", "null id").put("state", "queued"))
            .put(JSONObject().put("id", "browser-queue:doc:1")
                .put("text", "").put("state", "sending").put("watchRequestId", JSONObject.NULL))
        val parsed = PayloadCodec.decodeChatSnapshot(wire(false, false).put("browserQueue", queue))!!.browserQueue
        assertEquals(1, parsed?.size)
        assertEquals("Sending", parsed!!.single().statusLabel)
        assertEquals("", parsed.single().text)
        assertNull(parsed.single().watchRequestId)
    }

    @Test fun `old complete cache without footer remains ready`() {
        val saved = JSONObject(PayloadCodec.chatSnapshotToJson(PayloadCodec.decodeChatSnapshot(wire(false, false))!!))
        saved.remove("partial")
        saved.getJSONArray("messages").getJSONObject(0).remove("truncated")
        assertTrue(PayloadCodec.chatSnapshotFromJson(saved.toString())!!.hasReadyHistory)
    }
}
