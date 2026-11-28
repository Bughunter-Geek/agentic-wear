package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject

object CloudPickerCodec {
    private fun ref(json: JSONObject?): CloudCapabilityRef? = json?.let {
        val scope = it.optJSONObject("scope") ?: return null
        val revision = it.optString("revision").takeIf(String::isNotBlank) ?: return null
        val thread = scope.optString("threadId").takeIf(String::isNotBlank) ?: return null
        CloudCapabilityRef(revision, CloudPickerScope(thread, scope.optString("host"),
            if (scope.isNull("provider")) null else scope.optString("provider"), scope.optString("sourceId"), scope.optString("model")))
    }
    private fun effort(json: JSONObject?): CloudEffortChoice? = json?.let {
        val value = it.optString("value").takeIf(String::isNotBlank) ?: return null
        val label = it.optString("label").takeIf(String::isNotBlank) ?: return null
        val index = it.optInt("index", -1).takeIf { n -> n in 0..9 } ?: return null
        CloudEffortChoice(value, label, index)
    }
    private fun refJson(ref: CloudCapabilityRef) = JSONObject().put("revision", ref.revision).put("scope", JSONObject()
        .put("threadId", ref.scope.threadId).put("host", ref.scope.host).put("provider", ref.scope.provider ?: JSONObject.NULL)
        .put("sourceId", ref.scope.sourceId).put("model", ref.scope.model))
    private fun effortJson(e: CloudEffortChoice) = JSONObject().put("value", e.value).put("label", e.label).put("index", e.index)
    fun decodeCapabilities(json: JSONObject?): CloudCapabilities? = json?.let {
        val ref = ref(it) ?: return null
        val models = it.optJSONArray("models") ?: JSONArray()
        val efforts = it.optJSONArray("efforts") ?: JSONArray()
        val modelEfforts = it.optJSONArray("modelEfforts")?.let { entries ->
            (0 until minOf(entries.length(), 24)).mapNotNull { n ->
                val entry = entries.optJSONObject(n) ?: return@mapNotNull null
                val model = entry.optString("model").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val values = entry.optJSONArray("values") ?: return@mapNotNull null
                CloudModelEfforts(model, (0 until minOf(values.length(), 10)).map { i -> values.optString(i) }.filter(String::isNotBlank))
            }
        }
        CloudCapabilities(ref, it.optLong("observedAt"), it.optLong("modelsObservedAt"), it.optLong("effortsObservedAt"),
            it.optBoolean("modelsComplete"), it.optBoolean("effortsComplete"),
            (0 until minOf(models.length(), 24)).map { n -> models.optString(n) }.filter(String::isNotBlank),
            (0 until minOf(efforts.length(), 10)).mapNotNull { n -> effort(efforts.optJSONObject(n)) }, modelEfforts, it.optJSONArray("fastModels")?.let { a -> (0 until minOf(a.length(), 24)).map { n -> a.optString(n) }.filter(String::isNotBlank) })
    }
    fun capabilitiesJson(cap: CloudCapabilities): JSONObject = refJson(cap.ref).put("observedAt", cap.observedAt)
        .put("modelsObservedAt", cap.modelsObservedAt).put("effortsObservedAt", cap.effortsObservedAt)
        .put("modelsComplete", cap.modelsComplete).put("effortsComplete", cap.effortsComplete)
        .put("models", JSONArray(cap.models)).put("efforts", JSONArray(cap.efforts.map(::effortJson)))
        .apply { cap.fastModels?.let { put("fastModels", JSONArray(it)) } }
        .apply { cap.modelEfforts?.let { rows -> put("modelEfforts", JSONArray(rows.map { JSONObject().put("model", it.model).put("values", JSONArray(it.values)) })) } }
    fun requestJson(request: CloudSelectionRequest, forStorage: Boolean = false): JSONObject {
        if (!forStorage) {
            require(request.capability != null && request.capability.scope.threadId == request.threadId && request.unresolvedEffortIndex == null) { "Picker selection is unverified; draft kept" }
            require(request.model != null || request.effort != null) { "No explicit picker choice" }
        }
        return JSONObject().apply {
            request.capability?.let { put("capability", refJson(it)) }
            request.model?.let { put("model", it) }
            request.effort?.let { put("effort", effortJson(it)) }
            if (forStorage) { put("threadId", request.threadId); request.unresolvedEffortIndex?.let { put("unresolvedEffortIndex", it) } }
        }
    }
    fun storedRequest(json: JSONObject): CloudSelectionRequest? {
        val thread = json.optString("threadId").takeIf(String::isNotBlank) ?: return null
        return CloudSelectionRequest(thread, ref(json.optJSONObject("capability")),
            json.optString("model").takeIf(String::isNotBlank), effort(json.optJSONObject("effort")),
            if (json.has("unresolvedEffortIndex")) json.optInt("unresolvedEffortIndex", -1) else null)
    }
}
