package io.github.sirbughunter.agenticwear.live

import io.github.sirbughunter.agenticwear.data.RelayException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceGatewayRetryTest {
    private data class WireCommand(val messageId: String, val requestId: String, val callId: String, val ciphertext: String)

    @Test fun gatewayRecoveryRepostsIdenticalEncryptedEnvelopeAndCall() = runTest {
        val original = WireCommand("wire-1", "request-1", "call-1", "encrypted")
        val sent = mutableListOf<WireCommand>()
        sendVoiceStartupGatewayRetry("live.start", original, send = { item ->
            sent += item
            if (sent.size <= 3) throw RelayException(listOf(502, 503, 504)[sent.size - 1], "gateway")
        })
        assertEquals(4, sent.size)
        assertTrue(sent.all { it === original })
        assertEquals(2_650L, currentTime)
    }

    @Test fun sustainedBadGatewayStopsAfterBoundedAttemptsWithOriginalStatus() = runTest {
        var attempts = 0
        val original = Any()
        val error = runCatching {
            sendVoiceStartupGatewayRetry("live.capability", original, send = {
                assertSame(original, it)
                attempts++
                throw RelayException(502, "zrok gateway")
            })
        }.exceptionOrNull()
        assertEquals(5, attempts)
        assertTrue(error is RelayException)
        assertEquals(502, (error as RelayException).status)
        assertEquals(4_950L, currentTime)
    }

    @Test fun quotaAuthAndNonGatewayErrorsAreTerminal() = runTest {
        for ((status, message) in listOf(400 to "bad", 401 to "unauthorized", 429 to "rate limit",
            503 to "relay_daily_limit", 500 to "other server error")) {
            var attempts = 0
            val error = runCatching {
                sendVoiceStartupGatewayRetry("live.start", Any(), send = {
                    attempts++
                    throw RelayException(status, message)
                })
            }.exceptionOrNull()
            assertEquals(1, attempts)
            assertEquals(status, (error as RelayException).status)
        }
        assertEquals(0L, currentTime)
    }

    @Test fun stopHeartbeatNewTaskAndOtherCommandsNeverRetry502() = runTest {
        for (kind in listOf("live.stop", "live.heartbeat", "live.trace", "live.newTask", "chat.watch")) {
            assertFalse(isVoiceStartupControl(kind))
            var attempts = 0
            val error = runCatching {
                sendVoiceStartupGatewayRetry(kind, Any(), send = {
                    attempts++
                    throw RelayException(502, "gateway")
                })
            }.exceptionOrNull()
            assertEquals(1, attempts)
            assertTrue(error is RelayException)
        }
        for (kind in listOf("live.capability", "live.start", "live.activate"))
            assertTrue(isVoiceStartupControl(kind))
    }

    @Test fun hangupWhileBackingOffPreventsAnotherTransmission() = runTest {
        var attempts = 0
        val job = launch {
            sendVoiceStartupGatewayRetry("live.start", Any(), send = {
                attempts++
                throw RelayException(502, "gateway")
            })
        }
        runCurrent()
        assertEquals(1, attempts)
        job.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test fun stalledCapabilityRecoversNetworkAndReusesTheSameEnvelope() = runTest {
        val original = Any()
        var attempts = 0
        var recovered = 0
        var cancelled = false
        sendVoiceStartupGatewayRetry("live.capability", original, send = { envelope ->
            assertSame(original, envelope)
            attempts++
            if (attempts == 1) try { delay(20_000) } finally { cancelled = true }
        }, recover = { recovered++ })
        assertTrue(cancelled)
        assertEquals(2, attempts)
        assertEquals(1, recovered)
        assertEquals(4_000L, currentTime)
    }

    @Test fun hangupDuringCapabilityRecoveryNeverRetries() = runTest {
        var attempts = 0
        var recoveries = 0
        val job = launch {
            sendVoiceStartupGatewayRetry("live.capability", Any(), send = { attempts++; delay(20_000) },
                recover = { recoveries++; delay(20_000) })
        }
        runCurrent()
        advanceTimeBy(4_001)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(1, recoveries)
        job.cancelAndJoin()
        advanceTimeBy(20_000)
        assertEquals(1, attempts)
    }

    @Test fun hangingHttpIsBoundedFromFirstAttempt() = runTest {
        var attempts = 0
        val error = runCatching {
            sendVoiceStartupGatewayRetry("live.capability", Any(), send = {
                attempts++
                delay(20_000)
            })
        }.exceptionOrNull()
        assertTrue(error is TimeoutCancellationException)
        assertEquals(2, attempts)
        assertEquals(12_000L, currentTime)
    }

    @Test fun cancellationIsNeverRetried() = runTest {
        val cancellation = CancellationException("user ended call")
        var attempts = 0
        val error = runCatching {
            sendVoiceStartupGatewayRetry("live.activate", Any(), send = {
                attempts++
                throw cancellation
            })
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(cancellation.message, error?.message)
        assertEquals(1, attempts)
    }

    @Test fun exactReplyStopsHangingHttpAndReleasesItsRouteImmediately() = runTest {
        val reply = CompletableDeferred<Unit>()
        var stopped = false
        val job = launch {
            awaitVoiceStartupDelivery(reply) {
                try { delay(20_000) } finally { stopped = true }
            }
        }
        runCurrent()
        reply.complete(Unit)
        job.join()
        assertEquals(0L, currentTime)
        assertTrue(stopped)
    }

    @Test fun alreadyConfirmedCurrentCallDoesNotIssueAnotherPost() = runTest {
        val reply = CompletableDeferred<Unit>().also { it.complete(Unit) }
        var attempts = 0
        awaitVoiceStartupDelivery(reply) { attempts++ }
        assertEquals(0, attempts)
    }

    @Test fun unconfirmedSendFailureRemainsVisible() = runTest {
        val failure = RelayException(401, "unauthorized")
        val result = runCatching {
            awaitVoiceStartupDelivery(CompletableDeferred<Unit>()) { throw failure }
        }.exceptionOrNull()
        assertSame(failure, result)
    }

    @Test fun endingCallCancelsBothReceiptWaitAndPost() = runTest {
        var stopped = false
        val job = launch {
            awaitVoiceStartupDelivery(CompletableDeferred<Unit>()) {
                try { delay(20_000) } finally { stopped = true }
            }
        }
        runCurrent();job.cancelAndJoin()
        assertTrue(stopped)
        assertEquals(0L, currentTime)
    }
}
