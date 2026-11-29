package io.github.sirbughunter.agenticwear.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class WatchCaptureKind { IMAGE, VIDEO }

internal data class CapturedWatchMedia(
    val kind: WatchCaptureKind,
    val file: File,
    val mimeType: String,
    val byteLength: Int,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val preview: ImageBitmap?,
    val captureId: String = UUID.randomUUID().toString(),
    val privacyMasked: Boolean = false,
    /** The screen it was taken on, for the message that carries it. */
    val screenLabel: String? = null,
) {
    fun cleanup() {
        runCatching { file.delete() }
    }
}

internal tailrec fun Context.findWatchActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findWatchActivity()
    else -> null
}

internal fun makeThumbnailBitmap(source: Bitmap): ImageBitmap {
    val maxDim = maxOf(source.width, source.height).coerceAtLeast(1)
    val scale = minOf(1f, 160f / maxDim)
    val tw = (source.width * scale).toInt().coerceAtLeast(1)
    val th = (source.height * scale).toInt().coerceAtLeast(1)
    val thumb = Bitmap.createScaledBitmap(source, tw, th, true)
    return thumb.asImageBitmap()
}

internal suspend fun captureWatchScreenshot(context: Context, activity: Activity): CapturedWatchMedia {
    val window = activity.window ?: error("Watch screen is unavailable right now")
    val decor = window.decorView
    val width = decor.width.coerceAtLeast(1)
    val height = decor.height.coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val copyThread = HandlerThread("aw-shot-copy").apply { start() }
    try {
        val status = CompletableDeferred<Int>()
        PixelCopy.request(window, bitmap, { result -> status.complete(result) }, Handler(copyThread.looper))
        check(status.await() == PixelCopy.SUCCESS) { "Could not capture the Watch screen" }
        return withContext(Dispatchers.IO) {
            val preview = runCatching { makeThumbnailBitmap(bitmap) }.getOrNull()
            var file = File(context.cacheDir, "aw-cap-${UUID.randomUUID()}.png")
            var mime = "image/png"
            FileOutputStream(file).use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Could not encode screenshot" }
            }
            if (file.length() > 380_000L) {
                val jpg = File(context.cacheDir, "aw-cap-${UUID.randomUUID()}.jpg")
                FileOutputStream(jpg).use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) { "Could not compress screenshot" }
                }
                file.delete()
                file = jpg
                mime = "image/jpeg"
            }
            CapturedWatchMedia(
                kind = WatchCaptureKind.IMAGE,
                file = file,
                mimeType = mime,
                byteLength = file.length().toInt(),
                width = width,
                height = height,
                durationMs = 0L,
                preview = preview,
            )
        }
    } finally {
        runCatching { copyThread.quitSafely() }
        bitmap.recycle()
    }
}

