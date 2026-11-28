package io.github.sirbughunter.agenticwear.live

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.R
import io.github.sirbughunter.agenticwear.ui.WatchAppAudio
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume
import io.github.sirbughunter.agenticwear.voice.callingTonePlayerVolume
import io.github.sirbughunter.agenticwear.voice.VoiceSessionPhase
import io.github.sirbughunter.agenticwear.voice.VoiceSessionService
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

data class LiveVoiceState(val phase: String = "idle", val detail: String = "Choose a task, then Connect",
    val muted: Boolean = false, val caption: String = "", val taskId: String = "", val taskTitle: String = "", val taskContext: String = "",
    val taskPhase: String = "", val taskDetail: String = "", val mediaActivity: String = "ready",
    val inputLevel: Float = 0f, val outputLevel: Float = 0f, val approvalId: String? = null,
    val approvalScope: String? = null, val postsSpeechToChat: Boolean = false,
    val approvalDetail: String = "", val canApprove: Boolean = false, val deciding: Boolean = false,
    val connectedAtElapsedMs: Long? = null, val finishedDurationMs: Long? = null,
    val audioSuspended: Boolean = false, val audioDucked: Boolean = false, val playbackGain: Float = 1f)

/** Poll the relay inbox quickly while the SDP answer is pending, then at the steady in-call rate. */
internal fun livePollIntervalMs(mediaConnected: Boolean): Long =
    if (mediaConnected) LiveVoiceService.CALL_POLL_MS else LiveVoiceService.STARTUP_POLL_MS

