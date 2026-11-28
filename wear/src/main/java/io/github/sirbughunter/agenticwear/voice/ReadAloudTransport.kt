package io.github.sirbughunter.agenticwear.voice

import android.content.Context
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.live.LiveSignaling
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import io.github.sirbughunter.agenticwear.data.awaitInboxReply
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Most speech one compressed reply may carry: sixteen seconds. Raw PCM replies stay at four. */
internal const val READ_ALOUD_PACKET_PCM_BYTES = 768000

internal class ReadAloudRemoteFailure : IllegalStateException("Mac read-aloud is unavailable")
internal class ReadAloudNoReply : IllegalStateException("Mac read-aloud reply timed out")

internal data class ReadAloudChunk(val pcm: ByteArray, val done: Boolean, val processingMs: Long? = null, val final: Boolean = false,
    val batch: Boolean = false, val sentenceEnds: List<Long> = emptyList())

internal fun decodeReadAloudChunk(payload: JSONObject, streamId: String, sequence: Int): ReadAloudChunk {
    require(payload.optInt("version") == 1 && payload.optString("streamId") == streamId)
    if (payload.optString("kind") == "readAloud.error") throw ReadAloudRemoteFailure()
    require(payload.optString("kind") == "readAloud.chunk" && payload.optInt("sequence", -1) == sequence)
    require(payload.optInt("sampleRate") == 24000 && payload.opt("done") is Boolean)
    val encoded = payload.getString("audioBase64")
    require(encoded.length <= 256000)
    val wire = java.util.Base64.getDecoder().decode(encoded)
    val encoding = payload.opt("audioEncoding")
    require(encoding == null || encoding == "aac-m4a")
    val pcm = if (encoding == "aac-m4a") {
        val size = payload.get("pcmBytes") as? Number ?: error("Missing PCM size")
        val bytes = size.toDouble()
        require(bytes.isFinite() && bytes > 0 && bytes <= READ_ALOUD_PACKET_PCM_BYTES && bytes % 2 == 0.0)
        decodeReadAloudAac(wire, bytes.toInt())
    } else wire
    val done = payload.getBoolean("done")
    require(if (done) pcm.isEmpty() else pcm.isNotEmpty() && pcm.size <= (if (encoding == null) 192000 else READ_ALOUD_PACKET_PCM_BYTES) && pcm.size % 2 == 0)
    // Optional diagnostics never reject otherwise valid audio from an older bridge.
    val timing = payload.opt("processingMs") as? Number
    val processingMs = timing?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= 120000 && it % 1.0 == 0.0 }?.toLong()
    val terminal = payload.opt("final")
    require(terminal == null || terminal is Boolean)
    val final = terminal == true
    require(!final || !done)
    val batch = payload.opt("batch")
    require(batch == null || batch == true)
    val ends = if (batch == true) {
        val array = payload.getJSONArray("sentenceEnds")
        require(array.length() <= 8)
        List(array.length()) { i ->
            val raw = array.get(i) as? Number ?: error("Invalid sentence boundary")
            val n = raw.toDouble()
            require(n.isFinite() && n > 0 && n <= 301L * 192000L && n % 2.0 == 0.0)
            n.toLong()
        }.also { values -> require(values.zipWithNext().all { (a, b) -> a < b }) }
    } else emptyList()
    return ReadAloudChunk(pcm, done, processingMs, final, batch == true, ends)
}

/** Pull-driven, encrypted speech. Only an outstanding matching request can receive audio. */
internal interface MacSpeechSource {
    suspend fun <T> connected(block: suspend () -> T): T
    suspend fun chunk(streamId: String, sequence: Int, text: String? = null): ReadAloudChunk
    val supportsBatches: Boolean get() = false
    val supportsPushAhead: Boolean get() = false
    fun hasChunkDownloaded(streamId: String, sequence: Int): Boolean = false
    suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>? = null): ReadAloudChunk =
        chunk(streamId, sequence, texts?.firstOrNull())
    suspend fun stop(streamId: String)
    suspend fun timing(streamId: String, connectedMs: Long, firstReplyMs: Long, firstWriteMs: Long, playbackMs: Long, bridgeMs: Long?) {}
    suspend fun diagnostic(traceId: String, stage: String, reason: String, durationMs: Long, sentence: Int, packetMs: Long, fetching: Boolean, textComplete: Boolean, sourceStreamId: String?) {}
}

internal interface ReadAloudSignaling {
    suspend fun <T> connected(block: suspend () -> T): T
    suspend fun send(kind: String, fields: JSONObject, requestId: String)
    suspend fun poll()
}

