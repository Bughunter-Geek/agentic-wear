package io.github.sirbughunter.agenticwear.model

enum class SubmissionPhase { SENDING, QUEUED, ACCEPTED, RUNNING, COMPLETED, FAILED, UNCERTAIN }

data class SubmittedTurn(
    val requestId: String,
    val threadId: String?,
    val text: String,
    val createdAtMillis: Long,
    val phase: SubmissionPhase = SubmissionPhase.SENDING,
    val nativeTurnId: String? = null,
    val nativeMessageId: String? = null,
    /** Host event time; keep delayed idle inventory from hiding a newer running event. */
    val statusObservedAtMillis: Long = 0L,
) {
    fun matches(message: ChatMessage): Boolean = message.role == ChatRole.USER &&
        (message.watchRequestId == requestId || message.id == requestId || message.id == nativeMessageId ||
            (nativeTurnId != null && message.turnId == nativeTurnId && message.text == text) ||
            (threadId?.startsWith("t3:") == true && message.text == text))

    fun progress(next: SubmissionPhase, thread: String? = threadId, turn: String? = nativeTurnId, observedAtMillis: Long = 0L): SubmittedTurn {
        if (phase == SubmissionPhase.COMPLETED) return copy(threadId = thread ?: threadId, nativeTurnId = turn ?: nativeTurnId)
        val resolved = when {
            observedAtMillis > 0L && observedAtMillis < statusObservedAtMillis -> phase
            phase == SubmissionPhase.FAILED && next != SubmissionPhase.COMPLETED -> phase
            phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING) && next in setOf(SubmissionPhase.SENDING, SubmissionPhase.QUEUED) -> phase
            phase == SubmissionPhase.RUNNING && next == SubmissionPhase.ACCEPTED -> phase
            else -> next
        }
        return copy(threadId = thread ?: threadId, nativeTurnId = turn ?: nativeTurnId, phase = resolved,
            statusObservedAtMillis = maxOf(statusObservedAtMillis, observedAtMillis))
    }

    fun reconcile(snapshot: ChatSnapshot): SubmittedTurn {
        if (threadId != snapshot.threadId) return this
        val userIndex = snapshot.messages.indexOfLast(::matches)
        val user = snapshot.messages.getOrNull(userIndex)
        val turn = user?.turnId ?: nativeTurnId ?: return this
        fun answers(message: ChatMessage) = message.role == ChatRole.ASSISTANT && message.phase == ChatPhase.FINAL_ANSWER && !message.truncated
        // A Dot is one linear conversation without turns of its own. A spoken message can land between
        // a typed one and its answer, so any finished Dot message after ours answers it.
        val laterDotAnswer = threadId.startsWith("dot:") && userIndex >= 0 &&
            snapshot.messages.drop(userIndex + 1).any(::answers)
        val final = laterDotAnswer || snapshot.messages.any { it.turnId == turn && answers(it) }
        val running = snapshot.status == SessionStatus.ACTIVE && snapshot.generatedAtMillis >= statusObservedAtMillis &&
            snapshot.messages.lastOrNull()?.turnId == turn
        return copy(nativeTurnId = turn, nativeMessageId = user?.id ?: nativeMessageId,
            statusObservedAtMillis = if (running) maxOf(statusObservedAtMillis, snapshot.generatedAtMillis) else statusObservedAtMillis,
            phase = when {
                final || phase == SubmissionPhase.COMPLETED -> SubmissionPhase.COMPLETED
                phase == SubmissionPhase.FAILED && user == null -> phase
                running -> SubmissionPhase.RUNNING
                user != null && phase in setOf(SubmissionPhase.SENDING, SubmissionPhase.UNCERTAIN, SubmissionPhase.FAILED) -> SubmissionPhase.ACCEPTED
                else -> phase
            })
    }
}

