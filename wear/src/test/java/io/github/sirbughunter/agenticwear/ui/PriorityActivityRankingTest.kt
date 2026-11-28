package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.CHAT_ACTIVITY_DAY_MS
import io.github.sirbughunter.agenticwear.data.ChatInteraction
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.*
import org.junit.Test

class PriorityActivityRankingTest {
    private val now = 1_800_000_000_000L
    private val day = CHAT_ACTIVITY_DAY_MS
    private fun session(id: String, at: Long = now - 1) = AgentSession(id, id, at, SessionStatus.IDLE, false, false)
    private fun use(id: String, key: String, age: Long) = ChatInteraction(key, id, now - age)
    private fun rank(sessions: List<AgentSession>, uses: List<ChatInteraction> = emptyList()) =
        prioritySessions(sessions, emptyList(), emptyMap(), now, uses).map { it.session.id }

    @Test fun `All orders real Watch opens and desktop activity without pinning selected chats`() {
        val chats = listOf(session("old", now - day), session("desktop", now - 1), session("opened", 0))
        assertEquals(listOf("opened", "desktop", "old"), newestSessions(chats,
            mapOf("opened" to now), now).map { it.id })
        assertEquals(listOf("desktop", "opened", "old"), newestSessions(chats,
            mapOf("opened" to now - 2), now).map { it.id })
    }

    @Test fun `row recency identifies Watch opens separately from backend activity or idle state`() {
        val chat = session("a", now - 5 * 60_000)
        assertEquals("Opened on Watch 2m ago", sessionRecencyLabel(chat, now - 2 * 60_000, now))
        assertEquals("Opened on Watch just now", sessionRecencyLabel(chat, now, now))
        assertEquals("Last activity 5m ago · Not opened on Watch", sessionRecencyLabel(chat, null, now))
        assertEquals("Not opened on Watch", sessionRecencyLabel(session("unknown", 0), null, now))
        assertEquals("Not opened on Watch", sessionRecencyLabel(session("future", now + 1), now + 1, now))
        assertEquals("Thinking", sessionActivityLabel(chat.copy(status = SessionStatus.ACTIVE)))
    }

    @Test fun `seven day old pins unread errors attention and stale working states cannot hold a Priority place`() {
        val old = listOf(session("pin", now - 7 * day).copy(pinned = true),
            session("unread", now - 7 * day), session("error", now - 7 * day).copy(status = SessionStatus.ERROR),
            session("attention", now - 7 * day).copy(attention = "approval"),
            session("stale-working", now - 7 * day).copy(status = SessionStatus.ACTIVE))
        val busy = (1..PRIORITY_MIN_CHATS).map { session("busy-$it", now - it) }
        val alert = AgentAlert("old-event", AlertKind.COMPLETE, "unread", "title", "detail", now - 7 * day)
        assertEquals(busy.map { it.id }, prioritySessions(busy + old, listOf(alert), emptyMap(), now).map { it.session.id })
        assertEquals(old.map { it.id }.sorted(), pastSessions(busy + old, emptyMap(), now).map { it.id }.sorted())
        assertEquals(old.size + busy.size, newestSessions(busy + old, emptyMap(), now).size)
        assertTrue(old.first().pinned)
        // With nothing newer they only fill the list, so a quiet week is not an empty Priority.
        assertEquals(old.map { it.id }.sorted(), prioritySessions(old, listOf(alert), emptyMap(), now).map { it.session.id }.sorted())
    }

    @Test fun `newly available cloud chat precedes thirty used chats without inventing activity`() {
        val used = (1..30).map { session("used-$it") }
        val uses = used.map { use(it.id, "open:${it.id}", 1000) }
        val fresh = session("fresh", 0).copy(source = "cloud", watchReady = true)
        for (candidate in listOf(fresh, fresh.copy(pinned = true), fresh.copy(status = SessionStatus.ACTIVE))) {
            val result = prioritySessions(used + candidate, emptyList(), emptyMap(), now, uses)
            assertEquals("fresh", result.first().session.id)
            assertEquals(0L, sessionActivityAt(candidate, emptyMap(), now))
            assertEquals(PRIORITY_MAX_CHATS, result.size)
            assertEquals(rank(used, uses).take(PRIORITY_MAX_CHATS - 1), result.drop(1).map { it.session.id })
        }
        assertEquals(PriorityReason.WORKING, prioritySessions(listOf(fresh.copy(status = SessionStatus.ACTIVE)),
            emptyList(), emptyMap(), now).single().reason)
        val unavailable = rank(used + fresh.copy(watchReady = false), uses)
        assertEquals(PRIORITY_MAX_CHATS, unavailable.size)
        assertFalse("fresh" in unavailable)
    }

