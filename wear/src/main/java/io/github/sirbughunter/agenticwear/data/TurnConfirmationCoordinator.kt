package io.github.sirbughunter.agenticwear.data

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

/** One delivery attempt per request; repeated checks share its receipt and never resend. */
internal class TurnConfirmationCoordinator {
    private val active = ConcurrentHashMap<String, CompletableDeferred<String>>()
    fun contains(id: String): Boolean = active.containsKey(id)
    /** Join an already-running first delivery without creating another dispatch. */
    suspend fun joinIfActive(id: String): String? = active[id]?.await()
    suspend fun run(id: String, operation: suspend () -> String): String {
        val result = CompletableDeferred<String>()
        active.putIfAbsent(id, result)?.let { return it.await() }
        try {
            return operation().also { result.complete(it) }
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
            throw failure
        } finally {
            active.remove(id, result)
        }
    }
}
