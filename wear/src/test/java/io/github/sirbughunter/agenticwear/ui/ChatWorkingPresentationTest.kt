package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test

class ChatWorkingPresentationTest {
    private val chat = ChatSnapshot("chat", "Chat", SessionStatus.ACTIVE, emptyList(), 200L)
    private val send = SubmittedTurn("request", "chat", "Draft", 1L, SubmissionPhase.RUNNING, statusObservedAtMillis = 100L)
    private val state = WearUiState(selectedThreadId = "chat", chat = chat, submittedTurns = listOf(send))
    private fun presentation(value: WearUiState): ChatWorkingPresentation {
        val snapshot = value.chat?.takeIf { it.threadId == value.selectedThreadId }
        val submissions = chatSubmissions(value)
        return chatWorkingPresentation(value, submittedChatMessages(snapshot, submissions),
            currentSubmission(snapshot, submissions), chatStatusObservation(value))
    }
    @Test fun `a running Watch submission uses the working indicator rather than text only feedback`() {
        val work = presentation(state)
        assertTrue(work.showWorking)
        assertEquals("Thinking", work.workingLabel)
        assertNull(work.deliveryLabel)
    }
    @Test fun `delivery phases cannot hide independently observed native activity`() {
        for (phase in SubmissionPhase.entries) {
            val work = presentation(state.copy(submittedTurns = listOf(send.copy(phase = phase))))
            assertTrue("Native activity lost for $phase", work.showWorking)
            if (phase in setOf(SubmissionPhase.SENDING, SubmissionPhase.QUEUED, SubmissionPhase.FAILED, SubmissionPhase.UNCERTAIN))
                assertNotNull(work.deliveryLabel)
        }
    }
    @Test fun `a message the watch holds shows even while the chat cannot be read or waits on a question`() {
        val unreadable = chat.copy(status = SessionStatus.NOT_LOADED, historyLoading = true)
        val question = ChatMessage("question", "turn", ChatRole.ASSISTANT, "Pick one", ChatPhase.FINAL_ANSWER,
            questions = listOf(ChatQuestion("Which?", listOf("A", "B"))), questionItemId = "question")
        for (phase in listOf(SubmissionPhase.UNCERTAIN, SubmissionPhase.FAILED)) {
            val held = send.copy(phase = phase, statusObservedAtMillis = 0L)
            assertNotNull("$phase hidden while the chat cannot be read",
                presentation(state.copy(chat = unreadable, submittedTurns = listOf(held))).deliveryLabel)
            assertNotNull("$phase hidden behind a question",
                presentation(state.copy(chat = chat.copy(messages = listOf(question)), submittedTurns = listOf(held))).deliveryLabel)
        }
        // A delivered message still waits for readable history before saying anything.
        assertNull(presentation(state.copy(chat = unreadable, submittedTurns = listOf(send.copy(phase = SubmissionPhase.ACCEPTED)))).deliveryLabel)
    }
    @Test fun `an unrelated request error does not erase current activity`() {
        assertTrue(presentation(state.copy(error = "Could not load older history")).showWorking)
    }
    @Test fun `live unanswered questions replace thinking until the answer is selected`() {
        val question = ChatMessage("question", "turn", ChatRole.ASSISTANT, "Pick one", ChatPhase.FINAL_ANSWER,
            questions = listOf(ChatQuestion("Which?", listOf("A", "B"))), questionItemId = "question")
        val waiting = state.copy(chat = chat.copy(messages = listOf(question)))
        assertFalse(presentation(waiting).showWorking)
        assertTrue(presentation(waiting).questionPending)
        assertTrue(presentation(waiting.copy(answeredQuestionItems = setOf("question"))).showWorking)
    }
    @Test fun `pending permissions keep priority over the activity indicator`() {
        val permission = ChatMessage("permission", "turn", ChatRole.ASSISTANT, "Approval needed", ChatPhase.UNKNOWN,
            kind = ChatMessageKind.PERMISSION)
        val waiting = presentation(state.copy(chat = chat.copy(messages = listOf(permission))))
        assertFalse(waiting.showWorking)
        assertTrue(waiting.permissionPending)
    }
    @Test fun `newer authoritative stopped activity closes the indicator without completing delivery`() {
        for ((status, label) in listOf(SessionStatus.IDLE to "Sent · syncing reply",
            SessionStatus.ERROR to "Reply not received · check status")) {
            val work = presentation(state.copy(chat = chat.copy(status = status, generatedAtMillis = 300)))
            assertFalse(work.showWorking)
            assertEquals(label, work.deliveryLabel)
        }
        assertEquals(SubmissionPhase.RUNNING, send.phase)
    }
    @Test fun `a delayed idle inventory cannot suppress a newer running event`() {
        val value = state.copy(chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 50),
            sessions = listOf(AgentSession("chat", "Chat", 1, SessionStatus.IDLE, false, true)), sessionsGeneratedAtMillis = 70)
        assertTrue(presentation(value).showWorking)
    }
    @Test fun `compaction uses the same indicator and label for all active send phases`() {
        for (phase in listOf(SubmissionPhase.RUNNING, SubmissionPhase.ACCEPTED, SubmissionPhase.COMPLETED)) {
            val work = presentation(state.copy(chat = chat.copy(compacting = true), submittedTurns = listOf(send.copy(phase = phase))))
            assertTrue(work.showWorking)
            assertTrue(work.compacting)
            assertEquals("Compacting session", work.workingLabel)
            assertNull(work.deliveryLabel)
        }
    }
    @Test fun `Dot receipt readiness stays scoped and yields to newer idle evidence`() {
        val dot = state.copy(selectedThreadId = "dot:test", chat = chat.copy(threadId = "dot:test", status = SessionStatus.IDLE, generatedAtMillis = 50),
            submittedTurns = listOf(send.copy(threadId = "dot:test", phase = SubmissionPhase.ACCEPTED)))
        assertTrue(presentation(dot).showWorking)
        // Idle is only evidence once the Dot has had time to answer; a reported error ends the wait at once.
        assertTrue(presentation(dot.copy(chat = dot.chat!!.copy(generatedAtMillis = 300))).showWorking)
        assertFalse(presentation(dot.copy(chat = dot.chat!!.copy(generatedAtMillis = 1L + DOT_REPLY_GRACE_MILLIS))).showWorking)
        assertFalse(presentation(dot.copy(chat = dot.chat!!.copy(status = SessionStatus.ERROR, generatedAtMillis = 300))).showWorking)
        assertFalse(presentation(dot.copy(selectedThreadId = "other")).showWorking)
    }
    @Test fun `loading and unknown states never create a standalone thinking label`() {
        val loading = presentation(state.copy(openingChatThreadId = "chat"))
        assertTrue(loading.loading)
        assertFalse(loading.showWorking)
        assertNull(loading.deliveryLabel)
        val idle = presentation(state.copy(chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 100)))
        assertFalse(idle.showWorking)
        assertNotEquals("Thinking", idle.deliveryLabel)
    }
    private val userMsg = ChatMessage("user", "turn", ChatRole.USER, "Draft", ChatPhase.UNKNOWN, watchRequestId = "request")
    private val finalMsg = ChatMessage("final", "turn", ChatRole.ASSISTANT, "Done", ChatPhase.FINAL_ANSWER)
    private val answered = state.copy(chat = chat.copy(messages = listOf(userMsg, finalMsg)))
    @Test fun `idle before history and a later progress row do not report a lost reply`() {
        val idle = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 300)
        fun label(vararg rows: ChatMessage) = presentation(state.copy(chat = idle.copy(messages = rows.toList()),
            submittedTurns = listOf(send.copy(nativeTurnId = "turn")))).deliveryLabel
        val old = finalMsg.copy(id = "old", turnId = "other")
        assertEquals("Sent · syncing reply", label(old))
        assertEquals("Sent · syncing reply", label(userMsg, old))
        assertEquals("Sent · syncing reply", label(finalMsg, userMsg))
        val progress = finalMsg.copy(id = "activity", text = "Finishing", phase = ChatPhase.COMMENTARY)
        assertNull(label(userMsg, finalMsg.copy(phase = ChatPhase.UNKNOWN, liveAnswer = true), progress))
        assertNull(label(userMsg, finalMsg, progress))
    }
    @Test fun `a final answer cannot end observed activity before idle arrives`() {
        for (phase in listOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING, SubmissionPhase.COMPLETED)) {
            val work = presentation(answered.copy(submittedTurns = listOf(send.copy(phase = phase))))
            assertTrue("Active host hidden by reply for $phase", work.showWorking)
            assertNull(work.deliveryLabel)
        }
    }
    @Test fun `compaction keeps working after a final answer`() {
        val value = answered.copy(chat = answered.chat!!.copy(compacting = true))
        assertTrue(presentation(value).showWorking)
    }
    @Test fun `a newer user message after the final answer resumes working`() {
        val next = ChatMessage("user2", "turn2", ChatRole.USER, "More", ChatPhase.UNKNOWN)
        assertTrue(presentation(answered.copy(chat = answered.chat!!.copy(messages = listOf(userMsg, finalMsg, next)))).showWorking)
    }
    @Test fun `an idle chat with a completed submission and reply shows no delivery label`() {
        val value = answered.copy(chat = answered.chat!!.copy(status = SessionStatus.IDLE, generatedAtMillis = 300),
            submittedTurns = listOf(send.copy(phase = SubmissionPhase.COMPLETED)))
        assertNull(presentation(value).deliveryLabel)
    }
    @Test fun `loading still shows local sending state only`() {
        val loading = state.copy(openingChatThreadId = "chat")
        assertEquals("Sending\u2026", presentation(loading.copy(submittedTurns = listOf(send.copy(phase = SubmissionPhase.SENDING)))).deliveryLabel)
        assertNull(presentation(loading.copy(submittedTurns = listOf(send.copy(phase = SubmissionPhase.RUNNING)))).deliveryLabel)
    }
    @Test fun `final content never overrides active local cloud or Dot work across fresh observations`() {
        for (source in listOf("local", "cloud", "dot")) {
            val target = if (source == "dot") "dot:fixture" else "chat"
            val snapshot = answered.chat!!.copy(threadId = target)
            val session = AgentSession(target, "Chat", 1, SessionStatus.ACTIVE, false, true, source = source)
            val base = WearUiState(selectedThreadId = target, chat = snapshot, sessions = listOf(session), sessionsGeneratedAtMillis = 300)
            assertTrue("Old final hides new $source work", presentation(base).showWorking)
            assertFalse(presentation(base.copy(sessions = listOf(session.copy(status = SessionStatus.IDLE)), sessionsGeneratedAtMillis = 400)).showWorking)
            assertTrue(presentation(base.copy(sessionsGeneratedAtMillis = 500)).showWorking)
            assertFalse(presentation(base.copy(sessions = listOf(session.copy(status = SessionStatus.ERROR)), sessionsGeneratedAtMillis = 600)).showWorking)
        }
    }

    @Test fun `Dot final content clears receipt-only waiting without manufacturing activity`() {
        val target = "dot:fixture"
        val value = answered.copy(selectedThreadId = target,
            chat = answered.chat!!.copy(threadId = target, status = SessionStatus.IDLE, generatedAtMillis = 50),
            submittedTurns = listOf(send.copy(threadId = target, phase = SubmissionPhase.ACCEPTED)))
        assertFalse(presentation(value).showWorking)
        assertNull(presentation(value).deliveryLabel)
    }

    @Test fun `fresh active partial updates keep thinking without enabling incomplete controls`() {
        val oldUser = ChatMessage("old-user", "old", ChatRole.USER, "Previous", ChatPhase.UNKNOWN)
        val oldAnswer = ChatMessage("old-answer", "old", ChatRole.ASSISTANT, "Done", ChatPhase.FINAL_ANSWER)
        val first = chat.copy(messages = listOf(oldUser, oldAnswer), status = SessionStatus.ACTIVE)
        val delta = chat.copy(generatedAtMillis = 300, partial = true, messages = listOf(oldAnswer,
            ChatMessage("new-progress", "new", ChatRole.ASSISTANT, "Working", ChatPhase.COMMENTARY)))
        val merged = mergeChatSnapshot(first, delta)
        assertTrue(merged.partial)
        val value = state.copy(chat = merged, submittedTurns = emptyList())
        val work = presentation(value)
        assertTrue(work.loading)
        assertTrue("Fresh active partial update must not make thinking disappear", work.showWorking)
        assertFalse(work.questionPending)
        assertFalse(work.permissionPending)
        assertFalse(presentation(value.copy(chat = merged.copy(status = SessionStatus.IDLE, generatedAtMillis = 400))).showWorking)
        assertFalse(presentation(value.copy(chat = merged.copy(historyLoading = true))).showWorking)
        assertFalse(presentation(value.copy(openingChatThreadId = "chat")).showWorking)
        val question = ChatMessage("question", "new", ChatRole.ASSISTANT, "Pick", ChatPhase.FINAL_ANSWER,
            questions = listOf(ChatQuestion("Which?", listOf("A"))), questionItemId = "question")
        assertFalse(presentation(value.copy(chat = merged.copy(messages = listOf(question)))).showWorking)
        val permission = ChatMessage("permission", "new", ChatRole.ASSISTANT, "Allow?", ChatPhase.UNKNOWN,
            kind = ChatMessageKind.PERMISSION)
        assertFalse(presentation(value.copy(chat = merged.copy(messages = listOf(permission)))).showWorking)
    }


    @Test fun `waiting question retains activity icon through idle until answered`() {
        val question = ChatMessage("question", "turn", ChatRole.ASSISTANT, "Pick one", ChatPhase.FINAL_ANSWER,
            questions = listOf(ChatQuestion("Which?", listOf("A", "B"))), questionItemId = "question")
        val waiting = state.copy(chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 300, messages = listOf(question)))
        assertTrue(presentation(waiting).showActivity)
        assertFalse(presentation(waiting).showWorking)
        assertEquals("Waiting for your reply", presentation(waiting).waitingLabel)
        val answered = waiting.copy(answeredQuestionItems = setOf("question"))
        assertFalse(presentation(answered).showActivity)
        assertNull(presentation(answered).waitingLabel)
        val resumed = presentation(answered.copy(chat = answered.chat!!.copy(status = SessionStatus.ACTIVE)))
        assertTrue(resumed.showActivity)
        assertTrue(resumed.showWorking)
        assertNull(resumed.waitingLabel)
    }
    @Test fun `approval icon remains while idle and clears when permission resolves`() {
        val permission = ChatMessage("permission", "turn", ChatRole.ASSISTANT, "Allow?", ChatPhase.UNKNOWN,
            kind = ChatMessageKind.PERMISSION)
        val waiting = state.copy(chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = 300, messages = listOf(permission)))
        assertTrue(presentation(waiting).showActivity)
        assertFalse(presentation(waiting).showWorking)
        assertEquals("Waiting for approval", presentation(waiting).waitingLabel)
        assertFalse(presentation(waiting.copy(chat = waiting.chat!!.copy(messages = listOf(permission.copy(resolved = true))))).showActivity)
        assertFalse(presentation(waiting.copy(openingChatThreadId = "chat")).showActivity)
    }

    @Test fun `a quiet Dot keeps waiting right after sending and only then reports no reply`() {
        val dotSend = send.copy(createdAtMillis = 1_000L)
        fun at(observedAt: Long) = presentation(state.copy(
            sessions = listOf(AgentSession("chat", "Lumen", 1, SessionStatus.IDLE, false, true, source = "dot")),
            submittedTurns = listOf(dotSend), chat = chat.copy(status = SessionStatus.IDLE, generatedAtMillis = observedAt)))
        assertTrue(at(1_000L + 11_000L).showWorking)
        assertNull(at(1_000L + 11_000L).deliveryLabel)
        assertTrue(at(1_000L + DOT_REPLY_GRACE_MILLIS - 1L).showWorking)
        assertFalse(at(1_000L + DOT_REPLY_GRACE_MILLIS).showWorking)
        assertEquals("Still waiting · check status", at(1_000L + DOT_REPLY_GRACE_MILLIS).deliveryLabel)
    }
}
