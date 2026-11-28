package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.ModelPicker

internal fun effectiveLocalSpeedModel(state: WearUiState): String? {
    val target = threadIdForDraftSubmission(state)
    return localSelectionFor(state, target).model
        ?: state.chat?.takeIf { it.threadId == target }?.savedSettings?.model
        ?: state.models.firstOrNull { target == null && it.isDefault }?.model
}

/** Scope explicit choices to the selected chat and model. Omission inherits Codex. */
internal fun speedChoiceKey(state: WearUiState): String {
    val target = threadIdForDraftSubmission(state)
    val picker = draftModelSelection(state).picker
    val model = if (picker == ModelPicker.CLOUD) state.cloudChoice?.takeIf { it.threadId == target }?.model
        ?: state.cloudInfoFor(target)?.model else localSelectionFor(state, target).model
    return org.json.JSONArray(listOf(target ?: "new", model ?: "current")).toString()
}
internal fun requestedFastMode(state: WearUiState): Boolean? =
    when (draftModelSelection(state).picker) {
        ModelPicker.NONE, ModelPicker.T3 -> null
        else -> state.speedChoices[speedChoiceKey(state)]
    }

/** Returning control to the browser also removes this chat's explicit speed choices. */
internal fun WearUiState.withBrowserSettings(): WearUiState {
    val target = threadIdForDraftSubmission(this) ?: "new"
    val retained = speedChoices.filterKeys { key ->
        runCatching { org.json.JSONArray(key).optString(0) != target }.getOrDefault(true)
    }
    return copy(cloudChoice = null, speedChoices = retained)
}
