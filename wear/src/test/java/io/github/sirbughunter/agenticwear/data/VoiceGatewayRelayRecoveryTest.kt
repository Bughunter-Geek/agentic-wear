package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.live.sendVoiceStartupGatewayRetry
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceGatewayRelayRecoveryTest {
    @Test fun `stalled capability post recovers the session and sends the same envelope`() = runBlocking {
        val attempts = AtomicInteger()
        val recovered = AtomicInteger()
        val closed = AtomicInteger()
        val disconnected = CountDownLatch(1)
        val bodies = mutableListOf<ByteArrayOutputStream>()
        val route = object : RelayNetworkRoute {
            override fun open(url: URL): HttpURLConnection {
                val attempt = attempts.incrementAndGet()
                val body = ByteArrayOutputStream()
                synchronized(bodies) { bodies.add(body) }
                return object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun usingProxy() = false
                    override fun disconnect() { if (attempt == 1) disconnected.countDown() }
                    override fun getOutputStream() = body
                    override fun getResponseCode(): Int {
                        if (attempt == 1) check(disconnected.await(10, TimeUnit.SECONDS))
                        return 200
                    }
                    override fun getInputStream() = "{}".byteInputStream()
                }
            }
            override suspend fun recover() { recovered.incrementAndGet() }
            override fun close() { closed.incrementAndGet() }
        }
        val relay = RelayApi { route }
        val pairing = Pairing("https://relay.invalid", "pair", "credential", "key")
        val envelope = JSONObject().put("messageId", "same-id").put("ciphertext", "same-ciphertext")
        withTimeout(9_000) {
            relay.withNetworkSession {
                sendVoiceStartupGatewayRetry("live.capability", envelope,
                    send = { relay.sendToBridge(pairing, it) },
                    recover = { relay.recoverNetworkSession() })
            }
        }
        assertEquals(2, attempts.get())
        assertEquals(1, recovered.get())
        assertEquals(1, closed.get())
        assertTrue(disconnected.count == 0L)
        assertEquals(bodies[0].toString(Charsets.UTF_8.name()), bodies[1].toString(Charsets.UTF_8.name()))
    }
}
