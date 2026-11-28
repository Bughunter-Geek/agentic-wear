package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONArray
import org.json.JSONObject

internal object ActivityHistoryCodec {
    fun decode(array: JSONArray?): List<ActivityStep>? {
        if (array == null) return null
        val seen = HashSet<Pair<String, String>>()
        return buildList {
            // The newest 48: the bridge sends history oldest-first, so the current turn's steps are at the end.
            for (index in maxOf(0, array.length() - 48) until array.length()) {
                val row = array.optJSONObject(index) ?: continue
                fun readId(key: String) = (row.opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
                val id = readId("id") ?: continue
                val turn = readId("turnId") ?: continue
                val headline = PayloadCodec.decodeActivityHeadline(row) ?: continue
                val state = ActivityState.entries.firstOrNull { it.name.equals(row.optString("state"), true) } ?: continue
                if (seen.add(turn to id)) add(ActivityStep(id, turn, headline.icon, headline.title, state, readId("afterMessageId")))
            }
        }
    }
    fun encode(steps: List<ActivityStep>) = JSONArray().apply {
        steps.takeLast(48).forEach { step -> put(JSONObject().put("id", step.id).put("turnId", step.turnId)
            .put("icon", step.icon.name.lowercase()).put("title", step.title).put("state", step.state.name.lowercase())
            .apply { step.afterMessageId?.let { put("afterMessageId", it) } }) }
    }
}
