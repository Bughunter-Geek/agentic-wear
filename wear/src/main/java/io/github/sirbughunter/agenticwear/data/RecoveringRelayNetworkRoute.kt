package io.github.sirbughunter.agenticwear.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal data class RelayNetworkStatus(val internet: Boolean, val validated: Boolean, val directTransport: Boolean) {
    val validatedInternet: Boolean get() = internet && validated
    val validatedDirect: Boolean get() = validatedInternet && directTransport
}

internal interface RelayNetworkListener<N : Any> {
    fun available(network: N)
    fun capabilitiesChanged(network: N, usable: Boolean)
    fun lost(network: N)
    fun unavailable()
}

/** The platform boundary; request returns the release action for exactly that registration. */
internal interface RelayNetworkAccess<N : Any> {
    fun request(listener: RelayNetworkListener<N>): () -> Unit
    fun activeNetwork(): N?
    fun status(network: N): RelayNetworkStatus?
    fun open(url: URL, network: N?): HttpURLConnection
}

/** Connection-scoped recovery. No network from a suspended continuation is ever re-selected. */
internal class RecoveringRelayNetworkRoute<N : Any>(private val networks: RelayNetworkAccess<N>) : RelayNetworkRoute {
    private val lock = Any()
    private var recovery: Recovery? = null
    private var recoveryStarted = false
    private var closed = false

    private inner class Recovery : RelayNetworkListener<N> {
        val ready = CompletableDeferred<Unit>()
        var release: (() -> Unit)? = null
        var best: N? = null
        var selected: N? = null
        val invalidated = mutableSetOf<N>()

        override fun available(network: N) = synchronized(lock) {
            if (recovery !== this) return@synchronized
            best?.takeIf { it != network }?.let(invalidated::add)
            best = network
            selected = null
            invalidated.add(network) // Wait for capabilities, even if a fallback query is stale.
            Unit
        }

        override fun capabilitiesChanged(network: N, usable: Boolean) = synchronized(lock) {
            if (recovery !== this || best != network) return@synchronized
            if (usable) {
                invalidated.remove(network)
                selected = network
                ready.complete(Unit)
            } else {
                invalidated.add(network)
                selected = null
            }
            Unit
        }

        override fun lost(network: N) = synchronized(lock) {
            if (recovery !== this) return@synchronized
            invalidated.add(network)
            if (best == network) best = null
            if (selected == network) selected = null
        }

        override fun unavailable() = synchronized(lock) {
            if (recovery !== this) return@synchronized
            best?.let(invalidated::add)
            best = null
            selected = null
            ready.complete(Unit)
            Unit
        }
    }

    override fun open(url: URL): HttpURLConnection {
        val network = synchronized(lock) {
            if (closed) throw IOException("Relay network route is closed")
            if (!recoveryStarted) null else {
                val current = recovery ?: throw IOException("No validated relay network is available")
                val selected = current.selected
                if (selected != null && networks.status(selected)?.validatedDirect == true) selected else {
                    if (selected != null) {
                        current.invalidated.add(selected)
                        current.selected = null
                    }
                    // Query afresh for each connection. A lost/unvalidated callback wins over
                    // a stale activeNetwork/capabilities query for that same network. The
                    // default may be a Bluetooth phone proxy or VPN, not a direct transport.
                    networks.activeNetwork()?.takeIf {
                        it !in current.invalidated && networks.status(it)?.validatedInternet == true
                    } ?: throw IOException("No validated relay network is available")
                }
            }
        }
        // Opening may block: never hold the callback/close lock during connection work.
        return networks.open(url, network)
    }

    override suspend fun recover() {
        currentCoroutineContext().ensureActive()
        val next = Recovery()
        val previous = synchronized(lock) {
            if (closed) throw IOException("Relay network route is closed")
            val previous = recovery
            recoveryStarted = true
            recovery = next
            previous
        }
        try {
            previous?.let(::dispose)
            val release = networks.request(next)
            val retained = synchronized(lock) {
                if (recovery === next) {
                    next.release = release
                    true
                } else false
            }
            // close/cancellation may race the synchronous platform registration itself.
            if (!retained) {
                release()
                throw CancellationException("Relay network recovery ended during registration")
            }
            withTimeoutOrNull(8_000) { next.ready.await() }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (recovery !== next) throw CancellationException("Relay network recovery ended")
            }
        } catch (error: Throwable) {
            dispose(next)
            throw error
        }
    }

    override fun close() {
        val previous = synchronized(lock) {
            closed = true
            recovery.also { recovery = null }
        }
        previous?.let(::dispose)
    }

    private fun dispose(previous: Recovery) {
        val release = synchronized(lock) {
            if (recovery === previous) recovery = null
            previous.release.also { previous.release = null }
        }
        previous.ready.cancel(CancellationException("Relay network recovery ended"))
        release?.invoke()
    }
}
