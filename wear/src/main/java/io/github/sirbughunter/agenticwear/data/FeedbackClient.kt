package io.github.sirbughunter.agenticwear.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal const val MAX_FEEDBACK_NOTE_CHARS = 4_000
internal const val MAX_FEEDBACK_ATTACHMENT_BYTES = 4 * 1024 * 1024
internal const val PUBLIC_GITHUB_ISSUES_URL = "github.com/Bughunter-Geek/agentic-wear/issues"

internal val ALLOWED_FEEDBACK_MIME_TYPES = setOf("image/png", "image/jpeg", "video/mp4")

internal data class WatchFeedbackMetadata(
    val appVersion: String,
    val buildCode: Int,
    val releaseChannel: String,
    val watchModel: String,
    val wearOsVersion: String,
    val sdkInt: Int,
    val theme: String,
    val amoled: Boolean,
    val textSize: String,
    val screen: String,
    val privacyMasked: Boolean,
)

internal data class FeedbackSubmissionResult(
    val issueNumber: Int?,
    val issueUrl: String?,
)

/** The receiver answered and refused. Repeating the post cannot help and could file a second issue. */
internal class FeedbackRejectedException(val status: Int, message: String) : IOException(message)

internal class FeedbackDeliveryUnconfirmed(cause: Throwable? = null) :
    IOException("Delivery unconfirmed. Check GitHub Issues before posting again.", cause)

internal fun buildFeedbackPayloadJson(note: String, metadata: WatchFeedbackMetadata): JSONObject {
    val safeNote = note.trim().take(MAX_FEEDBACK_NOTE_CHARS)
    val meta = JSONObject()
        .put("appVersion", metadata.appVersion.take(80))
        .put("buildCode", metadata.buildCode)
        .put("releaseChannel", metadata.releaseChannel.take(40))
        .put("watchModel", metadata.watchModel.take(80))
        .put("wearOsVersion", metadata.wearOsVersion.take(40))
        .put("sdkInt", metadata.sdkInt)
        .put("theme", metadata.theme.take(40))
        .put("amoled", metadata.amoled)
        .put("textSize", metadata.textSize.take(40))
        .put("screen", metadata.screen.take(60))
        .put("privacyMasked", metadata.privacyMasked)
    return JSONObject()
        .put("version", 1)
        .put("source", "watch")
        .put("note", safeNote)
        .put("metadata", meta)
}

internal fun validateFeedbackSubmission(
    endpointUrl: String,
    note: String,
    attachmentBytes: Int?,
    attachmentMimeType: String?,
): String? {
    val trimmedUrl = endpointUrl.trim()
    if (trimmedUrl.isEmpty()) {
        return "1-tap public feedback isn't configured in this build yet. Visit $PUBLIC_GITHUB_ISSUES_URL or deploy the feedback receiver."
    }
    val parsed = runCatching { URL(trimmedUrl) }.getOrNull()
    if (parsed == null || parsed.protocol != "https" || parsed.host.isNullOrBlank()) {
        return "Feedback endpoint must use HTTPS."
    }
    val cleanNote = note.trim()
    if (cleanNote.isEmpty() && attachmentBytes == null) {
        return "Add a note or capture before posting."
    }
    if (cleanNote.length > MAX_FEEDBACK_NOTE_CHARS) {
        return "Feedback note is too long (max $MAX_FEEDBACK_NOTE_CHARS characters)."
    }
    if (attachmentBytes != null) {
        if (attachmentBytes <= 0) return "Attached capture is empty."
        if (attachmentBytes > MAX_FEEDBACK_ATTACHMENT_BYTES) {
            return "Attached capture is too large (max 4 MB)."
        }
        if (attachmentMimeType !in ALLOWED_FEEDBACK_MIME_TYPES) {
            return "Unsupported capture format."
        }
    }
    return null
}

internal fun parseFeedbackResponse(status: Int, responseText: String): FeedbackSubmissionResult {
    val json = runCatching { JSONObject(responseText) }.getOrNull()
    if (status in 200..299) {
        val number = json?.opt("issueNumber")
        if (json?.opt("ok") != true || number !is Int || number <= 0) throw FeedbackDeliveryUnconfirmed()
        val url = "https://$PUBLIC_GITHUB_ISSUES_URL/$number"
        return FeedbackSubmissionResult(issueNumber = number, issueUrl = url)
    }
    if (json?.opt("uncertain") == true || status >= 500 && json?.opt("definitive") != true) throw FeedbackDeliveryUnconfirmed()
    val serverError = json?.optString("error")?.takeIf(String::isNotBlank)
    val message = when (status) {
        429 -> serverError ?: "Too many feedback posts right now. Please try again later."
        400, 413 -> serverError ?: "Feedback could not be accepted."
        else -> serverError ?: "Could not post feedback (HTTP $status)."
    }
    throw FeedbackRejectedException(status, message)
}

internal class FeedbackClient internal constructor(private val newRoute: () -> RelayNetworkRoute) {
    constructor(context: Context) : this({ WatchRelayNetworkRoute(context.applicationContext) })