    @Test fun `a chat waiting for approval leads Priority and All ahead of chats used on the Watch`() {
        val used = (1..12).map { session("used-$it", now - it * 1_000L) }
        val uses = used.map { use(it.id, "open:${it.id}", 1_000) }
        val waiting = session("approval", now - 5 * 60_000L).copy(status = SessionStatus.ACTIVE, attention = "approval")
        val result = prioritySessions(used + waiting, emptyList(), emptyMap(), now, uses)
        assertEquals("approval", result.first().session.id)
        assertEquals(PriorityReason.NEEDS_YOU, result.first().reason)
        // Everyone else keeps exactly the order they had without the waiting chat.
        assertEquals(rank(used, uses), result.drop(1).map { it.session.id })
        assertEquals("approval", newestSessions(used + waiting, emptyMap(), now, uses).first().id)
        // Several waiting chats: the newest request first, whatever their Watch use.
        val older = session("older-question", now - 60 * 60_000L).copy(attention = "question")
        val newer = session("newer-approval", now - 2 * 60_000L).copy(attention = "approval")
        assertEquals(listOf("newer-approval", "older-question"), rank(listOf(older, newer, session("idle")), listOf(use("idle", "open:1", 10))).take(2))
        assertEquals(listOf("newer-approval", "older-question", "idle"), newestSessions(listOf(session("idle"), older, newer), emptyMap(), now).map { it.id })
    }

    @Test fun `a working chat always ranks above every idle chat however much the idle chats were used`() {
        val used = (1..12).map { session("used-$it", now - it * 1_000L) }
        val uses = used.flatMap { listOf(use(it.id, "send:${it.id}", 1_000), use(it.id, "open:${it.id}", 2_000)) }
        // Older and never used on the Watch: before this rule it ranked below all twelve used idle chats.
        val working = session("working", now - 30 * 60_000L).copy(status = SessionStatus.ACTIVE)
        val result = prioritySessions(used + working, emptyList(), emptyMap(), now, uses)
        assertEquals("working", result.first().session.id)
        assertEquals(PriorityReason.WORKING, result.first().reason)
        // Idle chats keep exactly the order they had without the working chat.
        assertEquals(rank(used, uses), result.drop(1).map { it.session.id })
        // Several working chats all stay above every idle chat, and a chat waiting for the user still leads them.
        val busyA = session("busy-a", now - 3 * 60 * 60_000L).copy(status = SessionStatus.ACTIVE)
        val busyB = session("busy-b", now - 60_000L).copy(status = SessionStatus.ACTIVE)
        val waiting = session("waiting", now - 10 * 60_000L).copy(attention = "question")
        val order = rank(used + busyA + busyB + working + waiting, uses)
        assertEquals("waiting", order.first())
        val firstIdle = order.indexOfFirst { it.startsWith("used-") }
        assertEquals(4, firstIdle)
        assertEquals(setOf("working", "busy-a", "busy-b"), order.subList(1, firstIdle).toSet())
        // A chat that stopped working drops back among the idle chats.
        assertEquals("working", rank(used + working.copy(status = SessionStatus.IDLE), uses).last())
    }

    @Test fun `a stale request or an undated chat cannot hold the top place`() {
        val stale = session("stale", now - 3 * day).copy(attention = "approval")
        val fresh = session("fresh", now - 1_000L)
        assertEquals("fresh", newestSessions(listOf(stale, fresh), emptyMap(), now).first().id)
        assertFalse(waitingForUser(stale, now - 3 * day, now))
        assertFalse(waitingForUser(session("undated", 0).copy(attention = "approval"), 0L, now))
        assertTrue(waitingForUser(session("live").copy(attention = "question"), now - 1, now))
    }

    @Test fun `actual repeated use outranks a single newer visit`() {
        val chats = listOf(session("newer"), session("frequent", now - day))
        val uses = listOf(use("frequent", "send:1", 1000), use("frequent", "call:2", 2000), use("newer", "open:3", 1))
        assertEquals(listOf("frequent", "newer"), rank(chats, uses))
        assertEquals(PriorityReason.USED_RECENTLY, prioritySessions(chats, emptyList(), emptyMap(), now, uses).first().reason)
    }

