package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.AgentActivity
import io.github.sirbughunter.agenticwear.model.AgentActivityStatus
import io.github.sirbughunter.agenticwear.model.MAX_CHAT_AGENTS
import org.json.JSONArray
import org.json.JSONObject

internal object AgentActivityCodec {
    private fun isSafeId(value: String): Boolean = value.length in 1..128 &&
        value.all { it.isLetterOrDigit() || it in "-_:." }

    fun decode(rows: JSONArray?): List<AgentActivity>? = rows?.let {
        val seen = mutableSetOf<String>()
        buildList {
            for (index in 0 until minOf(rows.length(), MAX_CHAT_AGENTS)) {
                val row = rows.optJSONObject(index) ?: continue
                val id = (row.opt("id") as? String)?.takeIf(::isSafeId) ?: continue
                if (!seen.add(id)) continue
                val stamp = (row.opt("updatedAt") as? Number)?.toLong()?.takeIf { it > 0 } ?: continue
                val status = when (row.optString("status")) {
                    "running" -> AgentActivityStatus.RUNNING
                    "waiting" -> AgentActivityStatus.WAITING
                    "completed" -> AgentActivityStatus.COMPLETED
                    "failed" -> AgentActivityStatus.FAILED
                    "paused" -> AgentActivityStatus.PAUSED
                    else -> AgentActivityStatus.UNKNOWN
                }
                add(AgentActivity(id, label(row.opt("name"), 48, "Subagent"),
                    label(row.opt("task"), 100, "Delegated task"), status, stamp))
            }
        }
    }

    fun encode(agents: List<AgentActivity>): JSONArray = JSONArray().apply {
        agents.take(MAX_CHAT_AGENTS).forEach { agent ->
            put(JSONObject().put("id", agent.id).put("name", agent.name).put("task", agent.task)
                .put("status", agent.status.name.lowercase()).put("updatedAt", agent.updatedAtMillis))
        }
    }

    private fun label(value: Any?, limit: Int, fallback: String): String {
        val text = (value as? String)?.trim().orEmpty()
        // An invalid metadata field is not a reason to surface raw tool data.
        if (text.isEmpty() || text.length > limit || text.any { it.isISOControl() } ||
            text.contains("<") || text.contains(">") || text.contains("{") || text.contains("}") ||
            text.contains("://") || text.startsWith("/") || text.startsWith("~")) return fallback
        return text
    }
}
