package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SavedBrowserDraft
import io.github.sirbughunter.agenticwear.model.ParkedLocalDraft
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.mergeChatSnapshot
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorRecoveryPolicyTest {
    @Test
    fun `Dot draft cannot detach into a new session even before its catalog loads`() {
        val state = WearUiState(selectedThreadId = "dot:lumen",
            transcript = Transcript("dot-review", "Keep this draft", "dot:lumen"))
        assertTrue(draftTargetsDot(state))
        assertSame(state, recoverDraftForNewSession(state))
        val opaque = state.copy(selectedThreadId = "opaque", transcript = state.transcript?.copy(threadId = "opaque"),
            sessions = listOf(AgentSession("opaque", "Lumen", 1, SessionStatus.IDLE, false, true, source = "dot")))
        assertTrue(draftTargetsDot(opaque))
        assertSame(opaque, recoverDraftForNewSession(opaque))
        val localDraft = state.copy(transcript = state.transcript?.copy(threadId = "local"))
        assertFalse(draftTargetsDot(localDraft))
        assertTrue(recoverDraftForNewSession(localDraft).submitDraftAsNewSession)
    }

    @Test
    fun `home warning survives a refreshed chat and cleared transient error`() {
        val archived = SavedBrowserDraft("archive", "old-request", "Saved text", true, 1L)
        val previous = ChatSnapshot("chat", "Chat", SessionStatus.IDLE, emptyList(), 1L,
            savedBrowserDrafts = listOf(archived))
        val refreshed = previous.copy(generatedAtMillis = 2L, historyLoading = true, savedBrowserDrafts = null)
        val before = WearUiState(isPaired = true, selectedThreadId = "chat", chat = previous, error = "Delivery uncertain")
        assertEquals(HomeLabelKind.ERROR, homeLabelKind(before, HomeTap.CALL))
        val after = before.copy(error = null, chat = mergeChatSnapshot(previous, refreshed))
        assertEquals(HomeLabelKind.DELIVERY_UNCONFIRMED, homeLabelKind(after, HomeTap.CALL))
        assertEquals(listOf(archived), after.chat?.savedBrowserDrafts)
    }

    @Test
    fun `home warning uses retained exact request and parked review when snapshot is unavailable`() {
        val uncertain = SubmittedTurn("request", "chat", "Saved text", System.currentTimeMillis(), SubmissionPhase.UNCERTAIN)
        val base = WearUiState(isPaired = true, selectedThreadId = "chat", submittedTurns = listOf(uncertain))
        assertEquals(HomeLabelKind.DELIVERY_UNCONFIRMED, homeLabelKind(base, HomeTap.CALL))
        val parked = ParkedLocalDraft(Transcript("review", "Saved text", "chat", savedBrowserDraftId = "archive"), false)
        assertTrue(selectedChatHasUnconfirmedDelivery(base.copy(submittedTurns = emptyList(), parkedLocalDrafts = listOf(parked))))
        assertTrue(selectedChatHasUnconfirmedDelivery(base.copy(submittedTurns = emptyList(), transcript = parked.transcript)))
        assertFalse(selectedChatHasUnconfirmedDelivery(base.copy(submittedTurns = listOf(uncertain.copy(phase = SubmissionPhase.ACCEPTED)))))
        assertFalse(selectedChatHasUnconfirmedDelivery(base.copy(submittedTurns = emptyList(), parkedLocalDrafts = listOf(parked.copy(transcript = parked.transcript.copy(savedBrowserDraftId = null))))))
    }

    @Test
    fun `home warning is scoped to the selected paired chat and does not displace active controls`() {
        val uncertain = SubmittedTurn("request", "chat", "Saved text", System.currentTimeMillis(), SubmissionPhase.UNCERTAIN)
        val base = WearUiState(isPaired = true, selectedThreadId = "chat", submittedTurns = listOf(uncertain))
        assertFalse(selectedChatHasUnconfirmedDelivery(base.copy(selectedThreadId = "other")))
        assertFalse(selectedChatHasUnconfirmedDelivery(base.copy(selectedThreadId = null)))
        assertFalse(selectedChatHasUnconfirmedDelivery(base.copy(isPaired = false)))
        assertEquals(HomeLabelKind.CALL, homeLabelKind(base, HomeTap.RETURN_TO_CALL))
        assertEquals(HomeLabelKind.SENDING, homeLabelKind(base.copy(pending = true), HomeTap.CALL))
        assertEquals(HomeLabelKind.UPDATE, homeLabelKind(base.copy(appUpdate = UpdateUiState(stage = UpdateStage.AVAILABLE)), HomeTap.CALL))
    }
    @Test
    fun `ordinary reply draft can become a new local session without an error`() {
        val state = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "desktop",
            transcript = Transcript("ordinary", "Request approval", "desktop"), replyingFromChat = true)
        val next = recoverDraftForNewSession(state)
        assertNull(threadIdForDraftSubmission(next))
        assertEquals("Request approval", next.transcript?.text)
        assertEquals("ordinary", next.transcript?.requestId)
        assertTrue(next.submitDraftAsNewSession)
        assertFalse(next.pending)
        assertEquals(WearScreen.TRANSCRIPT, next.screen)
    }

    @Test
    fun `switching destination cannot retarget an in-flight draft`() {
        val state = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "desktop",
            transcript = Transcript("ordinary", "Request approval", "desktop"))
        for (busy in listOf(state.copy(pending = true), state.copy(recording = true), state.copy(transcribing = true))) {
            assertEquals(busy, recoverDraftForNewSession(busy))
        }
    }

    @Test
    fun `long errors retain every character in the full detail and accessibility labels`() {
        val error = "Codex still owns this session in another client. " + "details ".repeat(180)

        val presentation = errorDetailPresentation(error)

        assertEquals(error, presentation.fullText)
        assertTrue(presentation.contentDescription.contains(error))
        assertEquals("Error · Details", presentation.compactLabel)
    }

    @Test
    fun `error accessibility guidance does not add duplicate punctuation`() {
        val presentation = errorDetailPresentation("The draft remains on this watch.")

        assertEquals(
            "Error: The draft remains on this watch. Tap for full details.",
            presentation.contentDescription,
        )
    }

    @Test
    fun `detail scroll affordance appears only while additional error text remains`() {
        assertNull(detailScrollAffordance(hasMoreContent = false))
        assertEquals("Swipe to read more ↓", detailScrollAffordance(hasMoreContent = true))
        assertNull(detailScrollAffordance(hasMoreContent = false))
    }

    @Test
    fun `detail overlay motion stays within the restrained round-watch budget`() {
        assertEquals(200, DetailOverlayMotionDurationMillis)
    }

    @Test
    fun `long permission requests retain every character in the accessibility label`() {
        val request = "Read repository status for approval. " + "scope ".repeat(180)

        assertTrue(permissionRequestContentDescription("Decision needed", request).contains(request))
    }

    @Test
    fun `foreign session errors expose refresh and explicit new session recovery`() {
        val expected = setOf(ErrorRecoveryAction.REFRESH_SESSIONS, ErrorRecoveryAction.START_NEW_SESSION)

        assertEquals(expected, recoveryActionsForError("Another Codex client owns this active session"))
        assertEquals(expected, recoveryActionsForError("Codex still owns this session in another client"))
        assertEquals(
            expected,
            recoveryActionsForError("This Codex App Server does not support queued watch prompts"),
        )
        assertEquals(
            expected,
            recoveryActionsForError("Codex could not synchronize this session after retrying. Agentic Wear did not queue or send your message, and your draft remains on the watch. Refresh sessions and retry."),
        )
    }

    @Test
    fun `temporarily unavailable chats offer refresh without discarding the selection`() {
        assertEquals(
            setOf(ErrorRecoveryAction.REFRESH_SESSIONS),
            recoveryActionsForError("The bridge could not load this session after resyncing"),
        )
    }

    @Test
    fun `starting fresh preserves the draft and never selects another session`() {
        val draft = Transcript("request-1", "Keep this prompt", "foreign-thread")
        val recovered = recoverDraftForNewSession(
            WearUiState(
                screen = WearScreen.TRANSCRIPT,
                selectedThreadId = "foreign-thread",
                transcript = draft,
                error = "active writer",
            ),
        )

        assertEquals(draft.requestId, recovered.transcript?.requestId)
        assertEquals(draft.text, recovered.transcript?.text)
        assertNull(recovered.transcript?.threadId)
        assertNull(recovered.selectedThreadId)
        assertNull(threadIdForDraftSubmission(recovered))
        assertTrue(recovered.submitDraftAsNewSession)
        assertNull(recovered.error)
        assertFalse(recovered.pending)
    }

    @Test
    fun `fresh-session destination never displays the first foreign session`() {
        val foreign = AgentSession(
            id = "foreign-thread",
            title = "Desktop-owned session",
            updatedAtMillis = 1L,
            status = SessionStatus.ACTIVE,
            ownedByWear = false,
            canAcceptDirectInput = false,
        )
        val state = WearUiState(
            sessions = listOf(foreign),
            transcript = Transcript("request-1", "Keep this prompt", "foreign-thread"),
            submitDraftAsNewSession = true,
        )

        assertEquals("Desktop-owned session", state.selectedSession?.title)
        assertEquals("New session — created only when you send", transcriptDestinationLabel(state))
    }

    @Test
    fun `draft label matches the actual recipient after a different chat opens`() {
        val original = AgentSession("original-chat", "Original", 1, SessionStatus.IDLE, false, true)
        val other = original.copy(id = "other-chat", title = "Other")
        val draft = Transcript("request", "Unsent", original.id)
        val state = WearUiState(selectedThreadId = other.id, sessions = listOf(other, original), transcript = draft)
        assertEquals(original.id, threadIdForDraftSubmission(state))
        assertEquals("Original", transcriptDestinationLabel(state))
        assertEquals(original.id, transcriptDestinationLabel(state.copy(sessions = listOf(other))))
        assertEquals("Other", transcriptDestinationLabel(state.copy(transcript = draft.copy(threadId = null))))
        assertEquals("New session", transcriptDestinationLabel(state.copy(selectedThreadId = null, transcript = draft.copy(threadId = null))))
    }

    @Test
    fun `normal retry targets only the draft thread or explicit selection`() {
        val draftThread = WearUiState(
            selectedThreadId = "different-thread",
            transcript = Transcript("request-1", "Retry me", "original-thread"),
        )
        val explicitSelection = WearUiState(
            selectedThreadId = "selected-thread",
            transcript = Transcript("request-2", "Send me", null),
        )
        val noDestination = WearUiState(
            sessions = listOf(
                AgentSession(
                    id = "first-foreign-thread",
                    title = "First foreign session",
                    updatedAtMillis = 1L,
                    status = SessionStatus.IDLE,
                    ownedByWear = false,
                    canAcceptDirectInput = true,
                ),
            ),
            transcript = Transcript("request-3", "Do not misroute me", null),
        )

        assertEquals("original-thread", threadIdForDraftSubmission(draftThread))
        assertEquals("selected-thread", threadIdForDraftSubmission(explicitSelection))
        assertNull(threadIdForDraftSubmission(noDestination))
    }

    @Test
    fun `start-new recovery is inert without a draft`() {
        val state = WearUiState(selectedThreadId = "foreign-thread", error = "active writer")

        assertEquals(state, recoverDraftForNewSession(state))
    }

    @Test
    fun `keystore operation failed maps to actionable user guidance`() {
        val presentation = errorDetailPresentation("Keystore operation failed")

        assertEquals(
            "Watch security hardware stayed busy after automatic retries. Close this message, then try Send again.",
            presentation.fullText,
        )
        assertTrue(presentation.contentDescription.contains("after automatic retries"))
        assertTrue(recoveryActionsForError("Keystore operation failed").isEmpty())
    }

    @Test
    fun `an old unconfirmed send no longer greets on Home but stays recorded`() {
        val now = 10L * HOME_UNCONFIRMED_MAX_AGE_MILLIS
        val old = SubmittedTurn("old", "chat", "Saved text", now - HOME_UNCONFIRMED_MAX_AGE_MILLIS, SubmissionPhase.UNCERTAIN)
        val state = WearUiState(isPaired = true, selectedThreadId = "chat", submittedTurns = listOf(old))
        assertFalse(selectedChatHasUnconfirmedDelivery(state, now))
        assertEquals(listOf(old), state.submittedTurns)
        assertTrue(selectedChatHasUnconfirmedDelivery(state, now - 1L))
    }

    @Test
    fun `closing the Home warning hides what it reported until something new is unconfirmed`() {
        val now = 2L * HOME_UNCONFIRMED_MAX_AGE_MILLIS
        val first = SubmittedTurn("first", "chat", "One", now - 1L, SubmissionPhase.UNCERTAIN)
        val state = WearUiState(isPaired = true, selectedThreadId = "chat", submittedTurns = listOf(first))
        val keys = homeUnconfirmedKeys(state, now)
        assertEquals(setOf("turn:first"), keys)
        val acknowledged = state.copy(acknowledgedUnconfirmedKeys = keys)
        assertFalse(selectedChatHasUnconfirmedDelivery(acknowledged, now))
        assertEquals(SubmissionPhase.UNCERTAIN, acknowledged.submittedTurns.single().phase)
        val second = SubmittedTurn("second", "chat", "Two", now - 1L, SubmissionPhase.UNCERTAIN)
        assertTrue(selectedChatHasUnconfirmedDelivery(acknowledged.copy(submittedTurns = listOf(first, second)), now))
    }
}
