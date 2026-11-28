package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.CloudSelectionRequest
import io.github.sirbughunter.agenticwear.model.ModelPicker
import io.github.sirbughunter.agenticwear.model.PendingQuestionReply
import io.github.sirbughunter.agenticwear.model.modelPickerFor
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState

internal const val DetailOverlayMotionDurationMillis = 200

/** Read-only evidence for the selected chat; never changes a delivery receipt. */
/** Older unconfirmed sends stay saved and reviewable in their chat; they no longer greet the user on Home. */
internal const val HOME_UNCONFIRMED_MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L

/** Identities behind the Home warning. Closing it acknowledges these only; a new one warns again. */
internal fun homeUnconfirmedKeys(state: WearUiState, nowMillis: Long = System.currentTimeMillis()): Set<String> {
    if (!state.isPaired) return emptySet()
    val threadId = state.selectedThreadId ?: return emptySet()
    return buildSet {
        state.submittedTurns.filter { it.threadId == threadId && it.phase == SubmissionPhase.UNCERTAIN &&
            nowMillis - it.createdAtMillis < HOME_UNCONFIRMED_MAX_AGE_MILLIS }.forEach { add("turn:${it.requestId}") }
        state.chat?.takeIf { it.threadId == threadId }?.savedBrowserDrafts?.forEach { add("draft:${it.id}") }
        state.parkedLocalDrafts.filter { it.selectedThreadId == threadId }
            .mapNotNull { it.transcript.savedBrowserDraftId }.forEach { add("draft:$it") }
        state.transcript?.takeIf { it.threadId == threadId }?.savedBrowserDraftId?.let { add("draft:$it") }
    }
}

internal fun selectedChatHasUnconfirmedDelivery(state: WearUiState, nowMillis: Long = System.currentTimeMillis()): Boolean =
    (homeUnconfirmedKeys(state, nowMillis) - state.acknowledgedUnconfirmedKeys).isNotEmpty()

/** The update step Home and Activity offer: null when there is no update to start, follow or install. */
internal fun updateStepLabel(update: UpdateUiState): String? = when (update.stage) {
    UpdateStage.AVAILABLE -> "Update available"
    UpdateStage.DOWNLOADING -> if (update.progress > 0) "Downloading ${update.progress}%" else "Downloading…"
    UpdateStage.READY -> "Install update"
    else -> null
}

internal enum class HomeLabelKind { ERROR, UPDATE, SENDING, CALL, DELIVERY_UNCONFIRMED, TALK, OPEN }

/** What a tap on Home's centre figure does. The figure, its badge and the label under it all follow this. */
internal enum class HomeTap { CALL, RETURN_TO_CALL, OPEN_CHAT }

/**
 * A running call is mirrored only on the chat it belongs to ([callTaskId]; a call that names no chat counts as this
 * one). Any other chat shows its own figure and opens on a tap while that call runs: the call pill leads back to it.
 * T3 Code chats have no calls, so they always open.
 */
internal fun homeTap(source: String?, selectedId: String?, callActive: Boolean, callTaskId: String): HomeTap = when {
    callActive && (callTaskId.isBlank() || selectedId == null || callTaskId == selectedId) -> HomeTap.RETURN_TO_CALL
    callActive || source == "t3" -> HomeTap.OPEN_CHAT
    else -> HomeTap.CALL
}
// Opening a chat sets `pending` briefly; that is not "busy" for Home (label and Dictate).
internal fun homeLabelKind(state: WearUiState, tap: HomeTap): HomeLabelKind {
    val busy = state.pending && state.openingChatThreadId == null
    return when {
        state.error != null && !busy -> HomeLabelKind.ERROR
        !busy && updateStepLabel(state.appUpdate) != null -> HomeLabelKind.UPDATE
        busy -> HomeLabelKind.SENDING
        tap == HomeTap.RETURN_TO_CALL -> HomeLabelKind.CALL
        selectedChatHasUnconfirmedDelivery(state) -> HomeLabelKind.DELIVERY_UNCONFIRMED
        tap == HomeTap.OPEN_CHAT -> HomeLabelKind.OPEN
        else -> HomeLabelKind.TALK
    }
}

enum class ErrorRecoveryAction {
    REFRESH_SESSIONS,
    START_NEW_SESSION,
}

data class ErrorDetailPresentation(
    val compactLabel: String,
    val fullText: String,
    val contentDescription: String,
)

internal fun errorDetailPresentation(message: String): ErrorDetailPresentation {
    val displayMessage = if (message.contains("Keystore operation failed", ignoreCase = true) ||
        message.contains("KeyStoreException", ignoreCase = true)
    ) {
        "Watch security hardware stayed busy after automatic retries. Close this message, then try Send again."
    } else {
        message
    }
    val separator = if (displayMessage.trimEnd().lastOrNull() in setOf('.', '!', '?')) " " else ". "
    return ErrorDetailPresentation(
        compactLabel = "Error · Details",
        fullText = displayMessage,
        contentDescription = "Error: $displayMessage${separator}Tap for full details.",
    )
}

