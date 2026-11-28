package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.data.CHAT_ACTIVITY_DAY_MS
import io.github.sirbughunter.agenticwear.data.ChatInteraction
import io.github.sirbughunter.agenticwear.data.recentChatInteractions
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.SessionStatus

/** Row labels describe the current state; enum order is not the ranking. */
enum class PriorityReason(val label: String) {
    NEEDS_YOU("Needs you"),
    WORKING("Thinking"),
    NEW_REPLY("New reply"),
    ERROR("Error"),
    PINNED("Pinned"),
    USED_RECENTLY("Used recently"),
    OPEN_IN_CHROME("Open in Chrome"),
    RECENT("Recent"),
    /** Filler when fewer than [PRIORITY_MIN_CHATS] chats were active in the rolling window. */
    EARLIER("Earlier"),
}

/** A cloud chat whose Chrome page is open and ready right now. It carries no activity time of its own: a chat
 * created in the browser has none until the bridge sees it work, so it is listed by availability, never by a made-up clock. */
fun isOpenInChrome(session: AgentSession): Boolean = session.source == "cloud" && session.watchReady

data class PriorityEntry(val session: AgentSession, val reason: PriorityReason)

/** A finished reply is unread when its COMPLETE alert is newer than the last time the chat was opened here. */
fun hasUnreadReply(threadId: String, alerts: List<AgentAlert>, lastOpened: Map<String, Long>): Boolean {
    val opened = lastOpened[threadId] ?: 0L
    return alerts.any { it.kind == AlertKind.COMPLETE && it.threadId == threadId && it.occurredAtMillis > opened }
}

const val PRIORITY_ACTIVITY_WINDOW_MS = 2 * CHAT_ACTIVITY_DAY_MS
/** Priority always lists the user's latest chats: never fewer than this when that many dated chats exist... */
const val PRIORITY_MIN_CHATS = 10
/** ...and never more than this, so the view stays a short list. The rest stay in Past and All. */
const val PRIORITY_MAX_CHATS = 20
const val PAST_ACTIVITY_WINDOW_MS = 7 * CHAT_ACTIVITY_DAY_MS

/** Backend activity and observed user actions count; never snapshot receipt/poll time. */
fun sessionActivityAt(session: AgentSession, lastOpened: Map<String, Long>, now: Long,
    interactions: List<ChatInteraction> = emptyList()): Long =
    listOf(session.updatedAtMillis, lastOpened[session.id] ?: 0L,
        interactions.filter { it.threadId == session.id && it.occurredAtMillis <= now }.maxOfOrNull { it.occurredAtMillis } ?: 0L)
        .filter { it > 0 && it <= now }.maxOrNull() ?: 0L

/** A chat paused on an approval or question, with recent activity, is waiting for the user right now. Such a chat leads every list.
 * A stale request (no activity for two days) is not treated as urgent, so it cannot hold the top place forever. */
fun waitingForUser(session: AgentSession, activityAt: Long, now: Long): Boolean =
    session.attention != null && activityAt > 0 && now - activityAt <= PRIORITY_ACTIVITY_WINDOW_MS

/** Newest first, but chats that wait for the user come before everything else (newest request first). */
fun newestSessions(sessions: List<AgentSession>, lastOpened: Map<String, Long>, now: Long,
    interactions: List<ChatInteraction> = emptyList()): List<AgentSession> {
    val unique = sessions.distinctBy { it.id }
    val observed = recentChatInteractions(interactions, now).groupBy { it.threadId }
    val activity = unique.associate { it.id to sessionActivityAt(it, lastOpened, now, observed[it.id].orEmpty()) }
    return unique.sortedWith(compareByDescending<AgentSession> { waitingForUser(it, activity.getValue(it.id), now) }
        .thenByDescending { activity.getValue(it.id) }.thenBy { it.id })
}

