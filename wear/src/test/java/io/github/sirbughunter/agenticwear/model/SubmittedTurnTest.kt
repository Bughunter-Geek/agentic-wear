package io.github.sirbughunter.agenticwear.model

import org.junit.Assert.*
import org.junit.Test

class SubmittedTurnTest {
    private val sent = SubmittedTurn("request-1", "chat", "This is just a test.", 1791576000000L)
    private fun user(id: String = "native-user", request: String? = "request-1", turn: String = "turn-1") =
        ChatMessage(id, turn, ChatRole.USER, sent.text, ChatPhase.UNKNOWN, watchRequestId = request)
    private fun answer(turn: String = "turn-1") = ChatMessage("answer", turn, ChatRole.ASSISTANT, "Received.", ChatPhase.FINAL_ANSWER)
    private fun snapshot(vararg messages: ChatMessage, status: SessionStatus = SessionStatus.IDLE) =
        ChatSnapshot("chat", "Task", status, emptyList(), 1791576001000L, messages = messages.toList())

    @Test fun uncertainLocalAttemptNeverTrailsNewerCanonicalVoiceMessages() {
        val uncertain = sent.copy(phase = SubmissionPhase.UNCERTAIN)
        val latest = snapshot(user("new-user", "new-request", "new-turn"), answer("new-turn"))
        assertEquals(latest.messages, submittedChatMessages(latest, listOf(uncertain)))
        assertEquals(SubmissionPhase.UNCERTAIN, uncertain.phase)
        assertEquals(sent.text, currentSubmission(latest, listOf(uncertain))?.text)
        val verified = snapshot(user(), answer())
        assertEquals(verified.messages, submittedChatMessages(verified, listOf(uncertain)))
    }
    @Test fun dispatchingIsNotEvidenceOfSuccessfulDelivery() {
        assertEquals(SubmissionPhase.SENDING, submissionPhaseFromWire("dispatching"))
        assertEquals(SubmissionPhase.ACCEPTED, submissionPhaseFromWire("accepted"))
    }
    @Test fun provisionalPreparedAndHostCopiesUseOneBubbleWithoutMatchingIdenticalText() {
        val draft = sent.copy(requestId = "draft")
        val aliases = mapOf(sent.requestId to draft.requestId)
        fun key(row: ChatMessage, s: SubmittedTurn) = outgoingRowKeys(listOf(row), listOf(s), aliases)[row.id] ?: row.id
        val expected = "watch-local-draft"
        assertEquals(expected, key(submittedChatMessages(null, listOf(draft)).single(), draft))
        assertEquals(expected, key(submittedChatMessages(null, listOf(sent)).single(), sent))
        assertEquals(expected, key(user(), sent))
        assertEquals(expected, key(user(request = null), sent.copy(nativeMessageId = "native-user")))
        assertEquals("old-user", key(user("old-user", null), sent))
        val duplicate = listOf(user(), user("second"))
        assertEquals(2, duplicate.map { outgoingRowKeys(duplicate, listOf(sent), aliases)[it.id] ?: it.id }.distinct().size)
    }

    @Test fun clippedNativeEchoKeepsTheExactSubmittedBodyUntilFullHistory() {
        val delivery = sent.copy(phase = SubmissionPhase.ACCEPTED)
        val short = user().copy(text = "This is just", truncated = true)
        val preview = snapshot(short).copy(partial = true)
        assertEquals(user(), submittedChatMessages(preview, listOf(delivery)).single())
        assertEquals(short, preview.messages.single())
        val nativeOnly = short.copy(watchRequestId = null)
        assertEquals(nativeOnly.copy(text = sent.text, truncated = false),
            submittedChatMessages(snapshot(nativeOnly), listOf(delivery.copy(nativeMessageId = nativeOnly.id))).single())
        for (other in listOf(short.copy(watchRequestId = "other"), short.copy(text = "Different"),
            short.copy(truncated = false))) {
            assertEquals(other, submittedChatMessages(snapshot(other), listOf(delivery.copy(nativeMessageId = other.id))).first())
        }
        assertEquals(user(), submittedChatMessages(snapshot(user()), listOf(delivery)).single())
    }

