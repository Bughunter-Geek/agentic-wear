package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.MAX_CHAT_LAST_OPENED
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.data.withChatOpened
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrioritySessionsTest {
    private fun session(id: String, status: SessionStatus = SessionStatus.IDLE, at: Long = 0, attention: String? = null) =
        AgentSession(id, id, at, status, false, false, attention = attention)

    private fun complete(thread: String, at: Long, kind: AlertKind = AlertKind.COMPLETE) =
        AgentAlert("e-$thread-$at", kind, thread, "t", "d", at)

    @Test
    fun `chats waiting for the user lead then working chats and the rest keep their labels and order by recency without counts`() {
        val sessions = listOf(
            session("idle"),
            session("err", SessionStatus.ERROR, 50),
            session("run-old", SessionStatus.ACTIVE, 10),
            session("run-new", SessionStatus.ACTIVE, 20),
            session("unread", at = 5),
            session("ask-old", SessionStatus.ACTIVE, 1, attention = "question"),
            session("ask-new", SessionStatus.IDLE, 2, attention = "approval"),
        )
        val result = prioritySessions(sessions, listOf(complete("unread", 100)), emptyMap(), 100_000_000L)
        // Working chats come right after the chats waiting for the user and above every other chat, even the newer error chat.
        assertEquals(listOf("ask-new", "ask-old", "run-new", "run-old", "err", "unread"), result.map { it.session.id })
        assertEquals(
            listOf(PriorityReason.NEEDS_YOU, PriorityReason.NEEDS_YOU, PriorityReason.WORKING, PriorityReason.WORKING, PriorityReason.ERROR, PriorityReason.NEW_REPLY),
            result.map { it.reason },
        )
    }

    @Test
    fun `rolling two days includes the exact boundary and pins or stale chats only fill up to ten`() {
        val now = 1_000_000_000L
        val edge = now - PRIORITY_ACTIVITY_WINDOW_MS
        val sessions = listOf(session("outside", at = edge - 1), session("boundary", at = edge),
            session("recent", at = now - 1), session("old-pin", at = 1).copy(pinned = true),
            session("future", at = now + 1), session("unknown"))
        // Fewer than ten chats are fresh, so the newest dated ones fill the list after them; unknown and future times never do.
        val result = prioritySessions(sessions, emptyList(), emptyMap(), now)
        assertEquals(listOf("recent", "boundary", "outside", "old-pin"), result.map { it.session.id })
        assertEquals(listOf(PriorityReason.RECENT, PriorityReason.RECENT, PriorityReason.EARLIER, PriorityReason.PINNED), result.map { it.reason })
        // With ten fresh chats the stale ones, pinned or not, stay out.
        val busy = (1..PRIORITY_MIN_CHATS).map { session("busy$it", at = now - it) }
        val full = prioritySessions(busy + sessions, emptyList(), emptyMap(), now).map { it.session.id }
        assertTrue("boundary" in full && "recent" in full)
        assertTrue(full.none { it == "outside" || it == "old-pin" || it == "future" || it == "unknown" })
        // Later, nothing is fresh any more: the same chats (the "future" one now has a valid past time) are only filler, never "recent".
        val aged = prioritySessions(sessions, emptyList(), emptyMap(), now + PRIORITY_ACTIVITY_WINDOW_MS + 2)
        assertEquals(5, aged.size)
        assertTrue(aged.none { it.reason == PriorityReason.RECENT })
    }

    @Test
    fun `priority lists at least ten and at most twenty of the newest chats`() {
        val now = 1_000_000_000_000L
        val day = 24 * 60 * 60 * 1_000L
        // Three fresh chats and thirty older ones: ten are listed, newest first, the fresh ones leading.
        val few = (1..3).map { session("fresh$it", at = now - it) } + (1..30).map { session("older$it", at = now - 3 * day - it * 1_000L) }
        val filled = prioritySessions(few, emptyList(), emptyMap(), now)
        assertEquals(PRIORITY_MIN_CHATS, filled.size)
        assertEquals(listOf("fresh1", "fresh2", "fresh3") + (1..7).map { "older$it" }, filled.map { it.session.id })
        assertEquals(List(7) { PriorityReason.EARLIER }, filled.drop(3).map { it.reason })
        // Thirty fresh chats: capped at twenty, the newest twenty.
        val many = (1..30).map { session("busy$it", at = now - it * 1_000L) }
        assertEquals((1..PRIORITY_MAX_CHATS).map { "busy$it" }, prioritySessions(many, emptyList(), emptyMap(), now).map { it.session.id })
        // Between the limits, exactly the fresh chats are listed.
        val between = (1..14).map { session("mid$it", at = now - it * 1_000L) } + (1..5).map { session("old$it", at = now - 4 * day - it) }
        assertEquals(14, prioritySessions(between, emptyList(), emptyMap(), now).size)
        // Fewer than ten dated chats exist: all of them, and never an undated one.
        assertEquals(listOf("only"), prioritySessions(listOf(session("only", at = now - 6 * day), session("undated")), emptyList(), emptyMap(), now).map { it.session.id })
    }

    @Test
    fun `past holds the rest of the last seven days after priority with no overlap`() {
        val now = 1_000_000_000_000L
        val day = 24 * 60 * 60 * 1_000L
        val chats = (1..25).map { session("busy$it", at = now - it * 1_000L) } +
            session("week", at = now - 6 * day) + session("older", at = now - 8 * day) + session("undated")
        val priority = prioritySessions(chats, emptyList(), emptyMap(), now).map { it.session.id }
        val past = pastSessions(chats, emptyMap(), now).map { it.id }
        assertEquals(PRIORITY_MAX_CHATS, priority.size)
        assertTrue(priority.intersect(past.toSet()).isEmpty())
        // The five fresh chats beyond the cap are not lost: they wait in Past, ahead of the older week chat.
        assertEquals((21..25).map { "busy$it" } + "week", past)
        assertEquals(chats.size, newestSessions(chats, emptyMap(), now).size)
    }

    @Test
    fun `the chats view opens in the last choice then falls back to All`() {
        assertEquals("All", startingSessionView(null, null))
        assertEquals("Priority", startingSessionView(null, "Priority"))
        assertEquals("Pinned", startingSessionView("Pinned", "Priority"))
        // Past, Scheduled and Activity were retired as views; a saved retired view opens All (or the saved filter).
        assertEquals("Priority", startingSessionView("Past", "Priority"))
        assertEquals("All", startingSessionView(null, "Scheduled"))
        assertEquals("All", startingSessionView(null, "Gone"))
        assertEquals("Priority", startingSessionView("Nope", "Priority"))
    }

    @Test
    fun `explicit user opening counts but unknown timestamps do not become recent`() {
        val now = 100_000_000L
        val sessions = listOf(session("opened"), session("observed"))
        assertEquals(listOf("opened"), prioritySessions(sessions, emptyList(), mapOf("opened" to now), now).map { it.session.id })
        assertEquals(0L, sessionActivityAt(session("future", at = now + 1), emptyMap(), now))
    }

    @Test
    fun `a cloud chat open in chrome is listed by availability without gaining an activity time`() {
        val now = 100_000_000L
        val fresh = session("fresh").copy(source = "cloud", watchReady = true)
        val stale = session("stale", at = now - PRIORITY_ACTIVITY_WINDOW_MS - 1).copy(source = "cloud", watchReady = true)
        val recent = session("recent", at = now - 1_000).copy(source = "cloud", watchReady = true)
        val closed = session("closed").copy(source = "cloud")
        val dot = session("dot").copy(source = "dot", watchReady = true)
        val mac = session("mac").copy(watchReady = true)
        val result = prioritySessions(listOf(recent, closed, dot, mac, stale, fresh), emptyList(), emptyMap(), now)
        // Open pages without recent activity rank as in use now (ahead of dated recency, then by id), yet never gain a clock.
        assertEquals(listOf("fresh", "stale", "recent"), result.map { it.session.id })
        assertEquals(listOf(PriorityReason.OPEN_IN_CHROME, PriorityReason.OPEN_IN_CHROME, PriorityReason.RECENT), result.map { it.reason })
        assertEquals(0L, sessionActivityAt(fresh, emptyMap(), now))
        assertTrue(pastSessions(listOf(stale), emptyMap(), now + 1).isEmpty())
        assertEquals("Open in Chrome", PriorityReason.OPEN_IN_CHROME.label)
    }

    @Test
    fun `native reliability task is recent while idle and unavailable and is not implicitly pinned`() {
        val now = 1_792_255_604_000L
        val target = session("01a1466f-94e8-76b3-a018-b414be2fd000", at = now - 60_000).copy(
            title = "Prepare Agentic Wear reliability", source = "cloud")
        val result = prioritySessions(listOf(target, target), emptyList(), emptyMap(), now)
        assertEquals(1, result.size)
        assertEquals(PriorityReason.RECENT, result.single().reason)
        assertFalse(result.single().session.pinned)
        assertEquals("Idle", sessionActivityLabel(target))
        assertEquals("Text unavailable", sessionAvailabilityLabel(target))
        assertEquals("Thinking", sessionActivityLabel(target.copy(status = SessionStatus.ACTIVE)))
        assertEquals("Needs secret on desktop", sessionActivityLabel(target.copy(status = SessionStatus.ACTIVE, attention = "secret")))
        assertEquals("Approval", sessionActivityLabel(target.copy(status = SessionStatus.ACTIVE, attention = "approval")))
        assertEquals("Answer needed", sessionActivityLabel(target.copy(status = SessionStatus.ACTIVE, attention = "question")))
        assertEquals("Open to connect", sessionActivityLabel(target.copy(status = SessionStatus.NOT_LOADED)))
        assertEquals("Idle", sessionActivityLabel(target.copy(status = SessionStatus.NOT_LOADED, canAcceptDirectInput = true)))
        assertEquals("Idle", sessionActivityLabel(target.copy(status = SessionStatus.NOT_LOADED, watchReady = true)))
        assertEquals("Thinking", sessionActivityLabel(target.copy(status = SessionStatus.ACTIVE, canAcceptDirectInput = true)))
        assertEquals("Error", sessionActivityLabel(target.copy(status = SessionStatus.ERROR, watchReady = true)))
        assertEquals("Text available · Voice unavailable", sessionAvailabilityLabel(target.copy(canAcceptDirectInput = true, voiceReady = false)))
    }

    @Test
    fun `a chat waiting for approval says Approval instead of Thinking`() {
        val waiting = session("ask", SessionStatus.ACTIVE, 1, attention = "approval")
        assertTrue(waiting.needsApproval())
        assertEquals("Approval", sessionActivityLabel(waiting))
        assertEquals("Thinking", sessionActivityLabel(session("busy", SessionStatus.ACTIVE, 1)))
        // A waiting question is paused for the user too (Hendrik, 18 Nov 2026); an ordinary error keeps its own wording.
        assertEquals("Answer needed", sessionActivityLabel(session("q", SessionStatus.ACTIVE, 1, attention = "question")))
        assertEquals("Error", sessionActivityLabel(session("bad", SessionStatus.ERROR, 1)))
        // The Priority label still reads "Needs you"; the row hides it because "Approval" already says so.
        assertEquals(PriorityReason.NEEDS_YOU, prioritySessions(listOf(waiting), emptyList(), emptyMap(), 100_000_000L).single().reason)
    }

    @Test
    fun `undated pins stay available outside priority without being presented as recent`() {
        val result = prioritySessions(listOf(session("pin").copy(pinned = true), session("idle")), emptyList(), emptyMap(), 100_000_000L)
        assertTrue(result.isEmpty())
    }

    @Test
    fun `retains longer titles and pinned status in snapshots`() {
        val title = "A longer chat title ".repeat(10).trim()
        val decoded = PayloadCodec.decodeSessions(JSONObject().put("version", 1).put("kind", "sessions.snapshot").put("sessions", JSONArray().put(JSONObject()
            .put("id", "pin").put("title", title).put("pinned", true))))
        assertEquals(title, decoded.single().title)
        assertTrue(decoded.single().pinned)
    }

    @Test
    fun `approval response binds to the displayed chat`() {
        val payload = io.github.sirbughunter.agenticwear.model.BridgePayload.ApprovalResponse(
            requestId = "response", approvalId = "exact-request", decision = "accept", threadId = "displayed-chat")
        assertEquals("displayed-chat", JSONObject(PayloadCodec.encode(payload)).getString("threadId"))
    }

    @Test
    fun `unread reply clears when chat opened after the alert`() {
        val alerts = listOf(complete("a", 100), complete("b", 100, AlertKind.ERROR))
        assertTrue(hasUnreadReply("a", alerts, emptyMap()))
        assertTrue(hasUnreadReply("a", alerts, mapOf("a" to 99L)))
        assertFalse(hasUnreadReply("a", alerts, mapOf("a" to 100L)))
        assertFalse(hasUnreadReply("b", alerts, emptyMap()))
        // Opened after the alert: no longer "New reply". The old chat is only filler now.
        assertEquals(PriorityReason.EARLIER, prioritySessions(listOf(session("a")), alerts, mapOf("a" to 100L), 1_000_000_000L).single().reason)
    }

    @Test
    fun `no duplicates and running error chat is listed once as working`() {
        val result = prioritySessions(
            listOf(session("x", SessionStatus.ACTIVE, 1), session("x", SessionStatus.ACTIVE, 1)),
            listOf(complete("x", 5)), emptyMap(), 100_000_000L,
        )
        assertEquals(1, result.size)
        assertEquals(PriorityReason.WORKING, result.single().reason)
    }

    @Test
    fun `last opened map is bounded and keeps newest`() {
        var map = emptyMap<String, Long>()
        for (i in 1..MAX_CHAT_LAST_OPENED + 25) map = withChatOpened(map, "t$i", i.toLong())
        assertEquals(MAX_CHAT_LAST_OPENED, map.size)
        assertTrue("t${MAX_CHAT_LAST_OPENED + 25}" in map)
        assertFalse("t1" in map)
    }

    @Test
    fun `source labels`() {
        assertEquals("Cloud", sourceLabel("cloud"))
        assertEquals("Dot", sourceLabel("dot"))
        assertEquals("T3", sourceLabel("t3"))
        assertNull(sourceLabel(null))
        assertNull(sourceLabel("automation"))
    }

    @Test
    fun `decodes attention and source and ignores unknown values`() {
        fun snapshot(vararg s: JSONObject) = JSONObject().put("version", 1).put("kind", "sessions.snapshot").put("sessions", JSONArray(s.toList()))
        val decoded = PayloadCodec.decodeSessions(snapshot(
            JSONObject().put("id", "dot:11111111111111111111111111111111").put("title", "Dot").put("status", "active").put("source", "dot").put("attention", "question"),
            JSONObject().put("id", "00000000-0000-4000-8000-000000000001").put("title", "Cloud").put("status", "idle").put("source", "cloud").put("attention", "approval"),
            JSONObject().put("id", "mac").put("title", "Mac").put("source", "weird").put("attention", "bogus"),
        ))
        assertEquals(3, decoded.size)
        assertEquals("dot" to "question", decoded[0].source to decoded[0].attention)
        assertEquals("cloud" to "approval", decoded[1].source to decoded[1].attention)
        assertNull(decoded[2].source)
        assertNull(decoded[2].attention)
        val restored = PayloadCodec.sessionsFromJson(PayloadCodec.sessionsToJson(decoded))
        assertEquals(decoded.map { it.source to it.attention }, restored.map { it.source to it.attention })
    }

    @Test
    fun `check status is scoped to the pending request's chat`() {
        assertTrue(canCheckDeliveryHere(true, "a", "a"))
        assertFalse(canCheckDeliveryHere(true, "a", "b"))
        assertFalse(canCheckDeliveryHere(true, "a", null))
        assertFalse(canCheckDeliveryHere(false, "a", "a"))
    }

    @Test
    fun `chat snapshot keeps newest one hundred twenty messages in order`() {
        val messages = JSONArray((1..140).map {
            JSONObject().put("id", "m$it").put("turnId", "t").put("role", "assistant").put("text", "text $it").put("phase", "final_answer")
        })
        val json = JSONObject().put("version", 1).put("kind", "chat.snapshot").put("threadId", "th")
            .put("title", "x").put("status", "idle").put("messages", messages)
        val snapshot = PayloadCodec.decodeChatSnapshot(json)!!
        assertEquals((21..140).map { "m$it" }, snapshot.messages.map { it.id })
    }
}
