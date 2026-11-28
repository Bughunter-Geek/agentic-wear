package io.github.sirbughunter.agenticwear.model

const val MAX_CHAT_AGENTS = 32

enum class AgentActivityStatus(val label: String) {
    RUNNING("Working"), WAITING("Waiting"), COMPLETED("Finished"),
    FAILED("Needs attention"), PAUSED("Paused"), UNKNOWN("Checking status"),
}

/** Public-facing metadata only. Native IDs correlate updates; they are never display labels. */
data class AgentActivity(
    val id: String,
    val name: String,
    val task: String,
    val status: AgentActivityStatus,
    val updatedAtMillis: Long,
)

/** Null is an omitted observation; an explicit empty list clears the cards. */
internal fun mergeAgentActivities(current: List<AgentActivity>?, incoming: List<AgentActivity>?): List<AgentActivity>? {
    if (incoming == null) return current
    val prior = current.orEmpty().associateBy { it.id }
    return incoming.distinctBy { it.id }.take(MAX_CHAT_AGENTS).map { next ->
        prior[next.id]?.takeIf { it.updatedAtMillis > next.updatedAtMillis } ?: next
    }
}