/** Separate foreground owner: wrist-down does not turn a live call into a stopped recording. */
class LiveVoiceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var peer: LivePeer? = null
    private val preferences by lazy { AppPreferences(this) }
    private lateinit var signaling: LiveSignaling
    private lateinit var audio: AudioManager
    private var focus: AudioFocusRequest? = null
    private var oldMode = AudioManager.MODE_NORMAL
    private var wakeLock: PowerManager.WakeLock? = null
    private var callId: String? = null
    private var ending = false
    /** The final state is already posted; only the late live.stop / trace sends and stopSelf remain. */
    private var endSettled = false
    private var endToken = 0
    private var nativeDotCall = false
    /** True for a Dot call, the only kind the bridge keeps through a control gap while its media is healthy. */
    private var dotContinuity = false
    private var callingPlayer: MediaPlayer? = null
    private var callingTone: CallingTone? = null
    private val callingToneStreamVolume by lazy { ReadAloudStreamVolume(audio) }
    private var pollJob: Job? = null
    private var eventsJob: Job? = null
    private var heartbeatJob: Job? = null
    private var disconnectJob: Job? = null
    private var startupJob: Job? = null
    private var levelsJob: Job? = null
    private var speaking = false
    private var network: VoiceNetwork? = null
    private var releaseNetworkMonitor: (() -> Unit)? = null
    private var readiness = NativeVoiceReadiness()
    private var preparation: DotVoicePreparation.Entry? = null
    private var audioFocusPolicy = LiveAudioFocusPolicy()
    private var audioFocusTimeoutJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        state.value = state.value.copy(playbackGain = preferences.livePlaybackGain)
        currentService = this
        signaling = LiveSignaling(this)
        audio = getSystemService(AudioManager::class.java)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Live voice", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
            })
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == BEGIN || intent?.action == BEGIN_NEW) {
            val binding = intent.getStringExtra(EXTRA_PAIR)
            if (binding == null || binding != io.github.sirbughunter.agenticwear.data.SecurePairingStore(this).read()?.binding) {
                if (callId == null) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (intent?.action in setOf(MUTE, PLAYBACK) && ignoresCallControl(callId, ending && !endSettled)) { stopSelf(); return START_NOT_STICKY }
        when (intent?.action) {
            BEGIN -> begin(intent.getStringExtra("thread"))
            BEGIN_NEW -> begin(null, createNew = true)
            END -> end()
            MUTE -> {
                val muted = !state.value.muted
                state.value = state.value.copy(muted = muted)
                applyAudioState()
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
            }
            PLAYBACK -> {
                preferences.livePlaybackGain = intent.getFloatExtra(EXTRA_PLAYBACK_GAIN, preferences.livePlaybackGain)
                val gain = preferences.livePlaybackGain
                state.value = state.value.copy(playbackGain = gain)
                peer?.playbackGain(gain)
                val toneGain = callingTonePlayerVolume(preferences.readAloudVolume, gain)
                runCatching { callingPlayer?.setVolume(toneGain, toneGain) }
            }
        }
        return START_NOT_STICKY
    }
    private fun recordFailure(id: String?, reason: String?, cause: String) {
        if (id.isNullOrBlank() || reason == null || cause in setOf("USER", "TASK_REMOVED")) return
        try {
            val current = state.value
            val title = current.taskTitle.ifBlank {
                preferences.sessions.firstOrNull { it.id == current.taskId }?.title.orEmpty()
            }
            val alert = liveVoiceFailureAlert(id, current.taskId, title, reason, cause, System.currentTimeMillis()) ?: return
            if (preferences.recordLocalActivityAlert(alert)) {
                sendBroadcast(Intent(io.github.sirbughunter.agenticwear.data.AgenticWearRepository.ACTION_STATE_CHANGED).setPackage(packageName))
            } else {
                android.util.Log.w("LiveVoiceService", "Could not persist live voice Activity error")
            }
        } catch (error: Exception) {
            android.util.Log.w("LiveVoiceService", "Could not persist live voice Activity error", error)
        }
    }

    private fun rejectStart(thread: String?, reason: String) {
        state.value = LiveVoiceState("error", reason, taskId = thread.orEmpty(), playbackGain = preferences.livePlaybackGain)
        recordFailure(UUID.randomUUID().toString(), reason, "PREFLIGHT")
        // Started via startForegroundService: promote once so stopping never violates the foreground contract.
        try { ServiceCompat.startForeground(this, NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
        catch (_: Exception) { /* Promotion can be refused; stopping is still correct. */ }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun begin(thread: String?, createNew: Boolean = false) {
        if (callId != null || (ending && !endSettled)) return
        if (createNew && newTaskPending) {
            rejectStart(thread, "Task creation is still pending. Wait for its reply before retrying."); return
        }
        if (!BuildConfig.LIVE_VOICE_RUNTIME || (!createNew && thread.isNullOrBlank())) {
            rejectStart(thread, "Choose a task and install the private WebRTC build first"); return
        }
        nativeDotCall = false
        dotContinuity = false
        callingTone = CallingTone(
            startPlayback = {
                // Use actual media playback, independent of the Watch's ringer setting.
                // Playback is optional and never blocks a functioning voice call.
                try {
                    val readAloudVolume = preferences.readAloudVolume
                    val toneGain = callingTonePlayerVolume(readAloudVolume, preferences.livePlaybackGain)
                    callingToneStreamVolume.begin(readAloudVolume, maxFraction = 0.88f)
                    VoiceTrace.event(VoiceTraceStage.TONE_VOLUME, count = audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                    callingPlayer = MediaPlayer.create(this,
                        R.raw.calling_tone,
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(), 0)
                    val player = callingPlayer
                    if (player == null) {
                        callingToneStreamVolume.restore()
                        VoiceTrace.event(VoiceTraceStage.TONE_FAILED, "OTHER")
                    } else {
                        player.isLooping = true
                        player.setVolume(toneGain, toneGain)
                        player.setOnErrorListener { _, _, _ ->
                            if (callingPlayer === player) {
                                VoiceTrace.event(VoiceTraceStage.TONE_FAILED, "OTHER")
                                stopCallingTonePlayback()
                            }
                            true
                        }
                        player.start()
                        WatchAppAudio.loopStart(player, toneGain) { WatchAppAudio.rawSound(this@LiveVoiceService, R.raw.calling_tone) }
                        VoiceTrace.event(VoiceTraceStage.TONE_START, "OPEN")
                    }
                } catch (error: RuntimeException) {
                    VoiceTrace.error(VoiceTraceStage.TONE_FAILED, error)
                    stopCallingTonePlayback()
                }
            },
            stopPlayback = ::stopCallingTonePlayback,
        )
        val prefs = AppPreferences(this)
        if (prefs.pending || VoiceSessionService.sessionState.value.phase in setOf(VoiceSessionPhase.RECORDING, VoiceSessionPhase.TRANSCRIBING)) {
            rejectStart(thread, "Finish dictation before connecting live voice"); return
        }
        preparation = thread?.let(DotVoicePreparation::claim)
        callId = preparation?.id ?: UUID.randomUUID().toString()
        VoiceTrace.begin(callId!!, thread.orEmpty())
        ending = false
        audioFocusPolicy = LiveAudioFocusPolicy()
        speaking = false
        readiness = NativeVoiceReadiness()
        state.value = LiveVoiceState(if (createNew) "creating" else "connecting",
            if (createNew) "Creating local voice task…" else "Checking Codex voice…", taskId = thread.orEmpty(), playbackGain = preferences.livePlaybackGain)
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            oldMode = audio.mode
            val focusCall = callId
            val focusPolicy = audioFocusPolicy
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { change ->
                    scope.launch {
                        if (!ending && callId == focusCall) handleAudioFocus(change, focusPolicy)
                    }
                }.build()
            focus = request
            check(audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Audio is busy. Try again after the current call." }
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            // Local calling feedback must not wait for catalog, network or SDP setup.
            if (!createNew && thread?.startsWith("dot:") == true) callingTone?.start()
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:live-voice").apply {
                setReferenceCounted(false); acquire(2L * 60L * 60L * 1000L)
            }
        } catch (error: Exception) { end(error.message ?: "Could not start live voice"); return }
        // Bound resources for both task initialization and conversational media.
        scope.launch { delay(2L * 60L * 60L * 1000L); end("Two-hour safety limit reached. Reconnect to continue.", "LIMIT") }
        if (createNew) {
            newTaskPending = true
            val expectedCall = callId
            startupJob = scope.launch {
                try {
                    createAndConnectVoiceTask(
                        create = {
                            try {
                                val task = signaling.createTask()
                                CreatedVoiceTask(task.getString("id"), task.optString("title"))
                            } finally { newTaskPending = false }
                        },
                        stillCurrent = { !ending && callId == expectedCall },
                        select = { task ->
                            prefs.selectedThreadId = task.id
                            sendBroadcast(Intent(io.github.sirbughunter.agenticwear.data.AgenticWearRepository.ACTION_STATE_CHANGED).setPackage(packageName))
                        },
                        connect = { task ->
                            state.value = state.value.copy(phase = "connecting", detail = "Connecting voice…", taskId = task.id, taskTitle = task.title)
                            startConnection(task.id)
                        },
                    )
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    if (!ending) end(error.message ?: "Task creation is not confirmed. Retry checks the same request.")
                }
            }
        } else startConnection(thread!!)
    }

    private fun startConnection(thread: String) {
        LiveSignaling.discardOldEvents()
        var capability = CompletableDeferred<JSONObject>()
        val nativeDotCatalog = CompletableDeferred<Boolean>()
        val firstMediaConnection = CompletableDeferred<Unit>()
        val expectedCall = callId ?: return
        val gate = readiness
        var transportSeq = preparation?.transportSeq ?: 0
        fun activateWhenReady() {
            if (gate.ready && !ending && callId == expectedCall) {
                applyAudioState()
                val firstConnection = !firstMediaConnection.isCompleted
                if (firstConnection) {
                    state.value = state.value.copy(connectedAtElapsedMs = SystemClock.elapsedRealtime())
                    VoiceTrace.event(VoiceTraceStage.MEDIA_STARTED, atEpochMs = System.currentTimeMillis())
                    preferences.recordChatInteraction(io.github.sirbughunter.agenticwear.data.ChatInteraction(
                        "call:$expectedCall", thread, System.currentTimeMillis()))
                }
                firstMediaConnection.complete(Unit)
                disconnectJob?.cancel(); state.value = state.value.withConnection(true)
                if (firstConnection) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
            }
        }
        var capabilityId: String? = null
        var answerApplied = false
        eventsJob = scope.launch {
            for (event in LiveSignaling.events) {
                if (event.optString("kind") == "live.capability" && event.optString("requestId") == capabilityId) {
                    capability.complete(event); continue
                }
                if (event.optString("kind") == "live.error" && event.optString("requestId") == capabilityId) {
                    capability.completeExceptionally(IllegalStateException(event.optString("message", "Could not check Codex voice"))); continue
                }
                if (event.optString("callId") != callId || ending) continue
                when (event.optString("kind")) {
                    "live.ready" -> { callingTone?.stop(); gate.accepted(); activateWhenReady() }
                    "live.answer" -> if (answerApplied) {
                        // A repeated answer must not renegotiate the established session.
                        VoiceTrace.event(VoiceTraceStage.ANSWER_DUPLICATE)
                    } else try {
                        answerApplied = true
                        VoiceTrace.event(VoiceTraceStage.ANSWER_RECEIVED)
                        peer?.answer(event.getString("sdp"))
                        VoiceTrace.event(VoiceTraceStage.ANSWER_APPLIED)
                    } catch (error: LinkageError) { VoiceTrace.error(VoiceTraceStage.ANSWER_FAILED, error); end("Voice runtime could not initialize. Phonon dictation is still available.") } catch (error: Exception) { VoiceTrace.error(VoiceTraceStage.ANSWER_FAILED, error); end("Voice negotiation failed") }
                    "live.closed" -> end(event.optString("reason", "Voice connection ended"), "REMOTE_CLOSED")
                    "live.error" -> end(event.optString("message", "Codex voice failed"), "SIGNALING_ERROR")
                    "live.task" -> {
                        val approval = event.optString("approvalId").takeIf { it.isNotBlank() }
                        state.value = state.value.withTaskApproval(event.optString("phase"), event.optString("detail"),
                            approval, event.optString("approvalDetail"), event.optBoolean("canControl"),
                            event.optString("resolvedApprovalId").takeIf { it.isNotBlank() },
                            event.optString("approvalScope").takeIf { it.isNotBlank() && it != "null" })
                    }
                }
            }
        }
        pollJob = scope.launch(Dispatchers.IO) {
            signaling.withPollingConnection {
                var lastSuccess = SystemClock.elapsedRealtime()
                while (isActive && !ending) {
                    try { signaling.poll(); lastSuccess = SystemClock.elapsedRealtime() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        VoiceTrace.error(VoiceTraceStage.POLL_FAILED, error)
                        if (SystemClock.elapsedRealtime() - lastSuccess > liveControlLossBudgetMs(dotContinuity, gate.ready)) {
                            withContext(Dispatchers.Main) { end("Bridge disconnected. Reconnect when it is available.", "SIGNALING_LOST") }; return@withPollingConnection
                        }
                    }
                    delay(livePollIntervalMs(firstMediaConnection.isCompleted))
                }
            }
        }
        startupJob = scope.launch {
            try {
                val prepared = preparation?.let { entry ->
                    withTimeout(10_000) { entry.ready.await() }.also { check(it != null && !entry.stopped) { "Preparation ended. Reconnect when ready." } }
                }
                if (prepared != null) { network = prepared.network; releaseNetworkMonitor = prepared.releaseMonitor }
                // Give WebRTC's network monitor a head start; the first peer is created within ~0.1 s.
                if (releaseNetworkMonitor == null) releaseNetworkMonitor = runCatching { NativeLivePeer.warmUpNetworkMonitor(this@LiveVoiceService) }.getOrNull()
                // Wake a direct radio while checking the catalog. A Bluetooth
                // browser-owned call needs that reply to permit the default-route transport.
                val initialTransport = (network ?: VoiceNetwork(this@LiveVoiceService).also { network = it }).currentTransport()
                VoiceTrace.event(VoiceTraceStage.NETWORK_REQUEST, initialTransport)
                val networkReady = async {
                    val bluetoothPermission = if (initialTransport == "BLUETOOTH") nativeDotCatalog else null
                    network!!.acquire(bluetoothDefaultRoute = bluetoothPermission)
                }
                var defaultNetworkRoute = false
                val voiceDiagnostics = VoiceAudioDiagnostics()
                val onPeerState: (String) -> Unit = { status ->
                    scope.launch {
                        if (ending || callId != expectedCall) return@launch
                        when (status) {
                            "connected" -> {
                                gate.connected(true); activateWhenReady()
                            }
                            "failed" -> end("Voice connection failed. Reconnect when ready.", "MEDIA_FAILED")
                            // The other side hung up, for example the agent ending the call. Not an error.
                            "ended" -> end(traceCause = "REMOTE_CLOSED")
                            "disconnected" -> {
                                gate.connected(false)
                                state.value = state.value.withConnection(false)
                                disconnectJob?.cancel()
                                disconnectJob = scope.launch { delay(10_000); end("Voice disconnected. Reconnect when ready.", "MEDIA_DISCONNECTED") }
                            }
                            "listening", "thinking", "speaking", "ready" -> {
                                val activePeer = peer
                                val sampleOnDemand = !levelSampling.active.value && voiceDiagnostics.wouldObserve(status) && activePeer != null
                                val wasSpeaking = speaking
                                if (status == "speaking") speaking = true
                                if (status == "listening") speaking = false // A genuine barge-in event.
                                if (status == "ready") {
                                    // response.done may precede the last speaker samples. Stats
                                    // and the output-buffer stop event settle the audible state.
                                    speaking = false
                                }
                                state.value = state.value.copy(mediaActivity = status)
                                if (sampleOnDemand) {
                                    activePeer!!.levels { input, output ->
                                        scope.launch {
                                            if (!ending && callId == expectedCall) {
                                                voiceDiagnostics.observe(
                                                    status,
                                                    wasSpeaking,
                                                    if (state.value.muted || audioFocusPolicy.suspended) 0f else input,
                                                    if (audioFocusPolicy.suspended) 0f else output,
                                                )?.let {
                                                    VoiceTrace.event(it.stage, it.state, count = it.count, atEpochMs = System.currentTimeMillis())
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    // Metadata only; zero activity can also mean unavailable stats.
                                    voiceDiagnostics.observe(status, wasSpeaking, state.value.inputLevel, state.value.outputLevel)?.let {
                                        VoiceTrace.event(it.stage, it.state, count = it.count, atEpochMs = System.currentTimeMillis())
                                    }
                                }
                            }
                            "response.done" -> if (!speaking) state.value = state.value.copy(mediaActivity = "ready")
                        }
                    }
                }
                val onPeerCaption: (String) -> Unit = { caption -> scope.launch { if (!ending && callId == expectedCall) state.value = state.value.copy(caption = (state.value.caption + caption).takeLast(2000)) } }
                val onPeerTransport: (String, String, String) -> Unit = { remotePeer, remoteIce, remoteChannel -> scope.launch {
                    val id = callId
                    if (!ending && gate.requiresHostAcceptance && id == expectedCall) {
                        transportSeq++
                        val snapshot = JSONObject().put("seq", transportSeq).put("peerState", remotePeer)
                            .put("iceState", remoteIce).put("channelState", remoteChannel)
                        launch(Dispatchers.IO) {
                            try { signaling.send("live.transport", id, JSONObject().put("transport", snapshot)) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* The call lease bounds a lost transport-state update. */ }
                        }
                    }
                } }
                val onPeerFullCaption: (String) -> Unit = { caption -> scope.launch { if (!ending && callId == expectedCall) state.value = state.value.copy(caption = caption.take(2000)) } }
                val createPeer = { NativeLivePeer(this@LiveVoiceService, onPeerState, onPeerCaption, onPeerTransport, onPeerFullCaption, defaultNetworkRoute = defaultNetworkRoute).also {
                    if (ending || callId != expectedCall) { it.close(); throw CancellationException("Previous voice call ended") }
                    peer = it; applyAudioState(); VoiceTrace.event(VoiceTraceStage.PEER_CREATED)
                } }
                // The offer does not depend on the capability reply, so build it while that round trip runs.
                // Failures are returned rather than thrown: a failed child would cancel startupJob before the
                // catch blocks below run (and a LinkageError would reach the uncaught-exception handler).
                if (prepared != null) {
                    // Same peer, SDP and lease; allocation may still be in flight.
                    peer = prepared.peer ?: error("Prepared peer unavailable")
                    applyAudioState()
                    gate.configure(true)
                    nativeDotCall = true
                    dotContinuity = true // Only a Dot is prepared ahead of the call.
                    (peer as NativeLivePeer).bind(onPeerState, onPeerCaption, onPeerTransport, onPeerFullCaption)
                    DotVoicePreparation.handoff(prepared)
                    answerApplied = answerApplied || prepared.answerApplied
                }
                val offerJob = async(Dispatchers.Default) {
                    try {
                        if (prepared != null) return@async Result.success(prepared.sdp)
                        val transport = networkReady.await()
                        defaultNetworkRoute = transport == "BLUETOOTH" && nativeDotCatalog.await()
                        VoiceTrace.event(VoiceTraceStage.NETWORK_READY, transport)
                        VoiceTrace.event(VoiceTraceStage.OFFER_BEGIN)
                        Result.success(offerWithFreshPeers(createPeer,
                            offer = { created -> withTimeout(15_000) { created.offerWithMuteState(audioFocusPolicy.effectiveMute(gate.effectiveMute(state.value.muted))) } },
                            retrying = { attempt ->
                                VoiceTrace.event(VoiceTraceStage.OFFER_RETRY, count = attempt); peer = null
                                // Retry only the unsent local offer. A supported native/cloud call can
                                // use Android's default route when adapter enumeration found no candidates.
                                // A fresh peer owns the fallback; no upstream call has been placed yet.
                                if (!defaultNetworkRoute) defaultNetworkRoute = nativeDotCatalog.await()
                            },
                        ).second)
                    } catch (timeout: TimeoutCancellationException) { Result.failure(timeout) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Throwable) { Result.failure(error) }
                }
                val (voice, offer) = awaitLiveStartupInputs(offerJob) {
                    val firstCapabilityId = UUID.randomUUID().toString()
                    capabilityId = firstCapabilityId
                    VoiceTrace.event(VoiceTraceStage.CAPABILITY_SEND)
                    if (prepared != null) capability.complete(prepared.catalog!!)
                    else withContext(Dispatchers.IO) { signaling.send("live.capability", fields = JSONObject().put("threadId", thread), requestId = firstCapabilityId, acknowledgement = capability) }
                    VoiceTrace.event(VoiceTraceStage.CAPABILITY_POSTED)
                    val firstCatalog = withTimeout(15_000) { capability.await() }
                    VoiceTrace.event(VoiceTraceStage.CAPABILITY_RECEIVED)
                    gate.configure(firstCatalog.optBoolean("requiresHostReady"))
                    if (gate.requiresHostAcceptance) peer?.mute(true)
                    val catalog = awaitNativeCallReadiness(firstCatalog,
                        recentNativeCall = NativeCallCooldownStore.recentlyEnded(this@LiveVoiceService, thread),
                        isNativeDot = { it.optBoolean("nativeDot") },
                        isReady = { it.optBoolean("realtimeApiAvailable") },
                        refresh = {
                            if (ending || callId != expectedCall) throw CancellationException("Previous voice call ended")
                            // Rotate the request identity before sending. A late response to an
                            // earlier probe cannot satisfy this fresh readiness check.
                            capability = CompletableDeferred()
                            val nextCapabilityId = UUID.randomUUID().toString()
                            capabilityId = nextCapabilityId
                            withContext(Dispatchers.IO) {
                                signaling.send("live.capability", fields = JSONObject().put("threadId", thread), requestId = nextCapabilityId, acknowledgement = capability)
                            }
                            capability.await()
                        },
                        waiting = {
                            state.value = state.value.copy(detail = "Checking whether Dot is ready for another call…")
                        })
                    if (ending || callId != expectedCall) throw CancellationException("Previous voice call ended")
                    check(catalog.optBoolean("realtimeApiAvailable")) {
                        when {
                            catalog.optBoolean("nativeDot") -> nativeDotUnavailableMessage(catalog.optString("readinessReason"))
                            catalog.optBoolean("nativeBrowserVoice") -> "Browser voice unavailable. Enable Relay (Agentic Wear Cloud Receiver) in Chrome and open this chat."
                            else -> "This Codex host has no compatible live voice interface"
                        }
                    }
                    gate.configure(catalog.optBoolean("requiresHostReady"))
                    if (gate.requiresHostAcceptance) peer?.mute(true)
                    val defaultVoice = catalog.getJSONObject("voices").getString("defaultV1")
                    catalog.optJSONObject("task")?.let { task ->
                        fun text(key: String) = if (task.isNull(key)) "" else task.optString(key).take(250)
                        state.value = state.value.copy(taskTitle = text("title"),
                            taskContext = listOf(text("cwd"), listOf(text("model"), text("effort")).filter { it.isNotBlank() }.joinToString(" · "))
                                .filter { it.isNotBlank() }.joinToString("\n"))
                    }
                    state.value = state.value.copy(postsSpeechToChat = catalog.optBoolean("cloudCompanion"))
                    voiceDiagnostics.configure(catalog.optBoolean("cloudCompanion"), catalog.optBoolean("nativeCloudVoice"))?.let {
                        VoiceTrace.event(it.stage, count = it.count, atEpochMs = System.currentTimeMillis())
                    }
                    nativeDotCall = (catalog.optBoolean("nativeDot") || catalog.optBoolean("nativeBrowserVoice")) && gate.requiresHostAcceptance
                    dotContinuity = catalog.optBoolean("nativeDot") && gate.requiresHostAcceptance
                    if (!nativeDotCall) callingTone?.stop()
                    nativeDotCatalog.complete(nativeDotCall || catalog.optBoolean("cloudCompanion"))
                    defaultVoice
                }
                applyAudioState()
                val id = callId ?: return@launch
                VoiceTrace.event(VoiceTraceStage.START_SEND)
                if (prepared != null) {
                    (peer as NativeLivePeer).activateAudio(audioFocusPolicy.effectiveMute(gate.effectiveMute(state.value.muted)))
                    withContext(Dispatchers.IO) { signaling.send("live.activate", id, acknowledgement = firstMediaConnection) }
                } else {
                    withContext(Dispatchers.IO) { signaling.send("live.start", id, JSONObject().put("approvalProtocol", 2).put("threadId", thread).put("voice", voice).put("sdp", offer), acknowledgement = firstMediaConnection) }
                }
                preparation = null
                VoiceTrace.event(VoiceTraceStage.START_POSTED)
                levelsJob = scope.launch {
                    levelSampling.active.collectLatest { visible ->
                        if (!visible) {
                            if (state.value.inputLevel != 0f || state.value.outputLevel != 0f) {
                                state.value = state.value.copy(inputLevel = 0f, outputLevel = 0f)
                            }
                            return@collectLatest
                        }
                        var inFlight = false
                        var inFlightAt = 0L
                        while (isActive && !ending) {
                            val activePeer = peer
                            val now = SystemClock.elapsedRealtime()
                            if (activePeer != null && (!inFlight || now - inFlightAt > 2_000L)) {
                                inFlight = true
                                inFlightAt = now
                                activePeer.levels { input, output ->
                                    scope.launch {
                                        if (peer === activePeer) inFlight = false
                                        if (!ending && levelSampling.active.value) {
                                            state.value = state.value.copy(
                                                inputLevel = if (state.value.muted || audioFocusPolicy.suspended) 0f else input,
                                                outputLevel = if (audioFocusPolicy.suspended) 0f else output,
                                            )
                                        }
                                    }
                                }
                            }
                            delay(200)
                        }
                    }
                }
                heartbeatJob = scope.launch(Dispatchers.IO) {
                    maintainLiveHeartbeat(
                        now = SystemClock::elapsedRealtime,
                        wait = { delay(it) },
                        stillCurrent = { isActive && !ending && callId == id },
                        send = { signaling.send("live.heartbeat", id, JSONObject().put("approvalProtocol", 2)) },
                        lost = { withContext(Dispatchers.Main) {
                            if (!ending && callId == id) end("Bridge connection lost. Reconnect when ready.", "HEARTBEAT_LOST")
                        } },
                        budgetMs = { liveControlLossBudgetMs(dotContinuity, gate.ready) },
                    )
                }
                if (!awaitLiveMediaStart(firstMediaConnection, liveStartupBudgetMs(nativeDotCall))) {
                    VoiceTrace.event(VoiceTraceStage.STARTUP_TIMEOUT)
                    end("Voice did not finish connecting. Your task is retained. Retry Connect to task; check the bridge if it fails again.")
                }
            } catch (timeout: TimeoutCancellationException) {
                // A timeout is a CancellationException too; without this the call would sit at "connecting".
                VoiceTrace.error(VoiceTraceStage.STARTUP_FAILED, timeout); end(STARTUP_TIMEOUT_MESSAGE)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: LinkageError) { VoiceTrace.error(VoiceTraceStage.STARTUP_FAILED, error); end("Voice runtime could not initialize. Phonon dictation is still available.") }
            catch (error: Exception) { VoiceTrace.error(VoiceTraceStage.STARTUP_FAILED, error); end(error.message ?: "Could not connect Codex voice") }
        }
    }
    private fun applyAudioState() {
        peer?.mute(audioFocusPolicy.effectiveMute(readiness.effectiveMute(state.value.muted)))
        peer?.suspendAudio(audioFocusPolicy.suspended)
        peer?.duckAudio(audioFocusPolicy.ducked)
        peer?.playbackGain(state.value.playbackGain)
    }

    private fun handleAudioFocus(change: Int, policy: LiveAudioFocusPolicy) {
        val signal = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> LiveAudioFocusSignal.GAIN
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> LiveAudioFocusSignal.TRANSIENT_LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> LiveAudioFocusSignal.DUCK
            AudioManager.AUDIOFOCUS_LOSS -> LiveAudioFocusSignal.PERMANENT_LOSS
            else -> LiveAudioFocusSignal.UNKNOWN
        }
        VoiceTrace.event(VoiceTraceStage.AUDIO_FOCUS, signal.name)
        when (val action = policy.change(signal, SystemClock.elapsedRealtime())) {
            LiveAudioFocusAction.DUCK, LiveAudioFocusAction.SUSPEND, LiveAudioFocusAction.RESUME -> {
                state.value = state.value.copy(audioSuspended = policy.suspended, audioDucked = policy.ducked,
                    inputLevel = 0f, outputLevel = 0f)
                if (policy.suspended) callingTone?.stop()
                applyAudioState()
                if (action != LiveAudioFocusAction.DUCK) {
                    audioFocusTimeoutJob?.cancel()
                    if (policy.suspended) {
                        val expectedCall = callId
                        audioFocusTimeoutJob = scope.launch {
                            delay(AUDIO_FOCUS_PAUSE_LIMIT_MS)
                            if (!ending && callId == expectedCall && policy.suspensionExpired(SystemClock.elapsedRealtime())) {
                                end("Audio stayed interrupted. Reconnect when ready.", "AUDIO_FOCUS_TIMEOUT")
                            }
                        }
                    }
                }
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
            }
            LiveAudioFocusAction.END -> end("Audio was interrupted. Reconnect when ready.", "AUDIO_FOCUS_LOSS")
            LiveAudioFocusAction.NONE -> Unit
        }
    }

    private fun end(reason: String? = null, traceCause: String = if (reason == null) "USER" else "OTHER") {
        if (ending) return
        val connectedAt = state.value.connectedAtElapsedMs
        val duration = liveCallDurationMs(connectedAt, state.value.finishedDurationMs, SystemClock.elapsedRealtime())
        VoiceTrace.event(VoiceTraceStage.END, traceCause, durationMs = duration, atEpochMs = System.currentTimeMillis())
        ending = true; endSettled = false
        val token = ++endToken
        recordFailure(callId, reason, traceCause)
        audioFocusPolicy.close()
        audioFocusTimeoutJob?.cancel(); audioFocusTimeoutJob = null
        DotVoicePreparation.abandon(preparation); preparation = null
        callingTone?.stop()
        val id = callId
        // A failed startup never established media and must not look like an ongoing teardown.
        // Fresh browser readiness is still required for every subsequent native attempt.
        if (id != null) NativeCallCooldownStore.ended(this, state.value.taskId, nativeDotCall && connectedAt != null)
        callId = null
        val trace = VoiceTrace.events()
        runCatching { peer?.close() }; peer = null
        network?.release(); network = null
        releaseNetworkMonitor?.invoke(); releaseNetworkMonitor = null
        pollJob?.cancel(); eventsJob?.cancel(); heartbeatJob?.cancel(); disconnectJob?.cancel(); startupJob?.cancel(); levelsJob?.cancel()
        releaseAudio()
        state.value = LiveVoiceState(if (reason == null) "idle" else "error", reason ?: "Call ended · Connect to continue", connectedAtElapsedMs = connectedAt, finishedDurationMs = duration, playbackGain = preferences.livePlaybackGain)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        endSettled = true
        // The stop and diagnostics sends are best effort and no longer hold the visible call open.
        scope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                try { if (id != null) withTimeout(3_000) { signaling.send("live.stop", id) } }
                catch (_: Exception) { /* Bridge lease expires after 45 seconds if stop cannot arrive. */ }
                // Best effort: metadata-only call diagnostics (stages, timings, network type) for the bridge log.
                try { if (id != null && trace.isNotEmpty()) withTimeout(2_000) {
                    signaling.send("live.trace", id, JSONObject().put("events", org.json.JSONArray(trace.map { JSONObject(it) })))
                } }
                catch (_: Exception) { /* Diagnostics never block ending the call. */ }
            }
            // A call started meanwhile keeps the service alive; only the latest end may stop it.
            withContext(Dispatchers.Main) { if (token == endToken && callId == null) stopSelf() }
        }
    }
    private fun stopCallingTonePlayback() {
        callingToneStreamVolume.restore()
        val player = callingPlayer ?: return
        callingPlayer = null
        WatchAppAudio.loopStop(player)
        // Release stops media immediately, including on error and service destruction.
        try { player.release() } catch (_: RuntimeException) { /* Optional player is already unavailable. */ }
        VoiceTrace.event(VoiceTraceStage.TONE_STOP, "CLOSED")
    }
    private fun releaseAudio() {
        callingTone?.stop()
        focus?.let(audio::abandonAudioFocusRequest); focus = null
        if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = oldMode
        wakeLock?.takeIf { it.isHeld }?.release(); wakeLock = null
    }
    override fun onTaskRemoved(rootIntent: Intent?) { end(traceCause = "TASK_REMOVED"); super.onTaskRemoved(rootIntent) }
    override fun onDestroy() {
        if (currentService === this) currentService = null
        val interrupted = !ending && callId != null
        if (interrupted) {
            // Unexpected service destruction can occur with the call screen already closed.
            // The stable call ID makes this idempotent with any prior error recording.
            recordFailure(callId, "Voice service stopped. Reconnect when ready.", "SERVICE_DESTROYED")
        }
        audioFocusPolicy.close()
        DotVoicePreparation.abandon(preparation); preparation = null
        runCatching { peer?.close() }; peer = null; network?.release(); network = null
        releaseNetworkMonitor?.invoke(); releaseNetworkMonitor = null; releaseAudio(); scope.cancel()
        if (interrupted) state.value = LiveVoiceState("error", "Voice service stopped. Reconnect when ready.", playbackGain = preferences.livePlaybackGain,
            connectedAtElapsedMs = state.value.connectedAtElapsedMs,
            finishedDurationMs = liveCallDurationMs(state.value.connectedAtElapsedMs, state.value.finishedDurationMs, SystemClock.elapsedRealtime()))
        callId = null
        super.onDestroy()
    }
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, LiveVoiceActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, LiveVoiceService::class.java).setAction(END), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val current = state.value
        val name = current.taskTitle.ifBlank {
            AppPreferences(this).sessions.firstOrNull { it.id == current.taskId }?.title.orEmpty()
        }.ifBlank { "Codex live voice" }.take(120)
        val status = when {
            current.phase == "creating" -> "Creating task"
            current.phase == "connecting" -> "Connecting"
            current.audioSuspended -> "Audio paused while another app uses audio"
            current.audioDucked -> "Call continues · other audio is playing"
            current.muted -> "Microphone muted"
            else -> "Call continues with the screen off"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle(name).setContentText(status)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(Person.Builder().setName(name).setImportant(true).build(), stop))
            .setContentIntent(open).setOngoing(true).setSilent(true)
        current.connectedAtElapsedMs?.let { connectedAt ->
            builder.setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - connectedAt).coerceAtLeast(0L))
                .setUsesChronometer(true)
        }
        OngoingActivity.Builder(this, NOTIFICATION, builder)
            .setStaticIcon(R.drawable.ic_stat_agent).setTouchIntent(open).setTitle(name)
            .setStatus(Status.Builder().addTemplate(status).build()).build().apply(this)
        return builder.build()
    }
    companion object {
        val state = MutableStateFlow(LiveVoiceState())
        private val levelSampling = LiveLevelSamplingGate()
        fun setLevelSurfaceVisible(surfaceId: String, visible: Boolean) = levelSampling.setVisible(surfaceId, visible)
        private var currentService: LiveVoiceService? = null
        private const val EXTRA_PAIR = "callPairBinding"
        @Volatile private var newTaskPending = false
        /** MUTE / PLAYBACK with no call and no end in progress: a stray start that should just stop. */
        internal fun ignoresCallControl(callId: String?, ending: Boolean) = callId == null && !ending
        private const val BEGIN_NEW = "live.begin-new"
        private const val BEGIN = "live.begin"
        private const val END = "live.end"
        private const val MUTE = "live.mute"
        private const val PLAYBACK = "live.playback"
        private const val EXTRA_PLAYBACK_GAIN = "gain"
        private const val CHANNEL = "live_voice_v2"
        private const val NOTIFICATION = 7302
        /** Inbox poll cadence until the first media connection, then for the rest of the call. */
        internal const val STARTUP_POLL_MS = 250L
        internal const val CALL_POLL_MS = 1000L
        internal const val STARTUP_TIMEOUT_MESSAGE = "Codex voice did not respond in time. Retry when ready."
        fun beginNew(context: Context) = enqueueStart(context, BEGIN_NEW, null)
        private fun enqueueStart(context: Context, action: String, thread: String?) {
            val binding = io.github.sirbughunter.agenticwear.data.SecurePairingStore(context).read()?.binding ?: return
            ContextCompat.startForegroundService(context, Intent(context, LiveVoiceService::class.java)
                .setAction(action).putExtra(EXTRA_PAIR, binding).putExtra("thread", thread))
        }
        // Called by the Watch's Disconnect action on the main thread, like service lifecycle callbacks.
        fun disconnect(context: Context) {
            DotVoicePreparation.cancel()
            currentService?.let { service ->
                DotVoicePreparation.abandon(service.preparation)
                service.preparation = null
                service.end()
            }
            context.stopService(Intent(context, LiveVoiceService::class.java))
        }
        fun begin(context: Context, thread: String) {
            if (NativeCallCooldownStore.remainingMs(context, thread) > 0) {
                state.value = LiveVoiceState(detail = "Please wait briefly before reconnecting", taskId = thread, playbackGain = AppPreferences(context).livePlaybackGain)
                return
            }
            enqueueStart(context, BEGIN, thread)
        }
        fun end(context: Context) { context.startService(Intent(context, LiveVoiceService::class.java).setAction(END)) }
        fun mute(context: Context) { context.startService(Intent(context, LiveVoiceService::class.java).setAction(MUTE)) }
        fun setPlaybackGain(context: Context, gain: Float) {
            context.startService(Intent(context, LiveVoiceService::class.java).setAction(PLAYBACK).putExtra(EXTRA_PLAYBACK_GAIN, gain))
        }
    }
}
