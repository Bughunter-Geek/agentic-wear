package io.github.sirbughunter.agenticwear.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudBatchPcmStreamTest {
    private class Source(val replies: List<ReadAloudChunk>) : MacSpeechSource {
        val requests = mutableListOf<List<String>?>()
        override suspend fun <T> connected(block: suspend () -> T): T = block()
        override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = error("not used")
        override suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>?): ReadAloudChunk {
            requests += texts; return replies[sequence]
        }
        override suspend fun stop(streamId: String) {}
    }
    private fun audio(vararg bytes: Int, ends: List<Long>, final: Boolean = false) =
        ReadAloudChunk(bytes.map { it.toByte() }.toByteArray(), false, final = final, batch = true, sentenceEnds = ends)

    private fun recoveringSource(fetch: suspend (String, Int, List<String>?) -> ReadAloudChunk) = object : MacSpeechSource {
        override suspend fun <T> connected(block: suspend () -> T): T = block()
        override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk = error("Batch expected")
        override suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>?) = fetch(streamId, sequence, texts)
        override suspend fun stop(streamId: String) {}
    }

    @Test fun slowMacGetsTimeToReconnectBeforeWatchFallback() = runTest {
        val requests = mutableListOf<Pair<String, Int>>()
        val source = recoveringSource { id, sequence, texts ->
            requests += id to sequence
            assertEquals(listOf("hello"), texts)
            // The recorded Mac needed 36.6 s for packet zero. Retrying its ID joins that same synthesis.
            delay((36_600L - testScheduler.currentTime).coerceAtLeast(0L))
            audio(1, 2, ends = listOf(2), final = true)
        }
        val stream = RecoveringMacSpeechBatch(listOf("hello"), source, {}, {})
        val piece = stream.next()!!.pieces.single()
        assertTrue(piece.complete)
        assertArrayEquals(byteArrayOf(1, 2), piece.pcm)
        assertEquals(3, requests.size)
        assertEquals(1, requests.distinct().size)
        assertEquals(36_600L, testScheduler.currentTime)
    }

    @Test fun reconnectAfterPartialSentenceDeliversEachCompleteMacSentenceOnce() = runTest {
        val starts = mutableListOf<List<String>>()
        val continuations = mutableListOf<Pair<String, Int>>()
        val source = recoveringSource { id, sequence, texts ->
            if (texts != null) starts += listOf(texts) else continuations += id to sequence
            when {
                starts.size == 1 && sequence == 0 -> audio(1, 2, 7, 8, ends = listOf(2))
                continuations.size == 1 -> throw java.io.IOException("route lost")
                starts.size == 1 -> throw ReadAloudRemoteFailure()
                else -> audio(3, 4, ends = listOf(2), final = true)
            }
        }
        val batch = RecoveringMacSpeechBatch(listOf("one", "two"), source, {}, {})
        val first = batch.next()!!.pieces.single()
        val second = batch.next()!!.pieces.single()
        assertNull(batch.next())
        assertEquals(listOf(0, 1), listOf(first.sentence, second.sentence))
        assertArrayEquals(byteArrayOf(1, 2), first.pcm)
        assertArrayEquals(byteArrayOf(3, 4), second.pcm)
        assertEquals(listOf(listOf("one", "two"), listOf("two")), starts)
        assertEquals(2, continuations.size)
        assertEquals(1, continuations.distinct().size)
        assertEquals(2, batch.consumedTexts)
    }

    @Test fun aLongMacSentenceKeepsItsVoiceWhilePacketsAreArriving() = runTest {
        val source = recoveringSource { _, sequence, _ ->
            if (sequence == 0) {
                delay(10_000L)
                audio(1, 2, ends = emptyList())
            } else {
                delay(38_000L)
                audio(3, 4, ends = listOf(4), final = true)
            }
        }
        val batch = RecoveringMacSpeechBatch(listOf("long sentence"), source, {}, {})
        val pcm = batch.next()!!.pieces.flatMap { it.pcm.toList() }.toByteArray()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), pcm)
        assertEquals(48_000L, testScheduler.currentTime)
        assertNull(batch.next())
    }

    @Test fun offlineReadAllowsFallbackAtDeadlineAndStopCancelsRecovery() = runTest {
        var attempts = 0
        val source = recoveringSource { _, _, _ -> attempts++; throw java.io.IOException("offline") }
        val batch = RecoveringMacSpeechBatch(listOf("only"), source, {}, {})
        val elapsed = runCatching { batch.next() }.exceptionOrNull()
        assertTrue(elapsed is TimeoutCancellationException)
        assertEquals(45_000L, testScheduler.currentTime)
        assertTrue(attempts in 2..10)
        val stopped = launch { batch.next() }
        runCurrent()
        stopped.cancelAndJoin()
        val count = attempts
        advanceTimeBy(60_000L)
        assertEquals(count, attempts)
    }

    @Test fun singlePacketCrossesSentencesWithExactBytesAndNoBoundaryRequest() = runTest {
        val source = Source(listOf(audio(1,2,3,4,5,6, ends=listOf(2,6), final=true)))
        val stream = ReadAloudBatchPcmStream(listOf("first", "second"), source, {}, {})
        val pieces = stream.next()!!.pieces
        assertEquals(listOf(0,1), pieces.map { it.sentence })
        assertArrayEquals(byteArrayOf(1,2), pieces[0].pcm)
        assertArrayEquals(byteArrayOf(3,4,5,6), pieces[1].pcm)
        assertTrue(pieces.all { it.complete }); assertNull(stream.next())
        assertEquals(listOf(listOf("first", "second")), source.requests)
        assertEquals(2,stream.consumedTexts)
    }
    @Test fun laterPacketMayConfirmBoundaryAtPreviousPacketEnd() = runTest {
        val source = Source(listOf(audio(1,2, ends=emptyList()),audio(3,4, ends=listOf(2,4),final=true)))
        val stream = ReadAloudBatchPcmStream(listOf("first","second"),source,{}, {})
        assertFalse(stream.next()!!.pieces.single().complete)
        val pieces=stream.next()!!.pieces
        assertEquals(0,pieces[0].pcm.size);assertTrue(pieces[0].complete);assertEquals(0,pieces[0].sentence)
        assertEquals(1,pieces[1].sentence);assertArrayEquals(byteArrayOf(3,4),pieces[1].pcm)
        assertNull(stream.next())
    }
    @Test fun incompleteOrChangedMetadataFailsBeforeExposingPacket() = runTest {
        for (bad in listOf(audio(3,4,ends=listOf(4,6),final=true), audio(3,4,ends=listOf(2),final=true),
            audio(3,4,ends=listOf(1,4),final=true),audio(3,4,ends=listOf(2,2),final=true))) {
            val source=Source(listOf(audio(1,2,ends=listOf(2)),bad))
            val stream=ReadAloudBatchPcmStream(listOf("a","b"),source,{}, {})
            stream.next()
            assertTrue(runCatching { stream.next() }.isFailure)
        }
    }
    @Test fun legacyBridgeCompletesOnlyFirstTextAndDoesNotPretendFollowingWasRead() = runTest {
        val source=Source(listOf(ReadAloudChunk(byteArrayOf(1,2),false,final=true)))
        val stream=ReadAloudBatchPcmStream(listOf("a","b"),source,{}, {})
        assertTrue(stream.next()!!.pieces.single().complete)
        assertEquals(1,stream.consumedTexts);assertNull(stream.next())
    }
    @Test fun legacyEofRemainsSupported() = runTest {
        val source=Source(listOf(ReadAloudChunk(byteArrayOf(1,2),false),ReadAloudChunk(byteArrayOf(),true)))
        val stream=ReadAloudBatchPcmStream(listOf("a","b"),source,{}, {})
        assertFalse(stream.next()!!.pieces.single().complete)
        assertTrue(stream.next()!!.pieces.single().complete)
        assertEquals(1,stream.consumedTexts);assertNull(stream.next())
    }
    @Test fun cancellationBeforeSendCannotPrepareAnySentence() = runTest {
        val source=Source(emptyList())
        val stream=ReadAloudBatchPcmStream(listOf("a","b"),source,{awaitCancellation()}, {})
        val work=launch { stream.next() };runCurrent();work.cancelAndJoin()
        assertTrue(source.requests.isEmpty())
    }
    @Test fun excessiveBatchIsRejectedBeforeRegistration() = runTest {
        val source=Source(emptyList());var opened=false
        val stream=ReadAloudBatchPcmStream(List(9){"a"},source,{opened=true}, {})
        assertTrue(runCatching { stream.next() }.isFailure);assertFalse(opened);assertTrue(source.requests.isEmpty())
    }
}
