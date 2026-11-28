package io.github.sirbughunter.agenticwear.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackClientRetryTest {
    private val metadata = WatchFeedbackMetadata(
        appVersion = "2.0.0-alpha.1", buildCode = 336, releaseChannel = "Alpha", watchModel = "Test Watch",
        wearOsVersion = "16", sdkInt = 36, theme = "Graphite", amoled = false, textSize = "Default",
        screen = "Settings", privacyMasked = true,
    )

    private class Route(private val answer: (attempt: Int) -> Pair<Int, String>?) : RelayNetworkRoute {
        val attempts = AtomicInteger()
        val recovered = AtomicInteger()
        override fun open(url: URL): HttpURLConnection {
            val attempt = attempts.incrementAndGet()
            return object : HttpURLConnection(url) {
                private val response = answer(attempt)
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getOutputStream(): OutputStream =
                    if (response == null) throw IOException("connection reset") else ByteArrayOutputStream()
                override fun getResponseCode(): Int = response!!.first.takeIf { it > 0 } ?: throw IOException("reply lost")
                override fun getInputStream() = response!!.second.byteInputStream()
                override fun getErrorStream() = response!!.second.byteInputStream()
            }
        }
        override suspend fun recover() { recovered.incrementAndGet() }
        override fun close() = Unit
    }

    private fun submit(route: Route) = runBlocking {
        FeedbackClient { route }.submit("https://feedback.example", "It broke", metadata, null, null)
    }

    @Test fun captureChecksWithdrawalSupportBeforePostingAnyMedia() = runBlocking {
        val file = java.io.File.createTempFile("feedback-test", ".png")
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            val legacy = Route { 404 to "{}" }
            val refused = FeedbackClient { legacy }.submit("https://feedback.example", "reviewed", metadata, file, "image/png")
            assertTrue(refused.exceptionOrNull() is FeedbackRejectedException)
            assertEquals(1, legacy.attempts.get())
            val ready = Route { attempt -> if (attempt == 1) 200 to """{"acceptsMedia":true}""" else 201 to """{"ok":true,"issueNumber":7}""" }
            val received = FeedbackClient { ready }.submit("https://feedback.example", "reviewed", metadata, file, "image/png")
            assertEquals(7, received.getOrThrow().issueNumber)
            assertEquals(2, ready.attempts.get())
        } finally { file.delete() }
    }

    @Test fun missingAttachmentKeepsTheDraftOutOfThePostRoute() = runBlocking {
        val client = FeedbackClient { error("Missing capture opened a network route") }
        val result = client.submit("https://feedback.example", "draft", metadata, java.io.File("unavailable-capture.png"), "image/png")
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("capture is missing"))
    }

    @Test
    fun aRefusalIsShownOnceAndNeverPostedAgain() {
        for ((status, body) in listOf(429 to """{"ok":false,"error":"Hourly per-device limit reached."}""",
            500 to """{"ok":false,"definitive":true,"error":"Feedback submission failed."}""",
            502 to """{"ok":false,"definitive":true,"error":"Could not create GitHub issue right now."}""")) {
            val route = Route { status to body }
            val error = submit(route).exceptionOrNull()
            assertTrue(error is FeedbackRejectedException)
            assertEquals(1, route.attempts.get())
            assertEquals(0, route.recovered.get())
        }
    }

    @Test
    fun neverRepeatsAnUncertainPostOrAcceptsAMissingReceipt() {
        for (response in listOf(0 to "", 502 to "", 409 to """{"uncertain":true}""", 200 to "", 201 to """{"ok":true}""")) {
            val route = Route { response }
            assertTrue(submit(route).exceptionOrNull() is FeedbackDeliveryUnconfirmed)
            assertEquals(1, route.attempts.get())
            assertEquals(0, route.recovered.get())
        }
    }

    @Test
    fun aBrokenConnectionIsRetriedOnceOnARecoveredRoute() {
        val route = Route { attempt -> if (attempt == 1) null else 201 to """{"ok":true,"issueNumber":7}""" }
        val result = submit(route).getOrThrow()
        assertEquals(7, result.issueNumber)
        assertEquals(2, route.attempts.get())
        assertEquals(1, route.recovered.get())
    }
}
