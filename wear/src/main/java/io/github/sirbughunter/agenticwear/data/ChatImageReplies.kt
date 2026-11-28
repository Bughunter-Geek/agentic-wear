package io.github.sirbughunter.agenticwear.data

import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Correlates a paired image reply to one visible image request. No image bytes go into chat history. */
internal object ChatImageReplies {
    private const val MaxImageBytes = 160 * 1024
    private val lane = ImageRequestLane()
    private data class Request(
        val threadId: String,
        val imageId: String,
        val thumbnail: Boolean,
        val reply: CompletableDeferred<Unit> = CompletableDeferred(),
        var encoded: String? = null,
    )
    private val pending = ConcurrentHashMap<String, Request>()

    suspend fun load(
        threadId: String,
        imageId: String,
        thumbnail: Boolean,
        sendAndWait: suspend (JSONObject, Deferred<Unit>) -> Boolean,
    ): ByteArray = lane.run(viewer = !thumbnail) {
        val requestId = UUID.randomUUID().toString()
        val request = Request(threadId, imageId, thumbnail)
        pending[requestId] = request
        try {
            val fields = JSONObject().put("version", 1).put("kind", "chat.image.read").put("requestId", requestId)
                .put("threadId", threadId).put("imageId", imageId).put("thumbnail", thumbnail)
            if (!sendAndWait(fields, request.reply)) throw IOException("Image request timed out")
            val encoded = request.encoded ?: throw IOException("Image unavailable")
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size !in 3..MaxImageBytes || bytes[0] != 0xff.toByte() ||
                bytes[1] != 0xd8.toByte() || bytes[2] != 0xff.toByte()
            ) throw IOException("Invalid image")
            bytes
        } finally {
            pending.remove(requestId, request)
        }
    }

    fun receive(payload: JSONObject) {
        val id = payload.optString("requestId")
        val request = pending[id] ?: return
        if (payload.optString("threadId") != request.threadId ||
            payload.optString("imageId") != request.imageId ||
            payload.opt("thumbnail") != request.thumbnail ||
            !pending.remove(id, request)
        ) return
        if (payload.optString("kind") == "chat.image.ready") {
            request.encoded = payload.optString("jpegBase64").takeIf { it.length in 4..((MaxImageBytes + 2) / 3 * 4) }
        }
        request.reply.complete(Unit)
    }
}
