package io.github.sirbughunter.agenticwear.voice

import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/**
 * One reply over bounded v1 streams. Consumed serially by the player's single prefetch.
 * Only text EOF advances to the next stream; final null means the entire reply is finished.
 * [opening] registers each ID with the player's cancellation owner BEFORE any network send.
 */
internal class ReadAloudPcmStream(
    private val texts: Iterator<String>,
    private val source: MacSpeechSource,
    private val opening: suspend (String) -> Unit,
    private val waiting: () -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Runs when the text opened last has delivered all of its audio. */
    private val ended: () -> Unit = {},
) {
    var streamId: String? = null
        private set
    private var sequence = 0
    private var receivedPcm = false
    private var openedAt = 0L
    private var finished = false
    private var finishAfterChunk = false

    suspend fun next(): ReadAloudChunk? {
        if (finished) return null
        while (true) {
            currentCoroutineContext().ensureActive()
            // Publish completion only after the caller has stored the final PCM bytes.
            // Older bridges still send an empty EOF response; new ones mark the final audio.
            if (finishAfterChunk) {
                finishAfterChunk = false
                streamId = null
                ended()
            }
            val firstText = if (streamId == null) {
                if (!texts.hasNext()) { finished = true; return null }
                texts.next().also { text ->
                    require(text.isNotBlank() && text.length <= READ_ALOUD_TEXT_CHARS)
                    val id = newId()
                    opening(id)
                    streamId = id
                    sequence = 0
                    receivedPcm = false
                    openedAt = nowMs()
                }
            } else null
            // Retain a deadline per bounded synthesis, not a cap on an arbitrarily long reply.
            val remaining = 20 * 60_000L - (nowMs() - openedAt)
            check(remaining > 0) { "Read-aloud synthesis timed out" }
            check(sequence <= 300) { "Read-aloud sequence limit exceeded" }
            val chunk = withTimeout(remaining) {
                if (firstText != null) awaitReadAloudStartup(waiting) {
                    source.chunk(checkNotNull(streamId), 0, firstText)
                } else source.chunk(checkNotNull(streamId), sequence)
            }
            currentCoroutineContext().ensureActive()
            if (chunk.done) {
                // An empty successful stream must not silently discard a nonempty text chunk.
                check(receivedPcm) { "Mac returned no speech" }
                streamId = null
                ended()
            } else {
                receivedPcm = true
                finishAfterChunk = chunk.final
                sequence++
                return chunk
            }
        }
    }
}
