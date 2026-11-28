package io.github.sirbughunter.agenticwear.notification

import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** The open chat is polled about every 18 s; a longer silence means nobody was watching it. */
internal const val LIVE_CHAT_WINDOW_MILLIS = 45_000L

/** One finished reply makes one sound, whether its text or its alert reaches the Watch first. */
internal const val ARRIVAL_REPEAT_WINDOW_MILLIS = 20_000L

internal fun arrivalAlreadyAnnounced(nowMillis: Long, lastMillis: Long?): Boolean =
    lastMillis != null && nowMillis - lastMillis in 0 until ARRIVAL_REPEAT_WINDOW_MILLIS

/** The newest reply in a chat's history, ignoring progress notes and permission cards. */
internal fun newestReply(snapshot: ChatSnapshot) = snapshot.messages.lastOrNull {
    it.role == ChatRole.ASSISTANT && it.kind == ChatMessageKind.MESSAGE && it.phase != ChatPhase.COMMENTARY
}

/**
 * Notices the moment a finished reply appears in the chat the user is watching, so its sound plays with
 * the text instead of with the later alert, and in chats that send no alert at all.
 * The first history seen after opening a chat, or after a pause, is only a baseline: old replies stay silent.
 */
internal class ReplyArrivalDetector {
    private var threadId: String? = null
    private val announced = LinkedHashSet<String>()
    private var seenAtMillis = 0L

    @Synchronized
    fun observe(snapshot: ChatSnapshot, nowMillis: Long): Boolean {
        // A reply arrives first in a short preview of the history, where long messages are cut short.
        // That preview is what the user sees appear, so it counts; waiting for full history delays the sound.
        if (snapshot.historyLoading) return false
        val watching = threadId == snapshot.threadId && nowMillis - seenAtMillis in 0..LIVE_CHAT_WINDOW_MILLIS
        val newest = newestReply(snapshot)?.id
        threadId = snapshot.threadId
        seenAtMillis = nowMillis
        if (!watching) {
            announced.clear()
            rememberShownReplies(snapshot)
            return false
        }
        // While the agent works the newest text may still change; the reply counts once the chat is idle.
        if (snapshot.status != SessionStatus.IDLE || newest == null) return false
        val isNew = newest !in announced
        rememberShownReplies(snapshot)
        return isNew
    }

    private fun rememberShownReplies(snapshot: ChatSnapshot) {
        for (row in snapshot.messages) {
            if (row.role == ChatRole.ASSISTANT && row.kind == ChatMessageKind.MESSAGE && row.phase != ChatPhase.COMMENTARY)
                announced.add(row.id)
        }
        while (announced.size > 256) announced.remove(announced.first())
    }

    /**
     * A read of an unchanged chat is answered "unchanged" instead of being resent (since Watch 334). That is the
     * stored snapshot seen again: it keeps the chat watched, so the reply that ends a long silent turn is still noticed.
     */
    fun observeUnchanged(stored: ChatSnapshot?, selectedThreadId: String?, threadId: String, revision: String, nowMillis: Long) {
        val shown = stored?.takeIf { it.threadId == threadId && it.threadId == selectedThreadId && it.revision == revision } ?: return
        observe(shown, nowMillis)
    }
}

/** A finished reply the user watched arrive in the open chat. */
internal data class ReplyArrived(val threadId: String, val replyId: String, val atMillis: Long)

/** Carries watched arrivals from whichever repository instance saw them to the open chat. */
internal object ReplyArrivals {
    private val arrivals = MutableSharedFlow<ReplyArrived>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<ReplyArrived> = arrivals
    fun announce(arrival: ReplyArrived) { arrivals.tryEmit(arrival) }
}

/** A reply whose full text has not loaded this long after it appeared is no longer read automatically. */
internal const val AUTO_READ_WINDOW_MILLIS = 30_000L

internal sealed interface AutoRead {
    data object Wait : AutoRead
    data object Drop : AutoRead
    data class Read(val message: ChatMessage) : AutoRead
}

/**
 * A reply first appears as a shortened preview; reading that would stop mid-sentence, so automatic
 * reading waits for the full text and gives up if the user leaves the chat or the moment has passed.
 */
internal fun autoReadReply(arrival: ReplyArrived, chat: ChatSnapshot?, selectedThreadId: String?, onChat: Boolean, nowMillis: Long): AutoRead {
    if (!onChat || selectedThreadId != arrival.threadId || nowMillis - arrival.atMillis !in 0..AUTO_READ_WINDOW_MILLIS) return AutoRead.Drop
    val reply = chat?.takeIf { it.threadId == arrival.threadId }?.messages?.firstOrNull { it.id == arrival.replyId } ?: return AutoRead.Wait
    return if (reply.truncated) AutoRead.Wait else if (reply.text.isBlank()) AutoRead.Drop else AutoRead.Read(reply)
}