/** Retain the local echo until its exact request/turn has a canonical user message. */
fun submittedChatMessages(snapshot: ChatSnapshot?, submissions: List<SubmittedTurn>, awaitingHistory: String? = null): List<ChatMessage> {
    val messages = snapshot?.messages.orEmpty().toMutableList()
    for (submission in submissions) {
        if (snapshot != null && submission.threadId != snapshot.threadId) continue
        // The receipt can turn up first in a clipped push. The Watch already has the exact text it sent.
        val previewIndex = messages.indexOfFirst { row ->
            row.role == ChatRole.USER && row.kind == ChatMessageKind.MESSAGE && row.truncated &&
                (row.watchRequestId == submission.requestId ||
                    (row.watchRequestId == null && (row.id == submission.requestId || row.id == submission.nativeMessageId)))
        }
        if (previewIndex >= 0) {
            val preview = messages[previewIndex]
            if (submission.text.startsWith(preview.text)) {
                messages[previewIndex] = preview.copy(text = submission.text, truncated = false)
            }
            continue
        }
        val fresh = submission.requestId == awaitingHistory &&
            submission.phase !in setOf(SubmissionPhase.FAILED, SubmissionPhase.UNCERTAIN) &&
            (snapshot?.generatedAtMillis ?: 0L) - submission.createdAtMillis <= STALE_REPLY_NOTICE_MILLIS
        if (messages.any { row -> submission.matches(row) &&
                (!fresh || row.watchRequestId == null || row.watchRequestId == submission.requestId) }) continue
        // A receipt and older history may arrive before the queued row. Keep the just-shown bubble at the tail.
        // Only the open screen that witnessed this send may do this; reopened history follows the host as usual.
        if (fresh && messages.none { it.turnId == submission.nativeTurnId && it.role == ChatRole.ASSISTANT &&
                it.phase == ChatPhase.FINAL_ANSWER && submission.phase == SubmissionPhase.COMPLETED }) {
            val localId = "watch-local-${submission.requestId}"
            messages.add(ChatMessage(localId, submission.nativeTurnId ?: localId, ChatRole.USER, submission.text,
                ChatPhase.UNKNOWN, watchRequestId = submission.requestId))
            continue
        }
        val turnIndex = messages.indexOfFirst { it.turnId == submission.nativeTurnId }
        // The canonical history owns completed turns; a stale failed/uncertain echo must not trail newer messages.
        if (submission.phase in setOf(SubmissionPhase.COMPLETED, SubmissionPhase.UNCERTAIN, SubmissionPhase.FAILED)) continue
        // Delivered, and the chat has stopped since: the host's history owns the message. When it is missing, the
        // history window has moved past it; an echo would only reappear under newer messages.
        if (snapshot?.hasReadyHistory == true && submission.deliveredAndSettled(snapshot.status, snapshot.generatedAtMillis)) continue
        // Once the history has shown the host's own copy, or long after delivery, a missing message means the
        // history window moved past it, also while a later turn is running.
        if (submission.historyOwns(snapshot?.generatedAtMillis ?: 0L)) continue
        if (isSuperseded(submission, submissions)) continue
        val echo = ChatMessage("watch-local-${submission.requestId}", submission.nativeTurnId ?: "watch-local-${submission.requestId}",
            ChatRole.USER, submission.text, ChatPhase.UNKNOWN, watchRequestId = submission.requestId)
        messages.add(if (turnIndex >= 0) turnIndex else messages.size, echo)
    }
    return messages
}

/** Preserve a bubble's Compose slot when the host supplies its own message id. Only exact identities qualify. */
internal fun outgoingRowKeys(messages: List<ChatMessage>, submissions: List<SubmittedTurn>,
    draftIds: Map<String, String>): Map<String, String> {
    if (submissions.isEmpty() && messages.none { it.role == ChatRole.USER && it.watchRequestId != null }) return emptyMap()
    val byNativeId = submissions.mapNotNull { s -> s.nativeMessageId?.let { it to s.requestId } }.toMap()
    val byRequest = submissions.associateBy { it.requestId }
    val nativeIds = messages.mapTo(mutableSetOf()) { it.id }
    val claimed = mutableSetOf<String>()
    return buildMap {
        for (message in messages) {
            if (message.role != ChatRole.USER) continue
            val request = message.watchRequestId ?: byNativeId[message.id] ?: byRequest[message.id]?.requestId ?: continue
            val key = "watch-local-${draftIds[request] ?: request}"
            if ((key == message.id || key !in nativeIds) && claimed.add(key)) put(message.id, key)
        }
    }
}