    @Test fun idlePreviewCannotHideAFreshAcceptedMessageMissingFromHistory() {
        val delivery = sent.copy(phase = SubmissionPhase.ACCEPTED)
        val old = answer("earlier")
        val staleWindow = snapshot(old).copy(partial = true)
        assertEquals(listOf(old.text, sent.text), submittedChatMessages(staleWindow, listOf(delivery)).map { it.text })
        assertEquals(listOf(old), submittedChatMessages(staleWindow.copy(partial = false), listOf(delivery)))
    }

    @Test fun inputIsVisibleBeforeAnyNativeHistoryArrives() {
        val visible = submittedChatMessages(null, listOf(sent))
        assertEquals(sent.text, visible.single().text)
        assertEquals(ChatRole.USER, visible.single().role)
        assertEquals("Sending…", submissionStatusLabel(sent, true, null))
    }
    @Test fun oldIdenticalTextDoesNotAcknowledgeANewRequest() {
        val old = snapshot(user("old-user", null, "old-turn"))
        assertEquals(2, submittedChatMessages(old, listOf(sent)).size)
        assertNull(sent.reconcile(old).nativeMessageId)
    }
    @Test fun exactCloudRequestReplacesLocalEcho() {
        val native = snapshot(user())
        assertEquals(1, submittedChatMessages(native, listOf(sent)).size)
        assertEquals("native-user", sent.reconcile(native).nativeMessageId)
    }
    @Test fun localClientMessageIdentityAlsoReplacesEcho() {
        val native = snapshot(user("request-1", null))
        assertEquals(1, submittedChatMessages(native, listOf(sent)).size)
    }
    @Test fun canonicalMessageCanReplaceLocalClientIdWithinTheKnownTurn() {
        val first = sent.reconcile(snapshot(user("request-1", null)))
        val later = snapshot(user("canonical-user", null))
        assertEquals("canonical-user", first.reconcile(later).nativeMessageId)
        assertEquals(1, submittedChatMessages(later, listOf(first)).size)
    }
    @Test fun matchingFinalAnswerStopsWorkingEvenIfSnapshotSaysActive() {
        val native = snapshot(user(), answer(), status = SessionStatus.ACTIVE)
        val done = sent.reconcile(native)
        assertEquals(SubmissionPhase.COMPLETED, done.phase)
        assertEquals("Reply received", submissionStatusLabel(done, false, native))
        assertEquals(SubmissionPhase.COMPLETED, done.progress(SubmissionPhase.QUEUED).phase)
        assertEquals(SubmissionPhase.COMPLETED, done.reconcile(snapshot(user(), status = SessionStatus.ACTIVE)).phase)
    }
    @Test fun unrelatedAnswerCannotCompleteThisSubmission() {
        val current = sent.reconcile(snapshot(user(), answer("other-turn")))
        assertNotEquals(SubmissionPhase.COMPLETED, current.phase)
    }
    @Test fun dotAnswerAfterASpokenMessageStillSettlesTheTypedOne() {
        val typed = sent.copy(threadId = "dot:1", phase = SubmissionPhase.RUNNING, nativeTurnId = "turn-1")
        fun dot(vararg messages: ChatMessage) = snapshot(*messages).copy(threadId = "dot:1")
        val spoken = ChatMessage("spoken", "turn-2", ChatRole.USER, "Spoken during a call.", ChatPhase.UNKNOWN)
        // The Dot answer is filed under the spoken message that arrived in between.
        val done = typed.reconcile(dot(user(), spoken, answer("turn-2")))
        assertEquals(SubmissionPhase.COMPLETED, done.phase)
        assertNull(currentSubmission(dot(user(), spoken, answer("turn-2")), listOf(done)))
        // An earlier answer, or no answer yet, settles nothing.
        assertEquals(SubmissionPhase.RUNNING, typed.reconcile(dot(answer("turn-0"), user(), spoken)).phase)
        // Other chats keep strict turn matching.
        assertNotEquals(SubmissionPhase.COMPLETED,
            sent.copy(phase = SubmissionPhase.RUNNING).reconcile(snapshot(user(), spoken, answer("turn-2"))).phase)
    }
    @Test fun typedCompletionDoesNotPretendHistoryHasArrived() {
        val done = sent.progress(SubmissionPhase.COMPLETED, turn = "turn-1")
        assertEquals("Reply ready · syncing history", submissionStatusLabel(done, false, snapshot()))
    }
    @Test fun finalCanReconcileWhenUserMessageFallsOutsideSnapshot() {
        val known = sent.copy(nativeTurnId = "turn-1", nativeMessageId = "native-user")
        assertEquals(SubmissionPhase.COMPLETED, known.reconcile(snapshot(answer())).phase)
    }
    @Test fun completedHistoryThatAgedOutIsNotAppendedAsANewMessage() {
        val old = sent.copy(phase = SubmissionPhase.COMPLETED, nativeTurnId = "old-turn", nativeMessageId = "old-user")
        assertEquals(1, submittedChatMessages(snapshot(answer()), listOf(old)).size)
    }
    @Test fun queuedAndUnconfirmedAreNotPresentedAsWorking() {
        assertEquals(SubmissionPhase.QUEUED, submissionPhaseFromWire("paused"))
        assertEquals("Queued · waiting to start", submissionStatusLabel(sent.copy(phase = SubmissionPhase.QUEUED), false, null))
        assertEquals("Checking delivery…", submissionStatusLabel(sent.copy(phase = SubmissionPhase.UNCERTAIN), true, null))
    }
    @Test fun failureKeepsOriginalTextVisibleForReview() {
        val failed = sent.copy(phase = SubmissionPhase.FAILED)
        assertTrue(submittedChatMessages(snapshot(), listOf(failed)).isEmpty())
        assertEquals(sent.text, currentSubmission(snapshot(), listOf(failed))?.text)
    }
    @Test fun unrelatedChatDoesNotDisplayThisLocalSubmission() {
        assertTrue(submittedChatMessages(snapshot().copy(threadId = "other"), listOf(sent)).isEmpty())
    }
    @Test fun laterNativeTurnOwnsCurrentWorkingState() {
        val done = sent.reconcile(snapshot(user(), answer()))
        assertNull(currentSubmission(snapshot(user(), answer(), user("next-user", "next-request", "next-turn"), status = SessionStatus.ACTIVE), listOf(done)))
        assertEquals(done, currentSubmission(snapshot(user(), answer(), status = SessionStatus.ACTIVE), listOf(done)))
    }
    @Test fun completedFeedbackCanAcquireNativeIdentityWithoutRegressing() {
        val done = sent.progress(SubmissionPhase.COMPLETED).progress(SubmissionPhase.RUNNING, turn = "turn-1")
        assertEquals(SubmissionPhase.COMPLETED, done.phase)
        assertEquals("turn-1", done.nativeTurnId)
    }
    @Test fun completedButUnseenReplyStillShowsSyncingWithOlderHistory() {
        val done = sent.progress(SubmissionPhase.COMPLETED, turn = "turn-1")
        assertEquals(done, currentSubmission(snapshot(answer("old-turn")), listOf(done)))
    }
    @Test fun uncertainTerminalNeverOffersANewMessageAsIfDeliveryHadFailed() {
        assertEquals(SubmissionPhase.UNCERTAIN, terminalSubmissionPhase("terminal.failed", "uncertain", SubmissionPhase.ACCEPTED))
        assertEquals(SubmissionPhase.UNCERTAIN, terminalSubmissionPhase("terminal.failed", "", SubmissionPhase.UNCERTAIN))
        assertEquals(SubmissionPhase.FAILED, terminalSubmissionPhase("terminal.failed", "failed", SubmissionPhase.UNCERTAIN))
        assertEquals(SubmissionPhase.COMPLETED, terminalSubmissionPhase("terminal.completed", "completed", SubmissionPhase.UNCERTAIN))
    }

