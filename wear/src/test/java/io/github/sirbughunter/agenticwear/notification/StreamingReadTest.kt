package io.github.sirbughunter.agenticwear.notification

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamingReadTest {
    private fun message(id: String, role: ChatRole, text: String, phase: ChatPhase = ChatPhase.UNKNOWN, liveAnswer: Boolean = false,
        truncated: Boolean = false) = ChatMessage(id = id, turnId = "t1", role = role, text = text, phase = phase,
            kind = ChatMessageKind.MESSAGE, liveAnswer = liveAnswer, truncated = truncated)

    private fun chat(status: SessionStatus, vararg messages: ChatMessage) =
        ChatSnapshot(threadId = "thread", title = "Chat", status = status, paragraphs = emptyList(), generatedAtMillis = 1L, messages = messages.toList())

    @Test fun openingPreviewDoesNotSpeakTheOlderProgressThatFullHistoryFillsIn() {
        val window = TurnUpdateWindow()
        val ask = message("ask", ChatRole.USER, "Test")
        fun progress(id: String) = message(id, ChatRole.ASSISTANT, id, ChatPhase.COMMENTARY).copy(settled = true)
        val old = progress("old")
        val anchor = progress("visible")
        val fresh = progress("new")
        val preview = chat(SessionStatus.ACTIVE, anchor).copy(partial = true)
        assertNull(window.next(preview, true, true) { false })
        assertNull(turnUpdateToRead(preview, emptySet()))
        val full = chat(SessionStatus.ACTIVE, ask, old, anchor, fresh)
        assertEquals("new", window.next(full, true, true) { false }?.id)
        assertNull(window.next(full, true, true) { false })
        assertNull(turnUpdateToRead(full.copy(historyLoading = true), emptySet()))
        assertNull(turnUpdateToRead(full.copy(status = SessionStatus.ERROR), emptySet()))
        assertNull(liveAnswerToRead(preview.copy(messages = listOf(fresh.copy(phase = ChatPhase.FINAL_ANSWER))), "thread", true))
    }

    @Test fun readsOnlyTheAnswerOfTheWorkingOpenChat() {
        val working = chat(SessionStatus.ACTIVE,
            message("ask", ChatRole.USER, "Why did the bridge restart?"),
            message("note", ChatRole.ASSISTANT, "Checking the logs.", ChatPhase.COMMENTARY),
            message("answer", ChatRole.ASSISTANT, "It restarted twice. Both times", liveAnswer = true))
        assertEquals("answer", liveAnswerToRead(working, "thread", onChat = true)?.id)
        // Not on the chat, another chat selected, or the turn already over: nothing streams.
        assertNull(liveAnswerToRead(working, "thread", onChat = false))
        assertNull(liveAnswerToRead(working, "other", onChat = true))
        assertNull(liveAnswerToRead(working.copy(status = SessionStatus.IDLE), "thread", onChat = true))
        // Only progress notes so far (or a chat that labels the answer only at the end, like T3): nothing to read yet.
        val notesOnly = chat(SessionStatus.ACTIVE, message("ask", ChatRole.USER, "Hi"),
            message("note", ChatRole.ASSISTANT, "Checking the logs.", ChatPhase.COMMENTARY))
        assertNull(liveAnswerToRead(notesOnly, "thread", onChat = true))
        // An answer from before your newest message is not this turn's answer.
        val old = chat(SessionStatus.ACTIVE, message("a0", ChatRole.ASSISTANT, "Old answer.", ChatPhase.FINAL_ANSWER),
            message("ask", ChatRole.USER, "Next?"))
        assertNull(liveAnswerToRead(old, "thread", onChat = true))
    }

    @Test fun anAnswerIsFinishedWhenCompletedOrTheTurnEndsAndItsFullTextIsHere() {
        val streaming = message("answer", ChatRole.ASSISTANT, "One. Two", liveAnswer = true)
        assertEquals(false, liveAnswerFinished(chat(SessionStatus.ACTIVE, streaming), streaming))
        val completed = streaming.copy(phase = ChatPhase.FINAL_ANSWER)
        assertEquals(true, liveAnswerFinished(chat(SessionStatus.ACTIVE, completed), completed))
        assertEquals(true, liveAnswerFinished(chat(SessionStatus.IDLE, streaming), streaming))
        val preview = completed.copy(truncated = true)
        assertEquals(false, liveAnswerFinished(chat(SessionStatus.IDLE, preview), preview))
    }

    @Test fun handsTheVoiceOnlySentencesThatCanNoLongerChange() {
        // The last sentence may still grow, so it waits.
        assertEquals(StreamStep.Append(listOf("One."), complete = false), planStreamingRead(emptyList(), listOf("One.", "Tw"), finished = false))
        assertEquals(StreamStep.Wait, planStreamingRead(listOf("One."), listOf("One.", "Two"), finished = false))
        assertEquals(StreamStep.Append(listOf("Two."), complete = false),
            planStreamingRead(listOf("One."), listOf("One.", "Two.", "Thr"), finished = false))
        // When the answer is complete, everything left is read, and the reading ends.
        assertEquals(StreamStep.Append(listOf("Two.", "Three."), complete = true),
            planStreamingRead(listOf("One."), listOf("One.", "Two.", "Three."), finished = true))
        assertEquals(StreamStep.Append(emptyList(), complete = true), planStreamingRead(listOf("One."), listOf("One."), finished = true))
        // A shorter preview of the same text arrives after the full one: wait.
        assertEquals(StreamStep.Wait, planStreamingRead(listOf("One.", "Two."), listOf("One.", "Tw…"), finished = false))
        // Text already read changed: stop, and continue from the first changed sentence at the end.
        assertEquals(StreamStep.Rewritten(1), planStreamingRead(listOf("One.", "Two."), listOf("One.", "Too.", "Three."), finished = false))
        assertEquals(StreamStep.Rewritten(1), planStreamingRead(listOf("One.", "Two."), listOf("One."), finished = true))
    }

    @Test fun readsEachFinishedT3UpdateOnceInOrderDuringTheTurn() {
        fun update(id: String, settled: Boolean = true) = message(id, ChatRole.ASSISTANT, "Update $id.", ChatPhase.COMMENTARY).copy(settled = settled)
        val working = chat(SessionStatus.ACTIVE, message("old", ChatRole.ASSISTANT, "Earlier reply.", ChatPhase.FINAL_ANSWER).copy(settled = true),
            message("ask", ChatRole.USER, "Go"), update("u1"), update("u2"), update("u3", settled = false))
        assertEquals("u1", turnUpdateToRead(working, emptySet())?.id)
        assertEquals("u2", turnUpdateToRead(working, setOf("u1"))?.id)
        // Still being written: not yet.
        assertNull(turnUpdateToRead(working, setOf("u1", "u2")))
        // After the turn, the normal end-of-turn reading takes over.
        assertNull(turnUpdateToRead(working.copy(status = SessionStatus.IDLE), emptySet()))
    }
}
