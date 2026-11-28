package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.ActivityHistoryCodec
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActivityHistoryTest {
    private val steps = listOf(
        ActivityStep("one", "turn", ActivityIcon.TERMINAL, "Ran Python", ActivityState.COMPLETED),
        ActivityStep("two", "turn", ActivityIcon.WEB, "Searching the web", ActivityState.RUNNING))
    private val chat = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 200, activitySteps = steps)
    @Test fun `activity details stay on their selected turn and update known steps`() {
        val target = ChatActivityTarget(steps, wholeTurn = true)
        val updated = steps.last().copy(state = ActivityState.COMPLETED, afterMessageId = "new-anchor")
        val next = ActivityStep("next", "next-turn", ActivityIcon.TOOL, "Using a tool", ActivityState.RUNNING)
        assertEquals(listOf(steps.first(), updated), activityDetailsSteps(target, emptyList(), listOf(updated, next)))
        val emptyTarget = ChatActivityTarget(wholeTurn = true, turnId = "turn")
        assertEquals(listOf(updated), activityDetailsSteps(emptyTarget, emptyList(), listOf(updated, next)))
    }
    @Test fun `batch anchors survive wire and cache while old payloads remain readable`() {
        val anchored = chat.copy(activitySteps = steps.map { it.copy(afterMessageId = "update") })
        val wire = JSONObject(PayloadCodec.chatSnapshotToJson(anchored)).put("version", 1).put("kind", "chat.snapshot").put("status", "active")
        val decoded = PayloadCodec.decodeChatSnapshot(wire)!!
        assertEquals(anchored.activitySteps, PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))!!.activitySteps)
        assertTrue(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(chat))!!.activitySteps!!.all { it.afterMessageId == null })
    }
    @Test fun `history survives wire persistence and terminal snapshots`() {
        val json = JSONObject(PayloadCodec.chatSnapshotToJson(chat)).put("version", 1).put("kind", "chat.snapshot").put("status", "active")
        val incoming = PayloadCodec.decodeChatSnapshot(json)!!
        assertEquals(steps, incoming.activitySteps)
        val restored = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(incoming))!!
        assertEquals(steps, restored.activitySteps)
        val stopped = restored.copy(status = SessionStatus.IDLE, generatedAtMillis = 300,
            activitySteps = steps.map { it.copy(state = ActivityState.COMPLETED) })
        assertEquals(stopped.activitySteps, mergeChatSnapshot(restored, stopped).activitySteps)
    }
    @Test fun `older updates cannot erase history and omitted metadata is preserved`() {
        assertEquals(steps, mergeChatSnapshot(chat, chat.copy(generatedAtMillis = 100, activitySteps = emptyList())).activitySteps)
        assertEquals(steps, mergeChatSnapshot(chat, chat.copy(generatedAtMillis = 300, activitySteps = null)).activitySteps)
        assertTrue(mergeChatSnapshot(chat, chat.copy(generatedAtMillis = 300, activitySteps = emptyList())).activitySteps!!.isEmpty())
        assertNull(mergeChatSnapshot(chat, chat.copy(threadId = "other", activitySteps = null)).activitySteps)
    }
    @Test fun `failed steps read like finished ones and only steps without a known end stay neutral`() {
        val ran = steps.map { it.copy(icon = ActivityIcon.TERMINAL, state = ActivityState.COMPLETED) }
        assertEquals("Ran 2 commands", activityGroupSummary(ran))
        assertEquals("Ran 2 commands", activityGroupSummary(ran.mapIndexed { i, step -> if (i == 0) step.copy(state = ActivityState.FAILED) else step }))
        assertEquals("2 actions", activityGroupSummary(steps))
    }
    @Test fun `a preview's step tail updates the running step at once and the full list still wins`() {
        fun step(id: String, state: ActivityState) = ActivityStep(id, "turn", ActivityIcon.TERMINAL, if (state == ActivityState.RUNNING) "Running Python" else "Ran Python", state, null)
        val known = chat.copy(activitySteps = listOf(step("a", ActivityState.COMPLETED)), generatedAtMillis = 1)
        val json = JSONObject(PayloadCodec.chatSnapshotToJson(known.copy(activitySteps = null, generatedAtMillis = 2))).put("version", 1).put("kind", "chat.snapshot")
            .put("activityTail", ActivityHistoryCodec.encode(listOf(step("b", ActivityState.RUNNING))))
        val preview = PayloadCodec.decodeChatSnapshot(json)!!
        val merged = mergeChatSnapshot(known, preview)
        assertEquals(listOf("a" to ActivityState.COMPLETED, "b" to ActivityState.RUNNING), merged.activitySteps!!.map { it.id to it.state })
        // The next preview finishes the same step in place, without duplicating it.
        val done = mergeChatSnapshot(merged, preview.copy(generatedAtMillis = 3, activityTail = listOf(step("b", ActivityState.COMPLETED))))
        assertEquals(listOf("a" to ActivityState.COMPLETED, "b" to ActivityState.COMPLETED), done.activitySteps!!.map { it.id to it.state })
        assertNull(done.activityTail)
        // A full list replaces the merged one.
        val full = mergeChatSnapshot(done, preview.copy(generatedAtMillis = 4, activityTail = null, activitySteps = listOf(step("c", ActivityState.COMPLETED))))
        assertEquals(listOf("c"), full.activitySteps!!.map { it.id })
    }

    @Test fun `metadata is bounded and rejects malformed unknown or duplicate steps`() {
        val json = JSONObject(PayloadCodec.chatSnapshotToJson(chat)).put("version", 1).put("kind", "chat.snapshot").put("status", "active")
        val valid = json.getJSONArray("activitySteps").getJSONObject(0)
        val rows = JSONArray().put(valid).put(valid).put(JSONObject(valid.toString()).put("id", "bad").put("state", "invented"))
        json.put("activitySteps", rows)
        assertEquals(1, PayloadCodec.decodeChatSnapshot(json)!!.activitySteps!!.size)
        val many = JSONArray(); repeat(80) { many.put(JSONObject(valid.toString()).put("id", "step$it")) }
        json.put("activitySteps", many)
        val decoded = PayloadCodec.decodeChatSnapshot(json)!!.activitySteps!!
        assertEquals(48, decoded.size)
        // The newest steps survive (the current turn is at the end of the history), not the oldest.
        assertEquals("step32", decoded.first().id); assertEquals("step79", decoded.last().id)
    }
}
