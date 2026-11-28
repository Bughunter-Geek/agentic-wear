package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.*
import org.junit.Test

class ChatOpeningTest {
    @Test fun staleReloadCannotRestoreAJustDismissedArchive() {
        val before = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat")
        val latest = before.copy(dismissedBrowserDrafts = setOf("chat" to "archive"))
        val merged = mergeReloadState(before, latest, before, WearScreen.CHAT, false, false, null)
        assertEquals(setOf("chat" to "archive"), merged.dismissedBrowserDrafts)
    }
    @Test fun aLatePreviewReadCannotReplaceTheHistoryJustOpened() {
        val full = io.github.sirbughunter.agenticwear.model.ChatSnapshot("chat", "Engineering",
            io.github.sirbughunter.agenticwear.model.SessionStatus.IDLE, emptyList(), 3L)
        val preview = full.copy(partial = true)
        val opening = beginOpeningChat(WearUiState(chat = preview), "chat")
        val ready = finishOpeningChat(opening, full)
        val raced = mergeReloadState(opening, ready, opening, WearScreen.CHAT, false, false, null)
        assertSame(full, raced.chat)
        assertNull(raced.openingChatThreadId)
        assertFalse(raced.pending)
        val newer = full.copy(generatedAtMillis = 4)
        assertSame(newer, finishOpeningChat(opening.copy(chat = newer), full).chat)
    }



    @Test fun reloadRetainsOnlyTheMatchingSavedDraftDecision() {
        val draft = io.github.sirbughunter.agenticwear.model.Transcript("review", "Edited", "chat", savedBrowserDraftId = "archive")
        val before = WearUiState(screen = WearScreen.TRANSCRIPT, selectedThreadId = "chat", transcript = draft)
        val decision = DraftLeaveConfirmation(draft, isNew = false, openChatAfterLeave = "other-chat")
        val latest = before.copy(draftLeaveConfirmation = decision)
        val merged = mergeReloadState(before, latest, before, WearScreen.TRANSCRIPT, true, false, null)
        assertEquals(decision, merged.draftLeaveConfirmation)
        val changed = before.copy(transcript = draft.copy(text = "newer"))
        assertNull(mergeReloadState(before, latest, changed, WearScreen.TRANSCRIPT, true, false, null).draftLeaveConfirmation)
        assertNull(mergeReloadState(before, latest, before, WearScreen.CHAT, true, false, null).draftLeaveConfirmation)
    }
    @Test fun reloadThatBeganDuringSendKeepsPreparedBubble() {
        val draft = io.github.sirbughunter.agenticwear.model.SubmittedTurn("draft", "chat", "send", 1)
        val before = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", sendingDraft = draft)
        val sent = draft.copy(requestId = "delivery")
        val latest = preparedChatSend(before, "draft", "delivery", listOf(sent))
        val merged = mergeReloadState(before, latest, before, WearScreen.CHAT, false, false, null)
        assertEquals(listOf(sent), merged.submittedTurns)
        assertEquals(mapOf("delivery" to "draft"), merged.outgoingBubbleIds)
        assertNull(merged.sendingDraft)
    }

