package io.github.sirbughunter.agenticwear.data

import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CancellableRelayRequestTest {
    @Test fun `cancellation returns while a blocking read has not returned and closes its connection`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val connection = object : HttpURLConnection(URL("https://relay.invalid")) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() { disconnected.complete(Unit) }
        }
        val call = async(Dispatchers.Default) {
            withRelayConnection({ connection }) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                "late result"
            }
        }
        try {
            withTimeout(2_000) { entered.await() }
            withTimeout(1_000) { call.cancelAndJoin(); disconnected.await() }
            assertTrue(call.isCancelled)
            assertEquals(1, release.count)
        } finally { release.countDown() }
    }

    @Test fun `failed route is recovered before retry and released afterwards`() = runBlocking {
        val attempts = AtomicInteger()
        var recovered = 0
        var closed = 0
        val route = object : RelayNetworkRoute {
            override fun open(url: URL): HttpURLConnection {
                attempts.incrementAndGet()
                if (recovered == 0) throw UnknownHostException("old proxy")
                return object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun usingProxy() = false
                    override fun disconnect() = Unit
                    override fun getResponseCode() = 401
                    override fun getErrorStream() = "{}".byteInputStream()
                }
            }
            override suspend fun recover() { recovered++ }
            override fun close() { closed++ }
        }
        try {
            RelayApi { route }.fetchInbox(Pairing("https://relay.invalid", "pair", "credential", "key"))
            fail("Expected authentication response")
        } catch (error: RelayException) { assertEquals(401, error.status) }
        assertEquals(2, attempts.get()); assertEquals(1, recovered); assertEquals(1, closed)
    }

    @Test fun `cancellation during network recovery releases the radio request`() = runBlocking {
        val recovering = CompletableDeferred<Unit>()
        var closed = false
        val route = object : RelayNetworkRoute {
            override fun open(url: URL): HttpURLConnection = throw UnknownHostException("offline")
            override suspend fun recover() { recovering.complete(Unit); awaitCancellation() }
            override fun close() { closed = true }
        }
        val call = launch { RelayApi { route }.fetchInbox(Pairing("https://relay.invalid", "pair", "credential", "key")) }
        withTimeout(2_000) { recovering.await(); call.cancelAndJoin() }
        assertTrue(closed)
    }
}
