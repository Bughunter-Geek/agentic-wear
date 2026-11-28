package io.github.sirbughunter.agenticwear.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudTransportTest {
    private class Wire : ReadAloudSignaling {
        var send: suspend (String, JSONObject, String) -> Unit = { _, _, _ -> }
        var fetch: suspend () -> Unit = { awaitCancellation() }
        override suspend fun <T> connected(block: suspend () -> T): T = block()
        override suspend fun send(kind: String, fields: JSONObject, requestId: String) = send.invoke(kind, fields, requestId)
        override suspend fun poll() = fetch()
    }
    private fun reply(id: String, sequence: Int = 0, stream: String = "stream") = JSONObject()
        .put("version", 1).put("kind", "readAloud.chunk").put("requestId", id).put("streamId", stream)
        .put("sequence", sequence).put("sampleRate", 24000).put("done", false).put("audioBase64", "AQI=")

    @Test fun batchedSentenceBoundariesAreStrictlyTypedOrderedAndBounded() {
        val packet = reply("r").put("batch", true).put("sentenceEnds", org.json.JSONArray(listOf(2L, 4L)))
        assertEquals(listOf(2L, 4L), decodeReadAloudChunk(packet, "stream", 0).sentenceEnds)
        for (bad in listOf(listOf(1L), listOf(2L, 2L), List(9) { (it + 1L) * 2 }, listOf("2"))) {
            assertTrue(runCatching { decodeReadAloudChunk(reply("r").put("batch", true)
                .put("sentenceEnds", org.json.JSONArray(bad)), "stream", 0) }.isFailure)
        }
    }

    @Test fun terminalAudioIsOptionalAndStrictlyValidated() {
        assertFalse(decodeReadAloudChunk(reply("r"), "stream", 0).final)
        assertTrue(decodeReadAloudChunk(reply("r").put("final", true), "stream", 0).final)
        assertTrue(runCatching { decodeReadAloudChunk(reply("r").put("final", "true"), "stream", 0) }.isFailure)
        assertTrue(runCatching { decodeReadAloudChunk(reply("r").put("final", true).put("done", true).put("audioBase64", ""), "stream", 0) }.isFailure)
    }

    @Test fun optionalTimingNeverBreaksCompatibleAudio() {
        for (invalid in listOf(-1, 120001, "bad", 1.5)) {
            val chunk = decodeReadAloudChunk(reply("r").put("processingMs", invalid), "stream", 0)
            assertNull(chunk.processingMs); assertArrayEquals(byteArrayOf(1, 2), chunk.pcm)
        }
        assertEquals(123L, decodeReadAloudChunk(reply("r").put("processingMs", 123), "stream", 0).processingMs)
        assertNull(decodeReadAloudChunk(reply("r"), "stream", 0).processingMs)
    }
    @Test fun timingUsesOnlyDurationsAndDoesNotPollOrRetry() = runTest {
        val wire = Wire(); var sends = 0
        wire.fetch = { fail("Timing must not poll") }
        wire.send = { kind, fields, _ ->
            sends++; assertEquals("readAloud.timing", kind)
            assertEquals(setOf("streamId", "connectedMs", "firstReplyMs", "firstWriteMs", "playbackMs", "bridgeMs"), fields.keys().asSequence().toSet())
            assertEquals(120000L, fields.getLong("playbackMs")); assertEquals(0L, fields.getLong("connectedMs"))
        }
        ReadAloudTransport(wire).timing("stream", -1, 100, 120, 999999, 80)
        assertEquals(1, sends)
    }

    @Test fun replyDuringStalledSendCancelsRedundantIO() = runTest {
        val wire = Wire(); var id = ""; var cancelled = false; var polls = 0
        wire.send = { _, _, request -> id = request; try { awaitCancellation() } finally { cancelled = true } }
        wire.fetch = { polls++ }
        val result = async { ReadAloudTransport(wire).chunk("stream", 0, "fixture") }
        runCurrent(); ReadAloudTransport.receive(reply(id))
        assertArrayEquals(byteArrayOf(1, 2), result.await().pcm)
        assertTrue(cancelled); assertEquals(0, polls); assertEquals(0, currentTime)
    }
    @Test fun duplicateAndReplayedChunksCannotCompleteTheNextSequence() = runTest {
        val wire = Wire(); val requests = mutableListOf<String>(); var cancelled = 0
        wire.send = { _, _, id -> requests.add(id) }
        wire.fetch = { try { awaitCancellation() } finally { cancelled++ } }
        val transport = ReadAloudTransport(wire)
        val first = async { transport.chunk("stream", 0, "fixture") }
        runCurrent(); val old = reply(requests.single())
        ReadAloudTransport.receive(old); ReadAloudTransport.receive(old); first.await()
        val second = async { transport.chunk("stream", 1) }; runCurrent()
        ReadAloudTransport.receive(old)
        ReadAloudTransport.receive(reply(requests.last(), 0))
        ReadAloudTransport.receive(reply(requests.last(), 1, "other")); runCurrent()
        assertFalse(second.isCompleted)
        ReadAloudTransport.receive(reply(requests.last(), 1)); second.await()
        assertEquals(2, cancelled); assertEquals(2, requests.size)
    }
    @Test fun acceptedReplyWinsCompetingSendFailureWithoutResend() = runTest {
        val wire = Wire(); var sends = 0
        wire.send = { _, _, id -> sends++; ReadAloudTransport.receive(reply(id)); throw IOException("late failure") }
        assertFalse(ReadAloudTransport(wire).chunk("stream", 0, "fixture").done)
        assertEquals(1, sends)
    }
    @Test fun cancellationWinsOverQueuedReplyAndLateReplyIsIgnored() = runTest {
        val wire = Wire(); var id = ""; var cancelled = false
        wire.send = { _, _, request -> id = request; try { awaitCancellation() } finally { cancelled = true } }
        val result = async { ReadAloudTransport(wire).chunk("stream", 0, "fixture") }
        runCurrent(); ReadAloudTransport.receive(reply(id)); result.cancelAndJoin()
        ReadAloudTransport.receive(reply(id)); assertTrue(result.isCancelled); assertTrue(cancelled)
    }
    @Test fun retryKeepsStreamAndSequenceAndRejectsOldRequest() = runTest {
        val wire = Wire(); val requests = mutableListOf<String>(); val bodies = mutableListOf<String>()
        wire.send = { _, fields, id -> requests.add(id); bodies.add(fields.toString()); if (requests.size == 1) throw IOException("lost") }
        val result = async { ReadAloudTransport(wire).chunk("stream", 3) }; runCurrent()
        assertEquals(2, requests.size); assertEquals(bodies[0], bodies[1]); assertNotEquals(requests[0], requests[1])
        ReadAloudTransport.receive(reply(requests[0], 3)); runCurrent(); assertFalse(result.isCompleted)
        ReadAloudTransport.receive(reply(requests[1], 3)); result.await()
    }
    @Test fun correlatedMacErrorIsNotTreatedAsAudioOrRetried() = runTest {
        val wire = Wire(); var sends = 0
        wire.send = { _, _, id -> sends++; ReadAloudTransport.receive(reply(id).put("kind", "readAloud.error")) }
        val failure = runCatching { ReadAloudTransport(wire).chunk("stream", 0, "fixture") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException); assertEquals(1, sends)
    }
    @Test fun responseDuringStalledPollBeatsItsCleanupFailure() = runTest {
        val wire = Wire(); var id = ""
        wire.send = { _, _, request -> id = request }
        wire.fetch = { try { awaitCancellation() } finally { throw IOException("late cleanup") } }
        val result = async { ReadAloudTransport(wire).chunk("stream", 0, "fixture") }
        runCurrent(); ReadAloudTransport.receive(reply(id)); result.await(); assertEquals(0, currentTime)
    }
    @Test fun fullNetworkRecoveryLeavesTimeForFirstAudio() = runTest {
        var waiting = 0
        val result = awaitReadAloudStartup({ waiting++ }) { delay(8_000); delay(1_250); "pcm" }
        assertEquals("pcm", result); assertEquals(1, waiting); assertEquals(9_250, currentTime)
    }
    @Test fun startupDeadlineCancelsIOWithoutLateAudioOrAnotherAttempt() = runTest {
        var cancelled = false; var waiting = 0
        val failure = runCatching { awaitReadAloudStartup({ waiting++ }) {
            try { awaitCancellation() } finally { cancelled = true }
        } }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException); assertTrue(cancelled)
        assertEquals(1, waiting); assertEquals(15_000, currentTime)
    }
    @Test fun fastAudioAndCancelledStartupNeverEmitLateWaitingStatus() = runTest {
        var waiting = 0
        awaitReadAloudStartup({ waiting++ }) { delay(200) }
        val result = launch { awaitReadAloudStartup({ waiting++ }) { awaitCancellation() } }
        runCurrent(); result.cancelAndJoin(); advanceTimeBy(20_000); runCurrent()
        assertEquals(0, waiting)
    }
    @Test fun startNegotiatesAacAndStillAcceptsLegacyPcm() = runTest {
        val wire = Wire()
        wire.send = { _, fields, id ->
            assertEquals("aac-m4a", fields.getString("audioEncoding"))
            assertEquals(READ_ALOUD_PACKET_PCM_BYTES, fields.getInt("packetPcmBytes"))
            ReadAloudTransport.receive(reply(id))
        }
        assertTrue(ReadAloudTransport(wire).chunk("stream", 0, "fixture").pcm.isNotEmpty())
    }
    @Test fun pushAheadIsRequestedOnlyWhenAdvertisedAndBufferedSecondChunkAvoidsExtraSend() = runTest {
        val wire = Wire(); val sent = mutableListOf<Pair<String, String>>()
        wire.send = { kind, fields, id ->
            sent += kind to fields.toString()
            if (kind == "readAloud.start") {
                ReadAloudTransport.receive(reply(id, 0, "stream-push"))
                ReadAloudTransport.receive(reply(id, 1, "stream-push").put("audioBase64", "AwQ="))
            }
        }
        val transport = ReadAloudTransport(wire) { true }
        assertTrue(transport.supportsPushAhead)
        val first = transport.chunk("stream-push", 0, "fixture")
        assertArrayEquals(byteArrayOf(1, 2), first.pcm)
        assertTrue(transport.hasChunkDownloaded("stream-push", 1))
        val second = transport.chunk("stream-push", 1)
        assertArrayEquals(byteArrayOf(3, 4), second.pcm)
        assertEquals(1, sent.size)
        assertEquals("readAloud.start", sent[0].first)
        assertEquals(1, JSONObject(sent[0].second).getInt("pushAhead"))
        transport.stop("stream-push")
        assertFalse(transport.hasChunkDownloaded("stream-push", 1))
    }

    @Test fun pushedSecondChunkArrivingDuringPollWaitAvoidsRedundantNextRequest() = runTest {
        val wire = Wire(); val sentKinds = mutableListOf<String>(); var startId = ""
        wire.send = { kind, _, id ->
            sentKinds += kind
            if (kind == "readAloud.start") {
                startId = id
                ReadAloudTransport.receive(reply(id, 0, "stream-late"))
            }
        }
        var polls = 0
        wire.fetch = {
            polls++
            if (sentKinds.size == 1 && polls == 2) {
                ReadAloudTransport.receive(reply(startId, 1, "stream-late").put("audioBase64", "BQY="))
            }
        }
        val transport = ReadAloudTransport(wire) { true }
        assertArrayEquals(byteArrayOf(1, 2), transport.chunk("stream-late", 0, "fixture").pcm)
        assertArrayEquals(byteArrayOf(5, 6), transport.chunk("stream-late", 1).pcm)
        assertEquals(listOf("readAloud.start"), sentKinds)
        transport.stop("stream-late")
    }

    @Test fun missingPushedChunkFallsBackToExplicitNextRequest() = runTest {
        val wire = Wire(); val sentKinds = mutableListOf<String>()
        wire.send = { kind, fields, id ->
            if (kind != "readAloud.stop") {
                sentKinds += kind
                val seq = if (kind == "readAloud.start") 0 else fields.getInt("sequence")
                ReadAloudTransport.receive(reply(id, seq, "stream-fallback").put("audioBase64", if (seq == 0) "AQI=" else "Bwg="))
            }
        }
        wire.fetch = { }
        val transport = ReadAloudTransport(wire) { true }
        assertArrayEquals(byteArrayOf(1, 2), transport.chunk("stream-fallback", 0, "fixture").pcm)
        assertArrayEquals(byteArrayOf(7, 8), transport.chunk("stream-fallback", 1).pcm)
        assertEquals(listOf("readAloud.start", "readAloud.next"), sentKinds)
        transport.stop("stream-fallback")
    }

    @Test fun unknownEncodingAndInvalidAacSizeAreRejectedBeforePlatformDecode() {
        for (body in listOf(reply("id").put("audioEncoding", "unknown"),
            reply("id").put("audioEncoding", "aac-m4a").put("pcmBytes", READ_ALOUD_PACKET_PCM_BYTES + 2),
            reply("id").put("audioEncoding", "aac-m4a").put("pcmBytes", 3))) {
            assertTrue(runCatching { decodeReadAloudChunk(body, "stream", 0) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
