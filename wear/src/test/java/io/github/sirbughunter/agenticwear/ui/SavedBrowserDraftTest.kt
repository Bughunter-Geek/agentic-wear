package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test

class SavedBrowserDraftTest {
    private val draft = SavedBrowserDraft("archive", "request", "Preserved message", true, 123)
    private val chat = ChatSnapshot("chat", "Chat", SessionStatus.IDLE, emptyList(), 1L, savedBrowserDrafts = listOf(draft))

    @Test fun `uncertain status review opens exact Dot text with explicit copy confirmation`() {
        val target = "dot:fixture"
        val original = SubmittedTurn("original", target, "Preserved uncertain text", 1, SubmissionPhase.UNCERTAIN)
        val other = original.copy(requestId = "another", text = "Other text", createdAtMillis = 2)
        val state = WearUiState(selectedThreadId = target, submittedTurns = listOf(original, other),
            sessions = listOf(AgentSession(target, "Lumen", 1, SessionStatus.IDLE, false, true, source = "dot")))
        val review = unconfirmedMessageForReview(state, original.requestId)!!
        assertEquals(original.text, review.transcript.text)
        assertEquals(target, review.transcript.threadId)
        assertNotEquals(original.requestId, review.transcript.requestId)
        assertEquals(review, unconfirmedMessageForReview(state, original.requestId))
        val editing = state.copy(transcript = review.transcript)
        assertTrue(draftNeedsDeliveryConfirmation(editing))
        assertTrue(savedDraftConfirmationMatches(editing, SavedDraftSendConfirmation(review.transcript,
            target, null, FollowUpAction.DEFAULT, original.requestId)))
        assertEquals(listOf(original, other), state.submittedTurns)
        assertNull(unconfirmedMessageForReview(state.copy(selectedThreadId = "other"), original.requestId))
        assertNull(unconfirmedMessageForReview(state.copy(submittedTurns = listOf(original.copy(phase = SubmissionPhase.ACCEPTED))), original.requestId))
        assertNull(unconfirmedMessageForReview(state.copy(pending = true), original.requestId))
        assertNull(unconfirmedMessageForReview(state.copy(recording = true), original.requestId))
        assertNull(unconfirmedMessageForReview(state, "stale"))
    }

    @Test fun `uncertain status review reuses edited foreground or parked review without duplication`() {
        val original = SubmittedTurn("original", "chat", "Original", 1, SubmissionPhase.UNCERTAIN)
        val state = WearUiState(selectedThreadId = "chat", submittedTurns = listOf(original))
        val review = unconfirmedMessageForReview(state, original.requestId)!!
        val edited = review.copy(transcript = review.transcript.copy(text = "Edited"))
        assertEquals(edited, unconfirmedMessageForReview(state.copy(parkedLocalDrafts = listOf(edited)), original.requestId))
        assertEquals(edited, unconfirmedMessageForReview(state.copy(transcript = edited.transcript), original.requestId))
        val unrelated = Transcript("unrelated", "Keep this draft", "chat")
        assertEquals(review, unconfirmedMessageForReview(state.copy(transcript = unrelated), original.requestId))
        assertEquals("Original", original.text)
    }