internal class ReadAloudTransport(
    private val signaling: ReadAloudSignaling,
    private val pushAheadEnabled: () -> Boolean = { false },
) : MacSpeechSource {
    constructor(context: Context) : this(
        object : ReadAloudSignaling {
            private val live = LiveSignaling(context.applicationContext)
            override suspend fun <T> connected(block: suspend () -> T): T = live.withPollingConnection(block)
            override suspend fun send(kind: String, fields: JSONObject, requestId: String) {
                live.send(kind, fields = fields, requestId = requestId)
            }
            override suspend fun poll() = live.poll()
        },
        pushAheadEnabled = { AppPreferences(context.applicationContext).readAloudPushSupported },
    )
    override suspend fun <T> connected(block: suspend () -> T): T = signaling.connected(block)

    override val supportsBatches: Boolean = true
    override val supportsPushAhead: Boolean get() = pushAheadEnabled()
    override fun hasChunkDownloaded(streamId: String, sequence: Int): Boolean =
        (streams[streamId]?.downloadedSequence?.get() ?: -1) >= sequence
    override suspend fun chunk(streamId: String, sequence: Int, text: String?): ReadAloudChunk =
        requestChunk(streamId, sequence, text, null)
    override suspend fun batchChunk(streamId: String, sequence: Int, texts: List<String>?): ReadAloudChunk =
        requestChunk(streamId, sequence, texts?.firstOrNull(), texts?.drop(1))

    private suspend fun awaitPushedChunk(state: StreamPushState, streamId: String, sequence: Int): ReadAloudChunk? {
        state.error.get()?.let { throw ReadAloudRemoteFailure() }
        state.buffered.remove(sequence)?.let { return decodeReadAloudChunk(it, streamId, sequence) }
        val response = CompletableDeferred<JSONObject>()
        val pending = Pending(streamId, sequence, response)
        state.waiting[sequence] = pending
        try {
            state.error.get()?.let { throw ReadAloudRemoteFailure() }
            state.buffered.remove(sequence)?.let { return decodeReadAloudChunk(it, streamId, sequence) }
            val arrived = awaitInboxReply(
                pending.received,
                2_500L,
                send = {},
                fetch = { signaling.poll() },
                initialPauseMs = 60L,
                maxPauseMs = 150L,
            )
            if (arrived) return decodeReadAloudChunk(response.await(), streamId, sequence)
        } catch (_: IOException) {
            // Fall through to an explicit readAloud.next request.
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
        } finally {
            state.waiting.remove(sequence, pending)
            response.cancel()
            pending.received.cancel()
        }
        return null
    }

    private suspend fun requestChunk(streamId: String, sequence: Int, text: String?, following: List<String>?): ReadAloudChunk {
        val pushCount = if (pushAheadEnabled()) 1 else 0
        val state = if (text != null) {
            if (pushCount > 0) registerStream(streamId) else { streams.remove(streamId); null }
        } else {
            streams[streamId]
        }
        if (text == null && state != null && sequence <= state.maxPushedSequence.get()) {
            awaitPushedChunk(state, streamId, sequence)?.let { return it }
        }
        // Retrying a lost response uses a new request id but the SAME stream/sequence.
        // The Mac caches that chunk, so a retry cannot skip or regenerate speech.
        var failure: Exception? = null
        repeat(2) {
            val requestId = UUID.randomUUID().toString()
            val response = CompletableDeferred<JSONObject>()
            val pending = Pending(streamId, sequence, response)
            requests[requestId] = pending
            if (state != null && pushCount > 0) {
                state.pushRequestIds += requestId
                state.maxPushedSequence.accumulateAndGet(sequence + pushCount, ::maxOf)
            }
            try {
                return withTimeout(25_000L) {
                    val fields = JSONObject().put("streamId", streamId)
                    if (text != null) {
                        fields.put("text", text)
                        fields.put("audioEncoding", "aac-m4a")
                        fields.put("packetPcmBytes", READ_ALOUD_PACKET_PCM_BYTES)
                        if (pushCount > 0) fields.put("pushAhead", pushCount)
                        if (following != null) fields.put("following", org.json.JSONArray(following))
                    } else {
                        fields.put("sequence", sequence)
                        if (pushCount > 0) fields.put("pushAhead", pushCount)
                    }
                    if (!awaitInboxReply(pending.received, 25_000L, send = {
                        signaling.send(if (text != null) "readAloud.start" else "readAloud.next", fields, requestId)
                    }, fetch = { signaling.poll() }, initialPauseMs = 60L, maxPauseMs = 150L)) throw ReadAloudNoReply()
                    decodeReadAloudChunk(response.await(), streamId, sequence)
                }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                failure = timeout
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IOException) { failure = error }
            finally { requests.remove(requestId, pending); response.cancel(); pending.received.cancel() }
        }
        throw failure ?: IllegalStateException("Mac read-aloud is unavailable")
    }

    override suspend fun timing(streamId: String, connectedMs: Long, firstReplyMs: Long, firstWriteMs: Long, playbackMs: Long, bridgeMs: Long?) {
        val fields = JSONObject().put("streamId", streamId)
            .put("connectedMs", connectedMs.coerceIn(0, 120000)).put("firstReplyMs", firstReplyMs.coerceIn(0, 120000))
            .put("firstWriteMs", firstWriteMs.coerceIn(0, 120000)).put("playbackMs", playbackMs.coerceIn(0, 120000))
        bridgeMs?.let { fields.put("bridgeMs", it.coerceIn(0, 120000)) }
        withTimeout(3000) { signaling.send("readAloud.timing", fields, UUID.randomUUID().toString()) }
    }

    override suspend fun diagnostic(traceId: String, stage: String, reason: String, durationMs: Long, sentence: Int, packetMs: Long, fetching: Boolean, textComplete: Boolean, sourceStreamId: String?) {
        val fields = JSONObject().put("streamId", traceId).put("stage", stage).put("reason", reason)
            .put("durationMs", durationMs.coerceIn(0L, 120_000L)).put("sentence", sentence.coerceIn(-1, 10_000))
            .put("packetMs", packetMs.coerceIn(0L, 120_000L)).put("fetching", fetching).put("textComplete", textComplete)
        sourceStreamId?.let { fields.put("sourceStreamId", it) }
        withTimeout(3000) { signaling.send("readAloud.diagnostic", fields, UUID.randomUUID().toString()) }
    }

    override suspend fun stop(streamId: String) {
        streams.remove(streamId)
        withTimeout(5000) { signaling.send("readAloud.stop", JSONObject().put("streamId", streamId), UUID.randomUUID().toString()) }
    }

    companion object {
        private data class Pending(val streamId: String, val sequence: Int, val result: CompletableDeferred<JSONObject>, val received: CompletableDeferred<Unit> = CompletableDeferred())
        private class StreamPushState {
            val pushRequestIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
            val maxPushedSequence = AtomicInteger(-1)
            val downloadedSequence = AtomicInteger(-1)
            val buffered = ConcurrentHashMap<Int, JSONObject>()
            val waiting = ConcurrentHashMap<Int, Pending>()
            val error = AtomicReference<JSONObject?>()
        }
        private val requests = ConcurrentHashMap<String, Pending>()
        private val streams = ConcurrentHashMap<String, StreamPushState>()
        private val streamOrder = java.util.ArrayDeque<String>()

        private fun registerStream(streamId: String): StreamPushState {
            val state = StreamPushState()
            synchronized(streamOrder) {
                streams[streamId] = state
                streamOrder.remove(streamId)
                streamOrder.addLast(streamId)
                while (streamOrder.size > 4) {
                    val stale = streamOrder.removeFirst()
                    if (stale != streamId) streams.remove(stale)
                }
            }
            return state
        }

        fun receive(payload: JSONObject) {
            if (payload.optInt("version") != 1) return
            val kind = payload.optString("kind")
            val requestId = payload.optString("requestId")
            val streamId = payload.optString("streamId")
            val request = requests[requestId]
            if (request != null && streamId == request.streamId &&
                (kind == "readAloud.error" || (kind == "readAloud.chunk" && payload.optInt("sequence", -1) == request.sequence))
            ) {
                // First correlated reply wins; duplicate/old chunks cannot advance the stream.
                if (request.result.complete(payload)) request.received.complete(Unit)
                return
            }
            val state = streams[streamId] ?: return
            if (requestId !in state.pushRequestIds) return
            if (kind == "readAloud.error") {
                state.error.compareAndSet(null, payload)
                for (waiter in state.waiting.values) {
                    if (waiter.result.complete(payload)) waiter.received.complete(Unit)
                }
                return
            }
            if (kind != "readAloud.chunk") return
            val sequence = payload.optInt("sequence", -1)
            if (sequence < 0 || sequence > state.maxPushedSequence.get()) return
            state.downloadedSequence.accumulateAndGet(sequence, ::maxOf)
            val waiter = state.waiting.remove(sequence)
            if (waiter != null) {
                if (waiter.result.complete(payload)) waiter.received.complete(Unit)
                return
            }
            if (state.buffered.size < 4) state.buffered.putIfAbsent(sequence, payload)
        }
    }
}