    @Test fun completedSendAndPickerAreNotResurrectedByAStaleReload() {
        val echo = io.github.sirbughunter.agenticwear.model.SubmittedTurn("review", "chat", "text", 1)
        val before = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", pending = true,
            sendingDraft = echo, cloudSelectionRefreshing = true)
        val latest = before.copy(pending = false, sendingDraft = null, cloudSelectionRefreshing = false)
        val stale = before.copy(error = "old")
        // The earlier reload copied the pre-read echo and picker flag back into the screen.
        assertFalse(canSwitchReviewDraft(stale.copy(pending = false)))
        val merged = mergeReloadState(before, latest, stale, WearScreen.CHAT, false, false, null)
        assertFalse(merged.pending); assertNull(merged.sendingDraft); assertFalse(merged.cloudSelectionRefreshing)
        assertTrue(canSwitchReviewDraft(merged))
    }

    @Test fun aReloadCannotClearANewerSendOrOverwriteANewerChat() {
        val before = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat")
        val echo = io.github.sirbughunter.agenticwear.model.SubmittedTurn("new", "chat", "new", 1)
        val sending = before.copy(pending = true, sendingDraft = echo)
        val merged = mergeReloadState(before, sending, before, WearScreen.CHAT, false, false, null)
        assertTrue(merged.pending); assertEquals(echo, merged.sendingDraft); assertFalse(canSwitchReviewDraft(merged))
        val moved = sending.copy(selectedThreadId = "another")
        assertSame(moved, mergeReloadState(before, moved, before, WearScreen.CHAT, false, false, null))
        val completedPersisted = before.copy(pending = true)
        assertFalse(mergeReloadState(completedPersisted, completedPersisted, before,
            WearScreen.CHAT, false, false, null).pending)
    }

    @Test fun onlyTheMatchingProvisionalEchoCanBeCleared() {
        val echo = io.github.sirbughunter.agenticwear.model.SubmittedTurn("new", "chat", "Keep", 1)
        val state = WearUiState(sendingDraft = echo, pending = true)
        assertSame(state, clearProvisionalDraft(state, "old"))
        val cleared = clearProvisionalDraft(state, "new")
        assertNull(cleared.sendingDraft); assertTrue(cleared.pending)
    }

    @Test fun aConfirmedSendReleasesOnlyItsOwnIdleForegroundLock() {
        val busy = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", pending = true)
        val completed = finishForegroundSubmission(busy, "chat", "chat", false)
        assertFalse(completed.pending); assertTrue(canSwitchReviewDraft(completed))
        assertTrue(finishForegroundSubmission(busy, "chat", "chat", true).pending)
        assertTrue(finishForegroundSubmission(busy.copy(recording = true), "chat", "chat", false).pending)
        assertTrue(finishForegroundSubmission(busy.copy(openingChatThreadId = "chat"), "chat", "chat", false).pending)
        val newer = io.github.sirbughunter.agenticwear.model.SubmittedTurn("new", "chat", "Keep", 1)
        assertTrue(finishForegroundSubmission(busy.copy(sendingDraft = newer), "chat", "chat", false).pending)
        assertTrue(finishForegroundSubmission(busy.copy(selectedThreadId = "elsewhere"), "chat", "chat", false).pending)
    }

    @Test fun reviewBusyErrorDoesNotEndSendVoiceOrQuestionWork() {
        val draft = io.github.sirbughunter.agenticwear.model.Transcript("review", "Keep", "chat")
        val question = io.github.sirbughunter.agenticwear.model.PendingQuestionReply("chat", "question", 0, "Choose")
        val echo = io.github.sirbughunter.agenticwear.model.SubmittedTurn("send", "chat", "Text", 1)
        val state = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", transcript = draft,
            pending = true, recording = true, transcribing = true, cloudSelectionRefreshing = true,
            sendingDraft = echo, pendingQuestionReply = question, answeredQuestionItems = setOf("prior"),
            demoVoiceActive = true, voiceLevel = .7f, reasoningEffort = "max")
        val shown = draftReviewFailureState(state, "Wait")
        assertEquals(state.copy(error = "Wait", showErrorDetails = false), shown)
        assertFalse(canSwitchReviewDraft(shown))
    }

    @Test fun aReloadCannotRestoreAnAnsweredQuestionOrCancelVoiceActivity() {
        val question = io.github.sirbughunter.agenticwear.model.PendingQuestionReply("chat", "question", 0, "Choose")
        val before = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "chat", pendingQuestionReply = question)
        val latest = before.copy(pendingQuestionReply = null, answeredQuestionItems = setOf("question"),
            voiceLoop = io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase.LISTENING)
        val merged = mergeReloadState(before, latest, before, WearScreen.CHAT, false, false, null)
        assertNull(merged.pendingQuestionReply); assertEquals(setOf("question"), merged.answeredQuestionItems)
        assertEquals(io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase.LISTENING, merged.voiceLoop)
    }

    @Test fun aQuestionReviewBlockExplainsTheOutstandingReply() {
        val question = io.github.sirbughunter.agenticwear.model.PendingQuestionReply("chat", "question", 0, "Choose")
        assertTrue(draftReviewBlockedMessage(WearUiState(pendingQuestionReply = question)).contains("question reply"))
    }
    @Test fun delayedSendDoesNotNavigateAwayFromANewerChatOrReview() {
        val state = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "original")
        assertTrue(shouldFollowSubmittedChat(state, 1, 1, "original", "original", null))
        assertFalse(shouldFollowSubmittedChat(state, 1, 2, "original", "original", null))
        assertFalse(shouldFollowSubmittedChat(state.copy(selectedThreadId = "other"), 1, 1, "original", "original", null))
        assertFalse(shouldFollowSubmittedChat(state.copy(screen = WearScreen.TRANSCRIPT), 1, 1, "original", "original", null))
        assertFalse(shouldFollowSubmittedChat(state.copy(transcript = io.github.sirbughunter.agenticwear.model.Transcript("new", "new draft", "original")), 1, 1, "original", "original", null))
    }

    @Test fun readOnlyStatusCheckCannotLockReplyOrConsumeUnrelatedPending() {
        val original = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "cloud",
            error = "Prior error", pending = false)
        val checking = beginReadOnlyDeliveryCheck(original, "original-request")
        assertFalse(checking.pending)
        assertEquals("original-request", checking.checkingTurnRequestId)
        assertNull(checking.error)
        assertEquals(checking, beginReadOnlyDeliveryCheck(checking, "other-request"))
        assertEquals(original.copy(pending = true), beginReadOnlyDeliveryCheck(original.copy(pending = true), "original-request"))
        val sending = checking.copy(pending = true)
        val finished = endReadOnlyDeliveryCheck(sending, "original-request", "cloud", null, true, "Check timed out")
        assertTrue(finished.pending)
        assertNull(finished.error)
        assertNull(finished.checkingTurnRequestId)
        assertEquals("Check timed out", endReadOnlyDeliveryCheck(checking,
            "original-request", "cloud", null, true, "Check timed out").error)
    }

    @Test fun lateReadOnlyReceiptErrorCannotChangeAnotherChatOrEditedDraft() {
        val original = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "cloud")
        val checking = beginReadOnlyDeliveryCheck(original, "old-request")
        val moved = checking.copy(selectedThreadId = "different", error = "Other chat error")
        val ended = endReadOnlyDeliveryCheck(moved, "old-request", "cloud", null, false, "Old failure")
        assertEquals("Other chat error", ended.error)
        assertNull(ended.checkingTurnRequestId)
        val edited = checking.copy(transcript = io.github.sirbughunter.agenticwear.model.Transcript("new", "New draft", "cloud"))
        assertNull(endReadOnlyDeliveryCheck(edited, "old-request", "cloud", null, true, "Old failure").error)
        assertEquals(edited, endReadOnlyDeliveryCheck(edited, "different-id", "cloud", null, true, "Old failure"))
    }

    @Test fun historyFailureIsVisibleOnlyInItsChatAndPreservesTheOngoingVoiceSession() {
        val active = WearUiState(screen = WearScreen.CHAT, selectedThreadId = "lumen",
            demoVoiceActive = true, recording = true, pending = true, voiceLevel = .7f)
        val failed = chatReadFailureState(active, "lumen", "DNS unavailable")
        assertEquals("DNS unavailable", failed.error)
        assertTrue(failed.demoVoiceActive)
        assertTrue(failed.recording)
        assertEquals(.7f, failed.voiceLevel, 0f)
        assertTrue(failed.pending)
        assertSame(active, chatReadFailureState(active, "other", "Other history failed"))
        val activity = active.copy(screen = WearScreen.ACTIVITY)
        assertSame(activity, chatReadFailureState(activity, "lumen", "History failed"))
    }
    @Test fun selectionIsRenderedBeforeNetworkCompletesWithoutResettingCallOrSettings() {
        val current = WearUiState(screen = WearScreen.SESSIONS, selectedThreadId = "dot", demoVoiceActive = true,
            privateTestUpdates = true, reasoningEffort = "max", error = "old network error")
        val opening = beginOpeningChat(current, "engineering")
        assertEquals("engineering", opening.selectedThreadId)
        assertEquals(WearScreen.CHAT, opening.screen)
        assertTrue(opening.pending)
        assertTrue(opening.demoVoiceActive)
        assertTrue(opening.privateTestUpdates)
        assertEquals("max", opening.reasoningEffort)
        assertNull(opening.error)
        assertNull(opening.chat)
    }
    @Test fun keepsSameChatPreviewAndDistinguishesLoadingFromThinking() {
        val saved = io.github.sirbughunter.agenticwear.model.ChatSnapshot("engineering", "Engineering",
            io.github.sirbughunter.agenticwear.model.SessionStatus.ACTIVE, emptyList(), 1L)
        val state = WearUiState(selectedThreadId = "engineering", chat = saved)
        val opening = beginOpeningChat(state, "engineering")
        assertSame(saved, opening.chat)
        assertTrue(isChatHistoryLoading(opening))
        assertTrue(isChatHistoryLoading(opening.copy(pending = false)))
        assertFalse(isChatHistoryLoading(opening.copy(pending = false, openingChatThreadId = null)))
        assertTrue(isChatHistoryLoading(opening.copy(pending = false, openingChatThreadId = null, chat = saved.copy(historyLoading = true))))
        assertNull(beginOpeningChat(state, "different").chat)
    }
    @Test fun failedOrUnloadedHistoryIsNeverAnEmptyConversation() {
        val state = WearUiState(selectedThreadId = "chat", error = "Could not reach relay")
        assertFalse(isChatHistoryEmpty(state))
        val empty = io.github.sirbughunter.agenticwear.model.ChatSnapshot("chat", "Chat",
            io.github.sirbughunter.agenticwear.model.SessionStatus.IDLE, emptyList(), 1L)
        assertTrue(isChatHistoryEmpty(state.copy(error = null, chat = empty)))
        assertFalse(isChatHistoryEmpty(state.copy(chat = empty.copy(historyLoading = true))))
        assertFalse(isChatHistoryEmpty(state.copy(chat = empty.copy(partial = true))))
        assertFalse(isChatHistoryEmpty(state.copy(chat = empty.copy(threadId = "other"))))
    }

    @Test fun aFailedOpenIsShownAtOnceEvenOverCachedHistoryOrARunningRetry() {
        val cached = io.github.sirbughunter.agenticwear.model.ChatSnapshot("dot:1", "Lumen",
            io.github.sirbughunter.agenticwear.model.SessionStatus.NOT_LOADED, emptyList(), 1L)
        val opening = beginOpeningChat(WearUiState(screen = WearScreen.CHAT, chat = cached, error = "old", chatOpeningError = "old"), "dot:1")
        assertFalse(chatOpeningFailed(opening))
        val failed = chatReadFailureState(opening, "dot:1", "The Dot is not connected.")
        // Cached history and a retry still in flight do not hide it.
        assertTrue(chatOpeningFailed(failed.copy(pending = true)))
        assertEquals(cached, failed.chat)
        // Another error, a dismissed error or reopening the chat ends it.
        assertFalse(chatOpeningFailed(failed.copy(error = "Sending failed")))
        assertFalse(chatOpeningFailed(failed.copy(error = null)))
        assertFalse(chatOpeningFailed(beginOpeningChat(failed, "dot:1")))
        // A failure for a chat that is no longer on screen changes nothing.
        assertFalse(chatOpeningFailed(chatReadFailureState(opening.copy(selectedThreadId = "other"), "dot:1", "x")))
        // A reload that read the record keeps it; one that has not yet does not drop it.
        val merged = mergeReloadState(opening, failed, failed.copy(chatOpeningError = null), WearScreen.CHAT, false, false, null)
        assertTrue(chatOpeningFailed(merged))
    }

    @Test fun theChatListKeepsAFailedOpenRedUntilTheBridgeSeesTheChatAgain() {
        val dot = io.github.sirbughunter.agenticwear.model.AgentSession("dot:1", "Lumen", 0L,
            io.github.sirbughunter.agenticwear.model.SessionStatus.NOT_LOADED, ownedByWear = false, canAcceptDirectInput = false)
        val failed = chatReadFailureState(beginOpeningChat(WearUiState(screen = WearScreen.CHAT), "dot:1"), "dot:1", "The Dot is not connected.")
        // Leaving the chat clears the visible error, not the record of the failed open.
        val list = failed.copy(screen = WearScreen.SESSIONS, error = null)
        assertTrue(chatOpenFailedInList(list, dot))
        assertFalse(chatOpenFailedInList(list, dot.copy(id = "other")))
        assertFalse(chatOpenFailedInList(list, dot.copy(status = io.github.sirbughunter.agenticwear.model.SessionStatus.IDLE)))
        assertTrue(chatOpenFailedInList(list, dot.copy(status = io.github.sirbughunter.agenticwear.model.SessionStatus.ERROR)))
        // Opening it again starts over; opening another chat keeps the record.
        assertFalse(chatOpenFailedInList(beginOpeningChat(list, "dot:1"), dot))
        assertTrue(chatOpenFailedInList(beginOpeningChat(list, "other"), dot))
    }

    @Test fun aChatTheBridgeCouldNotOpenIsRedOnHomeAndInTheListAtOnce() {
        val dot = io.github.sirbughunter.agenticwear.model.AgentSession("dot:1", "Lumen", 0L,
            io.github.sirbughunter.agenticwear.model.SessionStatus.ERROR, ownedByWear = false, canAcceptDirectInput = false,
            source = "dot", voiceReady = false, openFailed = true)
        // No open from this Watch needs to have failed first: the bridge's mark is enough.
        assertTrue(chatOpenFailedInList(WearUiState(), dot))
        assertEquals(StatusKind.Error, dot.indicatorKind())
        assertEquals("Couldn't open", dot.statusLabel())
        val back = dot.copy(status = io.github.sirbughunter.agenticwear.model.SessionStatus.IDLE, openFailed = false, voiceReady = true)
        assertFalse(chatOpenFailedInList(WearUiState(), back))
        assertEquals("Ready", back.statusLabel())
        val decoded = io.github.sirbughunter.agenticwear.data.PayloadCodec.decodeSessions(org.json.JSONObject(
            """{"version":1,"kind":"sessions.snapshot","sessions":[{"id":"dot:1","title":"Lumen","status":"error","source":"dot","openFailed":true},
               {"id":"dot:2","title":"Other","status":"idle","source":"dot","openFailed":true}]}"""))
        assertEquals(listOf(true, false), decoded.map { it.openFailed }) // only an errored chat can be marked
        val stored = io.github.sirbughunter.agenticwear.data.PayloadCodec.sessionsFromJson(
            io.github.sirbughunter.agenticwear.data.PayloadCodec.sessionsToJson(decoded))
        assertEquals(listOf(true, false), stored.map { it.openFailed })
    }

    @Test fun aFailedRefreshWhileSendingWaitsForTheSendsOwnOutcome() {
        val failed = chatReadFailureState(beginOpeningChat(WearUiState(screen = WearScreen.CHAT), "dot:1"), "dot:1",
            "The receiver could not open this chat.")
        assertTrue(chatOpeningFailed(failed))
        val sending = failed.copy(sendingDraft = io.github.sirbughunter.agenticwear.model.SubmittedTurn("r", "dot:1", "Hi", 1L))
        assertTrue(sendInFlight(sending))
        assertFalse(chatOpeningFailed(sending))
        // Once the send has settled, the failed open shows again.
        assertTrue(chatOpeningFailed(sending.copy(sendingDraft = null)))
        // A message to another chat does not hide this chat's failure.
        assertTrue(chatOpeningFailed(failed.copy(sendingDraft = io.github.sirbughunter.agenticwear.model.SubmittedTurn("r", "other", "Hi", 1L))))
    }
}
