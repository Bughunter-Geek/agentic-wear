package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.Transcript

/** The leave decision belongs to this exact draft and, for a chat link, its requested destination. */
data class DraftLeaveConfirmation(val draft: Transcript, val isNew: Boolean, val openChatAfterLeave: String? = null)

/** A retained delivery receipt must not hide a completed, editable dictation. */
internal fun restoredDraftScreen(
    paired: Boolean,
    hasTranscript: Boolean,
    awaitingTurn: Boolean,
    operationPending: Boolean,
    requestedScreen: WearScreen?,
): WearScreen = when {
    !paired -> WearScreen.PAIR
    awaitingTurn && operationPending -> requestedScreen ?: WearScreen.CHAT
    hasTranscript -> WearScreen.TRANSCRIPT
    else -> requestedScreen ?: if (awaitingTurn) WearScreen.CHAT else WearScreen.HOME
}

/** A swipe must be able to park the current draft before it leaves the editor. */
internal fun canSwipeBackFromDraft(state: WearUiState): Boolean =
    state.transcript != null && canSwitchReviewDraft(state)

/** Match the destination used after the current draft is safely parked. */
internal fun draftSwipeDestination(state: WearUiState): WearScreen =
    if (state.replyingFromChat || state.transcript?.savedBrowserDraftId != null || state.parkedLocalDrafts.isNotEmpty())
        WearScreen.CHAT else WearScreen.HOME

internal data class DraftLeaveQuestion(val title: String, val detail: String, val discard: String)

/** Leaving a draft always asks. A new one can be kept in Saved drafts or discarded; a saved one kept or removed. */
internal fun draftLeaveQuestion(isNew: Boolean): DraftLeaveQuestion =
    if (isNew) DraftLeaveQuestion("Keep this draft?", "Keep it in Saved drafts to finish later, or discard it.", "Discard")
    else DraftLeaveQuestion("Keep this draft?", "Don't keep removes this draft from Saved drafts.", "Don't keep")
