package io.github.sirbughunter.agenticwear.voice

import androidx.test.platform.app.InstrumentationRegistry
import io.github.sirbughunter.agenticwear.data.*
import io.github.sirbughunter.agenticwear.live.LiveSignaling
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.*
import java.io.*

class ReadAloudRouteAndroidTest {
    @Test fun liveSpeechAndRepositoryPollingReuseOneRecoveredRoute() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SecurePairingStore(context); val saved = store.read()
        val routes = java.util.concurrent.CopyOnWriteArrayList<IntArray>()
        val api = RelayApi {
            val stats = intArrayOf(0, 0, 0) // recoveries, closes, successful requests
            routes.add(stats)
            object : RelayNetworkRoute {
                override fun open(url: URL): HttpURLConnection {
                    check(stats[1] == 0)
                    if (stats[0] == 0) throw UnknownHostException("default route unavailable")
                    stats[2]++
                    return object : HttpURLConnection(url) {
                        override fun connect() = Unit
                        override fun disconnect() = Unit
                        override fun usingProxy() = false
                        override fun getResponseCode() = 200
                        override fun getOutputStream() = ByteArrayOutputStream()
                        override fun getInputStream() = ByteArrayInputStream("{\"messages\":[]}".toByteArray())
                    }
                }
                override suspend fun recover() { stats[0]++ }
                override fun close() { stats[1]++ }
            }
        }
        try {
            store.write(Pairing("https://relay.example", "fixture", "fixture", CryptoBox(context).publicKeyBase64()))
            val signaling = LiveSignaling(context, api)
            signaling.withPollingConnection {
                signaling.send("readAloud.start", fields = JSONObject().put("streamId", "fixture").put("text", "fixture"))
                repeat(3) {
                    signaling.poll()
                    signaling.send("readAloud.next", fields = JSONObject().put("streamId", "fixture").put("sequence", it + 1))
                }
                assertEquals(1, routes.first()[0]); assertEquals(0, routes.first()[1]); assertEquals(7, routes.first()[2])
            }
            assertEquals(1, routes.first()[1])
        } finally { if (saved == null) store.clear() else store.write(saved) }
    }
}
