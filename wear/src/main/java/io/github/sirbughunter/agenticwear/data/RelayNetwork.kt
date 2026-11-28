package io.github.sirbughunter.agenticwear.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.URL

internal interface RelayNetworkRoute {
    fun open(url: URL): HttpURLConnection
    suspend fun recover()
    fun close()
}

internal class DefaultRelayNetworkRoute : RelayNetworkRoute {
    override fun open(url: URL) = url.openConnection() as HttpURLConnection
    override suspend fun recover() = Unit
    override fun close() = Unit
}

/** Recover a failed Watch proxy/DNS route without rebinding the process or interrupting voice. */
internal class WatchRelayNetworkRoute(context: Context) : RelayNetworkRoute by
    RecoveringRelayNetworkRoute(AndroidRelayNetworkAccess(context))

private class AndroidRelayNetworkAccess(context: Context) : RelayNetworkAccess<Network> {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override fun open(url: URL, network: Network?): HttpURLConnection =
        (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection

    override fun activeNetwork(): Network? = connectivity.activeNetwork

    override fun status(network: Network): RelayNetworkStatus? =
        connectivity.getNetworkCapabilities(network)?.let(::networkStatus)

    override fun request(listener: RelayNetworkListener<Network>): () -> Unit {
        val registered = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { listener.available(network) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                listener.capabilitiesChanged(network, networkStatus(capabilities).validatedDirect)
            }
            override fun onLost(network: Network) { listener.lost(network) }
            override fun onUnavailable() { listener.unavailable() }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        connectivity.requestNetwork(request, registered)
        return { connectivity.unregisterNetworkCallback(registered) }
    }

    private fun networkStatus(capabilities: NetworkCapabilities) = RelayNetworkStatus(
        internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        directTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    )
}
