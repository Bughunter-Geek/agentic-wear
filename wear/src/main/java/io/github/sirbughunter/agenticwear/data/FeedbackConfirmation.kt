package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.FeedbackRating
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/** One foreground feedback request; replies may arrive through another repository's FCM inbox. */
internal class FeedbackConfirmation {
    private val lock = Any()
    private var active: Request? = null

    private class Request(
        val id: String,
        val threadId: String,
        val itemId: String,
        val rating: FeedbackRating,
        val reply: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    suspend fun await(
        requestId: String,
        threadId: String,
        itemId: String,
        rating: FeedbackRating,
        register: () -> Unit,
        sendAndPoll: suspend (Deferred<Unit>) -> Boolean,
    ) {
        val request = Request(requestId, threadId, itemId, rating)
        synchronized(lock) {
            check(active == null) { "Another feedback request is being confirmed" }
            active = request
            register()
        }
        try {
            // Includes network route setup, POST retries, inbox mutex contention and each HTTP fetch.
            // The inner reply poll may have its own deadline but can never extend this one.
            val confirmed = withTimeoutOrNull(FEEDBACK_TOTAL_TIMEOUT_MS) { sendAndPoll(request.reply) }
            if (confirmed != true) {
                // A matching ACK crossing the deadline wins; never infer success from a POST alone.
                if (request.reply.isCompleted) request.reply.await()
                else error(FEEDBACK_UNCONFIRMED_MESSAGE)
            }
        } finally {
            synchronized(lock) { if (active === request) active = null }
        }
    }

    /** Apply persistence before waking the waiter, so a confirmed thumb is already durable. */
    fun accept(requestId: String, threadId: String, itemId: String, rating: FeedbackRating, persist: () -> Unit): Boolean = synchronized(lock) {
        val request = active
        if (request != null && (request.id != requestId || request.threadId != threadId ||
                request.itemId != itemId || request.rating != rating)) return@synchronized false
        persist()
        request?.reply?.complete(Unit)
        true
    }

    fun reject(requestId: String, threadId: String, message: String, persist: () -> Unit): Boolean = synchronized(lock) {
        val request = active
        if (request != null && (request.id != requestId || request.threadId != threadId)) return@synchronized false
        persist()
        request?.reply?.completeExceptionally(IllegalStateException(message))
        true
    }

    companion object {
        const val FEEDBACK_TOTAL_TIMEOUT_MS = 34_000L
        // Leave a margin for an absolute deadline including network lease cleanup.
        const val FEEDBACK_POLL_TIMEOUT_MS = 33_500L
        const val FEEDBACK_UNCONFIRMED_MESSAGE =
            "Feedback is unconfirmed and may already have reached Codex. Check it on your Mac before rating again."
        const val FEEDBACK_NETWORK_UNCONFIRMED_MESSAGE =
            "Watch could not reach the relay to confirm feedback. It may have reached Codex; check on your Mac before rating again."
    }
}
