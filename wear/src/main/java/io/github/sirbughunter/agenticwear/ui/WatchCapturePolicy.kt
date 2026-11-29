package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentSession
import java.security.MessageDigest
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val WATCH_CAPTURE_MAX_DURATION_MS = 60_000L
internal const val WATCH_CAPTURE_CHUNK_BYTES = 96_000
internal const val WATCH_CAPTURE_MAX_TOTAL_BYTES = 4_200_000
internal const val WATCH_CAPTURE_MAX_CHUNKS = 10
internal const val WATCH_CAPTURE_MAX_VOICE_BYTES = 450_000

internal data class WatchCaptureDestination(
    val threadId: String?,
    val label: String,
    val isCurrentChat: Boolean,
    /** Where the chat lives (T3 Code, Codex, Cloud, Dot), shown under its name in the picker. */
    val detail: String? = null,
)

/** The capture target picker: the open chat first, then the most recently used chats, and every other chat on request. */
internal data class WatchCaptureChoices(
    val recent: List<WatchCaptureDestination>,
    val more: List<WatchCaptureDestination>,
)

/**
 * [ordered] is the chat list newest-first, by when you last used each chat on the watch or it last had activity
 * (see [newestSessions]). Duplicates and the open chat appear once; [more] is bounded so the list stays light.
 */
internal fun watchCaptureChoices(
    current: WatchCaptureDestination?,
    ordered: List<io.github.sirbughunter.agenticwear.model.AgentSession>,
    recentLimit: Int = 8,
    moreLimit: Int = 40,
): WatchCaptureChoices {
    val others = ordered.distinctBy { it.id }.filter { it.id != current?.threadId }
        .map { WatchCaptureDestination(it.id, it.title.ifBlank { "Untitled chat" }, isCurrentChat = false, detail = captureSourceLabel(it.source)) }
    val recentOthers = others.take(if (current != null) recentLimit - 1 else recentLimit)
    return WatchCaptureChoices(listOfNotNull(current) + recentOthers, others.drop(recentOthers.size).take(moreLimit))
}

internal fun captureSourceLabel(source: String?): String = when (source) {
    "t3" -> "T3 Code"
    "dot" -> "Dot"
    "cloud" -> "Cloud"
    else -> "Codex"
}

internal const val WATCH_CAPTURE_FEEDBACK_DEST_ID = "__public_github_feedback__"

internal fun feedbackCaptureDestination(): WatchCaptureDestination = WatchCaptureDestination(
    threadId = WATCH_CAPTURE_FEEDBACK_DEST_ID,
    label = "Send as feedback",
    isCurrentChat = false,
    detail = "Posts publicly on GitHub",
)

internal fun isFeedbackDestination(dest: WatchCaptureDestination?): Boolean =
    dest?.threadId == WATCH_CAPTURE_FEEDBACK_DEST_ID

/** A capture includes a dictation sent at most this long before the capture (or during it). */
internal const val WATCH_CAPTURE_DICTATION_WINDOW_MS = 3L * 60_000L

/**
 * The dictation a capture carries: the latest one, when it was sent during or shortly before the capture.
 * Masked captures and public feedback never carry a dictation.
 */
internal fun dictationForCapture(
    latest: io.github.sirbughunter.agenticwear.data.DictationTraceLog.Entry?,
    capturedAtWallMs: Long,
    privacyMasked: Boolean,
    feedback: Boolean,
): io.github.sirbughunter.agenticwear.data.DictationTraceLog.Entry? {
    if (privacyMasked || feedback || latest == null) return null
    return latest.takeIf { it.sentAtWallMs >= capturedAtWallMs - WATCH_CAPTURE_DICTATION_WINDOW_MS }
}

internal fun watchCaptureVideoSize(windowWidth: Int, windowHeight: Int): Int {
    val edge = minOf(windowWidth, windowHeight, 384)
    val aligned = (edge / 16) * 16
    return aligned.coerceIn(256, 384)
}

