package io.github.sirbughunter.agenticwear.model

data class CloudPickerScope(val threadId: String, val host: String, val provider: String?, val sourceId: String, val model: String)
data class CloudCapabilityRef(val revision: String, val scope: CloudPickerScope)
data class CloudEffortChoice(val value: String, val label: String, val index: Int)
data class CloudModelEfforts(val model: String, val values: List<String>)
fun cloudEffortLabel(value: String): String = when (value) {
    "none" -> "None"; "minimal" -> "Minimal"; "low" -> "Low"; "medium" -> "Medium"
    "high" -> "High"; "xhigh" -> "Extra High"; "max" -> "Max"; "ultra" -> "Ultra"; else -> value
}
data class CloudCapabilities(
    val ref: CloudCapabilityRef,
    val observedAt: Long,
    val modelsObservedAt: Long,
    val effortsObservedAt: Long,
    val modelsComplete: Boolean,
    val effortsComplete: Boolean,
    val models: List<String>,
    val efforts: List<CloudEffortChoice>,
    val modelEfforts: List<CloudModelEfforts>? = null,
    val fastModels: List<String>? = null,
) {
    /** Rebind only a unique punctuation-only native catalog alias, never an ambiguous name. */
    fun resolveModelName(model: String): String? {
        if (model in models) return model
        if (!ref.revision.startsWith("native-recovery:")) return null
        fun normalize(value: String) = value.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        val key = normalize(model)
        if (key.isEmpty()) return null
        return models.filter { normalize(it) == key }.singleOrNull()
    }
    fun effortsFor(model: String): List<CloudEffortChoice>? = modelEfforts?.firstOrNull { it.model == model }
        ?.values?.mapIndexed { index, value -> CloudEffortChoice(value, cloudEffortLabel(value), index) }
        ?: efforts.takeIf { model == ref.scope.model }
}

/** Explicit intent survives refresh, removal, model changes and process recreation. */
data class CloudSelectionRequest(
    val threadId: String,
    val capability: CloudCapabilityRef?,
    val model: String? = null,
    val effort: CloudEffortChoice? = null,
    val unresolvedEffortIndex: Int? = null,
)

fun cloudSelectionProblem(info: CloudModelInfo?, request: CloudSelectionRequest?, threadId: String?,
    now: Long = System.currentTimeMillis()): String? {
    if (request == null) return null
    if (threadId == null || request.threadId != threadId) return "The requested settings belong to another chat. Your draft is kept."
    val cap = info?.capabilities ?: return "This chat's picker has not been verified. Refresh its settings; your requested choices and draft are kept."
    val ref = request.capability
    if (ref == null || cap.ref != ref || cap.ref.scope.threadId != threadId || cap.ref.scope.host != "chatgpt.com" || cap.ref.scope.provider != null)
        return "The chat's model choices changed. Review and select your requested settings again; your draft is kept."
    fun fresh(at: Long) = at > 0 && at <= now + 5_000 && now - at < 60_000
    if (!fresh(cap.modelsObservedAt)) return "The model observation is stale. Refresh the picker; your draft is kept."
    val model = request.model ?: ref.scope.model
    if (model !in cap.models) return "$model has not been advertised for this chat. Your requested model and draft are kept."
    if (request.unresolvedEffortIndex != null) return "The requested reasoning level has no verified label. Select an observed choice; your draft is kept."
    val effort = request.effort ?: return null
    val choices = cap.effortsFor(model) ?: return "Reasoning choices for $model have not been observed. Select that model in the browser, then refresh. Your draft is kept."
    if (!fresh(cap.effortsObservedAt)) return "The reasoning observation is stale. Refresh the picker; your requested effort and draft are kept."
    if (effort !in choices) return "${effort.label} has not been advertised for $model. Your requested effort and draft are kept."
    return null
}

