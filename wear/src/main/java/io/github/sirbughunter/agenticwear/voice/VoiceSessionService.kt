package io.github.sirbughunter.agenticwear.voice

import io.github.sirbughunter.agenticwear.data.EditModelStatus
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import io.github.sirbughunter.agenticwear.MainActivity
import io.github.sirbughunter.agenticwear.R
import io.github.sirbughunter.agenticwear.data.AgenticWearRepository
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.data.WatchCaptureReplies
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class VoiceSessionPhase { IDLE, RECORDING, TRANSCRIBING, ERROR }

enum class CaptureNotePhase { IDLE, RECORDING, TRANSCRIBING, READY, ERROR }

data class VoiceSessionSnapshot(
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val voiceLevel: Float = 0f,
    /** Display level for the dictation bars ([VoiceLevelMeter]); detectors keep using [voiceLevel]. */
    val meterLevel: Float = 0f,
    val transcriptionStartedAtElapsedRealtime: Long? = null,
    val transcriptionRequestId: String? = null,
    val error: String? = null,
)

data class CaptureNoteSnapshot(
    val phase: CaptureNotePhase = CaptureNotePhase.IDLE,
    val voiceLevel: Float = 0f,
    /** Display level for the dictation bars ([VoiceLevelMeter]). */
    val meterLevel: Float = 0f,
    val startedAtElapsedRealtime: Long? = null,
    val requestId: String? = null,
    val text: String? = null,
    val error: String? = null,
    /** The recording was a spoken edit: [text] is the whole edited note, not words to add. */
    val edited: Boolean = false,
    val notice: String? = null,
    val choices: List<String> = emptyList(),
)

/**
 * Owns bridge-backed voice capture independently from MainActivity.
 *
 * Wear OS can navigate to the watch face after a wrist gesture. Recording must therefore be
 * attached to a foreground service, not the visibility lifecycle of the activity that started it.
 */
class VoiceSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var recorder: VoiceRecorder
    private lateinit var repository: AgenticWearRepository
    private lateinit var preferences: AppPreferences
    private var voiceMonitorJob: Job? = null
    private var timeoutJob: Job? = null
    private var transcriptionJob: Job? = null
    private var activeThreadId: String? = null
    private var notifyAfterMillis: Long? = null
    private var activePolish = true
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false
    private var promoted = false
    private var captureNoteMode = false
    private var captureRecordingId: String? = null
    private var activeCaptureRequestId: String? = null
    /** The note a capture recording edits by voice, or null for a new voice note. */
    private var captureEditBase: String? = null

    override fun onCreate() {
        super.onCreate()
        recorder = VoiceRecorder(this)
        repository = AgenticWearRepository(this)
        preferences = AppPreferences(this)
        createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_BEGIN -> begin(intent)
            ACTION_FINISH ->
                if (!captureNoteMode) {
                    // Nothing recording or transcribing: don't linger as an idle service.
                    if (!recorder.isRecording && transcriptionJob?.isActive != true) { stopping = true; stopSelf() }
                    else finishAndTranscribe(intent.getLongExtra("stop_elapsed", SystemClock.elapsedRealtime()))
                }
            ACTION_CAPTURE_NOTE_BEGIN -> intent.getStringExtra(EXTRA_CAPTURE_RECORDING_ID)?.let { id ->
                beginCaptureNote(id, intent.getStringExtra(EXTRA_CAPTURE_EDIT_BASE))
            }
            ACTION_CAPTURE_NOTE_FINISH ->
                if (captureNoteMode) finishCaptureNote(intent.getLongExtra("stop_elapsed", SystemClock.elapsedRealtime()))
                else if (!recorder.isRecording && transcriptionJob?.isActive != true) finishService(resetState = false)
            ACTION_CAPTURE_NOTE_CANCEL ->
                if (captureNoteMode) cancelActiveCaptureNote()
                else if (!recorder.isRecording && transcriptionJob?.isActive != true) finishService(resetState = false)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        voiceMonitorJob?.cancel()
        timeoutJob?.cancel()
        transcriptionJob?.cancel()
        WatchCaptureReplies.cancelTranscription(activeCaptureRequestId)
        activeCaptureRequestId = null
        captureEditBase = null
        if (recorder.isRecording) recorder.cancel()
        endCaptureRecording()
        releaseWakeLock()
        if (!stopping) {
            if (captureNoteMode) _captureNoteState.value = CaptureNoteSnapshot()
            else _sessionState.value = VoiceSessionSnapshot()
        }
        captureNoteMode = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun begin(intent: Intent) {
        if (captureNoteMode) {
            voiceMonitorJob?.cancel(); voiceMonitorJob = null
            timeoutJob?.cancel(); timeoutJob = null
            transcriptionJob?.cancel(); transcriptionJob = null
            WatchCaptureReplies.cancelTranscription(activeCaptureRequestId)
            activeCaptureRequestId = null
            captureEditBase = null
            if (recorder.isRecording) recorder.cancel()
            endCaptureRecording()
            _captureNoteState.value = CaptureNoteSnapshot()
            captureNoteMode = false
        }
        if (recorder.isRecording || _sessionState.value.phase == VoiceSessionPhase.TRANSCRIBING) return
        activeThreadId = intent.getStringExtra(EXTRA_THREAD_ID)
        // The hands-free voice loop sends what it heard without review, so it never asks for a polish.
        activePolish = intent.getBooleanExtra(EXTRA_POLISH, true)
        EditModelStatus.clear()
        notifyAfterMillis = intent.takeIf { it.hasExtra(EXTRA_NOTIFY_AFTER_MILLIS) }
            ?.getLongExtra(EXTRA_NOTIFY_AFTER_MILLIS, 0L)
        stopping = false

        runCatching {
            promoteToForeground(transcribing = false)
            acquireWakeLock()
            repository.clearRetryRecording()
            recorder.start()
        }.onFailure { error ->
            fail(error.message ?: "Could not start the microphone")
            return
        }

        serviceScope.launch(Dispatchers.IO) { runCatching { repository.prepareDraft(polish = activePolish) } }
        _sessionState.value = VoiceSessionSnapshot(phase = VoiceSessionPhase.RECORDING)
        voiceMonitorJob = serviceScope.launch(Dispatchers.Default) {
            val meter = VoiceLevelMeter()
            while (isActive && recorder.isRecording) {
                val amplitude = recorder.maxAmplitude()
                _sessionState.value = VoiceSessionSnapshot(
                    phase = VoiceSessionPhase.RECORDING,
                    voiceLevel = voiceActivityLevel(amplitude),
                    meterLevel = meter.next(amplitude),
                )
                delay(VOICE_LEVEL_INTERVAL_MS)
            }
        }
        timeoutJob = serviceScope.launch {
            delay(MAX_RECORDING_DURATION_MS)
            if (recorder.isRecording) finishAndTranscribe()
        }
    }

    private fun finishAndTranscribe(requestedAt: Long = SystemClock.elapsedRealtime()) {
        if (captureNoteMode || !recorder.isRecording) return
        voiceMonitorJob?.cancel()
        voiceMonitorJob = null
        timeoutJob?.cancel()
        timeoutJob = null
        VoiceLatency.start(requestedAt)
        val audio = recorder.stop()
        VoiceLatency.duration("capture_finish", requestedAt)
        if (audio == null) {
            fail("I didn't catch enough audio. Tap and try again.")
            return
        }

        val startedAt = requestedAt
        val requestId = UUID.randomUUID().toString()
        _sessionState.value = VoiceSessionSnapshot(
            phase = VoiceSessionPhase.TRANSCRIBING,
            transcriptionStartedAtElapsedRealtime = startedAt,
            transcriptionRequestId = requestId,
        )
        promoteToForeground(transcribing = true)
        transcriptionJob = serviceScope.launch(Dispatchers.IO) {
            try {
                repository.transcribe(
                    audioFile = audio,
                    threadId = activeThreadId,
                    requestId = requestId,
                    notifyAfterMillis = notifyAfterMillis,
                    polish = activePolish,
                )
                finishService()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                fail(error.message ?: "Transcription failed")
            }
        }
    }

    private fun endCaptureRecording() {
        captureRecordingId?.let { captureReadAloud.finish(it, SystemClock.elapsedRealtime()) }
        captureRecordingId = null
    }

    private fun beginCaptureNote(id: String, editBase: String?) {
        EditModelStatus.clear()
        if (!captureReadAloud.claim(id)) return
        if (!captureNoteMode && (recorder.isRecording || transcriptionJob?.isActive == true)) {
            captureReadAloud.finish(id, SystemClock.elapsedRealtime())
            _captureNoteState.value = CaptureNoteSnapshot(
                phase = CaptureNotePhase.ERROR,
                error = "Finish current dictation first.",
            )
            return
        }
        if (captureNoteMode && (recorder.isRecording || _captureNoteState.value.phase == CaptureNotePhase.TRANSCRIBING)) {
            if (id != captureRecordingId) captureReadAloud.finish(id, SystemClock.elapsedRealtime())
            return
        }
        captureRecordingId = id
        captureNoteMode = true
        activeCaptureRequestId = null
        captureEditBase = editBase?.takeIf(String::isNotBlank)
        stopping = false

        runCatching {
            promoteToForeground(transcribing = false)
            acquireWakeLock()
            recorder.start()
        }.onFailure { error ->
            failCaptureNote(error.message ?: "Could not start the microphone")
            return
        }

        // An edit is applied by the Mac's editing model: let it load while the edit is spoken.
        if (captureEditBase != null) serviceScope.launch(Dispatchers.IO) { runCatching { repository.prepareDraftEditor() } }
        _captureNoteState.value = CaptureNoteSnapshot(phase = CaptureNotePhase.RECORDING)
        voiceMonitorJob = serviceScope.launch(Dispatchers.Default) {
            val meter = VoiceLevelMeter()
            while (isActive && recorder.isRecording && captureNoteMode) {
                val amplitude = recorder.maxAmplitude()
                _captureNoteState.value = CaptureNoteSnapshot(
                    phase = CaptureNotePhase.RECORDING,
                    voiceLevel = voiceActivityLevel(amplitude),
                    meterLevel = meter.next(amplitude),
                )
                delay(VOICE_LEVEL_INTERVAL_MS)
            }
        }
        timeoutJob = serviceScope.launch {
            delay(MAX_CAPTURE_NOTE_DURATION_MS)
            if (captureNoteMode && recorder.isRecording) finishCaptureNote()
        }
    }

    private fun finishCaptureNote(requestedAt: Long = SystemClock.elapsedRealtime()) {
        if (!captureNoteMode || !recorder.isRecording) return
        voiceMonitorJob?.cancel()
        voiceMonitorJob = null
        timeoutJob?.cancel()
        timeoutJob = null
        val audio = try { recorder.stop() } finally { endCaptureRecording() }
        if (audio == null) {
            failCaptureNote("Didn't catch enough audio. Tap the mic and try again.")
            return
        }

        val requestId = UUID.randomUUID().toString()
        val editBase = captureEditBase
        captureEditBase = null
        activeCaptureRequestId = requestId
        _captureNoteState.value = CaptureNoteSnapshot(
            phase = CaptureNotePhase.TRANSCRIBING,
            startedAtElapsedRealtime = requestedAt,
            requestId = requestId,
        )
        promoteToForeground(transcribing = true)
        transcriptionJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val note = repository.transcribeCaptureNote(audio, requestId, editBase)
                withContext(Dispatchers.Main.immediate) {
                    if (activeCaptureRequestId == requestId) {
                        activeCaptureRequestId = null
                        _captureNoteState.value = CaptureNoteSnapshot(
                            phase = CaptureNotePhase.READY,
                            requestId = requestId,
                            text = note.text,
                            edited = editBase != null,
                            notice = note.notice,
                            choices = note.choices,
                        )
                        captureNoteMode = false
                        finishService(resetState = false)
                    }
                }
            } catch (cancelled: CancellationException) {
                audio.delete()
                throw cancelled
            } catch (error: Throwable) {
                withContext(Dispatchers.Main.immediate) {
                    if (activeCaptureRequestId == requestId) {
                        failCaptureNote(error.message ?: "Could not transcribe voice note")
                    }
                }
            }
        }
    }

    private fun cancelActiveCaptureNote() {
        voiceMonitorJob?.cancel(); voiceMonitorJob = null
        timeoutJob?.cancel(); timeoutJob = null
        transcriptionJob?.cancel(); transcriptionJob = null
        WatchCaptureReplies.cancelTranscription(activeCaptureRequestId)
        activeCaptureRequestId = null
        captureEditBase = null
        if (recorder.isRecording) recorder.cancel()
        endCaptureRecording()
        _captureNoteState.value = CaptureNoteSnapshot()
        captureNoteMode = false
        finishService(resetState = false)
    }

    private fun failCaptureNote(message: String) {
        EditModelStatus.clear()
        voiceMonitorJob?.cancel(); voiceMonitorJob = null
        timeoutJob?.cancel(); timeoutJob = null
        activeCaptureRequestId = null
        captureEditBase = null
        recorder.cancel()
        endCaptureRecording()
        _captureNoteState.value = CaptureNoteSnapshot(
            phase = CaptureNotePhase.ERROR,
            error = message,
        )
        captureNoteMode = false
        finishService(resetState = false)
    }

    private fun fail(message: String) {
        EditModelStatus.clear()
        recorder.cancel()
        preferences.pending = false
        preferences.lastError = message
        _sessionState.value = VoiceSessionSnapshot(
            phase = VoiceSessionPhase.ERROR,
            error = message,
        )
        sendBroadcast(Intent(AgenticWearRepository.ACTION_STATE_CHANGED).setPackage(packageName))
        finishService(resetState = false)
    }

    private fun finishService(resetState: Boolean = true) {
        stopping = true
        if (resetState) {
            if (captureNoteMode) _captureNoteState.value = CaptureNoteSnapshot()
            else _sessionState.value = VoiceSessionSnapshot()
        }
        captureNoteMode = false
        releaseWakeLock()
        // Started via startForegroundService: if promotion never succeeded, promote once before stopping.
        if (!promoted) runCatching { promoteToForeground(transcribing = false) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        promoted = false
        stopSelf()
    }

    private fun promoteToForeground(transcribing: Boolean) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(transcribing),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        promoted = true
    }

    private fun buildNotification(transcribing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val contentTitle = when {
            captureNoteMode && transcribing -> "Transcribing voice note"
            captureNoteMode -> "Listening for voice note"
            transcribing -> "Transcribing voice prompt"
            else -> "Listening for your prompt"
        }
        val contentText = if (transcribing) "Agentic Wear is preparing the transcript" else "Recording continues if you leave the app"
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)

        if (Build.VERSION.SDK_INT >= 36) {
            builder
                .setRequestPromotedOngoing(true)
                .setShortCriticalText(if (transcribing) "TXT" else "REC")
        }

        if (!transcribing) {
            val finishAction = if (captureNoteMode) ACTION_CAPTURE_NOTE_FINISH else ACTION_FINISH
            val finishIntent = PendingIntent.getService(
                this,
                if (captureNoteMode) 2 else 1,
                Intent(this, VoiceSessionService::class.java).setAction(finishAction),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Transcribe", finishIntent)
        }
        OngoingActivity.Builder(this, NOTIFICATION_ID, builder)
            .setStaticIcon(R.drawable.ic_stat_agent)
            .setTouchIntent(openIntent)
            .setTitle(if (transcribing) "Transcribing" else "Recording")
            .setStatus(Status.Builder().addTemplate(if (transcribing) "Preparing transcript" else "Listening").build())
            .build()
            .apply(this)
        return builder.build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:voice-session",
        ).apply {
            setReferenceCounted(false)
            acquire(VOICE_SESSION_WAKE_LOCK_LIMIT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    companion object {
        private const val ACTION_BEGIN = "io.github.sirbughunter.agenticwear.voice.BEGIN"
        private const val ACTION_FINISH = "io.github.sirbughunter.agenticwear.voice.FINISH"
        private const val ACTION_CAPTURE_NOTE_BEGIN = "io.github.sirbughunter.agenticwear.voice.CAPTURE_NOTE_BEGIN"
        private const val ACTION_CAPTURE_NOTE_FINISH = "io.github.sirbughunter.agenticwear.voice.CAPTURE_NOTE_FINISH"
        private const val ACTION_CAPTURE_NOTE_CANCEL = "io.github.sirbughunter.agenticwear.voice.CAPTURE_NOTE_CANCEL"
        internal val captureReadAloud = CaptureNoteReadAloudWindow()
        private const val EXTRA_CAPTURE_RECORDING_ID = "capture_recording_id"
        private const val EXTRA_CAPTURE_EDIT_BASE = "capture_edit_base"
        private const val EXTRA_THREAD_ID = "thread_id"
        private const val EXTRA_NOTIFY_AFTER_MILLIS = "notify_after_millis"
        private const val EXTRA_POLISH = "polish"
        private const val CHANNEL_ID = "voice_session_v1"
        private const val NOTIFICATION_ID = 7_301
        private const val VOICE_LEVEL_INTERVAL_MS = 80L
        private const val MAX_RECORDING_DURATION_MS = 4L * 60L * 1_000L
        private const val MAX_CAPTURE_NOTE_DURATION_MS = 90L * 1_000L
        private const val VOICE_SESSION_WAKE_LOCK_LIMIT_MS = MAX_RECORDING_DURATION_MS + 30_000L

        private val _sessionState = MutableStateFlow(VoiceSessionSnapshot())
        val sessionState: StateFlow<VoiceSessionSnapshot> = _sessionState.asStateFlow()

        private val _captureNoteState = MutableStateFlow(CaptureNoteSnapshot())
        val captureNoteState: StateFlow<CaptureNoteSnapshot> = _captureNoteState.asStateFlow()

        fun createNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Voice recording",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows while Agentic Wear records or transcribes a voice prompt"
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }

        fun begin(context: Context, threadId: String?, notifyAfterMillis: Long, polish: Boolean = true) {
            check(io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase !in setOf("creating", "connecting", "live", "reconnecting")) {
                "End live voice before starting dictation. Your draft is retained."
            }
            val intent = Intent(context, VoiceSessionService::class.java)
                .setAction(ACTION_BEGIN)
                .putExtra(EXTRA_THREAD_ID, threadId)
                .putExtra(EXTRA_NOTIFY_AFTER_MILLIS, notifyAfterMillis)
                .putExtra(EXTRA_POLISH, polish)
            ContextCompat.startForegroundService(context, intent)
        }

        fun finish(context: Context, requestedAt: Long = SystemClock.elapsedRealtime()) {
            context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_FINISH).putExtra("stop_elapsed", requestedAt))
        }

        fun cancel(context: Context) {
            EditModelStatus.clear()
            _sessionState.value = VoiceSessionSnapshot()
            context.stopService(Intent(context, VoiceSessionService::class.java))
        }

        /** Records a voice note; with [editBase], the recording is a spoken edit the Mac applies to that text. */
        fun beginCaptureNote(context: Context, editBase: String? = null) {
            check(io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase !in setOf("creating", "connecting", "live", "reconnecting")) {
                "End live voice before recording a voice note."
            }
            val id = UUID.randomUUID().toString()
            if (!captureReadAloud.claim(id)) return
            val intent = Intent(context, VoiceSessionService::class.java).setAction(ACTION_CAPTURE_NOTE_BEGIN)
                .putExtra(EXTRA_CAPTURE_RECORDING_ID, id)
                .apply { editBase?.takeIf(String::isNotBlank)?.let { putExtra(EXTRA_CAPTURE_EDIT_BASE, it) } }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: Exception) {
                captureReadAloud.finish(id, SystemClock.elapsedRealtime())
                throw error
            }
        }

        fun finishCaptureNote(context: Context, requestedAt: Long = SystemClock.elapsedRealtime()) {
            runCatching {
                context.startService(
                    Intent(context, VoiceSessionService::class.java)
                        .setAction(ACTION_CAPTURE_NOTE_FINISH)
                        .putExtra("stop_elapsed", requestedAt),
                )
            }
        }

        fun cancelCaptureNote(context: Context) {
            WatchCaptureReplies.cancelTranscription(_captureNoteState.value.requestId)
            _captureNoteState.value = CaptureNoteSnapshot()
            runCatching {
                context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_CAPTURE_NOTE_CANCEL))
            }
        }

        fun clearCaptureNote() {
            _captureNoteState.value = CaptureNoteSnapshot()
        }
    }
}
