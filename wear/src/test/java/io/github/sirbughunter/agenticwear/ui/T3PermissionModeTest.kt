package io.github.sirbughunter.agenticwear.ui
import io.github.sirbughunter.agenticwear.data.PERMISSION_DECISION_UNCONFIRMED
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.errorAfterPermissionChange
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class T3PermissionModeTest {
    @Test fun `Antigravity modes and Gemini choices survive cache and outgoing payload`() {
        val modes = listOf("approval-required", "auto-accept-edits", "full-access")
        val catalog = T3Catalog(listOf(T3Provider("antigravity", "Antigravity", listOf(T3Model("gemini-3.8-flash-high", "Gemini")), modes)), "Main")
        assertEquals(catalog, PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(catalog)))
        modes.forEach { mode ->
            val choice = T3Choice("antigravity", "Antigravity", "gemini-3.8-flash-high", "Gemini", runtimeMode = mode)
            assertEquals(choice, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(choice)))
            val payload = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("req", null, "Kept draft", t3Selection = choice)))
            assertEquals(mode, payload.getJSONObject("t3Selection").getString("runtimeMode"))
        }
    }
    @Test fun `permission change clears only a stale approval notice, never another error`() {
        assertNull(errorAfterPermissionChange(PERMISSION_DECISION_UNCONFIRMED))
        assertNull(errorAfterPermissionChange(null))
        assertEquals("Refresh this chat before choosing again.", errorAfterPermissionChange("Refresh this chat before choosing again."))
    }

    @Test fun `Codex offers its three names and Claude its four, each with its own labels`() {
        val codex = permissionOptions("codex", listOf("approval-required", "auto", "full-access"))
        assertEquals(listOf("Ask for approval", "Approve for me", "Full access"), codex.map { it.label })
        assertEquals(listOf("approval-required", "auto", "full-access"), codex.map { it.mode })
        val claude = permissionOptions("claudeAgent", listOf("approval-required", "auto-accept-edits", "auto", "full-access"))
        assertEquals(listOf("Ask for approval", "Auto-accept edits", "Auto", "Full access"), claude.map { it.label })
        assertEquals("Auto-approve edits, ask before other actions.", claude[1].detail)
    }

    @Test fun `Antigravity keeps its native wording and unknown drivers get plain names`() {
        val gemini = permissionOptions("antigravity", listOf("approval-required", "auto-accept-edits", "auto", "full-access"))
        assertEquals(listOf("Ask for approval", "Auto-accept edits", "Auto", "Full access"), gemini.map { it.label })
        assertEquals("Native auto_edit: edits allowed, commands may ask", gemini[1].detail)
        assertEquals("Native auto: safe work allowed, commands may ask", gemini[2].detail)
        assertEquals(listOf("Ask for approval", "Auto-accept edits", "Full access"), permissionOptions(null, listOf("approval-required", "auto-accept-edits", "full-access")).map { it.label })
    }

    @Test fun `catalog keeps each provider's driver and four-name permission list through the payload`() {
        val catalog = T3Catalog(listOf(
            T3Provider("codex", "Codex", listOf(T3Model("gpt-6.1-terra", "GPT-6.1 Terra")), listOf("approval-required", "auto", "full-access"), "codex"),
            T3Provider("claudeAgent", "Claude", listOf(T3Model("claude-haiku-5-5", "Haiku 5.5")), listOf("approval-required", "auto-accept-edits", "auto", "full-access"), "claudeAgent"),
        ), "Main")
        assertEquals(catalog, PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(catalog)))
        val choice = T3Choice("codex", "Codex", "gpt-6.1-terra", "GPT-6.1 Terra", runtimeMode = "auto")
        assertEquals(choice, PayloadCodec.t3ChoiceFromJson(PayloadCodec.t3ChoiceToJson(choice)))
    }

    @Test fun `every permission name the bridge advertises can be chosen, including Auto`() {
        // Build 230 rejected "auto" here, so Codex "Approve for me" and Claude "Auto" failed on the Watch.
        listOf("approval-required", "auto-accept-edits", "auto", "full-access").forEach { assertTrue(it, PayloadCodec.isT3RuntimeMode(it)) }
        assertFalse(PayloadCodec.isT3RuntimeMode("unknown"))
        assertFalse(PayloadCodec.isT3RuntimeMode(""))
    }

    @Test fun `unknown persisted permission mode is rejected rather than silently dropped`() {
        assertNull(PayloadCodec.t3ChoiceFromJson("""{"instanceId":"antigravity","model":"gemini-3.8-flash-high","runtimeMode":"unknown"}"""))
    }
    @Test fun `stale permission draft cannot overwrite the shared mode`() {
        val session = AgentSession("t3:abc", "Chat", 1L, SessionStatus.IDLE, false, true, source = "t3",
            t3 = T3ChatInfo("antigravity", "Antigravity", "gemini-3.8-flash-high", "Gemini"))
        val choice = T3Choice("antigravity", "Antigravity", "gemini-3.8-flash-high", "Gemini", threadId = "t3:abc", runtimeMode = "approval-required")
        val state = WearUiState(sessions = listOf(session), selectedThreadId = "t3:abc", t3NewChat = choice)
        assertNull(t3ChoiceForDraft(state))
        assertEquals(choice, t3ChoiceForDraft(state.copy(sessions = listOf(session.copy(t3 = session.t3!!.copy(instanceId = "other"))))))
        assertNull(t3ChoiceForDraft(state.copy(selectedThreadId = "t3:other")))
    }
    @Test fun `permission action contains no prompt or model selection`() {
        val p = JSONObject(PayloadCodec.encode(BridgePayload.SetT3Permissions("r", "t3:abc", "antigravity", "approval-required", "full-access")))
        assertEquals("t3.permissions.set", p.getString("kind"))
        assertFalse(p.has("text")); assertFalse(p.has("t3Selection"))
        assertEquals("full-access", p.getString("expectedMode"))
    }
}
