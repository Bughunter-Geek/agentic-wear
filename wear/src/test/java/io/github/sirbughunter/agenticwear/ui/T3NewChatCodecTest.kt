package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class T3NewChatCodecTest {
    private val providers = JSONArray().put(JSONObject().put("instanceId", "claudeAgent").put("label", "Claude")
        .put("models", JSONArray().put(JSONObject().put("model", "claude-opus-5-5").put("label", "Claude Opus 5.5"))))

    private fun catalogJson(projects: JSONArray?): JSONObject = JSONObject().put("providers", providers)
        .put("project", JSONObject().put("title", "Main")).apply { projects?.let { put("projects", it) } }

    @Test fun `projects from the bridge are decoded, saved with the catalog and read back`() {
        val projects = JSONArray()
            .put(JSONObject().put("id", "p1").put("title", "Agentic Wear continuity"))
            .put(JSONObject().put("id", "p2").put("title", "Life Organizer"))
        val decoded = PayloadCodec.decodeT3Catalog(catalogJson(projects))!!
        assertEquals(listOf(T3Project("p1", "Agentic Wear continuity"), T3Project("p2", "Life Organizer")), decoded.projects)
        assertEquals(decoded, PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(decoded)))
    }

    @Test fun `an older bridge without projects still decodes, with an empty project list`() {
        val decoded = PayloadCodec.decodeT3Catalog(catalogJson(null))!!
        assertEquals("Main", decoded.projectTitle)
        assertTrue(decoded.projects.isEmpty())
    }

    @Test fun `unsafe, untitled and duplicate projects are dropped`() {
        val projects = JSONArray()
            .put(JSONObject().put("id", "p1").put("title", "Good"))
            .put(JSONObject().put("id", "p1").put("title", "Duplicate id"))
            .put(JSONObject().put("id", "bad id with spaces").put("title", "Unsafe"))
            .put(JSONObject().put("id", "p3"))
        assertEquals(listOf(T3Project("p1", "Good")), PayloadCodec.decodeT3Catalog(catalogJson(projects))!!.projects)
    }

    @Test fun `a choice keeps its project and setup request through save and restore`() {
        val choice = T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5", effort = "high",
            projectId = "p2", projectTitle = "Life Organizer", prepare = true)
        assertEquals(choice, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(choice)))
        val plain = T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5")
        assertEquals(plain, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(plain)))
        assertFalse(PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(plain))!!.prepare)
    }

    private fun sent(choice: T3Choice): JSONObject = JSONObject(PayloadCodec.encode(
        BridgePayload.SubmitTurn("req-1", null, "Plan the week", t3Selection = choice))).getJSONObject("t3Selection")

    @Test fun `a new chat request carries the project and the setup flag only when they apply`() {
        val withEffort = sent(T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5", effort = "high", projectId = "p2", prepare = true))
        assertEquals("p2", withEffort.getString("projectId"))
        assertTrue(withEffort.getBoolean("prepare"))
        assertEquals("high", withEffort.getString("effort"))

        val defaultEffort = sent(T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5"))
        assertFalse(defaultEffort.has("projectId"))
        assertFalse(defaultEffort.has("prepare"))

        // prepare without an effort would be meaningless, so it is never sent
        assertFalse(sent(T3Choice("codex", "Codex", "gpt-6.1-sol", "GPT-6.1 Sol", prepare = true)).has("prepare"))
        // an unsafe project id is dropped instead of sent
        assertFalse(sent(T3Choice("codex", "Codex", "gpt-6.1-sol", "GPT-6.1 Sol", projectId = "../x y")).has("projectId"))
    }
}
