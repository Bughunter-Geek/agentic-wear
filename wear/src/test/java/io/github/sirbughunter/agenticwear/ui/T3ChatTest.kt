package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class T3ChatTest {
    private val catalog = T3Catalog(
        listOf(
            T3Provider("claudeAgent", "Claude", listOf(T3Model("claude-opus-5-5", "Claude Opus 5.5"), T3Model("claude-sonnet-5-5", "Claude Sonnet 5.5"))),
            T3Provider("antigravity", "Antigravity", listOf(T3Model("gemini-4-argon-high", "Gemini 4 Argon (High)"))),
        ),
        "Life Organizer",
    )
    private val opus = T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5")
    private val t3Chat = AgentSession(
        id = "t3:abc", title = "Review the diff", updatedAtMillis = 1L, status = SessionStatus.IDLE, ownedByWear = false,
        canAcceptDirectInput = true, source = "t3",
        t3 = T3ChatInfo("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5", "Main"),
    )

    private fun snapshot(vararg extra: Pair<String, Any?>): JSONObject = JSONObject()
        .put("version", 1).put("kind", "sessions.snapshot")
        .put("sessions", org.json.JSONArray().put(JSONObject()
            .put("id", "t3:abc").put("title", "Review the diff").put("updatedAt", 5L).put("status", "idle")
            .put("ownedByWear", false).put("canAcceptDirectInput", true).put("watchReady", true).put("source", "t3")
            .put("t3", JSONObject().put("instanceId", "claudeAgent").put("provider", "Claude").put("model", "claude-opus-5-5")
                .put("modelLabel", "Claude Opus 5.5").put("project", "Main"))))
        .also { json -> extra.forEach { (key, value) -> json.put(key, value) } }

    @Test fun `a T3 chat keeps its source and model through decode and the saved list`() {
        val decoded = PayloadCodec.decodeSessions(snapshot()).single()
        assertEquals("t3", decoded.source)
        assertEquals(t3Chat.t3, decoded.t3)
        assertEquals(decoded, PayloadCodec.sessionsFromJson(PayloadCodec.sessionsToJson(listOf(decoded))).single())
    }

    @Test fun `an unsafe T3 model is dropped instead of shown`() {
        val broken = snapshot()
        broken.getJSONArray("sessions").getJSONObject(0).getJSONObject("t3").put("model", "bad model\u0000")
        val decoded = PayloadCodec.decodeSessions(broken).single()
        assertEquals("t3", decoded.source)
        assertNull(decoded.t3)
    }

    @Test fun `the T3 catalog decodes, round trips and ignores junk`() {
        val json = JSONObject()
            .put("providers", org.json.JSONArray()
                .put(JSONObject().put("instanceId", "claudeAgent").put("label", "Claude").put("models", org.json.JSONArray()
                    .put(JSONObject().put("model", "claude-opus-5-5").put("label", "Claude Opus 5.5"))
                    .put(JSONObject().put("model", "claude-opus-5-5").put("label", "Duplicate"))
                    .put(JSONObject().put("model", "bad model").put("label", "Bad"))))
                .put(JSONObject().put("instanceId", "empty").put("label", "Empty").put("models", org.json.JSONArray())))
            .put("project", JSONObject().put("id", "p1").put("title", "Main"))
        val decoded = PayloadCodec.decodeT3Catalog(json)!!
        assertEquals(listOf("claudeAgent"), decoded.providers.map { it.instanceId })
        assertEquals(listOf(T3Model("claude-opus-5-5", "Claude Opus 5.5")), decoded.providers.single().models)
        assertEquals("Main", decoded.projectTitle)
        assertEquals(catalog, PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(catalog)))
        assertNull(PayloadCodec.decodeT3Catalog(null))
        assertNull(PayloadCodec.decodeT3Catalog(JSONObject().put("providers", org.json.JSONArray())))
    }

    @Test fun `the saved T3 model round trips with optional threadId and a corrupt one is ignored`() {
        assertEquals(opus, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(opus)))
        val scoped = opus.copy(threadId = "t3:abc")
        assertEquals(scoped, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(scoped)))
        val withEffort = opus.copy(effort = "high", threadId = "t3:abc")
        assertEquals(withEffort, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(withEffort)))
        assertNull(PayloadCodec.t3ChoiceFromJson("not json"))
        assertNull(PayloadCodec.t3ChoiceFromJson("""{"instanceId":"x","model":"bad model"}"""))
    }

    @Test fun `advertised Ultra survives catalog storage and the outgoing choice`() {
        val model = T3Model("gpt-6.1-terra", "GPT-6.1 Terra", listOf("low", "medium", "high", "xhigh", "max", "ultra"))
        val source = T3Catalog(listOf(T3Provider("codex", "Codex", listOf(model))), "Main")
        val restored = PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(source))!!
        assertEquals(model.reasoningEfforts, restored.providers.single().models.single().reasoningEfforts)
        val choice = T3Choice("codex", "Codex", model.model, model.label, effort = "ultra", prepare = true)
        val outgoing = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello", t3Selection = choice)))
        assertEquals("ultra", outgoing.getJSONObject("t3Selection").getString("effort"))
        assertTrue(outgoing.getJSONObject("t3Selection").getBoolean("prepare"))
    }

    @Test fun `a T3 problem is a short single line and absent when not reported`() {
        assertNull(PayloadCodec.decodeT3Problem(snapshot()))
        assertEquals("T3 Code changed its data layout", PayloadCodec.decodeT3Problem(snapshot("t3Problem" to "T3 Code changed its data layout\u0000")))
        assertEquals(160, PayloadCodec.decodeT3Problem(snapshot("t3Problem" to "x".repeat(500)))!!.length)
    }

    @Test fun `only a new T3 chat sends a model choice and it never sends a Codex model`() {
        val plain = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r", "t3:abc", "hello")))
        assertFalse(plain.has("t3Selection"))
        assertFalse(plain.has("model"))
        val started = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello", t3Selection = opus)))
        assertEquals("claudeAgent", started.getJSONObject("t3Selection").getString("instanceId"))
        assertEquals("claude-opus-5-5", started.getJSONObject("t3Selection").getString("model"))
        assertNotEquals(
            PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello", t3Selection = opus)),
            PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello")),
        )
        val unsafe = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello", t3Selection = opus.copy(model = "bad model"))))
        assertFalse(unsafe.has("t3Selection"))
        val startedWithEffort = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r", null, "hello", t3Selection = opus.copy(effort = "low"))))
        assertEquals("low", startedWithEffort.getJSONObject("t3Selection").getString("effort"))
    }

    @Test fun `T3 chats and new T3 drafts use the T3 picker and no speed setting`() {
        assertEquals(ModelPicker.T3, modelPickerFor("t3", null))
        assertEquals(ModelPicker.MAC, modelPickerFor(null, null))
        val existing = WearUiState(sessions = listOf(t3Chat), selectedThreadId = "t3:abc", transcript = Transcript("d", "Hi", "t3:abc"),
            speedChoices = mapOf("[\"t3:abc\",\"current\"]" to true))
        assertEquals(ModelPicker.T3, draftModelSelection(existing).picker)
        assertNull(requestedFastMode(existing))
        val fresh = WearUiState(sessions = listOf(t3Chat), submitDraftAsNewSession = true, transcript = Transcript("d", "Hi", null),
            t3Catalog = catalog, t3NewChat = opus)
        assertNull(threadIdForDraftSubmission(fresh))
        assertEquals(ModelPicker.T3, draftModelSelection(fresh).picker)
        assertNull(requestedFastMode(fresh))
        assertEquals("New T3 chat — created only when you send", transcriptDestinationLabel(fresh))
        val codex = fresh.copy(t3NewChat = null)
        assertEquals(ModelPicker.MAC, draftModelSelection(codex).picker)
        assertEquals("New session — created only when you send", transcriptDestinationLabel(codex))
    }

    @Test fun `a stale T3 model never changes a reply to a Codex chat or a different T3 chat, while an active switch on the target T3 chat applies`() {
        val codexChat = t3Chat.copy(id = "codex-1", source = null, t3 = null)
        val reply = WearUiState(sessions = listOf(codexChat), selectedThreadId = "codex-1", transcript = Transcript("d", "Hi", "codex-1"), t3NewChat = opus)
        assertNotNull(threadIdForDraftSubmission(reply))
        assertEquals(ModelPicker.MAC, draftModelSelection(reply).picker)
        assertNull(t3ChoiceForDraft(reply))

        val t3Unscoped = WearUiState(sessions = listOf(t3Chat), selectedThreadId = "t3:abc", transcript = Transcript("d", "Hi", "t3:abc"), t3NewChat = opus)
        assertNull(t3ChoiceForDraft(t3Unscoped))

        val sameModel = WearUiState(sessions = listOf(t3Chat), selectedThreadId = "t3:abc", transcript = Transcript("d", "Hi", "t3:abc"),
            t3NewChat = opus.copy(threadId = "t3:abc"))
        assertNull(t3ChoiceForDraft(sameModel))

        val switched = T3Choice("antigravity", "Antigravity", "gemini-4-argon-high", "Gemini 4 Argon (High)", threadId = "t3:abc")
        val withSwitch = WearUiState(sessions = listOf(t3Chat), selectedThreadId = "t3:abc", transcript = Transcript("d", "Hi", "t3:abc"),
            t3NewChat = switched)
        assertEquals(switched, t3ChoiceForDraft(withSwitch))

        val effortOnlySwitch = opus.copy(threadId = "t3:abc", effort = "low")
        val withEffortSwitch = WearUiState(sessions = listOf(t3Chat), selectedThreadId = "t3:abc", transcript = Transcript("d", "Hi", "t3:abc"),
            t3NewChat = effortOnlySwitch)
        assertEquals(effortOnlySwitch, t3ChoiceForDraft(withEffortSwitch))
    }

    @Test fun speedOnlyChoiceIsSentWhenModelAndEffortMatch() {
        val codex = t3Chat.copy(t3 = T3ChatInfo("codex", "Codex", "gpt-6.1-sol", "GPT-6.1 Sol",
            effort = "high", serviceTier = "default"))
        val choice = T3Choice("codex", "Codex", "gpt-6.1-sol", "GPT-6.1 Sol",
            effort = "high", threadId = codex.id, serviceTier = "priority")
        val draft = WearUiState(sessions = listOf(codex), selectedThreadId = codex.id,
            transcript = Transcript("d", "Hi", codex.id), t3NewChat = choice)
        assertEquals(choice, t3ChoiceForDraft(draft))
        assertNull(t3ChoiceForDraft(draft.copy(t3NewChat = choice.copy(serviceTier = "default"))))
    }

    @Test fun `a submitted T3 turn reconciles to completed when the T3 snapshot arrives`() {
        val sub = SubmittedTurn("req-watch-1", "t3:abc", "Test from watch", 10L, SubmissionPhase.ACCEPTED)
        val snap = ChatSnapshot(
            threadId = "t3:abc",
            title = "Review the diff",
            status = SessionStatus.IDLE,
            messages = listOf(
                ChatMessage("t3:m1", "t3:r1", ChatRole.USER, "Test from watch", ChatPhase.UNKNOWN),
                ChatMessage("t3:m2", "t3:r1", ChatRole.ASSISTANT, "It worked!", ChatPhase.FINAL_ANSWER),
            ),
            paragraphs = listOf(ChatParagraph("t3:m2", "It worked!", ChatPhase.FINAL_ANSWER)),
            generatedAtMillis = 20L,
        )
        val reconciled = sub.reconcile(snap)
        assertEquals(SubmissionPhase.COMPLETED, reconciled.phase)
        assertEquals("t3:r1", reconciled.nativeTurnId)
    }
}
