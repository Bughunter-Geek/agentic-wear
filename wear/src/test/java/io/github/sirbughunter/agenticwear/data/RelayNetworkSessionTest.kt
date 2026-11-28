package io.github.sirbughunter.agenticwear.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelayNetworkSessionTest {
    private val pairing = Pairing("https://relay.example", "pair", "credential", "key")

    @Test fun `recovered route survives send and every inbox poll until the whole read finishes`() = runBlocking {
        val routes = mutableListOf<FakeRoute>()
        val api = RelayApi { FakeRoute(failFirst = true).also(routes::add) }
        api.withNetworkSession {
            api.sendToBridge(pairing, JSONObject())
            repeat(3) { api.fetchInbox(pairing) }
            assertEquals(1, routes.size)
            assertEquals(1, routes.single().recoveries)
            assertEquals(0, routes.single().closed)
        }
        assertEquals(1, routes.single().closed)
    }

    @Test fun `push completion cancels HTTP polling and releases the retained route promptly`() = runBlocking {
        val route = FakeRoute(); val api = RelayApi { route }
        val waiting = CompletableDeferred<Unit>(); val reply = CompletableDeferred<Unit>()
        val read = async {
            api.withNetworkSession {
                awaitInboxReply(reply, 5000, { api.sendToBridge(pairing, JSONObject()) }, {
                    waiting.complete(Unit); awaitCancellation()
                })
            }
        }
        waiting.await(); reply.complete(Unit)
        assertTrue(withTimeout(1000) { read.await() })
        assertEquals(1, route.closed)
    }

    @Test fun `overlapping and nested reads cannot release each other's network`() = runBlocking {
        val routes = mutableListOf<FakeRoute>(); val api = RelayApi { FakeRoute().also(routes::add) }
        val firstReady = CompletableDeferred<Unit>(); val finishFirst = CompletableDeferred<Unit>()
        val first = async {
            api.withNetworkSession {
                api.sendToBridge(pairing, JSONObject()); firstReady.complete(Unit); finishFirst.await()
            }
        }
        firstReady.await()
        api.withNetworkSession {
            api.withNetworkSession { api.fetchInbox(pairing) }
            assertEquals(listOf(0, 0), routes.map { it.closed })
        }
        assertEquals(listOf(0, 1), routes.map { it.closed })
        finishFirst.complete(Unit); first.await()
        assertEquals(listOf(1, 1), routes.map { it.closed })
    }

    @Test fun `cancellation and terminal authentication failure release without hiding the error`() = runBlocking {
        val route = FakeRoute(); val api = RelayApi { route }; val entered = CompletableDeferred<Unit>()
        val read = launch { api.withNetworkSession { entered.complete(Unit); awaitCancellation() } }
        entered.await(); read.cancelAndJoin(); assertEquals(1, route.closed)
        val authRoute = FakeRoute(status = 401); val authApi = RelayApi { authRoute }
        val error = runCatching { authApi.withNetworkSession { authApi.fetchInbox(pairing) } }.exceptionOrNull()
        assertTrue(error is RelayException); assertEquals(401, (error as RelayException).status)
        assertEquals(0, authRoute.recoveries); assertEquals(1, authRoute.closed)
    }

    private class FakeRoute(private val failFirst: Boolean = false, private val status: Int = 200) : RelayNetworkRoute {
        var opens = 0; var recoveries = 0; var closed = 0
        override fun open(url: URL): HttpURLConnection {
            check(closed == 0)
            if (opens++ == 0 && failFirst) throw UnknownHostException("fixture")
            return object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = status
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getInputStream() = ByteArrayInputStream("{\"messages\":[]}".toByteArray())
                override fun getErrorStream() = ByteArrayInputStream("{\"error\":\"denied\"}".toByteArray())
            }
        }
        override suspend fun recover() { check(closed == 0); recoveries++ }
        override fun close() { closed++ }
    }
}
