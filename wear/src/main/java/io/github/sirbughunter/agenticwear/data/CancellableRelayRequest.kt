package io.github.sirbughunter.agenticwear.data

import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine

/** HttpURLConnection is blocking; cancellation must return before its read/DNS timeout. */
internal suspend fun <T> withRelayConnection(
    open: () -> HttpURLConnection,
    request: (HttpURLConnection) -> T,
): T = suspendCancellableCoroutine { continuation ->
    val active = AtomicReference<HttpURLConnection?>()
    continuation.invokeOnCancellation {
        // Some implementations serialize disconnect with read. Never block the cancelling caller.
        active.get()?.let { connection ->
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { connection.disconnect() }
        }
    }
    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
        try {
            if (!continuation.isActive) return@dispatch
            val connection = open()
            active.set(connection)
            if (continuation.isActive) continuation.resume(request(connection))
        } catch (error: Exception) {
            continuation.resumeWithException(error)
        } finally {
            active.get()?.disconnect()
        }
    }
}
