package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import org.json.JSONArray
import org.json.JSONObject

const val CHAT_ACTIVITY_DAY_MS = 24 * 60 * 60 * 1_000L
const val CHAT_INTERACTION_RETENTION_MS = 7 * CHAT_ACTIVITY_DAY_MS
const val MAX_CHAT_INTERACTIONS = 512

/** Actual Watch actions only. No message text, poll times, or inferred desktop counts. */
data class ChatInteraction(val eventId: String, val threadId: String, val occurredAtMillis: Long)

fun recentChatInteractions(items: List<ChatInteraction>, now: Long): List<ChatInteraction> = items
    .filter { it.eventId.length in 1..256 && it.threadId.isNotBlank() && it.threadId.length <= 128 &&
        it.occurredAtMillis > 0 && it.occurredAtMillis <= now && now - it.occurredAtMillis <= CHAT_INTERACTION_RETENTION_MS }
    .sortedWith(compareBy<ChatInteraction> { it.occurredAtMillis }.thenBy { it.threadId }.thenBy { it.eventId })
    // Keep the original time when receipts/reconnects repeat an action.
    .distinctBy { it.threadId to it.eventId }
    .takeLast(MAX_CHAT_INTERACTIONS)

fun withChatInteraction(current: List<ChatInteraction>, item: ChatInteraction, now: Long): List<ChatInteraction> {
    val retained = recentChatInteractions(current, now)
    if (retained.any { it.threadId == item.threadId && it.eventId == item.eventId }) return retained
    return recentChatInteractions(retained + item, now)
}

/** Reopening/retrying the same chat within one minute is one visit. */
fun chatOpenedInteraction(threadId: String, now: Long) = ChatInteraction("open:${now / 60_000}", threadId, now)

/** Queued, failed and unconfirmed sends do not count; receipt retries share the request identity. */
fun confirmedChatInteraction(item: SubmittedTurn): ChatInteraction? =
    if (item.phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING, SubmissionPhase.COMPLETED))
        item.threadId?.takeIf { it.isNotBlank() }?.let { ChatInteraction("send:${item.requestId}", it, item.createdAtMillis) }
    else null

fun encodeChatInteractions(items: List<ChatInteraction>): String = JSONArray().also { json ->
    items.forEach { json.put(JSONObject().put("eventId", it.eventId).put("threadId", it.threadId).put("at", it.occurredAtMillis)) }
}.toString()

fun decodeChatInteractions(raw: String?, now: Long): List<ChatInteraction> = runCatching {
    if (raw == null || raw.length > 256_000) return emptyList()
    val json = JSONArray(raw)
    if (json.length() > MAX_CHAT_INTERACTIONS) return emptyList()
    recentChatInteractions((0 until json.length()).mapNotNull { index ->
        val item = json.optJSONObject(index) ?: return@mapNotNull null
        ChatInteraction(item.optString("eventId"), item.optString("threadId"), item.optLong("at"))
    }, now)
}.getOrDefault(emptyList())