/** The rolling 48 hours, with twice the weight for observed Watch interactions in the latest 24 hours, filled to
 * [PRIORITY_MIN_CHATS] with the next most recently active chats and capped at [PRIORITY_MAX_CHATS].
 * Backend activity supplies recency, never an invented interaction count. Pins/status cannot keep an inactive
 * chat here: a stale chat only appears as filler, in recency order, and only while fewer than the minimum are fresh.
 * Ongoing work still keeps its actual status label.
 */
fun prioritySessions(
    sessions: List<AgentSession>,
    alerts: List<AgentAlert>,
    lastOpened: Map<String, Long>,
    now: Long = System.currentTimeMillis(),
    interactions: List<ChatInteraction> = emptyList(),
): List<PriorityEntry> {
    val unique = sessions.distinctBy { it.id }
    val observed = recentChatInteractions(interactions, now).groupBy { it.threadId }
    val scores = observed.mapValues { (_, items) -> items.sumOf {
        when (now - it.occurredAtMillis) {
            in 0..CHAT_ACTIVITY_DAY_MS -> 2
            in (CHAT_ACTIVITY_DAY_MS + 1)..PRIORITY_ACTIVITY_WINDOW_MS -> 1
            else -> 0
        }
    } }
    val activity = unique.associate { it.id to sessionActivityAt(it, lastOpened, now, observed[it.id].orEmpty()) }
    fun reasonFor(session: AgentSession, recent: Boolean) = when {
        session.attention != null -> PriorityReason.NEEDS_YOU
        session.status == SessionStatus.ACTIVE -> PriorityReason.WORKING
        hasUnreadReply(session.id, alerts, lastOpened) -> PriorityReason.NEW_REPLY
        session.status == SessionStatus.ERROR -> PriorityReason.ERROR
        session.pinned -> PriorityReason.PINNED
        (scores[session.id] ?: 0) > 0 -> PriorityReason.USED_RECENTLY
        !recent -> if (isOpenInChrome(session)) PriorityReason.OPEN_IN_CHROME else PriorityReason.EARLIER
        else -> PriorityReason.RECENT
    }
    val fresh = unique.mapNotNull { session ->
        val activityAt = activity.getValue(session.id)
        val recent = activityAt > 0 && now - activityAt <= PRIORITY_ACTIVITY_WINDOW_MS
        if (!recent && !isOpenInChrome(session)) return@mapNotNull null
        PriorityEntry(session, reasonFor(session, recent))
    }.sortedWith(compareByDescending<PriorityEntry> { waitingForUser(it.session, activity.getValue(it.session.id), now) }
        // Among chats that wait for the user the newest request comes first; Watch use does not outrank a pending approval.
        .thenByDescending { if (waitingForUser(it.session, activity.getValue(it.session.id), now)) activity.getValue(it.session.id) else 0L }
        // A chat that is working right now always ranks above every idle one, however much the idle chats were used on the
        // Watch. Only a chat waiting for the user outranks it. Watch use and recency only order chats within the same group.
        .thenByDescending { it.session.status == SessionStatus.ACTIVE }
        .thenByDescending {
        // Newly available pages must not be buried below dozens of frequently used chats.
        // Keep status labels and real activity clocks separate from this availability rank.
        isOpenInChrome(it.session) && (activity.getValue(it.session.id) == 0L ||
            now - activity.getValue(it.session.id) > PRIORITY_ACTIVITY_WINDOW_MS)
    }.thenByDescending { scores[it.session.id] ?: 0 }
        .thenByDescending { if (it.reason == PriorityReason.OPEN_IN_CHROME) now else activity.getValue(it.session.id) }
        .thenBy { it.session.id })
        .take(PRIORITY_MAX_CHATS)
    if (fresh.size >= PRIORITY_MIN_CHATS) return fresh
    // Too few chats were active lately: top up with the newest dated ones. Unknown or future times never qualify.
    val listed = fresh.mapTo(HashSet()) { it.session.id }
    val earlier = unique.filter { it.id !in listed && activity.getValue(it.id) > 0 }
        .sortedWith(compareByDescending<AgentSession> { activity.getValue(it.id) }.thenBy { it.id })
        .take(PRIORITY_MIN_CHATS - fresh.size)
        .map { PriorityEntry(it, reasonFor(it, recent = false)) }
    return fresh + earlier
}