internal class WatchClipRecorder(
    private val context: Context,
    private val activity: Activity,
    private val captureAudio: Boolean = true,
    private val onAutoStop: () -> Unit,
) {
    private val stopped = AtomicBoolean(false)
    private var outputFile: File? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var copyThread: HandlerThread? = null
    private var drainThread: Thread? = null
    private var pumpThread: Thread? = null
    private val eosReached = CountDownLatch(1)
    @Volatile private var muxerStarted = false
    @Volatile private var trackIndex = -1
    @Volatile private var lastPtsUs = -1L
    @Volatile private var approxBytes = 0L
    @Volatile private var previewBitmap: ImageBitmap? = null
    @Volatile private var recorderFailure: Throwable? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var startedAtMs = 0L
    private var audioCapture: ClipAudioCapture? = null
    @Volatile private var firstVideoPtsUs = -1L
    @Volatile private var firstFramePostedNanos = -1L

    fun start(maskFrame: kotlinx.coroutines.Deferred<Unit>? = null) {
        val window = activity.window ?: error("Watch screen is unavailable right now")
        val decor = window.decorView
        val winW = decor.width.coerceAtLeast(1)
        val winH = decor.height.coerceAtLeast(1)
        val size = watchCaptureVideoSize(winW, winH)
        videoWidth = size
        videoHeight = size

        val file = File(context.cacheDir, "aw-clip-${UUID.randomUUID()}.mp4")
        outputFile = file

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size, size).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 420_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = enc.createInputSurface()
        val mx = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        enc.start()

        codec = enc
        inputSurface = surface
        muxer = mx
        val ct = HandlerThread("aw-clip-copy").apply { start() }
        copyThread = ct
        startedAtMs = SystemClock.elapsedRealtime()
        audioCapture = if (captureAudio) WatchAppAudio.beginCapture() else null

        val dt = Thread({
            drainLoop(enc, mx)
        }, "aw-clip-drain")
        drainThread = dt
        dt.start()

        val pt = Thread({
            pumpLoop(window, surface, Handler(ct.looper), winW, winH, size)
        }, "aw-clip-pump")
        pumpThread = pt
        if (maskFrame == null) pt.start() else maskFrame.invokeOnCompletion { error ->
            if (!stopped.get()) {
                if (error == null) pt.start() else {
                    recorderFailure = error
                    activity.runOnUiThread { if (!stopped.get()) onAutoStop() }
                }
            }
        }
    }

    /** Also fences PixelCopy results already in flight before the UI can reveal private text. */
    fun stopSampling() { stopped.set(true) }

    private fun drainLoop(enc: MediaCodec, mx: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        var firstPtsUs = -1L
        try {
            var drainDeadline = Long.MAX_VALUE
            while (true) {
                if (stopped.get() && drainDeadline == Long.MAX_VALUE) drainDeadline = SystemClock.elapsedRealtime() + 2_500L
                val idx = enc.dequeueOutputBuffer(info, 25_000L)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (SystemClock.elapsedRealtime() >= drainDeadline) break
                    continue
                }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(enc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                    continue
                }
                if (idx < 0) continue
                val buf = enc.getOutputBuffer(idx)
                try {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0
                    }
                    if (buf != null && info.size > 0 && muxerStarted && trackIndex >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        if (firstPtsUs < 0L) {
                            firstPtsUs = info.presentationTimeUs
                            firstVideoPtsUs = firstPtsUs
                        }
                        val rel = maxOf(lastPtsUs + 1L, info.presentationTimeUs - firstPtsUs)
                        lastPtsUs = rel
                        val sampleInfo = MediaCodec.BufferInfo().apply {
                            set(info.offset, info.size, rel, info.flags)
                        }
                        mx.writeSampleData(trackIndex, buf, sampleInfo)
                        approxBytes += info.size
                    }
                } finally {
                    enc.releaseOutputBuffer(idx, false)
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        } catch (t: Throwable) {
            recorderFailure = t
        } finally {
            eosReached.countDown()
        }
    }

    private fun pumpLoop(
        window: android.view.Window,
        surface: Surface,
        copyHandler: Handler,
        winW: Int,
        winH: Int,
        size: Int,
    ) {
        val raw = Bitmap.createBitmap(winW, winH, Bitmap.Config.ARGB_8888)
        val dstRect = Rect(0, 0, size, size)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var capturedPreview = false
        try {
            while (!stopped.get()) {
                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                if (elapsed >= WATCH_CAPTURE_MAX_DURATION_MS || approxBytes >= 3_600_000L) {
                    if (stopped.compareAndSet(false, true)) {
                        activity.runOnUiThread { onAutoStop() }
                    }
                    break
                }
                val frameDone = CountDownLatch(1)
                var ok = false
                try {
                    PixelCopy.request(window, raw, { result ->
                        ok = result == PixelCopy.SUCCESS
                        frameDone.countDown()
                    }, copyHandler)
                    frameDone.await(350L, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                    ok = false
                }
                if (ok && !stopped.get()) {
                    if (!capturedPreview) {
                        capturedPreview = true
                        previewBitmap = runCatching { makeThumbnailBitmap(raw) }.getOrNull()
                    }
                    runCatching {
                        val canvas: Canvas = surface.lockCanvas(null)
                        try {
                            canvas.drawBitmap(raw, null, dstRect, paint)
                        } finally {
                            if (firstFramePostedNanos < 0L) firstFramePostedNanos = System.nanoTime()
                            surface.unlockCanvasAndPost(canvas)
                        }
                    }
                }
                if (captureAudio) WatchAppAudio.pollPlayheads()
                try {
                    Thread.sleep(66L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (t: Throwable) {
            recorderFailure = t
        } finally {
            raw.recycle()
        }
    }

    suspend fun stop(): CapturedWatchMedia = withContext(Dispatchers.IO) {
        val stopNanos = System.nanoTime()
        val duration = (SystemClock.elapsedRealtime() - startedAtMs).coerceIn(0L, WATCH_CAPTURE_MAX_DURATION_MS)
        stopped.set(true)
        pumpThread?.join(1_500L)
        runCatching { codec?.signalEndOfInputStream() }
        eosReached.await(2_500L, TimeUnit.MILLISECONDS)
        drainThread?.join(1_000L)

        val mx = muxer
        val started = muxerStarted
        val hasFrames = lastPtsUs >= 0L
        muxer = null
        val endUs = maxOf(lastPtsUs + 1L, videoStartNanos()?.let { (stopNanos - it) / 1000L } ?: 0L)
        val finalizeError = runCatching {
            if (started && hasFrames && mx != null) {
                // Static frames can be coalesced by the encoder. Keep the last picture on screen until Stop.
                finishClipVideoTrack(mx, trackIndex, endUs)
                mx.stop()
            }
        }.exceptionOrNull()
        runCatching { mx?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { copyThread?.quitSafely() }
        copyThread = null

        val file = outputFile ?: error("Recording output missing")
        if (finalizeError != null || !started || !hasFrames || !file.exists() || file.length() < 512L) {
            audioCapture?.let(WatchAppAudio::cancelCapture)
            audioCapture = null
            file.delete()
            throw (finalizeError ?: recorderFailure ?: IllegalStateException("Clip was too short; hold the dot slightly longer"))
        }
        val clip = withAppSound(file, endUs)
        outputFile = clip
        CapturedWatchMedia(
            kind = WatchCaptureKind.VIDEO,
            file = clip,
            mimeType = "video/mp4",
            byteLength = clip.length().toInt(),
            width = videoWidth,
            height = videoHeight,
            durationMs = duration,
            preview = previewBitmap,
        )
    }

    /** Where the first frame sits on the System.nanoTime clock that the app's sounds are timed on. */
    private fun videoStartNanos(): Long? {
        val pts = firstVideoPtsUs
        val posted = firstFramePostedNanos
        if (pts >= 0L && posted >= 0L && kotlin.math.abs(pts * 1000L - posted) < 1_000_000_000L) return pts * 1000L
        return posted.takeIf { it >= 0L }
    }

    /**
     * The clip with the sounds the app played while it recorded. A clip in which nothing played stays as it is; if
     * the sound cannot be added, the clip is kept without it rather than lost.
     */
    private fun withAppSound(video: File, endUs: Long): File {
        val capture = audioCapture ?: return video
        audioCapture = null
        val start = videoStartNanos()
        if (start == null) {
            WatchAppAudio.cancelCapture(capture)
            return video
        }
        val pcm = WatchAppAudio.finishCapture(capture, System.nanoTime(), start, endUs) ?: return video
        val output = File(context.cacheDir, "aw-clip-${UUID.randomUUID()}.mp4")
        return try {
            muxClipWithSound(video, pcm, CLIP_AUDIO_RATE, output)
            check(output.length() in 512L..WATCH_CAPTURE_MAX_TOTAL_BYTES.toLong()) { "Clip with sound has an invalid size" }
            video.delete()
            output
        } catch (t: Throwable) {
            output.delete()
            Log.w("AgenticWearCapture", "Clip kept without its sound", t)
            video
        }
    }

    fun cancel() {
        stopped.set(true)
        audioCapture?.let(WatchAppAudio::cancelCapture)
        audioCapture = null
        pumpThread?.interrupt()
        runCatching { codec?.signalEndOfInputStream() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { if (muxerStarted) muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { copyThread?.quitSafely() }
        copyThread = null
        outputFile?.delete()
        outputFile = null
    }
}
