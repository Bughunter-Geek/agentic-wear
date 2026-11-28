package io.github.sirbughunter.agenticwear.data

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

// A paginated desktop inventory can use the 30 s server deadline plus relay delivery.
internal const val SESSION_LIST_REFRESH_TIMEOUT_MS = 35_000L

/** A fetch or an unrelated push is not confirmation of this list request. */
internal class SessionListRefresher {
    private val replies = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun received(requestId: String?) {
        if (requestId != null) replies[requestId]?.complete(Unit)
    }

    suspend fun refresh(requestId: String, send: suspend () -> Unit, fetch: suspend () -> Unit): Boolean {
        val reply = CompletableDeferred<Unit>()
        check(replies.putIfAbsent(requestId, reply) == null)
        try {
            return awaitInboxReply(reply, SESSION_LIST_REFRESH_TIMEOUT_MS, send, fetch)
        } finally {
            replies.remove(requestId, reply)
        }
    }
}
