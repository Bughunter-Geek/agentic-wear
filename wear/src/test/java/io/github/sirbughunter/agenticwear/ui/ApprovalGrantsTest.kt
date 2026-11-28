package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.isT3ApprovalToken
import io.github.sirbughunter.agenticwear.data.isValidApprovalGrant
import io.github.sirbughunter.agenticwear.model.BridgePayload
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalGrantsTest {
    private val token = "t3-approval:abc123"

    private fun card(
        grants: List<String> = emptyList(), canControl: Boolean = true, approvalId: String = token,
        title: String? = null, source: String? = null, text: String = "Allow it?",
    ) = ChatMessage("m", "turn", ChatRole.ASSISTANT, text, ChatPhase.UNKNOWN, ChatMessageKind.PERMISSION, approvalId = approvalId,
        canControl = canControl, approvalGrants = grants, approvalTitle = title, approvalSource = source)

    /** The chat.snapshot the bridge sends: lowercase role/kind/phase, one permission message. */
    private fun snapshotJson(message: ChatMessage): JSONObject {
        val item = JSONObject().put("id", message.id).put("turnId", message.turnId).put("role", "assistant").put("kind", "permission")
            .put("text", message.text).put("phase", "unknown").put("approvalId", message.approvalId).put("canControl", message.canControl).put("resolved", false)
        if (message.approvalGrants.isNotEmpty()) item.put("approvalGrants", JSONArray(message.approvalGrants))
        message.approvalTitle?.let { item.put("approvalTitle", it) }
        message.approvalSource?.let { item.put("approvalSource", it) }
        return JSONObject().put("version", 1).put("kind", "chat.snapshot").put("threadId", "t3:chat").put("title", "Chat").put("status", "active")
            .put("messages", JSONArray().put(item))
    }

    private fun overWire(message: ChatMessage): ChatMessage = PayloadCodec.decodeChatSnapshot(snapshotJson(message))!!.messages.single()
    private fun saved(message: ChatMessage): ChatMessage =
        PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(ChatSnapshot("t3:chat", "Chat", SessionStatus.ACTIVE, emptyList(), 1, messages = listOf(message))))!!.messages.single()

    // ---- wire and saved copy ------------------------------------------------------------------------------------

    @Test fun `grants and the question pieces survive the wire and the saved copy`() {
        val message = card(listOf("session", "always"), title = "Allow Chrome?", source = "com.google.Chrome", text = "Allow Chrome?\n\ncom.google.Chrome")
        for (decoded in listOf(overWire(message), saved(message))) {
            assertEquals(listOf("session", "always"), decoded.approvalGrants)
            assertEquals("Allow Chrome?", decoded.approvalTitle)
            assertEquals("com.google.Chrome", decoded.approvalSource)
        }
    }

    @Test fun `a card without grants stays a plain once-only card`() {
        val decoded = overWire(card())
        assertTrue(decoded.approvalGrants.isEmpty()); assertNull(decoded.approvalTitle); assertNull(decoded.approvalSource)
    }

    @Test fun `unknown grant words are dropped and the rest are ordered weakest first without repeats`() {
        val json = snapshotJson(card(listOf("session", "always")))
        json.getJSONArray("messages").getJSONObject(0).put("approvalGrants", JSONArray(listOf("always", "forever", "session", "session", "")))
        assertEquals(listOf("session", "always"), PayloadCodec.decodeChatSnapshot(json)!!.messages.single().approvalGrants)
    }

    @Test fun `grants exist only on a controllable T3 approval`() {
        // Another approval path, a card the bridge no longer lets the Watch decide, and a non-card all get no grant, so no hold option can appear.
        assertTrue(overWire(card(listOf("always"), approvalId = "app-server-approval-1")).approvalGrants.isEmpty())
        assertTrue(overWire(card(listOf("always"), canControl = false)).approvalGrants.isEmpty())
        assertEquals(listOf("always"), overWire(card(listOf("always"))).approvalGrants)
    }

    @Test fun `an oversized or control-character piece is not trusted`() {
        val json = snapshotJson(card(listOf("session")))
        val item = json.getJSONArray("messages").getJSONObject(0)
        item.put("approvalSource", "bad\u0007source").put("approvalTitle", "x".repeat(5_000))
        val decoded = PayloadCodec.decodeChatSnapshot(json)!!.messages.single()
        assertNull(decoded.approvalSource)
        assertEquals(2_000, decoded.approvalTitle!!.length)
    }

    // ---- what the Watch sends -----------------------------------------------------------------------------------

    @Test fun `an allow carries its grant and an ordinary approval carries none`() {
        val withGrant = JSONObject(PayloadCodec.encode(BridgePayload.ApprovalResponse("r", "t3:chat", token, "accept", null, "session")))
        assertEquals("approval.respond", withGrant.getString("kind")); assertEquals("accept", withGrant.getString("decision")); assertEquals("session", withGrant.getString("grant"))
        val plain = JSONObject(PayloadCodec.encode(BridgePayload.ApprovalResponse("r", "t3:chat", token, "accept")))
        assertFalse(plain.has("grant"))
    }

    @Test fun `a grant is valid only with an allow, never with a decline or a this-chat scope`() {
        assertTrue(isValidApprovalGrant(true, null, null)); assertTrue(isValidApprovalGrant(false, null, null))
        assertTrue(isValidApprovalGrant(true, null, "session")); assertTrue(isValidApprovalGrant(true, null, "always"))
        assertFalse(isValidApprovalGrant(false, null, "session")); assertFalse(isValidApprovalGrant(false, null, "always"))
        assertFalse(isValidApprovalGrant(true, "conversation", "session"))
        for (word in listOf("forever", "once", "", "accept", "acceptAlways", "ALWAYS")) assertFalse(word, isValidApprovalGrant(true, null, word))
    }

    @Test fun `only a T3 approval token can take a grant`() {
        assertTrue(isT3ApprovalToken(token)); assertFalse(isT3ApprovalToken("approval-9")); assertFalse(isT3ApprovalToken(null))
    }

    // ---- choices and holds --------------------------------------------------------------------------------------

    @Test fun `the choices shown are allow once plus exactly the grants offered`() {
        assertEquals(listOf(ApprovalChoice.ONCE), approvalChoices(emptyList()))
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.SESSION), approvalChoices(listOf("session")))
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.ALWAYS), approvalChoices(listOf("always")))
        assertEquals(ApprovalChoice.entries, approvalChoices(listOf("always", "session")))
        assertEquals(listOf(ApprovalChoice.ONCE), approvalChoices(listOf("forever")))
    }

    @Test fun `remembered grants need a deliberate hold and the permanent one needs longer`() {
        assertFalse(isHoldArmed(ApprovalChoice.ONCE, 10_000))
        assertFalse(isHoldArmed(ApprovalChoice.SESSION, HOLD_SESSION_MS - 1)); assertTrue(isHoldArmed(ApprovalChoice.SESSION, HOLD_SESSION_MS))
        assertFalse(isHoldArmed(ApprovalChoice.ALWAYS, HOLD_ALWAYS_MS - 1)); assertTrue(isHoldArmed(ApprovalChoice.ALWAYS, HOLD_ALWAYS_MS))
        assertTrue(HOLD_SESSION_MS in 300..700); assertTrue(HOLD_ALWAYS_MS > HOLD_SESSION_MS)
        assertEquals(0L, ApprovalChoice.ONCE.holdMs)
    }

    @Test fun `each choice maps to the grant the bridge is told and a clear confirmation`() {
        assertNull(ApprovalChoice.ONCE.grant); assertEquals("session", ApprovalChoice.SESSION.grant); assertEquals("always", ApprovalChoice.ALWAYS.grant)
        assertEquals(ApprovalChoice.SESSION, choiceForGrant("session")); assertEquals(ApprovalChoice.ONCE, choiceForGrant(null)); assertEquals(ApprovalChoice.ONCE, choiceForGrant("nonsense"))
        assertEquals(listOf("Allowed", "Allowed for this session", "Always allowed"), ApprovalChoice.entries.map { it.remembered })
    }

    // ---- layout -------------------------------------------------------------------------------------------------

    @Test fun `the pieces are used only when they reproduce the whole text exactly`() {
        val exact = card(title = "Allow Chrome?", source = "com.google.Chrome", text = "Allow Chrome?\n\ncom.google.Chrome")
        assertEquals(ApprovalLayout("Allow Chrome?", "com.google.Chrome"), approvalLayout(exact))
        assertEquals(ApprovalLayout("Allow Chrome?", null), approvalLayout(card(title = "Allow Chrome?", text = "Allow Chrome?")))
        assertNull(approvalLayout(exact.copy(text = "Allow Safari?\n\ncom.google.Chrome")))   // the pieces disagree with the text: show the text
        assertNull(approvalLayout(exact.copy(approvalSource = "com.apple.Safari")))
        assertNull(approvalLayout(card(text = "Allow Chrome?")))                              // no pieces from an older bridge
    }

    @Test fun `quoted names are emphasised without dropping any character`() {
        val text = "Allow the t3-code MCP server to run tool \"t3_preview_close\"?"
        val spans = quotedSpans(text)
        assertEquals(listOf("\"t3_preview_close\""), spans.map { text.substring(it.first, it.last + 1) })
        assertEquals(2, quotedSpans("a \"b\" c \"d\"").size)
        assertTrue(quotedSpans("no quotes").isEmpty()); assertTrue(quotedSpans("one \" only").isEmpty())
    }
}
