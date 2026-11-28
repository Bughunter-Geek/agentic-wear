package io.github.sirbughunter.agenticwear.data

import java.io.IOException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Serialize HTTP readers separately from local delivery: a stalled fetch must not block FCM. */
internal class InboxDelivery {
    private val readers = Mutex()
    private val deliveries = Mutex()

    suspend fun <T, R> fetchAndApply(fetch: suspend () -> T, apply: (T) -> R): R = readers.withLock {
        val result = fetch()
        this@InboxDelivery.apply { apply(result) }
    }

    suspend fun <T> apply(deliver: () -> T): T = deliveries.withLock { deliver() }
}

/** The reply, including one delivered by FCM, ends the wait and cancels the redundant HTTP poll. */
internal suspend fun awaitInboxReply(
    reply: Deferred<Unit>,
    timeoutMs: Long,
    send: suspend () -> Unit,
    fetch: suspend () -> Unit,
    initialPauseMs: Long = 150L,
    maxPauseMs: Long = 1_200L,
): Boolean {
    val safeInitial = initialPauseMs.coerceAtLeast(1L)
    val safeMax = maxPauseMs.coerceAtLeast(safeInitial)
    var lastFetchFailure: IOException? = null
    val received = withTimeoutOrNull(timeoutMs) {
        awaitReplyOrWork(reply) {
            send()
            var pause = safeInitial
            while (currentCoroutineContext().isActive && !reply.isCompleted) {
                try {
                    fetch()
                    lastFetchFailure = null
                } catch (error: IOException) {
                    // A radio/DNS transition is recoverable while the same request remains pending.
                    lastFetchFailure = error
                }
                if (!reply.isCompleted) delay(pause)
                pause = (pause * 2).coerceAtMost(safeMax)
            }
            reply.await()
        }
        true
    }
    if (received == true) return true
    lastFetchFailure?.let { throw it }
    return false
}

/** A matching push can finish a request even while its HTTP upload or poll is blocked. */
internal suspend fun awaitReplyOrWork(reply: Deferred<Unit>, work: suspend () -> Unit) = supervisorScope {
    val worker = async {
        try {
            work()
            Result.success(Unit)
        } catch (error: Exception) {
            Result.failure<Unit>(error)
        }
    }
    try {
        select<Unit> {
            reply.onAwait { }
            worker.onAwait { outcome ->
                coroutineContext.ensureActive()
                // The reply may have completed before its select handler runs.
                if (reply.isCompleted) reply.await() else outcome.getOrThrow()
            }
        }
    } finally {
        worker.cancel()
    }
}
