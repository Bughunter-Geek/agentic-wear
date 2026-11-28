package io.github.sirbughunter.agenticwear.update

internal enum class UpdateTransport { WIFI, CELLULAR }

/** Current validated download networks. No process binding or call routing. */
internal class UpdateNetworkRoute<T> {
    private var wifi: T? = null
    private var cellular: T? = null
    @Synchronized fun current(): T? = wifi ?: cellular
    @Synchronized fun available(network: T, transport: UpdateTransport): Boolean {
        val before = current()
        when (transport) {
            UpdateTransport.WIFI -> wifi = network
            UpdateTransport.CELLULAR -> cellular = network
        }
        return before != current()
    }
    @Synchronized fun lost(network: T): Boolean {
        val before = current()
        if (wifi == network) wifi = null
        if (cellular == network) cellular = null
        return before != current()
    }
    @Synchronized fun clear() { wifi = null; cellular = null }
}
