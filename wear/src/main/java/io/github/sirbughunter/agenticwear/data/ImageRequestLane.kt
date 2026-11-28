package io.github.sirbughunter.agenticwear.data

import java.util.ArrayDeque
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One transfer at a time. When it finishes, an opened viewer precedes waiting previews. */
internal class ImageRequestLane {
    private val lock = Any()
    private val viewers = ArrayDeque<CompletableDeferred<Unit>>()
    private val previews = ArrayDeque<CompletableDeferred<Unit>>()
    private var busy = false

    suspend fun <T> run(viewer: Boolean, block: suspend () -> T): T {
        val permit = CompletableDeferred<Unit>()
        val queue = if (viewer) viewers else previews
        val immediate = synchronized(lock) {
            if (busy) {
                queue.addLast(permit)
                false
            } else {
                busy = true
                true
            }
        }
        try {
            if (!immediate) permit.await()
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            val next = synchronized(lock) {
                // A queued cancellation only withdraws itself. The owner hands off its slot.
                if (queue.remove(permit)) null
                else (viewers.pollFirst() ?: previews.pollFirst()).also { if (it == null) busy = false }
            }
            next?.complete(Unit)
        }
    }
}
