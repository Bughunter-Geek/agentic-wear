package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.sirbughunter.agenticwear.model.MAX_TRANSCRIPT_CHARS
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal class UnconfirmedWatchCapture(cause: Throwable) : IOException("Capture delivery is unconfirmed", cause)

internal data class WatchCaptureReplyResult(
    val delivered: Boolean,
    val threadId: String?,
    val noteText: String?,
)

/** What the Mac made of a voice note. For a voice edit: the edited note, and its notice or the matches to choose from. */
internal data class SpokenNote(
    val text: String,
    val notice: String? = null,
    val choices: List<String> = emptyList(),
)

internal object WatchCaptureReplies {
    internal data class ChunkOutcome(
        val ack: Boolean,
        val ready: WatchCaptureReplyResult?,
    )

    private data class Request(
        val captureId: String,
        val chunkIndex: Int,
        val reply: CompletableDeferred<Unit> = CompletableDeferred(),
        var ack: Boolean = false,
        var ready: WatchCaptureReplyResult? = null,
        var error: String? = null,
    )

    private data class NoteRequest(
        val reply: CompletableDeferred<Unit> = CompletableDeferred(),
        var text: String? = null,
        var notice: String? = null,
        var choices: List<String> = emptyList(),
        var error: String? = null,
    )

    private val lane = Mutex()
    private val pending = ConcurrentHashMap<String, Request>()
    private val pendingNotes = ConcurrentHashMap<String, NoteRequest>()

    suspend fun <T> withUploadLane(block: suspend () -> T): T = lane.withLock { block() }

    // The bridge keeps unfinished captures for two minutes since the last accepted part.
    // Allow a slow Bluetooth upload, then start a fresh window for its acknowledgment.
    suspend fun sendChunkAndAwaitReply(
        reply: Deferred<Unit>,
        isFinal: Boolean,
        send: suspend () -> Unit,
        fetch: suspend () -> Unit,
    ): Boolean {
        awaitReplyOrWork(reply) {
            val uploaded = withTimeoutOrNull(90_000L) { send(); true } ?: false
            if (!uploaded) throw IOException("Watch capture upload timed out")
        }
        if (reply.isCompleted) {
            reply.await()
            return true
        }
        return awaitInboxReply(reply, if (isFinal) 45_000L else 15_000L, send = {}, fetch = fetch)
    }

    suspend fun awaitChunk(
        requestId: String,
        captureId: String,
        chunkIndex: Int,
        sendAndWait: suspend (Deferred<Unit>) -> Boolean,
    ): ChunkOutcome {
        val request = Request(captureId, chunkIndex)
        pending[requestId] = request
        try {
            if (!sendAndWait(request.reply)) throw IOException("Watch capture timed out waiting for your Mac")
            request.error?.let { throw IOException(it) }
            return ChunkOutcome(request.ack, request.ready)
        } finally {
            pending.remove(requestId, request)
        }
    }

    fun receive(payload: JSONObject) {
        val id = payload.optString("requestId")
        val request = pending[id] ?: return
        val incomingCapture = payload.optString("captureId")
        if (incomingCapture != request.captureId) return
        if (payload.optString("kind") == "watch.capture.ack" && payload.optInt("chunkIndex", -1) != request.chunkIndex) return
        if (!pending.remove(id, request)) return
        when (payload.optString("kind")) {
            "watch.capture.ack" -> request.ack = true
            "watch.capture.ready" -> if (payload.opt("delivered") !is Boolean || !payload.has("threadId")) {
                request.error = "Your Mac did not confirm the capture destination"
            } else request.ready = WatchCaptureReplyResult(
                delivered = payload.optBoolean("delivered", false),
                threadId = if (payload.isNull("threadId")) null else payload.getString("threadId"),
                noteText = payload.optString("noteText").takeIf(String::isNotBlank),
            )
            "watch.capture.error" -> request.error = payload.optString("message").takeIf(String::isNotBlank)
                ?: "Your Mac could not save that Watch capture"
        }
        request.reply.complete(Unit)
    }

    suspend fun awaitTranscription(
        requestId: String,
        sendAndWait: suspend (Deferred<Unit>) -> Boolean,
    ): SpokenNote {
        val request = NoteRequest()
        pendingNotes[requestId] = request
        try {
            if (!sendAndWait(request.reply)) {
                throw IOException("Voice note timed out waiting for FluidVoice on your Mac")
            }
            request.error?.let { throw IOException(it) }
            val text = request.text?.takeIf(String::isNotBlank)
                ?: throw IOException("Fluid Speech Pro did not return recognizable speech")
            return SpokenNote(text, request.notice, request.choices)
        } finally {
            pendingNotes.remove(requestId, request)
        }
    }

    fun tryReceiveTranscription(payload: JSONObject): Boolean {
        val id = payload.optString("requestId")
        if (id.isBlank()) return false
        val request = pendingNotes.remove(id) ?: return false
        when (payload.optString("kind")) {
            "transcription.ready" -> {
                val text = payload.optString("text").trim().take(MAX_TRANSCRIPT_CHARS)
                if (text.isNotEmpty()) request.text = text
                else request.error = "Fluid Speech Pro did not return recognizable speech"
                request.notice = payload.optString("editNotice").trim().take(240).takeIf(String::isNotEmpty)
                request.choices = payload.optJSONArray("editChoices")?.let { choices ->
                    (0 until minOf(choices.length(), 5)).mapNotNull { i ->
                        choices.optString(i).trim().take(MAX_TRANSCRIPT_CHARS).takeIf(String::isNotEmpty)
                    }
                }.orEmpty()
            }
            "transcription.error" -> {
                request.error = payload.optString("message").trim().takeIf(String::isNotEmpty)
                    ?: "FluidVoice could not transcribe your voice note"
            }
            else -> {
                pendingNotes.putIfAbsent(id, request)
                return false
            }
        }
        request.reply.complete(Unit)
        return true
    }

    fun cancelTranscription(requestId: String?) {
        if (requestId.isNullOrBlank()) return
        pendingNotes.remove(requestId)?.reply?.cancel()
    }
}
