package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ModelOption

/** What the editor shows and the Watch sends for a local Codex chat. A null field means "keep the chat's own". */
internal data class LocalSelection(val model: String?, val effort: String?)

/**
 * An existing local chat sends only what was chosen for THIS message, so it keeps its own model and effort otherwise.
 * The choice is stored in the draft (it is parked with the draft, kept when a send fails and cleared with the draft on
 * acceptance) and applies only while the draft is addressed to the chat it was made for. A new chat has no settings yet
 * and starts from the Watch defaults.
 */
internal fun localSelectionFor(state: WearUiState, target: String?): LocalSelection =
    if (target == null) LocalSelection(state.selectedModel, state.reasoningEffort)
    else state.transcript?.takeIf { it.threadId == target }?.let { LocalSelection(it.chosenModel, it.chosenEffort) }
        ?: LocalSelection(null, null)

/**
 * What the chips and the Model dialog SHOW for a local chat: the choice made for this message, field by field, else what
 * Codex has saved for the chat. This is for display only. Sending uses [localSelectionFor], which never reads saved settings,
 * so a message keeps the chat's own settings by sending none.
 */
internal fun localDisplayFor(state: WearUiState, target: String?): LocalSelection {
    val chosen = localSelectionFor(state, target)
    if (target == null) return chosen
    val saved = state.chat?.takeIf { it.threadId == target }?.savedSettings
    return LocalSelection(chosen.model ?: saved?.model, chosen.effort ?: saved?.effort)
}

/** True when the selection names a model the bridge does not offer, or an effort that model does not support. */
internal fun localSelectionProblem(models: List<ModelOption>, selection: LocalSelection): Boolean {
    val model = selection.model ?: return false
    val advertised = models.firstOrNull { it.model == model } ?: return true
    return selection.effort != null && selection.effort !in advertised.supportedReasoningEfforts
}

/**
 * A message that keeps the chat's own effort is sent as a null effort. A bridge that has not advertised support rejects
 * that without any answer, which would strand the send as "uncertain", so the Watch refuses and keeps the draft instead.
 */
internal fun keepCannotBeSent(state: WearUiState, selection: LocalSelection, target: String?): Boolean =
    target != null && selection.effort == null && !state.bridgeKeepsChatSettings
