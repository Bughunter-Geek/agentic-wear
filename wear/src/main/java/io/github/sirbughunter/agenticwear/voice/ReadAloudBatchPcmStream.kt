package io.github.sirbughunter.agenticwear.voice

import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** Sentence boundaries refer to cumulative PCM bytes, never estimates of speech timing. */
internal data class ReadAloudPiece(val sentence: Int, val pcm: ByteArray, val complete: Boolean)
internal data class ReadAloudPacket(val pieces: List<ReadAloudPiece>, val processingMs: Long?)

/** One bounded batch; supports a permissive older bridge that only speaks the first supplied text. */
internal class ReadAloudBatchPcmStream(
    private val texts: List<String>, private val source: MacSpeechSource,
    private val opening: suspend (String) -> Unit, private val waiting: () -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    var streamId: String? = null; private set
    var consumedTexts: Int = 1; private set
    private var sequence = 0
    val hasNextDownloaded: Boolean get() = streamId?.let { source.hasChunkDownloaded(it, sequence) } == true
    private var openedAt = 0L
    private var receivedBytes = 0L
    private var knownEnds = emptyList<Long>()
    private var sentence = 0
    private var batch: Boolean? = null
    private var finished = false

    suspend fun next(): ReadAloudPacket? {
        currentCoroutineContext().ensureActive()
        if (finished) return null
        val starting = sequence == 0
        if (streamId == null) {
            require(texts.size in 1..8 && texts.all { it.isNotBlank() && it.length <= READ_ALOUD_TEXT_CHARS })
            val id = newId(); opening(id); streamId = id; openedAt = nowMs()
        }
        val remaining = 20 * 60_000L - (nowMs() - openedAt)
        check(remaining > 0 && sequence <= 300) { "Read-aloud batch limit exceeded" }
        val chunk = withTimeout(remaining) {
            if (starting) awaitReadAloudStartup(waiting) { source.batchChunk(checkNotNull(streamId), sequence, texts) }
            else source.batchChunk(checkNotNull(streamId), sequence)
        }
        currentCoroutineContext().ensureActive()
        check(chunk.pcm.size % 2 == 0 && chunk.pcm.size <= READ_ALOUD_PACKET_PCM_BYTES)
        check(if (chunk.done) chunk.pcm.isEmpty() else chunk.pcm.isNotEmpty())
        check(!chunk.final || !chunk.done)
        if (batch == null) { batch = chunk.batch; consumedTexts = if (chunk.batch) texts.size else 1 }
        check(batch == chunk.batch) { "Speech batch identity changed" }
        sequence++
        if (!chunk.batch) {
            // Older bridges may only synthesize the first text. Leave the rest for the next batch.
            receivedBytes += chunk.pcm.size
            check(receivedBytes > 0) { "Mac returned no speech" }
            finished = chunk.done || chunk.final
            return ReadAloudPacket(listOf(ReadAloudPiece(0, chunk.pcm, finished)), chunk.processingMs)
        }
        val end = receivedBytes + chunk.pcm.size
        val ends = chunk.sentenceEnds
        check(ends.size <= texts.size && ends.size >= knownEnds.size && ends.take(knownEnds.size) == knownEnds)
        check(ends.all { it > 0 && it % 2L == 0L && it <= end } && ends.zipWithNext().all { (a, b) -> a < b })
        if (chunk.done || chunk.final) check(ends.size == texts.size && ends.last() == end) { "Incomplete speech batch" }
        // Validate the entire packet before exposing any bytes or completion to the cache.
        val pieces = ArrayList<ReadAloudPiece>()
        var offset = receivedBytes
        var index = sentence
        while (index < texts.size) {
            val boundary = ends.getOrNull(index)
            if (boundary != null) check(boundary >= offset) { "Speech boundary moved backwards" }
            val stop = minOf(end, boundary ?: end)
            val complete = boundary != null && stop == boundary
            if (stop > offset || complete) pieces += ReadAloudPiece(index,
                chunk.pcm.copyOfRange((offset - receivedBytes).toInt(), (stop - receivedBytes).toInt()), complete)
            offset = stop
            if (complete) index++ else break
            if (offset == end && ends.getOrNull(index) != offset) break
        }
        check(offset == end) { "Speech bytes outside sentence boundaries" }
        receivedBytes = end; knownEnds = ends; sentence = index
        finished = index == texts.size
        return ReadAloudPacket(pieces, chunk.processingMs)
    }
}