/** Past is a view, never an archive/delete: chats active in the last 7 days that Priority does not list.
 * All and Pinned retain older or undated chats. */
fun pastSessions(sessions: List<AgentSession>, lastOpened: Map<String, Long>, now: Long,
    interactions: List<ChatInteraction> = emptyList()): List<AgentSession> {
    val observed = recentChatInteractions(interactions, now).groupBy { it.threadId }
    val inPriority = prioritySessions(sessions, emptyList(), lastOpened, now, interactions).mapTo(HashSet()) { it.session.id }
    return newestSessions(sessions, lastOpened, now, interactions).filter {
        val activityAt = sessionActivityAt(it, lastOpened, now, observed[it.id].orEmpty())
        it.id !in inPriority && activityAt > 0 && now - activityAt <= PAST_ACTIVITY_WINDOW_MS
    }
}

/** A permission card is waiting on this chat. The agent is paused for the user, so the row must not say it is thinking. */
fun AgentSession.needsApproval(): Boolean = attention == "approval"

/** The agent asked a question (Codex or a T3 "Input requested" card) and waits for the answer: paused, not thinking. */
fun AgentSession.needsAnswer(): Boolean = attention == "question"

/** A T3 secret card waits on the desktop; only the desktop can answer it, so the row says where to go. */
fun AgentSession.needsDesktopSecret(): Boolean = attention == "secret"

/** Activity and the channel's present capabilities are separate facts. */
fun sessionActivityLabel(session: AgentSession): String = if (session.needsApproval()) "Approval"
    else if (session.needsAnswer()) "Answer needed"
    else if (session.needsDesktopSecret()) "Needs secret on desktop" else when (session.status) {
    SessionStatus.ACTIVE -> if (session.compacting) "Compacting session" else "Thinking"
    SessionStatus.IDLE -> "Idle"
    SessionStatus.ERROR -> "Error"
    SessionStatus.NOT_LOADED -> if (session.canAcceptDirectInput || session.watchReady) "Idle" else "Open to connect"
}

/** The source of each clock stays explicit: activity is not time spent idle. */
internal fun sessionRecencyLabel(session: AgentSession, lastOpened: Long?, now: Long): String {
    val opened = lastOpened?.takeIf { it in 1..now }
    val activity = session.updatedAtMillis.takeIf { it in 1..now }
    return when {
        opened != null -> "Opened on Watch ${relativeAge(opened, now)}"
        activity != null -> "Last activity ${relativeAge(activity, now)} · Not opened on Watch"
        else -> "Not opened on Watch"
    }
}

private fun relativeAge(at: Long, now: Long): String =
    if (now - at < 60_000) "just now" else "${shortAgo(at, now)} ago"

fun sessionAvailabilityLabel(session: AgentSession): String = buildString {
    append(when {
        session.canAcceptDirectInput -> "Text available"
        session.source == "cloud" || session.source == "dot" -> "Text unavailable"
        else -> "Text availability unknown"
    })
    session.voiceReady?.let { append(if (it) " · Voice available" else " · Voice unavailable") }
}

/** Secondary row label for browser-route chats; null for Mac chats. */
fun sourceLabel(source: String?): String? = when (source) {
    "cloud" -> "Cloud"
    "dot" -> "Dot"
    "t3" -> "T3"
    else -> null
}

/** Check-status is only offered in the chat the unconfirmed request belongs to. */
fun canCheckDeliveryHere(canCheck: Boolean, pendingThreadId: String?, chatThreadId: String?): Boolean =
    canCheck && pendingThreadId == chatThreadId