fun submissionPhaseFromWire(value: String): SubmissionPhase? = when (value) {
    "queued", "waiting", "paused" -> SubmissionPhase.QUEUED
    "dispatching" -> SubmissionPhase.SENDING
    "accepted" -> SubmissionPhase.ACCEPTED
    "running" -> SubmissionPhase.RUNNING
    "completed" -> SubmissionPhase.COMPLETED
    "failed", "expired" -> SubmissionPhase.FAILED
    "uncertain", "reconnecting" -> SubmissionPhase.UNCERTAIN
    else -> null
}

/** Fresh stopped activity changes presentation, never delivery/failure/completion state. */
fun SubmittedTurn.hasNewerStoppedActivity(status: SessionStatus?, observedAtMillis: Long): Boolean =
    status in setOf(SessionStatus.IDLE, SessionStatus.ERROR) &&
        observedAtMillis > (statusObservedAtMillis.takeIf { it > 0L } ?: createdAtMillis)

/** The host took the message and the chat has stopped since. Presentation only; the record itself is unchanged. */
fun SubmittedTurn.deliveredAndSettled(status: SessionStatus?, observedAtMillis: Long): Boolean =
    phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING) && hasNewerStoppedActivity(status, observedAtMillis)

/** Delivered and either already matched to the host's message or older than the notice window. */
fun SubmittedTurn.historyOwns(nowMillis: Long): Boolean =
    phase in setOf(SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING) &&
        (nativeMessageId != null || nowMillis - createdAtMillis > STALE_REPLY_NOTICE_MILLIS)

/** "Reply not received" is about a turn that just stopped; after this long it no longer describes the chat. */
const val STALE_REPLY_NOTICE_MILLIS = 30 * 60 * 1000L

fun submissionStatusLabel(submission: SubmittedTurn, checking: Boolean, snapshot: ChatSnapshot?,
    status: SessionStatus? = snapshot?.status, observedAtMillis: Long = snapshot?.generatedAtMillis ?: 0L,
): String = when (submission.phase) {
    SubmissionPhase.SENDING -> "Sending…"
    SubmissionPhase.QUEUED -> "Queued · waiting to start"
    SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING -> when {
        // Idle and reply history travel independently. Only an explicit error indicates a problem.
        submission.hasNewerStoppedActivity(status, observedAtMillis) ->
            if (status == SessionStatus.ERROR) "Reply not received · check status" else "Sent · syncing reply"
        submission.phase == SubmissionPhase.RUNNING -> "Thinking"
        else -> "Sent · awaiting response"
    }
    SubmissionPhase.COMPLETED -> if (snapshot?.messages?.any { it.turnId == submission.nativeTurnId && it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER && !it.truncated } == true) "Reply received" else "Reply ready · syncing history"
    SubmissionPhase.FAILED -> "Needs attention · message preserved"
    SubmissionPhase.UNCERTAIN -> if (checking) "Checking delivery…" else "Delivery unconfirmed · check status"
}

/** Completed feedback yields to a later native turn, while an unseen reply remains syncing. */
fun currentSubmission(snapshot: ChatSnapshot?, submissions: List<SubmittedTurn>): SubmittedTurn? {
    val latest = submissions.lastOrNull() ?: return null
    // A delivered turn that stopped without a reply long ago (for example interrupted by a later message) is history.
    if (snapshot != null && latest.deliveredAndSettled(snapshot.status, snapshot.generatedAtMillis) &&
        snapshot.generatedAtMillis - latest.createdAtMillis > STALE_REPLY_NOTICE_MILLIS) return null
    if (latest.phase != SubmissionPhase.COMPLETED || snapshot == null) return latest
    val ownLastIndex = snapshot.messages.indexOfLast { it.turnId == latest.nativeTurnId || latest.matches(it) }
    if (ownLastIndex >= 0 && snapshot.messages.drop(ownLastIndex + 1).any { it.turnId != latest.nativeTurnId }) return null
    if (ownLastIndex < 0 && latest.nativeMessageId != null && snapshot.messages.isNotEmpty()) return null
    return latest
}

fun terminalSubmissionPhase(kind: String, deliveryState: String, current: SubmissionPhase): SubmissionPhase =
    if (kind == "terminal.completed") SubmissionPhase.COMPLETED
    else submissionPhaseFromWire(deliveryState) ?: if (current == SubmissionPhase.UNCERTAIN) current else SubmissionPhase.FAILED

private val LIVE_PHASES = setOf(SubmissionPhase.QUEUED, SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING, SubmissionPhase.COMPLETED)