internal fun detailScrollAffordance(hasMoreContent: Boolean): String? =
    if (hasMoreContent) "Swipe to read more ↓" else null

internal fun permissionRequestContentDescription(stateLabel: String, messageText: String): String =
    "Permission request. $stateLabel. $messageText"

internal fun recoveryActionsForError(message: String?): Set<ErrorRecoveryAction> {
    if (message.isNullOrBlank()) return emptySet()
    if (
        Regex(
            "active writer|actively writing this session|active session in another client|" +
                "session is (currently )?active in another client|owns this session in another client|" +
                "another Codex client|session is busy|does not support queued watch prompts|" +
                "could not synchronize this session|synchronize this session",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(message)
    ) {
        return setOf(ErrorRecoveryAction.REFRESH_SESSIONS, ErrorRecoveryAction.START_NEW_SESSION)
    }
    return if (
        Regex("could not load this session|not synced|no longer available", RegexOption.IGNORE_CASE)
            .containsMatchIn(message)
    ) setOf(ErrorRecoveryAction.REFRESH_SESSIONS) else emptySet()
}

internal fun draftTargetsDot(state: WearUiState): Boolean {
    val target = threadIdForDraftSubmission(state) ?: return false
    return target.startsWith("dot:") || state.sessions.any { it.id == target && it.source == "dot" }
}

internal fun recoverDraftForNewSession(state: WearUiState): WearUiState {
    val draft = state.transcript ?: return state
    if (state.pending || state.recording || state.transcribing || draftTargetsDot(state)) return state
    return state.copy(
        selectedThreadId = null,
        chat = null,
        transcript = draft.copy(threadId = null),
        error = null,
        submitDraftAsNewSession = true,
    )
}

internal fun threadIdForDraftSubmission(state: WearUiState): String? {
    if (state.submitDraftAsNewSession) return null
    return state.transcript?.threadId ?: state.selectedThreadId
}

internal fun t3ChoiceForDraft(state: WearUiState): io.github.sirbughunter.agenticwear.model.T3Choice? {
    if (pendingQuestionForDraft(state) != null || draftTargetsDot(state)) return null
    val target = threadIdForDraftSubmission(state)
    val choice = state.t3NewChat ?: return null
    if (target == null) return choice.takeIf { it.threadId == null }
    val session = state.sessions.firstOrNull { it.id == target && it.source == "t3" } ?: return null
    if (choice.threadId != target) return null
    val effective = if (session.t3?.instanceId == choice.instanceId) choice.copy(runtimeMode = null) else choice
    if (effective.runtimeMode == null && session.t3?.instanceId == effective.instanceId && session.t3.model == effective.model && (effective.effort == null || effective.effort == session.t3.effort) &&
        (effective.serviceTier == null || effective.serviceTier == session.t3.serviceTier)) return null
    return effective
}

internal fun transcriptDestinationLabel(state: WearUiState): String = when {
    t3ChoiceForDraft(state) != null && threadIdForDraftSubmission(state) == null -> "New T3 chat — created only when you send"
    state.submitDraftAsNewSession -> "New session — created only when you send"
    else -> threadIdForDraftSubmission(state)?.let { target ->
        state.sessions.firstOrNull { it.id == target }?.title?.takeIf { it.isNotBlank() }
            ?: state.chat?.takeIf { it.threadId == target }?.title?.takeIf { it.isNotBlank() }
            ?: target
    } ?: "New session"
}

/** A question answer continues the exact pending item; it does not start a model-selected turn. */
internal fun pendingQuestionForDraft(state: WearUiState): PendingQuestionReply? {
    val draft = state.transcript ?: return null
    return state.pendingQuestionReply?.takeIf {
        it.threadId == draft.threadId && it.threadId == threadIdForDraftSubmission(state)
    }
}

internal data class DraftModelSelection(val picker: ModelPicker, val cloudChoice: CloudSelectionRequest?)

/** Retain ordinary reply settings while leaving pending question answers independent of catalogs. */
internal fun draftModelSelection(state: WearUiState): DraftModelSelection {
    if (pendingQuestionForDraft(state) != null) return DraftModelSelection(ModelPicker.NONE, null)
    val target = threadIdForDraftSubmission(state)
    if (target == null && t3ChoiceForDraft(state) != null) return DraftModelSelection(ModelPicker.T3, null)
    return DraftModelSelection(
        modelPickerFor(state.sessions.firstOrNull { it.id == target }?.source, state.cloudInfoFor(target)),
        state.cloudChoice?.takeIf { it.threadId == target },
    )
}