    @Test fun freshIdleStopsStaleThinkingWithoutInventingCompletionOrDiscardingTheDraft() {
        val running = sent.progress(SubmissionPhase.RUNNING, turn = "turn-1", observedAtMillis = 200)
        val idle = snapshot(user()).copy(generatedAtMillis = 300)
        assertEquals("Sent · syncing reply", submissionStatusLabel(running, false, idle))
        assertEquals(SubmissionPhase.RUNNING, running.reconcile(idle).phase)
        assertEquals(sent.text, running.text)
    }

    @Test fun delayedIdleCannotHideANewerRunningEventAndAgeDoesNotChangeActiveWork() {
        val running = sent.progress(SubmissionPhase.RUNNING, turn = "turn-1", observedAtMillis = 300)
        val oldIdle = snapshot(user()).copy(generatedAtMillis = 200)
        assertEquals("Thinking", submissionStatusLabel(running, false, oldIdle))
        assertEquals("Thinking", submissionStatusLabel(running, false, oldIdle.copy(status = SessionStatus.ACTIVE, generatedAtMillis = Long.MAX_VALUE)))
    }

    @Test fun stoppedActivityDoesNotClearFailuresOrTreatUnknownAsIdle() {
        val running = sent.progress(SubmissionPhase.RUNNING, turn = "turn-1", observedAtMillis = 100)
        val current = snapshot(user()).copy(generatedAtMillis = 300)
        assertEquals("Needs attention · message preserved", submissionStatusLabel(running.copy(phase = SubmissionPhase.FAILED), false, current))
        assertEquals("Thinking", submissionStatusLabel(running, false, current.copy(status = SessionStatus.NOT_LOADED)))
    }

