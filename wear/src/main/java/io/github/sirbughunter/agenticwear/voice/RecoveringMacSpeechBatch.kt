package io.github.sirbughunter.agenticwear.voice

import io.github.sirbughunter.agenticwear.data.RelayException
import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** Only complete sentences enter the playback cache. A lost connection can then resume even
 * after the Mac's old stream has expired, without repeating audio or skipping any words. */
internal class RecoveringMacSpeechBatch(
    private val texts: List<String>,
    private val source: MacSpeechSource,
    private val opening: suspend (String) -> Unit,
    private val waiting: () -> Unit,
) {
    private var first = 0
    private var committed = 0
    private var stream = newStream()
    private val pending = ArrayList<ReadAloudPiece>()
    private var pendingBytes = 0L

    private fun newStream() = ReadAloudBatchPcmStream(texts.drop(first), source, opening, waiting)
    val streamId: String? get() = stream.streamId
    val hasNextDownloaded: Boolean get() = stream.hasNextDownloaded
    val consumedTexts: Int get() = first + stream.consumedTexts

    /** Start a fresh stall window after each real Mac packet, even during a long sentence. */
    suspend fun next(): ReadAloudPacket? {
        while (true) {
            val packet = withTimeout(45_000L) { fetchPacket() } ?: return null
            val ready = ArrayList<ReadAloudPiece>()
            for (piece in packet.pieces) {
                pendingBytes += piece.pcm.size
                check(pendingBytes <= 24L * 1024 * 1024) { "Mac sentence exceeds the playback cache" }
                pending += if (first == 0) piece else piece.copy(sentence = first + piece.sentence)
                if (piece.complete) {
                    ready.addAll(pending)
                    pending.clear()
                    pendingBytes = 0L
                    committed++
                }
            }
            if (ready.isNotEmpty()) return packet.copy(pieces = ready)
        }
    }

    private suspend fun fetchPacket(): ReadAloudPacket? {
        var backoff = 1_000L
        while (true) {
            try {
                return stream.next()
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                when (error) {
                    is IOException, is TimeoutCancellationException, is ReadAloudNoReply -> Unit
                    is RelayException -> if (error.status !in setOf(408, 425, 429) && error.status !in 500..599) throw error
                    is ReadAloudRemoteFailure -> {
                        // A remote rejection can mean the old Mac session expired. Rebuild only
                        // unfinished text. A transport timeout alone keeps the original synthesis.
                        pending.clear()
                        pendingBytes = 0L
                        first = committed
                        stream = newStream()
                    }
                    else -> throw error
                }
                waiting()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(15_000L)
                stream.streamId?.let { opening(it) }
            }
        }
    }
}
