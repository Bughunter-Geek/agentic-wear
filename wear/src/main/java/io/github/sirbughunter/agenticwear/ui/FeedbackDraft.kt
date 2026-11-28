package io.github.sirbughunter.agenticwear.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File

/** Leaving the feedback screen with any of these asks whether to save or discard them. */
internal fun hasUnsentFeedback(note: String, hasAttachment: Boolean): Boolean = note.isNotBlank() || hasAttachment

/** What survives a restart about a draft's capture; the bytes themselves stay in app storage. */
internal data class FeedbackDraftCaptureRecord(
    val kind: WatchCaptureKind,
    val fileName: String,
    val mimeType: String,
    val byteLength: Int,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val privacyMasked: Boolean,
    val screenLabel: String?,
) {
    fun toJson(): String = JSONObject()
        .put("kind", kind.name)
        .put("file", fileName)
        .put("mime", mimeType)
        .put("bytes", byteLength)
        .put("width", width)
        .put("height", height)
        .put("durationMs", durationMs)
        .put("masked", privacyMasked)
        .put("screen", screenLabel ?: JSONObject.NULL)
        .toString()

    companion object {
        /** Null for anything this build didn't write, so a damaged record is dropped, never half-restored. */
        fun fromJson(text: String?): FeedbackDraftCaptureRecord? = runCatching {
            val json = JSONObject(text ?: return null)
            val fileName = json.getString("file")
            require(fileName.matches(Regex("capture-[A-Za-z0-9-]{1,64}\\.(png|jpg|mp4)")))
            FeedbackDraftCaptureRecord(
                kind = WatchCaptureKind.valueOf(json.getString("kind")),
                fileName = fileName,
                mimeType = json.getString("mime"),
                byteLength = json.getInt("bytes"),
                width = json.getInt("width"),
                height = json.getInt("height"),
                durationMs = json.getLong("durationMs"),
                privacyMasked = json.getBoolean("masked"),
                screenLabel = if (json.isNull("screen")) null else json.getString("screen"),
            )
        }.getOrNull()
    }
}

/**
 * Keeps unsent feedback on the Watch until it is posted or discarded, across navigation and app
 * restarts. A capture moves out of the cache, which Android may clear, into app storage.
 */
internal class FeedbackDraftStore(context: Context, binding: String?) {
    private val owner = ownerKey(binding)
    private val original = context.getSharedPreferences("feedback_draft", Context.MODE_PRIVATE)
    private val legacyOwner = original.getString("original_owner", null)
    private val suffix = if (legacyOwner == owner || (legacyOwner == null && binding != null)) "" else "-$owner"
    private val prefs = context.getSharedPreferences("feedback_draft$suffix", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "feedback-draft$suffix")

    var note: String
        get() = prefs.getString(KEY_NOTE, "").orEmpty()
        set(value) = prefs.edit {
            if (value.isBlank()) {
                remove(KEY_NOTE)
                remove(KEY_DRAFT_ID)
            } else {
                if (!prefs.contains(KEY_DRAFT_ID)) putString(KEY_DRAFT_ID, java.util.UUID.randomUUID().toString())
                putString(KEY_NOTE, value)
            }
        }

    /** The text-only draft keeps its own identity across process death and an ambiguous reply. */
    fun submissionSeed(): String = synchronized(original) {
        prefs.getString(KEY_DRAFT_ID, null) ?: java.util.UUID.randomUUID().toString().also { id ->
            check(prefs.edit().putString(KEY_DRAFT_ID, id).commit()) { "Could not preserve the feedback draft" }
        }
    }

    /** Moves a new capture into the draft, replacing any earlier one. Runs file I/O: call off the main thread. */
    fun adopt(media: CapturedWatchMedia, screenLabel: String?): CapturedWatchMedia {
        clearCapture()
        directory.mkdirs()
        val extension = when (media.mimeType) {
            "image/jpeg" -> "jpg"
            "video/mp4" -> "mp4"
            else -> "png"
        }
        val target = File(directory, "capture-${media.captureId}.$extension")
        if (!media.file.renameTo(target)) {
            media.file.copyTo(target, overwrite = true)
            media.file.delete()
        }
        val adopted = media.copy(file = target)
        val record = FeedbackDraftCaptureRecord(adopted.kind, target.name, adopted.mimeType, adopted.byteLength,
            adopted.width, adopted.height, adopted.durationMs, adopted.privacyMasked, screenLabel)
        prefs.edit { putString(KEY_CAPTURE, record.toJson()) }
        return adopted
    }

    /** The saved capture with a fresh thumbnail, or null. Decodes media: call off the main thread. */
    fun restoreCapture(): Pair<CapturedWatchMedia, String?>? {
        val record = FeedbackDraftCaptureRecord.fromJson(prefs.getString(KEY_CAPTURE, null))
        val file = record?.let { File(directory, it.fileName) }
        if (record == null || file == null || !file.isFile) {
            clearCapture()
            return null
        }
        val media = CapturedWatchMedia(
            captureId = record.fileName.substringAfter("capture-").substringBeforeLast('.'),
            kind = record.kind,
            file = file,
            mimeType = record.mimeType,
            byteLength = record.byteLength,
            width = record.width,
            height = record.height,
            durationMs = record.durationMs,
            preview = captureThumbnail(file, record.kind),
            privacyMasked = record.privacyMasked,
        )
        return media to record.screenLabel
    }

    /** Deletes the saved capture. Runs file I/O: call off the main thread. */
    fun clearCapture() {
        prefs.edit { remove(KEY_CAPTURE) }
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun captureThumbnail(file: File, kind: WatchCaptureKind) = runCatching {
        val frame = if (kind == WatchCaptureKind.VIDEO) {
            MediaMetadataRetriever().run {
                try {
                    setDataSource(file.absolutePath)
                    getFrameAtTime(0)
                } finally {
                    release()
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val largest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = Integer.highestOneBit((largest / 160).coerceAtLeast(1))
            })
        }
        frame?.let(::makeThumbnailBitmap)
    }.getOrNull()

    companion object {
        private const val KEY_NOTE = "note"
        private const val KEY_CAPTURE = "capture"
        private const val KEY_DRAFT_ID = "submission_seed"

        private fun ownerKey(binding: String?): String = binding?.let {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8)))
        } ?: "unpaired"

        /** Adopt an old installation's single draft once, before its pairing can be replaced. */
        @Synchronized fun bindOriginalDraft(context: Context, binding: String?) {
            val legacy = context.getSharedPreferences("feedback_draft", Context.MODE_PRIVATE)
            if (!legacy.contains("original_owner")) {
                check(legacy.edit().putString("original_owner", ownerKey(binding)).commit()) { "Could not bind the feedback draft" }
            }
        }
    }
}