/**
 * A failed/uncertain send is superseded once a newer send in the same thread got through; an
 * in-flight one is superseded once a newer send in the same thread COMPLETED (turns are sequential).
 */
fun isSuperseded(item: SubmittedTurn, all: List<SubmittedTurn>): Boolean {
    val newer = all.filter { it.requestId != item.requestId && it.threadId == item.threadId && it.createdAtMillis > item.createdAtMillis }
    return when (item.phase) {
        SubmissionPhase.FAILED, SubmissionPhase.UNCERTAIN -> newer.any { it.phase in LIVE_PHASES }
        SubmissionPhase.SENDING, SubmissionPhase.QUEUED, SubmissionPhase.ACCEPTED, SubmissionPhase.RUNNING ->
            newer.any { it.phase == SubmissionPhase.COMPLETED }
        SubmissionPhase.COMPLETED -> false
    }
}

/** Submissions worth showing as status/echo: stale failed/uncertain ones are hidden. */
fun visibleSubmissions(all: List<SubmittedTurn>): List<SubmittedTurn> = all.filterNot { isSuperseded(it, all) }

const val COMPLETED_RETENTION_MILLIS = 60 * 60 * 1000L
const val STALE_SEND_RETENTION_MILLIS = 24 * 60 * 60 * 1000L

/** An encrypted outbox record owns its metadata until its exact receipt or explicit dismissal. */
fun pruneSubmittedTurns(items: List<SubmittedTurn>, nowMillis: Long,
    outboxRequestIds: Set<String> = emptySet()): List<SubmittedTurn> = items.filter { item ->
    if (item.requestId in outboxRequestIds) return@filter true
    // A definitive late failure must remain reviewable after its encrypted
    // outbox pin is cleared. Keep creation time for chronological ordering.
    val retentionStart = if (item.phase == SubmissionPhase.FAILED)
        maxOf(item.createdAtMillis, item.statusObservedAtMillis) else item.createdAtMillis
    val age = nowMillis - retentionStart
    when (item.phase) {
        SubmissionPhase.FAILED, SubmissionPhase.UNCERTAIN -> !isSuperseded(item, items) && age <= STALE_SEND_RETENTION_MILLIS
        // A completed send also stays while it is what supersedes an older record that cannot be pruned yet
        // (a saved delivery); dropping it would bring the older one's echo and status back.
        SubmissionPhase.COMPLETED -> (age <= COMPLETED_RETENTION_MILLIS || items.any { older ->
            older.requestId in outboxRequestIds && older.threadId == item.threadId && older.createdAtMillis < item.createdAtMillis &&
                older.phase != SubmissionPhase.COMPLETED }) &&
            items.none { it.requestId != item.requestId && it.threadId == item.threadId && it.createdAtMillis > item.createdAtMillis }
        else -> !isSuperseded(item, items) && age <= STALE_SEND_RETENTION_MILLIS
    }
}

/** Enforce the display/history bound without evicting a still-recoverable outbox identity. */
fun boundedSubmittedTurns(items: List<SubmittedTurn>, nowMillis: Long,
    outboxRequestIds: Set<String>, limit: Int = 16): List<SubmittedTurn> {
    val retained = pruneSubmittedTurns(items, nowMillis, outboxRequestIds)
    val protectedCount = retained.count { it.requestId in outboxRequestIds }
    check(protectedCount <= limit) { "Too many saved deliveries; keep their identities until resolved." }
    var toRemove = (retained.size - limit).coerceAtLeast(0)
    return retained.filter { item ->
        if (item.requestId !in outboxRequestIds && toRemove > 0) {
            toRemove--
            false
        } else true
    }
}

/** Local dismissal only; nothing is sent. */
fun dismissSubmittedTurn(items: List<SubmittedTurn>, requestId: String): List<SubmittedTurn> =
    items.filterNot { it.requestId == requestId }

data class DismissResult(val items: List<SubmittedTurn>, val clearPendingDelivery: Boolean)

/** Dismissing also abandons the unconfirmed delivery tracked for the same request; other chats are untouched. */
fun dismissStuckSend(items: List<SubmittedTurn>, pendingRequestId: String?, requestId: String): DismissResult =
    DismissResult(dismissSubmittedTurn(items, requestId), pendingRequestId != null && pendingRequestId == requestId)