    @Test fun `recent use outweighs equal frequency from the previous day`() {
        val chats = listOf(session("yesterday"), session("today", now - 5000))
        assertEquals(listOf("today", "yesterday"), rank(chats,
            listOf(use("yesterday", "send:old", day + 1), use("today", "send:new", 5000))))
    }

    @Test fun `frequency weighting changes precisely after 24 hours and expires after 48 hours`() {
        val chats = listOf(session("day-edge", 0), session("previous-day", 0), session("two-day-edge", 0), session("expired", now - 1))
        val uses = listOf(use("day-edge", "send:a", day), use("previous-day", "send:b", day + 1),
            use("two-day-edge", "send:c", 2 * day), use("expired", "send:d", 2 * day + 1))
        assertEquals(listOf("day-edge", "previous-day", "two-day-edge", "expired"), rank(chats, uses))
    }

    @Test fun `expired frequency cannot keep boosting a chat with a recent backend update`() {
        val chats = listOf(session("formerly-busy"), session("used-now", now - 2))
        val uses = (1..20).map { use("formerly-busy", "send:$it", 2 * day + it) } + use("used-now", "send:new", 2)
        assertEquals(listOf("used-now", "formerly-busy"), rank(chats, uses))
    }

    @Test fun `duplicate receipts do not increase frequency or move their original activity time`() {
        val uses = listOf(use("a", "send:1", 5000), use("a", "send:1", 1), use("b", "send:2", 1000))
        assertEquals(listOf("b", "a"), rank(listOf(session("a", 0), session("b", 0)), uses))
    }

    @Test fun `ties are deterministic and duplicate sessions are not displayed twice`() {
        val a = session("a")
        val b = session("b")
        assertEquals(listOf("a", "b"), rank(listOf(b, a, a)))
        assertEquals(listOf("a", "b"), rank(listOf(a, b)))
    }

    @Test fun `two day and seven day boundaries have no overlaps or lost history`() {
        val busy = (1..PRIORITY_MIN_CHATS).map { session("busy-$it", now - it) }
        val chats = busy + listOf(session("recent", now - 2 * day), session("past", now - 2 * day - 1),
            session("week", now - 7 * day), session("older", now - 7 * day - 1), session("undated", 0), session("future", now + 1))
        val priority = rank(chats)
        assertEquals(busy.map { it.id } + "recent", priority)
        assertEquals(listOf("past", "week"), pastSessions(chats, emptyMap(), now).map { it.id })
        assertTrue(priority.intersect(pastSessions(chats, emptyMap(), now).map { it.id }.toSet()).isEmpty())
        assertEquals(chats.map { it.id }.toSet(), newestSessions(chats, emptyMap(), now).map { it.id }.toSet())
    }

    @Test fun `unknown and future values cannot invent recency but a real open can restore a chat`() {
        val chats = listOf(session("unknown", 0), session("future", now + 1))
        assertTrue(rank(chats, listOf(ChatInteraction("send:future", "unknown", now + 1))).isEmpty())
        assertEquals(listOf("unknown"), prioritySessions(chats, emptyList(), mapOf("unknown" to now), now).map { it.session.id })
    }

    @Test fun `a working chat ranks above an idle chat used on the Watch and keeps its working label`() {
        val idle = session("idle")
        val working = session("engineering").copy(status = SessionStatus.ACTIVE, source = "cloud")
        val result = prioritySessions(listOf(idle, working), emptyList(), emptyMap(), now, listOf(use("idle", "call:1", 1)))
        assertEquals(SessionStatus.ACTIVE, result.first().session.status)
        assertEquals(PriorityReason.WORKING, result.first().reason)
        // Watch use and voice calls still label the idle chat; they only order chats within the same group.
        assertEquals(SessionStatus.IDLE, result.last().session.status)
        assertEquals(PriorityReason.USED_RECENTLY, result.last().reason)
    }

    @Test fun `call and confirmed send observations remain useful for Past without a backend timestamp`() {
        val busy = (1..PRIORITY_MIN_CHATS).map { session("busy-$it", now - it) }
        val chats = busy + listOf(session("voice", 0), session("send", 0))
        val uses = listOf(use("voice", "call:1", 3 * day), use("send", "send:1", 4 * day))
        assertEquals(busy.map { it.id }, rank(chats, uses))
        assertEquals(listOf("voice", "send"), pastSessions(chats, emptyMap(), now, uses).map { it.id })
    }
}