/**
 * The answer to read while it is still being written: in the open, working chat, the newest assistant message of the
 * current turn that Codex started as the answer ([ChatMessage.liveAnswer]) or that already completed as one.
 * Progress notes are never chosen; chats that only label the answer at the end (T3) have none, and keep the
 * end-of-turn reading.
 */
internal fun liveAnswerToRead(chat: ChatSnapshot?, selectedThreadId: String?, onChat: Boolean): ChatMessage? {
    if (chat == null || !onChat || chat.threadId != selectedThreadId || chat.status != SessionStatus.ACTIVE || chat.historyLoading) return null
    val afterUser = chat.messages.indexOfLast { it.role == ChatRole.USER } + 1
    if (chat.partial && afterUser == 0) return null
    return chat.messages.subList(afterUser.coerceAtMost(chat.messages.size), chat.messages.size).lastOrNull {
        it.role == ChatRole.ASSISTANT && it.kind == ChatMessageKind.MESSAGE && it.phase != ChatPhase.COMMENTARY &&
            (it.liveAnswer || it.phase == ChatPhase.FINAL_ANSWER)
    }
}

/** The message's text is final: Codex completed it as the answer, or the turn is over, and its full text is here. */
internal fun liveAnswerFinished(chat: ChatSnapshot, message: ChatMessage): Boolean =
    !message.truncated && (message.phase == ChatPhase.FINAL_ANSWER || chat.status == SessionStatus.IDLE)

internal sealed interface StreamStep {
    /** Nothing new that is safe to read yet. */
    data object Wait : StreamStep
    /** [more] sentences can be read; [complete] when they are the last ones. */
    data class Append(val more: List<String>, val complete: Boolean) : StreamStep
    /** Text already handed to the voice changed from sentence [from] on: stop, and read the final text from there. */
    data class Rewritten(val from: Int) : StreamStep
}

/**
 * What to hand the voice next, given the sentences [sent] so far and the reply's sentences [texts] now. Until the
 * reply is [finished] its last sentence may still grow, so only the ones before it are read.
 */
internal fun planStreamingRead(sent: List<String>, texts: List<String>, finished: Boolean): StreamStep {
    val ready = if (finished) texts else texts.dropLast(1)
    val common = minOf(sent.size, ready.size)
    val differs = (0 until common).firstOrNull { sent[it] != ready[it] }
    if (differs != null) return StreamStep.Rewritten(differs)
    // A shorter preview of the same text can arrive after the full text: wait for more.
    if (ready.size < sent.size) return if (finished) StreamStep.Rewritten(ready.size) else StreamStep.Wait
    val more = ready.drop(sent.size)
    return if (more.isEmpty() && !finished) StreamStep.Wait else StreamStep.Append(more, finished)
}

/**
 * The next T3 update to read during a turn: the oldest fully written assistant message after your newest message
 * that has not been read yet. Only while the agent works; the end-of-turn reading covers the rest.
 */
internal fun turnUpdateToRead(chat: ChatSnapshot, seen: Set<String>, scheduled: (String) -> Boolean = { false }): ChatMessage? {
    if (chat.status != SessionStatus.ACTIVE || chat.historyLoading) return null
    val afterUser = chat.messages.indexOfLast { it.role == ChatRole.USER } + 1
    if (chat.partial && afterUser == 0) return null
    return chat.messages.drop(afterUser).firstOrNull {
        it.role == ChatRole.ASSISTANT && it.kind == ChatMessageKind.MESSAGE && it.settled && !it.truncated &&
            it.text.isNotBlank() && it.id !in seen && !scheduled(it.id)
    }
}

/** The first complete history fills in older progress behind the opening preview. Only later updates are new. */
internal class TurnUpdateWindow {
    private var thread: String? = null
    private var opening: Set<String>? = null
    private val seen = LinkedHashSet<String>()

    fun reset() { thread = null }

    fun next(chat: ChatSnapshot, visible: Boolean, canRead: Boolean, scheduled: (String) -> Boolean): ChatMessage? {
        if (thread != chat.threadId || !visible) {
            thread = chat.threadId
            seen.clear()
            chat.messages.filter { it.settled }.forEach { seen.add(it.id) }
            opening = if (chat.hasReadyHistory) null else chat.messages.mapTo(mutableSetOf()) { it.id }
            return null
        }
        opening?.let { initial ->
            if (!chat.hasReadyHistory) return null
            val anchor = chat.messages.indexOfLast { it.id in initial }
            val old = if (anchor < 0) chat.messages else chat.messages.take(anchor + 1)
            old.filter { it.id !in initial && it.settled }.forEach { seen.add(it.id) }
            opening = null
        }
        if (!canRead) return null
        val next = turnUpdateToRead(chat, seen, scheduled) ?: return null
        seen.add(next.id)
        while (seen.size > 256) seen.remove(seen.first())
        return next
    }
}
