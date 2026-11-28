package io.github.sirbughunter.agenticwear.voice

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudPcmStreamTest {
    private class Source : MacSpeechSource {
        val calls = mutableListOf<Triple<String, Int, String?>>()
        var fetch: suspend (String, Int, String?) -> ReadAloudChunk = { _, seq, _ ->
            if (seq == 0) ReadAloudChunk(byteArrayOf(1, 2), false) else ReadAloudChunk(byteArrayOf(), true)
        }
        override suspend fun <T> connected(block: suspend () -> T): T = block()
        override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk {
            calls += Triple(streamId, sequence, text)
            return fetch(streamId, sequence, text)
        }
        override suspend fun stop(streamId: String) {}
    }

    @Test fun terminalAudioAdvancesWithoutAnEofRoundTripAndCommitsBytesFirst() = runTest {
        val source = Source().apply { fetch = { _, _, _ -> ReadAloudChunk(byteArrayOf(1, 2), false, final = true) } }
        var endedCount = 0; var ids = 0
        val stream = ReadAloudPcmStream(listOf("first", "second").iterator(), source, {}, {},
            newId = { "s${++ids}" }, ended = { endedCount++ })
        assertArrayEquals(byteArrayOf(1, 2), stream.next()!!.pcm)
        assertEquals(0, endedCount) // Caller stores the bytes before completion is published.
        assertArrayEquals(byteArrayOf(1, 2), stream.next()!!.pcm)
        assertEquals(1, endedCount)
        assertNull(stream.next()); assertNull(stream.next())
        assertEquals(2, endedCount)
        assertEquals(listOf(Triple("s1", 0, "first"), Triple("s2", 0, "second")), source.calls)
    }

    @Test fun terminalAudioStillChecksAdmissionBeforePreparingTheNextSentence() = runTest {
        val source = Source().apply { fetch = { _, _, _ -> ReadAloudChunk(byteArrayOf(1, 2), false, final = true) } }
        var starts = 0
        val stream = ReadAloudPcmStream(listOf("first", "blocked").iterator(), source, { check(++starts == 1) }, {})
        stream.next()
        assertTrue(runCatching { stream.next() }.isFailure)
        assertEquals(1, source.calls.size)
    }

    @Test fun crossesTextEofWithoutExposingDoneOrSkippingContent() = runTest {
        val source = Source(); var ids = 0; val opened = mutableListOf<String>()
        val stream = ReadAloudPcmStream(listOf("first", "last").iterator(), source,
            opening = { opened += it }, waiting = {}, newId = { "s${++ids}" })
        assertFalse(stream.next()!!.done)
        assertEquals(listOf("s1"), opened)
        assertFalse(stream.next()!!.done)
        assertEquals(listOf("s1", "s2"), opened)
        assertNull(stream.next()); assertNull(stream.next())
        assertEquals(listOf(Triple("s1", 0, "first"), Triple("s1", 1, null),
            Triple("s2", 0, "last"), Triple("s2", 1, null)), source.calls)
    }

    @Test fun emptySpeechIsFailureAndCannotSkipToNextText() = runTest {
        val source = Source().apply { fetch = { _, _, _ -> ReadAloudChunk(byteArrayOf(), true) } }
        val stream = ReadAloudPcmStream(listOf("first", "never").iterator(), source, {}, {})
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, source.calls.size)
    }

    @Test fun startupTimeoutCancelsTheRequestAndDoesNotReadLaterText() = runTest {
        var cancelled = false; var waiting = 0
        val source = Source().apply { fetch = { _, _, _ ->
            try { awaitCancellation() } finally { cancelled = true }
        } }
        val stream = ReadAloudPcmStream(listOf("first", "never").iterator(), source, {}, { waiting++ })
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is TimeoutCancellationException)
        assertTrue(cancelled); assertEquals(1, waiting); assertEquals(1, source.calls.size)
    }

    @Test fun cancellationDuringOpeningCannotSendAudioRequest() = runTest {
        var registered: String? = null
        val source = Source()
        val stream = ReadAloudPcmStream(listOf("first").iterator(), source,
            opening = { registered = it; awaitCancellation() }, waiting = {})
        val read = launch { stream.next() }; runCurrent()
        assertNotNull(registered)
        read.cancelAndJoin()
        assertTrue(source.calls.isEmpty())
    }

    @Test fun cancellationDuringNextStartRetainsExactIdForOwnerStop() = runTest {
        val source = Source(); var id = 0; var registered: String? = null; var cancelled = false
        source.fetch = { stream, seq, _ ->
            if (stream == "s2") try { awaitCancellation() } finally { cancelled = true }
            else if (seq == 0) ReadAloudChunk(byteArrayOf(1, 2), false) else ReadAloudChunk(byteArrayOf(), true)
        }
        val stream = ReadAloudPcmStream(listOf("first", "second", "never").iterator(), source,
            opening = { registered = it }, waiting = {}, newId = { "s${++id}" })
        stream.next()
        val next = launch { stream.next() }; runCurrent()
        assertEquals("s2", registered)
        next.cancelAndJoin()
        assertTrue(cancelled); assertEquals(2, id)
    }

    @Test fun admissionGuardRunsBeforeEveryTextStart() = runTest {
        val source = Source(); var opened = 0
        val stream = ReadAloudPcmStream(listOf("first", "blocked").iterator(), source,
            opening = { check(++opened == 1) }, waiting = {})
        stream.next()
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf("first", null), source.calls.map { it.third })
    }

    @Test fun laterFailureIsPropagatedWithoutRetryingOrSkippingText() = runTest {
        val source = Source().apply { fetch = { _, seq, text ->
            if (text == "second") throw IOException("fixture")
            if (seq == 0) ReadAloudChunk(byteArrayOf(1, 2), false) else ReadAloudChunk(byteArrayOf(), true)
        } }
        val stream = ReadAloudPcmStream(listOf("first", "second", "never").iterator(), source, {}, {})
        stream.next()
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is IOException)
        assertEquals(listOf("first", null, "second"), source.calls.map { it.third })
    }

    @Test fun deadlineAppliesPerTextNotToTheWholeLongReply() = runTest {
        val source = Source()
        val stream = ReadAloudPcmStream(listOf("first", "second").iterator(), source, {}, {}, nowMs = { currentTime })
        stream.next(); advanceTimeBy(19 * 60_000L)
        stream.next(); advanceTimeBy(19 * 60_000L)
        assertNull(stream.next())
    }

    @Test fun oversizeTextIsRejectedBeforeRegistrationOrTransmission() = runTest {
        val source = Source(); var opened = false
        val stream = ReadAloudPcmStream(listOf("x".repeat(481)).iterator(), source, { opened = true }, {})
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is IllegalArgumentException)
        assertFalse(opened); assertTrue(source.calls.isEmpty())
    }

    @Test fun preservesPerStreamSequenceBound() = runTest {
        val source = Source().apply { fetch = { _, _, _ -> ReadAloudChunk(byteArrayOf(1, 2), false) } }
        val stream = ReadAloudPcmStream(listOf("first").iterator(), source, {}, {})
        repeat(301) { stream.next() }
        assertTrue(runCatching { stream.next() }.exceptionOrNull() is IllegalStateException)
        assertEquals(301, source.calls.size)
    }
}
