package io.github.sirbughunter.agenticwear.data

import android.os.SystemClock

/**
 * Private builds: the latest dictation the Mac keeps a troubleshooting record of, with the Watch's own timings.
 * A screen capture taken during or shortly after that dictation names it, and the Mac adds the audio, what it heard,
 * the cleanup and the edited result to the capture message. Memory only; nothing is stored.
 */
internal object DictationTraceLog {
    internal data class Entry(
        val requestId: String,
        /** Wall-clock time the recording was sent, to match a capture to it. */
        val sentAtWallMs: Long,
        val voiceEdit: Boolean,
        val stopToUploadMs: Long?,
        val uploadMs: Long?,
        val sentToReadyMs: Long? = null,
        val readyToShownMs: Long? = null,
        /** For a voice edit: the draft it edited. */
        val before: String? = null,
        /** What the Mac heard, when it differs from the result (the Mac sends it for a cleaned-up dictation). */
        val heard: String? = null,
        /** The draft the Mac returned: the polished dictation or the edited draft. */
        val result: String? = null,
        /** Why the dictation failed, when it did. */
        val error: String? = null,
        val sourceThreadId: String? = null,
        val pairBinding: String? = null,
        val confirmedDestination: String? = null,
    )

    @Volatile private var latest: Entry? = null
    private var uploadDoneAt = 0L
    private var readyAt = 0L

    @Synchronized fun sent(
        requestId: String,
        voiceEdit: Boolean,
        stopAt: Long?,
        uploadStartedAt: Long,
        now: Long = SystemClock.elapsedRealtime(),
        before: String? = null,
        sourceThreadId: String? = null,
        pairBinding: String? = null,
    ) {
        uploadDoneAt = now
        readyAt = 0L
        latest = Entry(
            requestId = requestId,
            sentAtWallMs = System.currentTimeMillis(),
            voiceEdit = voiceEdit,
            stopToUploadMs = stopAt?.let { (uploadStartedAt - it).coerceAtLeast(0L) },
            uploadMs = (now - uploadStartedAt).coerceAtLeast(0L),
            before = before,
            sourceThreadId = sourceThreadId,
            pairBinding = pairBinding,
        )
    }

    /** The Mac's answer for [requestId], shown when you open the dictation on a capture. */
    @Synchronized fun received(requestId: String, heard: String?, result: String) {
        val entry = latest?.takeIf { it.requestId == requestId } ?: return
        latest = entry.copy(heard = heard?.takeIf { it != result }, result = result)
    }

    @Synchronized fun failed(requestId: String, message: String) {
        val entry = latest?.takeIf { it.requestId == requestId } ?: return
        latest = entry.copy(error = message.ifBlank { "Transcription failed" })
    }

    @Synchronized fun ready(now: Long = SystemClock.elapsedRealtime()) {
        val entry = latest ?: return
        if (entry.sentToReadyMs != null) return
        readyAt = now
        latest = entry.copy(sentToReadyMs = (now - uploadDoneAt).coerceAtLeast(0L))
    }

    @Synchronized fun shown(now: Long = SystemClock.elapsedRealtime()) {
        val entry = latest ?: return
        if (entry.readyToShownMs != null || readyAt == 0L) return
        latest = entry.copy(readyToShownMs = (now - readyAt).coerceAtLeast(0L))
    }

    fun latest(): Entry? = latest

    @Synchronized fun clear() { latest = null; uploadDoneAt = 0L; readyAt = 0L }
}

/** A Mac-only save stays at the origin. Sending to a different conversation needs its own tap. */
internal fun DictationTraceLog.Entry.forDestination(threadId: String?, confirmed: Boolean): DictationTraceLog.Entry? =
    when {
        threadId == null || threadId == sourceThreadId -> this
        confirmed -> copy(confirmedDestination = threadId)
        else -> null
    }

/** The Watch's half of the timings, in the characters the Mac accepts. */
internal fun DictationTraceLog.Entry.watchTimings(): String = listOfNotNull(
    stopToUploadMs?.let { "stop→upload start $it ms" },
    uploadMs?.let { "upload $it ms" },
    sentToReadyMs?.let { "sent→result $it ms" },
    readyToShownMs?.let { "result→shown $it ms" },
).joinToString(" · ").ifBlank { "none" }
