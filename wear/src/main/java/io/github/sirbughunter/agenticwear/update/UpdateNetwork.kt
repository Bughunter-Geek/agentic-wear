package io.github.sirbughunter.agenticwear.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val UPDATE_NETWORK_WAIT_MS = 15_000L
private const val UPDATE_CELLULAR_WAIT_MS = 5_000L

/**
 * Requests Wi-Fi first in preference order, with cellular then default as fallback.
 * Requests stay held through download, including a late Wi-Fi wake-up.
 * Blocking; call from the download thread. Not bound process-wide: use network.openConnection(url).
 */
internal class UpdateNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val routes = UpdateNetworkRoute<Network>()
    @Volatile private var generation = 0

    fun current(): Network? = routes.current()

    /** Returns the granted network, or null (default network fallback). */
    fun acquire(timeoutMs: Long = UPDATE_NETWORK_WAIT_MS): Network? {
        release()
        val epoch = generation
        val latch = CountDownLatch(1)
        val anyReady = CountDownLatch(1)
        fun request(transport: UpdateTransport): Boolean {
            val androidTransport = if (transport == UpdateTransport.WIFI) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(androidTransport).build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    synchronized(this@UpdateNetwork) {
                        if (generation != epoch) return
                        // VALIDATED is observed, not requested as a mutable capability.
                        val usable = capabilities.hasTransport(androidTransport) &&
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (usable) routes.available(network, transport) else routes.lost(network)
                        if (usable && transport == UpdateTransport.WIFI) latch.countDown()
                        if (usable) anyReady.countDown()
                    }
                }
                override fun onLost(network: Network) {
                    synchronized(this@UpdateNetwork) {
                        if (generation == epoch) routes.lost(network)
                    }
                }
            }
            return runCatching { connectivity.requestNetwork(request, callback) }.isSuccess.also {
                if (it) callbacks += callback
            }
        }
        val wifiRequested = request(UpdateTransport.WIFI)
        try { if (wifiRequested) latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); return current() }
        if (current() == null && request(UpdateTransport.CELLULAR)) {
            try { anyReady.await(UPDATE_CELLULAR_WAIT_MS, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return current()
    }

    @Synchronized fun release() {
        generation++
        callbacks.forEach { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callbacks.clear()
        routes.clear()
    }
}