    internal suspend fun submit(
        endpointUrl: String,
        note: String,
        metadata: WatchFeedbackMetadata,
        attachmentFile: File?,
        attachmentMimeType: String?,
        submissionId: String = UUID.randomUUID().toString(),
        beforePublish: () -> Unit = {},
    ): Result<FeedbackSubmissionResult> = withContext(Dispatchers.IO) {
        val uploadContext = coroutineContext
        runCatching {
            if (attachmentFile != null && !attachmentFile.isFile) throw IOException("The capture is missing. Record it again before posting.")
            val fileLength = attachmentFile?.takeIf { it.isFile }?.length()?.let {
                if (it > Int.MAX_VALUE) Int.MAX_VALUE else it.toInt()
            }
            val problem = validateFeedbackSubmission(endpointUrl, note, fileLength, attachmentMimeType)
            if (problem != null) throw IOException(problem)

            val url = URL("${endpointUrl.trim().trimEnd('/')}/v1/feedback")
            val payloadBytes = buildFeedbackPayloadJson(note, metadata).toString().toByteArray(Charsets.UTF_8)
            val route = newRoute()
            var started = false
            fun post(): FeedbackSubmissionResult {
                if (attachmentFile != null) verifyMediaSupport(route, URL(url, "media-status"))
                return postMultipart(route, url, payloadBytes, attachmentFile, attachmentMimeType, submissionId,
                checkActive = { uploadContext.ensureActive() }, beforeBody = {
                    uploadContext.ensureActive()
                    beforePublish()
                    started = true
                })
            }
            try {
                try {
                    post()
                } catch (rejected: FeedbackRejectedException) {
                    throw rejected
                } catch (uncertain: FeedbackDeliveryUnconfirmed) {
                    throw uncertain
                } catch (first: IOException) {
                    if (started) throw FeedbackDeliveryUnconfirmed(first)
                    uploadContext.ensureActive()
                    route.recover()
                    try {
                        post()
                    } catch (second: IOException) {
                        if (started && second !is FeedbackRejectedException && second !is FeedbackDeliveryUnconfirmed) throw FeedbackDeliveryUnconfirmed(second)
                        throw second
                    }
                }
            } finally {
                route.close()
            }
        }
    }

    /** Older receivers cannot withdraw published media. Check before sending any capture bytes. */
    private fun verifyMediaSupport(route: RelayNetworkRoute, url: URL) {
        val connection = route.open(url)
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            val ready = connection.responseCode == 200 && connection.inputStream.use {
                runCatching { JSONObject(String(readBounded(BufferedInputStream(it)), Charsets.UTF_8)).optBoolean("acceptsMedia") }.getOrDefault(false)
            }
            if (!ready) throw FeedbackRejectedException(503,
                "Public attachments are unavailable. Your draft is saved. You can also send the capture to your Mac.")
        } finally {
            connection.disconnect()
        }
    }

    private fun postMultipart(
        route: RelayNetworkRoute,
        url: URL,
        payloadBytes: ByteArray,
        attachmentFile: File?,
        attachmentMimeType: String?,
        submissionId: String,
        checkActive: () -> Unit,
        beforeBody: () -> Unit,
    ): FeedbackSubmissionResult {
        val boundary = "----awfb-${UUID.randomUUID().toString().replace("-", "")}"
        val connection = route.open(url)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20_000
            connection.readTimeout = 45_000
            connection.doOutput = true
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setChunkedStreamingMode(16 * 1024)
            connection.setRequestProperty("X-Feedback-Id", submissionId)
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { out ->
                beforeBody()
                writePartHeader(out, boundary, "payload", null, "application/json; charset=utf-8")
                out.write(payloadBytes)
                out.write(CRLF)
                if (attachmentFile != null && attachmentMimeType != null) {
                    val ext = when (attachmentMimeType) {
                        "image/jpeg" -> "jpg"
                        "video/mp4" -> "mp4"
                        else -> "png"
                    }
                    writePartHeader(out, boundary, "attachment", "capture.$ext", attachmentMimeType)
                    attachmentFile.inputStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                    }
                    out.write(CRLF)
                }
                out.write("--$boundary--\r\n".toByteArray(Charsets.US_ASCII))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.let { BufferedInputStream(it).use(::readBounded) } ?: ByteArray(0)
            return parseFeedbackResponse(status, String(bytes, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    private fun writePartHeader(
        out: OutputStream,
        boundary: String,
        name: String,
        filename: String?,
        contentType: String,
    ) {
        val sb = StringBuilder()
        sb.append("--").append(boundary).append("\r\n")
        sb.append("Content-Disposition: form-data; name=\"").append(name).append("\"")
        if (filename != null) sb.append("; filename=\"").append(filename).append("\"")
        sb.append("\r\nContent-Type: ").append(contentType).append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun readBounded(input: BufferedInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4 * 1024)
        while (output.size() < 64 * 1024) {
            val count = input.read(buffer, 0, minOf(buffer.size, 64 * 1024 - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        private val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
    }
}
