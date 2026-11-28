package io.github.sirbughunter.agenticwear.notification

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyArrivalTest {
    private fun reply(id: String, phase: ChatPhase = ChatPhase.UNKNOWN) = ChatMessage(id, id, ChatRole.ASSISTANT, "text", phase)
    private fun user(id: String) = ChatMessage(id, id, ChatRole.USER, "text", ChatPhase.UNKNOWN)
    private fun chat(status: SessionStatus, vararg messages: ChatMessage, thread: String = "chat", loading: Boolean = false) =
        ChatSnapshot(thread, "Chat", status, emptyList(), 1, messages = messages.toList(), historyLoading = loading)

    @Test fun olderPreviewsCannotAnnounceTheSameRepliesAgain() {
        val detector = ReplyArrivalDetector()
        val old = chat(SessionStatus.IDLE, reply("old"))
        val current = chat(SessionStatus.IDLE, reply("old"), reply("new"))
        assertFalse(detector.observe(old, 0))
        assertTrue(detector.observe(current, 1_000))
        assertFalse(detector.observe(old.copy(partial = true), 2_000))
        assertFalse(detector.observe(current, 3_000))
    }

    @Test fun `a reply that finishes while the chat is watched sounds once`() {
        val detector = ReplyArrivalDetector()
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1")), 0))
        assertFalse(detector.observe(chat(SessionStatus.ACTIVE, reply("a1"), user("u2")), 5_000))
        assertFalse(detector.observe(chat(SessionStatus.ACTIVE, reply("a1"), user("u2"), reply("a2")), 10_000))
        assertTrue(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2")), 12_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2")), 30_000))
    }

    @Test fun `opening a chat or returning after a pause never sounds for what is already there`() {
        val detector = ReplyArrivalDetector()
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1")), 0))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("b9"), thread = "other"), 1_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), reply("a2")), 2_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), reply("a2"), reply("a3")), 2_000 + LIVE_CHAT_WINDOW_MILLIS + 1))
    }

    @Test fun `an interrupted turn, progress notes and unfinished history stay silent`() {
        val detector = ReplyArrivalDetector()
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1")), 0))
        assertFalse(detector.observe(chat(SessionStatus.ACTIVE, reply("a1"), user("u2")), 1_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2")), 2_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("n1", ChatPhase.COMMENTARY)), 3_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2"), loading = true), 4_000))
        assertTrue(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2", ChatPhase.FINAL_ANSWER)), 5_000))
    }

    @Test fun `a reply shown in a shortened history preview sounds at once, and not again with the full history`() {
        val detector = ReplyArrivalDetector()
        val cutOld = reply("a1").copy(truncated = true)
        assertFalse(detector.observe(chat(SessionStatus.IDLE, cutOld).copy(partial = true), 0))
        assertTrue(detector.observe(chat(SessionStatus.IDLE, cutOld, user("u2"), reply("a2").copy(truncated = true)).copy(partial = true), 1_000))
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2")), 18_000))
    }

    @Test fun `unchanged answers during a long silent turn keep the chat watched`() {
        val detector = ReplyArrivalDetector()
        val working = chat(SessionStatus.ACTIVE, reply("a1"), user("u2")).copy(revision = "rev-1")
        assertFalse(detector.observe(working, 0))
        // Two minutes of "unchanged" answers; without them the reply below would count as already there and stay silent.
        for (t in 2_000L..120_000L step 2_000L) detector.observeUnchanged(working, "chat", "chat", "rev-1", t)
        assertTrue(detector.observe(chat(SessionStatus.IDLE, reply("a1"), user("u2"), reply("a2")).copy(revision = "rev-2"), 121_000))
    }

    @Test fun `an unchanged answer for another chat or revision does not count as watching`() {
        val detector = ReplyArrivalDetector()
        val shown = chat(SessionStatus.ACTIVE, reply("a1")).copy(revision = "rev-1")
        assertFalse(detector.observe(shown, 0))
        detector.observeUnchanged(shown, "chat", "chat", "rev-other", 40_000)
        detector.observeUnchanged(shown, "other", "chat", "rev-1", 40_000)
        detector.observeUnchanged(null, "chat", "chat", "rev-1", 40_000)
        assertFalse(detector.observe(chat(SessionStatus.IDLE, reply("a1"), reply("a2")).copy(revision = "rev-2"), 60_000))
    }

    @Test fun `text and alert of one reply share one sound`() {
        assertFalse(arrivalAlreadyAnnounced(1_000, null))
        assertTrue(arrivalAlreadyAnnounced(1_000, 1_000))
        assertTrue(arrivalAlreadyAnnounced(1_000 + ARRIVAL_REPEAT_WINDOW_MILLIS - 1, 1_000))
        assertFalse(arrivalAlreadyAnnounced(1_000 + ARRIVAL_REPEAT_WINDOW_MILLIS, 1_000))
    }

    private fun answer(id: String, text: String, truncated: Boolean = false) =
        ChatMessage(id, "turn", ChatRole.ASSISTANT, text, ChatPhase.FINAL_ANSWER, truncated = truncated)

    @Test fun `automatic reading waits for the full text of the watched reply`() {
        val arrival = ReplyArrived("chat", "r2", 1_000)
        val preview = chat(SessionStatus.IDLE, answer("r1", "old"), answer("r2", "cut sho", truncated = true))
        assertEquals(AutoRead.Wait, autoReadReply(arrival, preview, "chat", true, 2_000))
        assertEquals(AutoRead.Wait, autoReadReply(arrival, null, "chat", true, 2_000))
        assertEquals(AutoRead.Wait, autoReadReply(arrival, chat(SessionStatus.IDLE, answer("r1", "old")), "chat", true, 2_000))
        val full = answer("r2", "cut short no longer")
        assertEquals(AutoRead.Read(full), autoReadReply(arrival, chat(SessionStatus.IDLE, answer("r1", "old"), full), "chat", true, 2_000))
    }

    @Test fun `automatic reading is dropped when the user left or the moment passed`() {
        val arrival = ReplyArrived("chat", "r", 1_000)
        val shown = chat(SessionStatus.IDLE, answer("r", "hello"))
        assertEquals(AutoRead.Drop, autoReadReply(arrival, shown, "chat", false, 2_000))
        assertEquals(AutoRead.Drop, autoReadReply(arrival, shown, "other", true, 2_000))
        assertEquals(AutoRead.Drop, autoReadReply(arrival, shown, "chat", true, 1_000 + AUTO_READ_WINDOW_MILLIS + 1))
        assertEquals(AutoRead.Drop, autoReadReply(arrival, shown, "chat", true, 999))
        assertEquals(AutoRead.Drop, autoReadReply(arrival, chat(SessionStatus.IDLE, answer("r", "  ")), "chat", true, 2_000))
        // Another chat's history must never be read under this chat's arrival.
        assertEquals(AutoRead.Wait, autoReadReply(arrival, chat(SessionStatus.IDLE, answer("r", "hello"), thread = "other"), "chat", true, 2_000))
    }
}