    @Test fun `uncertain local draft needs explicit confirmation tied to original and exact settings`() {
        val review = Transcript("review", "same message", "chat")
        val original = SubmittedTurn("old-request", "chat", review.text, 1L, SubmissionPhase.UNCERTAIN)
        val session = AgentSession("chat", "Chat", 1, SessionStatus.IDLE, false, true, source = "cloud")
        val state = WearUiState(selectedThreadId="chat", sessions=listOf(session), transcript=review,
            submittedTurns=listOf(original), cloudChoice=CloudSelectionRequest("chat",null,"chosen"))
        assertTrue(draftNeedsDeliveryConfirmation(state))
        val confirmation = SavedDraftSendConfirmation(review,"chat",state.cloudChoice,FollowUpAction.DEFAULT,original.requestId)
        assertTrue(savedDraftConfirmationMatches(state,confirmation))
        assertFalse(savedDraftConfirmationMatches(state,confirmation.copy(originalRequestId="other")))
        assertFalse(savedDraftConfirmationMatches(state.copy(cloudChoice=null),confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(transcript=review.copy(text="edited")),confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(submittedTurns=listOf(original.copy(phase=SubmissionPhase.ACCEPTED))),confirmation))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(submittedTurns=listOf(original.copy(threadId="other")))))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(sessions=listOf(session.copy(source="local")))))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(submittedTurns=emptyList())))
    }
    @Test fun `uncertain Dot draft offers one explicit copy with exact original and review guards`() {
        val target = "dot:fixture"
        val review = Transcript("dot-review", "same Dot message", target)
        val original = SubmittedTurn("dot-original", target, review.text, 1L, SubmissionPhase.UNCERTAIN)
        val session = AgentSession(target, "Lumen", 1, SessionStatus.IDLE, false, true, source = "dot")
        val state = WearUiState(selectedThreadId=target, sessions=listOf(session), transcript=review,
            submittedTurns=listOf(original))
        val confirmation = SavedDraftSendConfirmation(review,target,null,FollowUpAction.DEFAULT,original.requestId)
        assertTrue(draftNeedsDeliveryConfirmation(state))
        assertTrue(savedDraftConfirmationMatches(state,confirmation))
        assertFalse(savedDraftConfirmationMatches(state,confirmation.copy(originalRequestId="different")))
        assertFalse(savedDraftConfirmationMatches(state.copy(selectedThreadId="dot:other"),confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(transcript=review.copy(text="edited")),confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(pending=true),confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(submittedTurns=listOf(original.copy(phase=SubmissionPhase.ACCEPTED))),confirmation))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(submittedTurns=emptyList())))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(submittedTurns=listOf(original.copy(threadId="dot:other")))))
        assertFalse(draftNeedsDeliveryConfirmation(state.copy(sessions=listOf(session.copy(source="local")))))
        assertEquals(SubmissionPhase.UNCERTAIN,original.phase)
    }

    @Test fun `dismissal hides only the exact archive in its own chat`() {
        val other = draft.copy(id = "other")
        val dismissed = setOf("chat" to "archive")
        assertEquals(listOf(other), visibleBrowserDrafts(listOf(draft, other), emptyList(), "chat", dismissed))
        assertEquals(listOf(draft, other), visibleBrowserDrafts(listOf(draft, other), emptyList(), "another", dismissed))
        val state = WearUiState(selectedThreadId = "chat", chat = chat, dismissedBrowserDrafts = dismissed)
        assertNull(savedBrowserDraftForReview(state, "archive"))
        assertEquals(draft, savedBrowserDraftForReview(state.copy(dismissedBrowserDrafts = emptySet()), "archive"))
    }

    @Test fun `kept review replaces only its exact browser entry in the visible list`() {
        val kept = ParkedLocalDraft(Transcript("review", "Edited", "chat", savedBrowserDraftId = draft.id), false)
        val other = draft.copy(id = "different")
        assertEquals(listOf(other), visibleBrowserDrafts(listOf(draft, other), listOf(kept), "chat"))
        assertEquals(listOf(draft, other), visibleBrowserDrafts(listOf(draft, other), listOf(kept), "other"))
        assertEquals(listOf(draft, other), visibleBrowserDrafts(listOf(draft, other), listOf(kept.copy(submitAsNewSession = true)), "chat"))
        assertEquals("Preserved message", draft.text)
    }

    @Test fun `saved send confirmation cannot be reused for another draft chat or settings`() {
        val review = Transcript("review", draft.text, "chat", savedBrowserDraftId = draft.id)
        val session = AgentSession("chat", "Chat", 1, SessionStatus.IDLE, false, true, source = "cloud")
        val choice = CloudSelectionRequest("chat", null, "Selected model")
        val state = WearUiState(selectedThreadId = "chat", sessions = listOf(session), transcript = review, cloudChoice = choice)
        val confirmation = SavedDraftSendConfirmation(review, "chat", choice, FollowUpAction.DEFAULT)
        assertTrue(savedDraftConfirmationMatches(state, confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(transcript = review.copy(text = "edited")), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(transcript = review.copy(requestId = "new")), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(selectedThreadId = "other"), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(submitDraftAsNewSession = true), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(cloudChoice = null), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(sessions = listOf(session.copy(source = "dot"))), confirmation))
        assertFalse(savedDraftConfirmationMatches(state.copy(pending = true), confirmation))
    }

    @Test fun `saved text and uncertainty survive cache and a partial snapshot without duplicate outbox`() {
        val restored = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(chat))!!
        assertEquals(chat.savedBrowserDrafts, restored.savedBrowserDrafts)
        val partial = chat.copy(generatedAtMillis = 2L, partial = true, savedBrowserDrafts = null)
        assertEquals(listOf(draft), mergeChatSnapshot(restored, partial).savedBrowserDrafts)
        val old = SubmittedTurn("request", "chat", draft.text, 1, SubmissionPhase.UNCERTAIN)
        val state = WearUiState(selectedThreadId = "chat", chat = restored, submittedTurns = listOf(old))
        assertTrue(chatSubmissions(state).isEmpty())
        assertEquals(SubmissionPhase.UNCERTAIN, state.submittedTurns.single().phase)
        assertEquals(listOf(old), chatSubmissions(state.copy(chat = restored.copy(savedBrowserDrafts = listOf(draft.copy(retired = false))))))
    }

    @Test fun `review selects exact chat draft even with another draft but refuses in flight actions`() {
        val state = WearUiState(selectedThreadId = "chat", chat = chat)
        assertEquals(draft, savedBrowserDraftForReview(state, "archive"))
        assertNull(savedBrowserDraftForReview(state.copy(selectedThreadId = "other"), "archive"))
        assertNull(savedBrowserDraftForReview(state, "unknown"))
        assertEquals(draft, savedBrowserDraftForReview(state.copy(transcript = Transcript("edit", "Keep this", "chat")), "archive"))
        assertNull(savedBrowserDraftForReview(state.copy(pending = true), "archive"))
        assertNull(savedBrowserDraftForReview(state.copy(recording = true), "archive"))
        assertNull(savedBrowserDraftForReview(state.copy(cloudSelectionRefreshing = true), "archive"))
        assertNull(savedBrowserDraftForReview(state.copy(sendingDraft = SubmittedTurn("send", "chat", "text", 1)), "archive"))
    }

    @Test fun `failed message review takes priority over retry when both are present`() {
        assertEquals(ChatPrimaryAction.REVIEW_FAILED, chatPrimaryAction(reviewFailed = true, retrying = true))
        assertEquals(ChatPrimaryAction.RETRY, chatPrimaryAction(reviewFailed = false, retrying = true))
        assertEquals(ChatPrimaryAction.REPLY, chatPrimaryAction(reviewFailed = false, retrying = false))
    }

    @Test fun `opening an unchanged archived review reuses the parked copy without replacing edited copies`() {
        val original = ParkedLocalDraft(Transcript("one", draft.text, "chat", savedBrowserDraftId = draft.id), false)
        val edited = ParkedLocalDraft(Transcript("two", "Edited text", "chat", savedBrowserDraftId = draft.id), false)
        val state = WearUiState(selectedThreadId = "chat", chat = chat, parkedLocalDrafts = listOf(edited, original))
        assertEquals(original, reusableSavedBrowserReview(state, draft))
        assertNull(reusableSavedBrowserReview(state.copy(parkedLocalDrafts = listOf(edited)), draft))
        assertNull(reusableSavedBrowserReview(state.copy(selectedThreadId = "other"), draft))
    }
}