/** Rebind only semantic intent, never an old slider position or a new browser default. */
private fun reboundCloudSelection(info: CloudModelInfo?, request: CloudSelectionRequest,
    threadId: String?, reviewAt: Long? = null, verifiedRefresh: Boolean = false): CloudSelectionRequest {
    require(threadId != null && request.threadId == threadId) { "The requested settings belong to another chat. Your draft is kept." }
    val original = requireNotNull(request.capability) { "The requested settings have no verified identity. Select them again; your draft is kept." }
    val old = original.scope
    require(old.threadId == threadId && old.host == "chatgpt.com" && old.provider == null &&
        old.sourceId.isNotBlank() && original.revision.isNotBlank()) {
        "The chat's picker identity changed. Review its settings; your draft is kept."
    }
    val requestedModel = request.model ?: old.model
    require(requestedModel.isNotBlank()) { "The requested model has no verified identity. Your draft is kept." }
    require(request.unresolvedEffortIndex == null && (request.effort == null ||
        (request.effort.value.isNotBlank() && request.effort.label.isNotBlank()))) {
        "The requested reasoning level has no verified label. Select an observed choice; your draft is kept."
    }
    val cap = info?.capabilities
    // Missing/expired catalogs are not evidence that a structurally verified intent disappeared.
    if (cap == null && reviewAt != null) return request.copy(model = requestedModel)
    requireNotNull(cap) { "This chat's picker is unavailable. Refresh its settings; your requested choices and draft are kept." }
    val model = cap.resolveModelName(requestedModel) ?: requestedModel
    val fresh = cap.ref.scope
    require(fresh.threadId == threadId && fresh.host == old.host && fresh.provider == null && fresh.sourceId.isNotBlank()) {
        "The chat's picker identity changed. Review its settings; your draft is kept."
    }
    if (fresh.sourceId != old.sourceId) {
        // A reopened receiver has a new document ID. Cached data may enable
        // refresh, but only the exact chat's requested fresh read can bind it.
        if (reviewAt != null) return request.copy(model = model)
        require(verifiedRefresh) { "This chat reopened. Refresh its settings; your draft is kept." }
    }
    fun authoritative(at: Long) = reviewAt == null ||
        (at > 0 && at <= reviewAt + 5_000 && reviewAt - at < 60_000)
    require(!authoritative(cap.modelsObservedAt) || model in cap.models) {
        "$model has not been advertised for this chat. Your requested model and draft are kept."
    }
    val effort = request.effort?.let { requested ->
        if (!authoritative(cap.effortsObservedAt)) requested else {
            if (cap.modelEfforts == null) require(fresh.model == model && info.model == model) {
                "Reasoning choices for $model have not been observed. Select that model in the browser, then refresh. Your draft is kept."
            }
            val choices = requireNotNull(cap.effortsFor(model)) {
                "Reasoning choices for $model have not been observed. Select that model in the browser, then refresh. Your draft is kept."
            }
            requireNotNull(choices.singleOrNull { it.value == requested.value && it.label == requested.label && it.index in 0..9 }) {
                "${requested.label} has not been advertised for $model. Your requested effort and draft are kept."
            }
        }
    }
    return request.copy(capability = cap.ref, model = model, effort = effort)
}

/** Only a fresh catalog can disprove intent before the Send action refreshes expired data. */
fun cloudSelectionReviewProblem(info: CloudModelInfo?, request: CloudSelectionRequest?, threadId: String?,
    now: Long = System.currentTimeMillis()): String? {
    if (request == null) return null
    return try { reboundCloudSelection(info, request, threadId, reviewAt = now); null }
    catch (error: IllegalArgumentException) { error.message }
}

/** No delivery is prepared until this returns a fresh, authoritative same-chat selection. */
suspend fun prepareCloudSelection(info: CloudModelInfo?, request: CloudSelectionRequest, threadId: String,
    now: () -> Long = System::currentTimeMillis,
    refresh: suspend (String) -> CloudModelInfo?): CloudSelectionRequest {
    cloudSelectionReviewProblem(info, request, threadId, now())?.let { error(it) }
    val refreshRequired = cloudSelectionProblem(info, request, threadId, now()) != null
    val observed = if (refreshRequired) refresh(threadId) else info
    val rebound = reboundCloudSelection(observed, request, threadId, verifiedRefresh = refreshRequired)
    cloudSelectionProblem(observed, rebound, threadId, now())?.let { error(it) }
    return rebound
}