    @Test fun truncatedFinalIsNotAReceivedReply() {
        val running = sent.progress(SubmissionPhase.RUNNING, turn = "turn-1")
        val preview = snapshot(user(), answer().copy(truncated = true)).copy(partial = true)
        assertEquals(SubmissionPhase.RUNNING, running.reconcile(preview).phase)
        assertEquals("Reply ready · syncing history", submissionStatusLabel(running.copy(phase = SubmissionPhase.COMPLETED), false, preview))
    }

    @Test fun olderRunningEventsCannotReplaceNewerStatusTime() {
        val running = sent.progress(SubmissionPhase.RUNNING, observedAtMillis = 300)
        val old = running.progress(SubmissionPhase.ACCEPTED, observedAtMillis = 100)
        assertEquals(300, old.statusObservedAtMillis)
        assertEquals(SubmissionPhase.RUNNING, old.phase)
    }


    @Test fun deliveredTurnThatStoppedLongAgoNeitherTrailsTheChatNorKeepsItsNotice() {
        // Watch 279 report: a T3 turn interrupted by a resend from the Mac stayed "Reply not received" for two days,
        // and once its message left the 60-message window its echo sat under every newer reply.
        val sent = SubmittedTurn("w1", "t3:t", "Okay, so the screen gliding is perfect.", 1_000L, SubmissionPhase.RUNNING,
            statusObservedAtMillis = 2_000L)
        val newer = ChatMessage("a9", "r9", ChatRole.ASSISTANT, "Latest reply", ChatPhase.FINAL_ANSWER)
        val later = ChatSnapshot("t3:t", "Chat", SessionStatus.IDLE, emptyList(), 2_000L + STALE_REPLY_NOTICE_MILLIS + 1, messages = listOf(newer))
        assertEquals(listOf(newer), submittedChatMessages(later, listOf(sent)))
        assertNull(currentSubmission(later, listOf(sent)))
        // Shortly after the stop the notice still shows, but the echo already defers to the history.
        val soon = later.copy(generatedAtMillis = 3_000L)
        assertEquals(sent, currentSubmission(soon, listOf(sent)))
        assertEquals(listOf(newer), submittedChatMessages(soon, listOf(sent)))
        // While the chat still works on it, the echo stays.
        val working = soon.copy(status = SessionStatus.ACTIVE)
        assertEquals(2, submittedChatMessages(working, listOf(sent)).size)
        // Watch 280 report: a later turn running in the same chat brought the old echo back. Once the history has
        // shown the host's copy, or long after delivery, it stays gone even while the chat is busy.
        val busyLater = later.copy(status = SessionStatus.ACTIVE)
        assertEquals(listOf(newer), submittedChatMessages(busyLater, listOf(sent)))
        assertEquals(listOf(newer), submittedChatMessages(working, listOf(sent.copy(nativeMessageId = "m-host"))))
    }

    @Test fun completedSendStaysWhileItSupersedesASavedOlderDelivery() {
        val old = SubmittedTurn("w1", "t3:t", "first", 1_000L, SubmissionPhase.RUNNING)
        val done = SubmittedTurn("w2", "t3:t", "second", 2_000L, SubmissionPhase.COMPLETED)
        val later = 2_000L + COMPLETED_RETENTION_MILLIS + 1
        assertEquals(listOf(old, done), pruneSubmittedTurns(listOf(old, done), later, outboxRequestIds = setOf("w1")))
        assertEquals(emptyList<SubmittedTurn>(), pruneSubmittedTurns(listOf(old, done), later).filter { it.requestId == "w2" })
    }
}
