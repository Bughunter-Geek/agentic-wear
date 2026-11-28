package io.github.sirbughunter.agenticwear.live

import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AlertKind

/** The Activity row describes a failed call attempt, not the lifetime of its UI. */
internal fun liveVoiceFailureAlert(
    callId: String?, threadId: String, taskTitle: String, reason: String?, termination: String,
    occurredAtMillis: Long,
): AgentAlert? {
    if (callId.isNullOrBlank() || reason == null || termination in setOf("USER", "TASK_REMOVED")) return null
    if (termination == "REMOTE_CLOSED" && reason.trim() in setOf("Call ended", "Cloud voice call ended", "Voice connection ended")) return null
    val task = taskTitle.trim().replace(Regex("\\s+"), " ").take(60)
    val detail = reason.trim().replace(Regex("\\s+"), " ").take(300).ifBlank { "Live voice call failed" }
    return AgentAlert(
        eventId = "live-voice-error:$callId",
        kind = AlertKind.ERROR,
        threadId = threadId,
        title = if (task.isEmpty()) "Live voice call failed" else "Live voice failed · $task",
        detail = detail,
        occurredAtMillis = occurredAtMillis,
    )
}
