package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.mergeChatSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** Shared by repository instances, including the foreground reader and FCM receiver. */
internal class ChatReadCoordinator {
    private val lock = Any()
    private var foreground: Request? = null
    private var pending: Request? = null
    val replyArrivals = io.github.sirbughunter.agenticwear.notification.ReplyArrivalDetector()

    private class Superseded : CancellationException("Chat read superseded")

    private class Request(
        val id: String,
        val threadId: String,
        val startedAtMillis: Long,
        val owner: Job,
        val reply: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    suspend fun read(
        preferences: AppPreferences,
        requestId: String,
        threadId: String,
        send: suspend () -> Unit,
        fetch: suspend () -> Unit,
    ): ChatSnapshot? = coroutineScope {
        val request = Request(requestId, threadId, 0L, coroutineContext.job)
        val previous = synchronized(lock) {
            val previous = foreground ?: pending
            foreground = request
            pending = request
            preferences.pendingChatRequestId = requestId
            preferences.lastReadyChatRequestId = null
            preferences.lastError = null
            previous
        }
        try {
            previous?.owner?.cancel(Superseded())
            coroutineContext.ensureActive()
            val received = try {
                awaitInboxReply(request.reply, SESSION_LIST_REFRESH_TIMEOUT_MS, send, fetch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (foreground === request && pending === request && preferences.lastError == null) {
                        preferences.recordChatOpeningError(requestId, threadId,
                            error.message ?: "Could not fetch complete chat history", System.currentTimeMillis())
                    }
                }
                throw error
            }
            synchronized(lock) {
                coroutineContext.ensureActive()
                if (foreground !== request) throw Superseded()
                if (!received && pending === request && preferences.lastError == null) {
                    preferences.recordChatOpeningError(requestId, threadId,
                        "Chat history couldn't be fully loaded. Check the connection and tap Retry.", System.currentTimeMillis())
                }
                if (received) preferences.chatSnapshot?.takeIf {
                    isReadyChatRead(requestId, threadId, it, preferences.lastReadyChatRequestId)
                } else null
            }
        } finally {
            synchronized(lock) {
                if (foreground === request) foreground = null
                clearPending(preferences, request)
            }
        }
    }

    suspend fun refresh(
        preferences: AppPreferences,
        requestId: String,
        threadId: String,
        nowMillis: Long,
        send: suspend () -> Unit,
    ) {
        try {
            coroutineScope {
                val request = Request(requestId, threadId, nowMillis, coroutineContext.job)
                val previous = synchronized(lock) {
                    // Keep ownership until read() exits, even if its reply has just been delivered.
                    if (foreground != null) return@coroutineScope
                    val previous = pending
                    if (previous != null && preferences.pendingChatRequestId == previous.id &&
                        nowMillis - previous.startedAtMillis < BACKGROUND_REFRESH_TIMEOUT_MS
                    ) return@coroutineScope
                    pending = request
                    preferences.pendingChatRequestId = requestId
                    previous
                }
                try {
                    previous?.owner?.cancel(Superseded())
                    coroutineContext.ensureActive()
                    send()
                } catch (error: Throwable) {
                    synchronized(lock) { clearPending(preferences, request) }
                    throw error
                }
                // A background request stays pending after sending, until its reply or expiry.
            }
        } catch (_: Superseded) {
            // Superseding this send is not cancellation of the long-lived stream caller.
            // Check outside the cancelled child scope so real caller cancellation still wins.
            currentCoroutineContext().ensureActive()
        }
    }

    fun receiveSnapshot(preferences: AppPreferences, snapshot: ChatSnapshot): Unit = synchronized(lock) {
        if (shouldAcceptChatSnapshot(
                selectedThreadId = preferences.selectedThreadId,
                pendingRequestId = preferences.pendingChatRequestId,
                // Merge enforces freshness while allowing an older full payload to hydrate a preview.
                currentGeneratedAtMillis = null,
                incomingThreadId = snapshot.threadId,
                incomingRequestId = snapshot.requestId,
                incomingGeneratedAtMillis = snapshot.generatedAtMillis,
            ) || preferences.isOwnedChatOpeningReply(snapshot)
        ) {
            val stored = mergeChatSnapshot(preferences.chatSnapshot, snapshot)
            preferences.saveChatSnapshot(stored, prepareForForeground = true)
            preferences.changeSubmittedTurns { items -> items.map { it.reconcile(stored) } }
            // Only a full, accepted payload may recover the error owned by this open.
            if (snapshot.hasReadyHistory && stored.hasReadyHistory) preferences.recoverChatOpeningError(snapshot)
        }
        val requestId = preferences.pendingChatRequestId ?: return@synchronized
        val request = pending
        if (snapshot.threadId != preferences.selectedThreadId ||
            (request != null && (request.id != requestId || request.threadId != snapshot.threadId))
        ) return@synchronized
        // Content freshness and read acknowledgement are independent: an older correlated
        // reply can acknowledge newer ready history without replacing it.
        if (snapshot.requestId == requestId && !snapshot.partial && snapshot.messages.none { it.truncated }) {
            preferences.lastReadyChatRequestId = requestId
        }
        if (isReadyChatRead(requestId, snapshot.threadId, preferences.chatSnapshot, preferences.lastReadyChatRequestId)) {
            // Persisted correlation still works if delivery outlives the in-memory owner.
            if (request != null) clearPending(preferences, request) else preferences.pendingChatRequestId = null
            request?.reply?.complete(Unit)
        }
    }

    fun receiveUnchanged(
        preferences: AppPreferences,
        requestId: String,
        threadId: String,
        revision: String,
    ): Boolean = synchronized(lock) {
        val current = preferences.chatSnapshot
        if (current == null || current.threadId != threadId || !current.hasReadyHistory || current.revision != revision) {
            return@synchronized false
        }
        val activeRequestId = preferences.pendingChatRequestId ?: return@synchronized false
        if (activeRequestId != requestId || threadId != preferences.selectedThreadId) {
            return@synchronized false
        }
        val request = pending
        if (request != null && (request.id != requestId || request.threadId != threadId)) {
            return@synchronized false
        }
        preferences.lastReadyChatRequestId = requestId
        if (request != null) clearPending(preferences, request) else preferences.pendingChatRequestId = null
        request?.reply?.complete(Unit)
        true
    }

    fun receiveError(preferences: AppPreferences, requestId: String, threadId: String, message: String, failedAtMillis: Long = 0L): Unit = synchronized(lock) {
        val request = pending
        if ((request != null && (request.id != requestId || request.threadId != threadId)) || !shouldAcceptChatError(
                preferences.selectedThreadId, preferences.pendingChatRequestId, threadId, requestId,
            )
        ) return@synchronized
        preferences.recordChatOpeningError(requestId, threadId, message, failedAtMillis)
        if (request != null) clearPending(preferences, request) else preferences.pendingChatRequestId = null
        request?.reply?.completeExceptionally(IllegalStateException(message))
    }

    fun clear(preferences: AppPreferences) {
        val previous = synchronized(lock) {
            val previous = listOfNotNull(foreground, pending).distinct()
            foreground = null
            pending = null
            preferences.pendingChatRequestId = null
            preferences.lastReadyChatRequestId = null
            preferences.chatSnapshot = null
            previous
        }
        previous.forEach { it.owner.cancel(CancellationException("Chat reads cleared")) }
    }

    // Only the owner can clear persisted state; an older coroutine may finish much later.
    private fun clearPending(preferences: AppPreferences, request: Request) {
        if (pending !== request) return
        pending = null
        if (preferences.pendingChatRequestId == request.id) preferences.pendingChatRequestId = null
    }

    private companion object {
        const val BACKGROUND_REFRESH_TIMEOUT_MS = 5_000L
    }
}
