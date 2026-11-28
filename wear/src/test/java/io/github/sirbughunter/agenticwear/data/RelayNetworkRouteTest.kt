package io.github.sirbughunter.agenticwear.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayNetworkRouteTest {
    @Test fun `connections use validated replacement B without requiring loss of A`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        route.open(url)
        assertEquals(listOf<String?>(null), network.opened)
        assertTrue(network.registrations.isEmpty())
        val recovering = async { route.recover() }
        runCurrent()
        val callback = network.registrations.single().listener
        network.validated.addAll(listOf("A", "B"))
        callback.available("A")
        callback.capabilitiesChanged("A", true)
        recovering.await()
        route.open(url)
        callback.available("B")
        callback.capabilitiesChanged("B", true)
        // A may still have queued events, despite B now being the best network.
        callback.capabilitiesChanged("A", true)
        callback.lost("A")
        route.open(url)
        assertEquals(listOf(null, "A", "B"), network.opened)
        route.close()
        assertEquals(1, network.registrations.single().releases)
    }

    @Test fun `loss before recovery resumes cannot reselect A from the completed signal`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        val callback = network.registrations.single().listener
        network.active = "A"
        network.validated.add("A")
        callback.available("A")
        callback.capabilitiesChanged("A", true)
        callback.lost("A")
        // Even a stale fallback capability query must not resurrect a lost network.
        recovering.await()
        assertUnavailable(route)
        assertTrue(network.opened.isEmpty())
        network.active = "B"
        network.validated.add("B")
        route.open(url)
        assertEquals(listOf("B"), network.opened)
        route.close()
        assertEquals(1, network.registrations.single().releases)
    }

    @Test fun `replacement waits for validation and later validation loss invalidates selection`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        val callback = network.registrations.single().listener
        network.validated.addAll(listOf("A", "B"))
        callback.available("A")
        callback.capabilitiesChanged("A", true)
        recovering.await()
        callback.available("B")
        network.active = "A"
        assertUnavailable(route)
        network.active = "B"
        callback.capabilitiesChanged("B", false)
        assertUnavailable(route)
        callback.capabilitiesChanged("B", true)
        route.open(url)
        callback.capabilitiesChanged("B", false)
        assertUnavailable(route)
        // A fresh validated callback, rather than the old deferred, can restore B.
        callback.capabilitiesChanged("B", true)
        route.open(url)
        assertEquals(listOf("B", "B"), network.opened)
        route.close()
    }

    @Test fun `fallback after timeout must be validated and is checked again for every connection`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        network.active = "fallback"
        advanceTimeBy(8_000)
        runCurrent()
        recovering.await()
        assertUnavailable(route)
        assertTrue(network.opened.isEmpty())
        network.validated.add("fallback")
        route.open(url)
        network.validated.clear()
        assertUnavailable(route)
        network.active = null
        assertUnavailable(route)
        assertEquals(listOf("fallback"), network.opened)
        assertEquals(0, network.registrations.single().releases)
        route.close()
        assertEquals(1, network.registrations.single().releases)
        assertEquals(8_000, currentTime)
    }

    @Test fun `unavailable request can use a validated active fallback immediately`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        network.active = "fallback"
        network.validated.add("fallback")
        network.registrations.single().listener.unavailable()
        recovering.await()
        route.open(url)
        assertEquals(listOf("fallback"), network.opened)
        assertEquals(0, currentTime)
        route.close()
        assertEquals(1, network.registrations.single().releases)
    }

    @Test fun `validated default phone proxy or VPN survives direct network acquisition timeout`() = runTest {
        for (defaultRoute in listOf("bluetooth-phone-proxy", "default-vpn")) {
            val network = FakeNetworks()
            val route = RecoveringRelayNetworkRoute(network)
            network.active = defaultRoute
            network.nonDirect.add(defaultRoute)
            network.validated.add(defaultRoute)
            val recovering = async { route.recover() }
            runCurrent()
            val started = currentTime
            advanceTimeBy(8_000)
            runCurrent()
            recovering.await()
            route.open(url)
            assertEquals(listOf(defaultRoute), network.opened)
            assertEquals(8_000, currentTime - started)
            // Default transport is unrestricted, but both capabilities remain required.
            network.withoutInternet.add(defaultRoute)
            assertUnavailable(route)
            network.withoutInternet.clear()
            network.validated.clear()
            assertUnavailable(route)
            route.close()
            assertEquals(1, network.registrations.single().releases)
        }
    }

    @Test fun `a fresh capability query rejects selection even before its loss callback`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        network.validated.add("A")
        network.registrations.single().listener.apply {
            available("A")
            capabilitiesChanged("A", true)
        }
        recovering.await()
        network.active = "A"
        network.validated.clear()
        assertUnavailable(route)
        assertTrue(network.opened.isEmpty())
        route.close()
    }

    @Test fun `close before continuation resumes releases once and ignores late callbacks`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val recovering = async { route.recover() }
        runCurrent()
        val callback = network.registrations.single().listener
        network.validated.addAll(listOf("A", "B"))
        callback.available("A")
        callback.capabilitiesChanged("A", true)
        route.close()
        callback.available("B")
        callback.capabilitiesChanged("B", true)
        recovering.join()
        assertTrue(recovering.isCancelled)
        assertUnavailable(route)
        assertTrue(network.opened.isEmpty())
        route.close()
        assertEquals(1, network.registrations.single().releases)
    }

    @Test fun `cancellation releases the request and its callbacks cannot affect later recovery`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        val first = async { route.recover() }
        runCurrent()
        first.cancelAndJoin()
        assertEquals(1, network.registrations[0].releases)
        val second = async { route.recover() }
        runCurrent()
        network.validated.addAll(listOf("old", "new"))
        network.registrations[1].listener.apply {
            available("new")
            capabilitiesChanged("new", true)
        }
        network.registrations[0].listener.apply {
            available("old")
            capabilitiesChanged("old", true)
            lost("new")
            unavailable()
        }
        second.await()
        route.open(url)
        assertEquals(listOf("new"), network.opened)
        assertEquals(0, network.registrations[1].releases)
        route.close()
        assertEquals(listOf(1, 1), network.registrations.map { it.releases })
    }

    @Test fun `a second recovery unregisters the first before creating another request`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        network.onRequest = { callback ->
            network.validated.add("A")
            callback.available("A")
            callback.capabilitiesChanged("A", true)
        }
        route.recover()
        network.onRequest = { callback ->
            assertEquals(1, network.registrations[0].releases)
            network.validated.add("B")
            callback.available("B")
            callback.capabilitiesChanged("B", true)
        }
        route.recover()
        route.open(url)
        assertEquals(listOf("B"), network.opened)
        route.close()
        assertEquals(listOf(1, 1), network.registrations.map { it.releases })
    }

    @Test fun `close during synchronous registration still releases the returned callback`() = runTest {
        val network = FakeNetworks()
        val route = RecoveringRelayNetworkRoute(network)
        network.onRequest = { route.close() }
        val recovering = async { route.recover() }
        recovering.join()
        assertTrue(recovering.isCancelled)
        assertEquals(1, network.registrations.single().releases)
        route.close()
        assertEquals(1, network.registrations.single().releases)
        assertUnavailable(route)
    }

    private fun assertUnavailable(route: RelayNetworkRoute) {
        try {
            route.open(url)
            fail("Must not open an unvalidated, lost, or closed route")
        } catch (_: IOException) { }
    }

    private class FakeNetworks : RelayNetworkAccess<String> {
        class Registration(val listener: RelayNetworkListener<String>, var releases: Int = 0)
        val registrations = mutableListOf<Registration>()
        val validated = mutableSetOf<String>()
        val nonDirect = mutableSetOf<String>()
        val withoutInternet = mutableSetOf<String>()
        val opened = mutableListOf<String?>()
        var active: String? = null
        var onRequest: ((RelayNetworkListener<String>) -> Unit)? = null

        override fun request(listener: RelayNetworkListener<String>): () -> Unit {
            val registration = Registration(listener)
            registrations.add(registration)
            onRequest?.invoke(listener)
            return { registration.releases++ }
        }

        override fun activeNetwork(): String? = active
        override fun status(network: String) = RelayNetworkStatus(
            internet = network !in withoutInternet,
            validated = network in validated,
            directTransport = network !in nonDirect,
        )
        override fun open(url: URL, network: String?): HttpURLConnection {
            opened.add(network)
            return object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
            }
        }
    }

    private companion object {
        val url = URL("https://relay.invalid")
    }
}
