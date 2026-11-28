package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Share only a pending PUT. A later callback still repairs a lost registration on the relay. */
internal class FcmRegistrationUpdates(private val scope: CoroutineScope) {
    private data class Pending(val pairing: Pairing, val installationId: String, val write: Deferred<Unit>)
    private var pending: Pending? = null

    suspend fun update(pairing: Pairing, installationId: String, send: suspend () -> Unit) {
        val write = synchronized(this) {
            val previous = pending
            if (previous != null && !previous.write.isCompleted && previous.pairing == pairing && previous.installationId == installationId) {
                previous.write
            } else {
                // An earlier installation ID must finish before its replacement, even if WorkManager cancels its waiter.
                scope.async(start = CoroutineStart.LAZY) { previous?.write?.join(); send() }.also { next ->
                    pending = Pending(pairing, installationId, next)
                    next.invokeOnCompletion { synchronized(this) { if (pending?.write === next) pending = null } }
                    next.start()
                }
            }
        }
        write.await()
    }
}
