package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.CloudSelectionRequest
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.Transcript

/** The confirmation is tied to the exact review, chat, settings and requested action. */
internal data class SavedDraftSendConfirmation(
    val transcript: Transcript,
    val targetThreadId: String?,
    val cloudChoice: CloudSelectionRequest?,
    val action: FollowUpAction,
    val originalRequestId: String? = null,
    val fastMode: Boolean? = null,
)

/** Dot copies use the same exact-request checks; browser archive copies stay cloud-only. */
private fun supportsLocalDraftCopy(state: WearUiState, target: String): Boolean {
    val source = state.sessions.singleOrNull { it.id == target }?.source
    return source == "cloud" || (source == "dot" && target.startsWith("dot:"))
}

/** Text only triggers a conservative copy warning; it never proves delivery. */
internal fun unconfirmedDraftAttempt(state: WearUiState): io.github.sirbughunter.agenticwear.model.SubmittedTurn? {
    val draft = state.transcript ?: return null
    val target = threadIdForDraftSubmission(state) ?: return null
    if (draft.savedBrowserDraftId != null || draft.threadId != target || pendingQuestionForDraft(state) != null ||
        !supportsLocalDraftCopy(state, target)) return null
    return state.submittedTurns.filter { it.threadId == target &&
        it.phase == io.github.sirbughunter.agenticwear.model.SubmissionPhase.UNCERTAIN &&
        it.text.trim() == draft.text.trim() }.minWithOrNull(compareBy({ it.createdAtMillis }, { it.requestId }))
}

internal fun draftNeedsDeliveryConfirmation(state: WearUiState): Boolean =
    state.transcript?.savedBrowserDraftId != null || unconfirmedDraftAttempt(state) != null

internal fun savedDraftConfirmationMatches(state: WearUiState, confirmation: SavedDraftSendConfirmation): Boolean {
    val draft = confirmation.transcript
    val target = confirmation.targetThreadId
    val originMatches = if (draft.savedBrowserDraftId != null) confirmation.originalRequestId == null
        else confirmation.originalRequestId != null && unconfirmedDraftAttempt(state)?.requestId == confirmation.originalRequestId
    return requestedFastMode(state) == confirmation.fastMode && originMatches && target != null && draft.threadId == target &&
        state.transcript == draft && state.selectedThreadId == target &&
        threadIdForDraftSubmission(state) == target && state.cloudChoice == confirmation.cloudChoice &&
        (if (draft.savedBrowserDraftId != null) state.sessions.singleOrNull { it.id == target }?.source == "cloud"
            else supportsLocalDraftCopy(state, target)) &&
        pendingQuestionForDraft(state) == null && !state.pending && !state.cloudSelectionRefreshing &&
        !state.recording && !state.transcribing
}