internal fun splitCaptureChunks(
    bytes: ByteArray,
    // Use smaller parts on the Watch link, keeping large clips within the bridge's ten-part limit.
    chunkSize: Int = maxOf(WATCH_CAPTURE_CHUNK_BYTES, (bytes.size + WATCH_CAPTURE_MAX_CHUNKS - 1) / WATCH_CAPTURE_MAX_CHUNKS),
): List<ByteArray> {
    require(bytes.isNotEmpty() && bytes.size <= WATCH_CAPTURE_MAX_TOTAL_BYTES) {
        "Capture is too large to send safely over the Watch link"
    }
    require(chunkSize > 0) { "Chunk size must be positive" }
    val count = (bytes.size + chunkSize - 1) / chunkSize
    require(count <= WATCH_CAPTURE_MAX_CHUNKS) { "Capture exceeds maximum chunk count" }
    return List(count) { index ->
        val start = index * chunkSize
        val end = minOf(bytes.size, start + chunkSize)
        bytes.copyOfRange(start, end)
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun resolveWatchCaptureDestinations(
    screen: WearScreen,
    openThreadId: String?,
    openChatTitle: String?,
    defaultThreadId: String?,
    defaultThreadTitle: String?,
    sessions: List<AgentSession>,
): Pair<WatchCaptureDestination, WatchCaptureDestination?> {
    val currentDest = if (screen == WearScreen.CHAT && !openThreadId.isNullOrBlank()) {
        val label = openChatTitle?.takeIf(String::isNotBlank)
            ?: sessions.firstOrNull { it.id == openThreadId }?.title?.takeIf(String::isNotBlank)
            ?: "Current chat"
        WatchCaptureDestination(openThreadId, label, isCurrentChat = true)
    } else {
        null
    }

    val savedSession = defaultThreadId?.let { id -> sessions.firstOrNull { it.id == id } }
    val fallbackSession = savedSession
        ?: defaultThreadId?.takeIf(String::isNotBlank)?.let { null }
        ?: sessions.firstOrNull { it.source == "t3" }
        ?: sessions.firstOrNull()

    val fallbackDest = when {
        savedSession != null -> WatchCaptureDestination(savedSession.id, savedSession.title.ifBlank { "Saved fallback" }, false)
        !defaultThreadId.isNullOrBlank() -> WatchCaptureDestination(defaultThreadId, defaultThreadTitle?.ifBlank { "Saved fallback" } ?: "Saved fallback", false)
        fallbackSession != null -> WatchCaptureDestination(fallbackSession.id, fallbackSession.title.ifBlank { "Newest chat" }, false)
        else -> null
    }

    if (currentDest != null) {
        val alternate = fallbackDest?.takeIf { it.threadId != currentDest.threadId }
        return currentDest to alternate
    }
    return (fallbackDest ?: WatchCaptureDestination(null, "Mac only (no chat)", false)) to null
}

internal fun formatCaptureDuration(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}

internal fun formatCaptureSize(bytes: Int): String = if (bytes >= 1_048_576) {
    "${((bytes * 10.0 / 1_048_576.0).roundToInt() / 10.0)} MB"
} else {
    "${maxOf(1, (bytes / 1024f).roundToInt())} KB"
}

internal fun normalizeWatchCaptureDotAngleDeg(angleDeg: Float, fallbackDeg: Float = 18f): Float {
    if (!angleDeg.isFinite()) return fallbackDeg
    val mod = ((angleDeg + 180f) % 360f + 360f) % 360f - 180f
    return if (mod.isFinite()) mod else fallbackDeg
}

internal fun computeWatchCaptureDotAngleFromFinger(
    fingerScreenX: Float,
    fingerScreenY: Float,
    grabOffsetX: Float,
    grabOffsetY: Float,
    centerX: Float,
    centerY: Float,
    currentAngleDeg: Float,
): Float {
    val safeAngle = normalizeWatchCaptureDotAngleDeg(currentAngleDeg)
    if (!fingerScreenX.isFinite() || !fingerScreenY.isFinite() || !centerX.isFinite() || !centerY.isFinite()) {
        return safeAngle
    }
    val desiredCenterX = fingerScreenX - (if (grabOffsetX.isFinite()) grabOffsetX else 0f)
    val desiredCenterY = fingerScreenY - (if (grabOffsetY.isFinite()) grabOffsetY else 0f)
    val dx = desiredCenterX - centerX
    val dy = desiredCenterY - centerY
    val dist = hypot(dx, dy)
    if (!dist.isFinite() || dist < 12f) {
        return safeAngle
    }
    val rawAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    return normalizeWatchCaptureDotAngleDeg(rawAngle, safeAngle)
}

/** What one upload does besides carrying its own capture. */
/** The most captures one message can carry; the Mac advertises how many it takes. */
const val MAX_WATCH_CAPTURE_ATTACHMENTS = 15

internal data class CaptureBundle(val hold: Boolean = false, val attachmentIds: List<String> = emptyList())

/**
 * How many captures one message to [destination] may carry. Several go only through a Mac that offers it, to chats
 * that read them as files; public feedback, Dot and browser chats take one.
 */
internal fun captureAttachmentLimit(destination: WatchCaptureDestination, source: String?, offered: Int): Int =
    if (isFeedbackDestination(destination) || destination.threadId?.startsWith("dot:") == true ||
        source == "dot" || source == "cloud") 1 else offered.coerceIn(1, MAX_WATCH_CAPTURE_ATTACHMENTS)
