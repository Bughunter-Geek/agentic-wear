package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.CloudSelectionRequest
import io.github.sirbughunter.agenticwear.model.ModelPicker
import io.github.sirbughunter.agenticwear.model.PendingQuestionReply
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyFlowPolicyTest {
    @Test
    fun `text reply opens an empty draft on the exact live chat`() {
        val draft = Transcript("reply-request", "", "thread-live")
        val state = prepareTextReply(
            WearUiState(screen = WearScreen.REPLY, pending = true, error = "old error"),
            draft,
        )

        assertEquals(WearScreen.TRANSCRIPT, state.screen)
        assertEquals("thread-live", state.selectedThreadId)
        assertEquals(draft, state.transcript)
        assertTrue(state.replyingFromChat)
        assertFalse(state.pending)
        assertNull(state.error)
        assertEquals("thread-live", threadIdForDraftSubmission(state))
    }

    @Test
    fun `only the Type reply opens the keyboard and editing a saved or failed draft shows the editor`() {
        val draft = Transcript("edit-request", "Is this still this chat still working", "thread-live")
        val editing = prepareTextReply(WearUiState(screen = WearScreen.CHAT, openKeyboardOnEntry = true), draft)
        assertEquals(WearScreen.TRANSCRIPT, editing.screen)
        assertTrue(editing.replyingFromChat)
        assertFalse(editing.openKeyboardOnEntry)
        val typing = prepareTypedReply(WearUiState(screen = WearScreen.REPLY), Transcript("type-request", "", "thread-live"))
        assertEquals(WearScreen.TRANSCRIPT, typing.screen)
        assertTrue(typing.replyingFromChat)
        assertTrue(typing.openKeyboardOnEntry)
    }

    private fun questionState(source: String? = null) = WearUiState(
        screen = WearScreen.TRANSCRIPT,
        sessions = listOf(AgentSession("thread-live", "Question", 1L, SessionStatus.IDLE, false, true, source = source)),
        selectedThreadId = "thread-live",
        selectedModel = "Preserved model missing from catalog",
        transcript = Transcript("answer-request", "My answer", "thread-live"),
        pendingQuestionReply = PendingQuestionReply("thread-live", "question-item", 0, "Choose an option"),
    )

    @Test fun `pending local question answer does not require an unrelated model catalog`() {
        val state = questionState()
        assertEquals(state.pendingQuestionReply, pendingQuestionForDraft(state))
        assertEquals(ModelPicker.NONE, draftModelSelection(state).picker)
        assertNull(draftModelSelection(state).cloudChoice)
        assertTrue(state.models.isEmpty())
        assertEquals(ModelPicker.MAC, draftModelSelection(state.copy(pendingQuestionReply = null)).picker)
    }

    @Test fun `pending cloud question answer preserves requested choices without applying them`() {
        val choice = CloudSelectionRequest("thread-live", null, model = "Preserved browser model")
        val state = questionState("cloud").copy(cloudChoice = choice)
        assertEquals(ModelPicker.NONE, draftModelSelection(state).picker)
        assertNull(draftModelSelection(state).cloudChoice)
        assertEquals(choice, state.cloudChoice)
        val ordinary = draftModelSelection(state.copy(pendingQuestionReply = null))
        assertEquals(ModelPicker.CLOUD, ordinary.picker)
        assertEquals(choice, ordinary.cloudChoice)
    }

    @Test fun `stale question cannot bypass model checks for another draft or a new session`() {
        val original = questionState("cloud")
        val different = original.copy(transcript = original.transcript!!.copy(threadId = "thread-other"))
        assertNull(pendingQuestionForDraft(different))
        assertEquals(ModelPicker.MAC, draftModelSelection(different).picker)
        val newSession = original.copy(submitDraftAsNewSession = true)
        assertNull(pendingQuestionForDraft(newSession))
        assertEquals(ModelPicker.MAC, draftModelSelection(newSession).picker)
        assertEquals("question-item", original.pendingQuestionReply?.questionItemId)
    }
    @Test fun `swipe parks an ordinary reply while its uncertain receipt stays independent`() {
        val draft = Transcript("editor-id", "Keep this reply", "thread-live")
        val uncertain = io.github.sirbughunter.agenticwear.model.SubmittedTurn(
            "delivery-id", "thread-live", "Keep this reply", 1L,
            phase = io.github.sirbughunter.agenticwear.model.SubmissionPhase.UNCERTAIN)
        val state = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "thread-live",
            transcript = draft, replyingFromChat = true, submittedTurns = listOf(uncertain))
        assertTrue(canSwipeBackFromDraft(state))
        assertEquals(WearScreen.CHAT, draftSwipeDestination(state))
        assertEquals(WearScreen.HOME, draftSwipeDestination(state.copy(replyingFromChat = false)))
        assertEquals(uncertain, state.submittedTurns.single())
    }

    @Test fun `swipe cannot abandon a busy draft or lose a question reply`() {
        val state = questionState()
        assertFalse(canSwipeBackFromDraft(state))
        val ordinary = state.copy(pendingQuestionReply = null)
        assertTrue(canSwipeBackFromDraft(ordinary))
        assertFalse(canSwipeBackFromDraft(ordinary.copy(pending = true)))
        assertFalse(canSwipeBackFromDraft(ordinary.copy(cloudSelectionRefreshing = true)))
        assertFalse(canSwipeBackFromDraft(ordinary.copy(recording = true)))
        assertFalse(canSwipeBackFromDraft(ordinary.copy(transcribing = true)))
        assertFalse(canSwipeBackFromDraft(ordinary.copy(transcript = null)))
    }

}
