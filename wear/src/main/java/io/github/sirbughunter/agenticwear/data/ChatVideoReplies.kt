package io.github.sirbughunter.agenticwear.data

import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One chunk in memory at a time. Only a complete, digest-checked clip reaches the player. */
internal object ChatVideoReplies {
    private const val ChunkBytes = 144 * 1024
    private const val MaxBytes = 4_500_000
    private data class Request(val thread: String, val image: String, val offset: Int) {
        val reply = CompletableDeferred<Unit>()
        var payload: JSONObject? = null
    }
    private val pending = ConcurrentHashMap<String, Request>()

    fun receive(payload: JSONObject) {
        val id = payload.optString("requestId")
        val request = pending[id] ?: return
        if (payload.optString("threadId") != request.thread || payload.optString("imageId") != request.image ||
            payload.optInt("offset", -1) != request.offset || !pending.remove(id, request)) return
        if (payload.optString("kind") == "chat.video.ready") request.payload = payload
        request.reply.complete(Unit)
    }

    suspend fun download(thread: String, image: String, target: File,
                         send: suspend (JSONObject, Deferred<Unit>) -> Boolean) {
        var size = 0
        var offset = 0
        var checksum = ""
        val digest = MessageDigest.getInstance("SHA-256")
        target.outputStream().use { output ->
            do {
                val id = UUID.randomUUID().toString()
                val request = Request(thread, image, offset)
                pending[id] = request
                val response = try {
                    val fields = JSONObject().put("version", 1).put("kind", "chat.video.read").put("requestId", id)
                        .put("threadId", thread).put("imageId", image).put("offset", offset)
                    if (!send(fields, request.reply)) throw IOException("Video request timed out")
                    request.payload ?: throw IOException("Video unavailable")
                } finally {
                    pending.remove(id, request)
                }
                if (offset == 0) {
                    size = response.getInt("size")
                    checksum = response.getString("sha256")
                    require(size in 16..MaxBytes && checksum.matches(Regex("[0-9a-f]{64}")))
                }
                require(response.getInt("size") == size && response.getString("sha256") == checksum)
                val expected = minOf(ChunkBytes, size - offset)
                val encoded = response.getString("dataBase64")
                require(encoded.length == (expected + 2) / 3 * 4)
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                require(bytes.size == expected)
                output.write(bytes)
                digest.update(bytes)
                offset += expected
            } while (offset < size)
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == checksum)
    }
}
