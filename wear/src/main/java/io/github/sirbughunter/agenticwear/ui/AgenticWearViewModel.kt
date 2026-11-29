package io.github.sirbughunter.agenticwear.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.data.AgenticWearRepository
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.data.SavedDraftSendIdentity
import io.github.sirbughunter.agenticwear.data.errorAfterPermissionChange
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.FeedbackRating
import io.github.sirbughunter.agenticwear.model.PendingQuestionReply
import io.github.sirbughunter.agenticwear.model.QuestionAnswer
import io.github.sirbughunter.agenticwear.model.pendingQuestionReply
import io.github.sirbughunter.agenticwear.model.questionEventId
import io.github.sirbughunter.agenticwear.notification.AgentNotifier
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.MAX_TRANSCRIPT_CHARS
import io.github.sirbughunter.agenticwear.model.ModelOption
import io.github.sirbughunter.agenticwear.model.CloudModelInfo
import io.github.sirbughunter.agenticwear.voice.ReadAloudProgress
import io.github.sirbughunter.agenticwear.voice.ReadAloudScript
import io.github.sirbughunter.agenticwear.voice.ReplySpeaker
import io.github.sirbughunter.agenticwear.voice.BargeInDetector
import io.github.sirbughunter.agenticwear.voice.BargeInMonitor
import io.github.sirbughunter.agenticwear.voice.LOOP_WAIT_TIMEOUT_MS
import io.github.sirbughunter.agenticwear.voice.EndpointDecision
import io.github.sirbughunter.agenticwear.voice.LOOP_START_TIMEOUT_MS
import io.github.sirbughunter.agenticwear.voice.SpeechEndpointDetector
import io.github.sirbughunter.agenticwear.voice.VoiceLoopEffect
import io.github.sirbughunter.agenticwear.voice.VoiceLoopEvent
import io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase
import io.github.sirbughunter.agenticwear.voice.finalReplyFor
import io.github.sirbughunter.agenticwear.voice.reduceVoiceLoop
import io.github.sirbughunter.agenticwear.voice.speechPlainText
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.editedDraft
import io.github.sirbughunter.agenticwear.model.undoDraft
import io.github.sirbughunter.agenticwear.model.draftActionAllowed
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.ParkedLocalDraft
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.update.AppRelease
import io.github.sirbughunter.agenticwear.update.AppUpdateManager
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import io.github.sirbughunter.agenticwear.voice.DeviceSpeechController
import io.github.sirbughunter.agenticwear.voice.VoiceSessionPhase
import io.github.sirbughunter.agenticwear.voice.VoiceSessionService
import io.github.sirbughunter.agenticwear.voice.VoiceSessionSnapshot
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

enum class WearScreen {
    HOME, PAIR, SESSIONS, TRANSCRIPT, REPLY, CHAT, ALERT, SETTINGS, ACTIVITY,
    // Settings pages (see ScreensSettings.kt); each returns to SETTINGS.
    SETTINGS_APPEARANCE, SETTINGS_VOICE, SETTINGS_ALERTS, SETTINGS_DOT, SETTINGS_UPDATES, SETTINGS_CHANGELOG, SETTINGS_CHANGELOG_RELEASE, SETTINGS_FEEDBACK, SETTINGS_ABOUT,
}

data class WearUiState(
    val screen: WearScreen = WearScreen.HOME,
    val isPaired: Boolean = false,
    val feedbackPairingBinding: String? = null,
    val sessions: List<AgentSession> = emptyList(),
    val sessionsRefreshing: Boolean = false,
    val sessionsRefreshError: String? = null,
    val sessionsUpdatedAtMillis: Long = 0L,
    /** Authenticated host generation; receipt/refresh times are not status evidence. */
    val sessionsGeneratedAtMillis: Long = 0L,
    val models: List<ModelOption> = emptyList(),
    val speedChoices: Map<String, Boolean> = emptyMap(),
    val fastModeSupported: Boolean = false,
    val fastModeEligible: Boolean = false,
    /** Models a new T3 Code chat can start on; null when the bridge reports none. */
    val t3Catalog: io.github.sirbughunter.agenticwear.model.T3Catalog? = null,
    /** Why T3 Code chats cannot be read right now; null while they read fine or T3 is not installed. */
    val t3Problem: String? = null,
    /** Set while the open draft starts a NEW T3 chat on this model; null means the draft goes to Codex. */
    val t3NewChat: io.github.sirbughunter.agenticwear.model.T3Choice? = null,
    /** The model switch sent with the latest message, until the chat reports its new model; see [thinkingMarkFor]. */
    val sentT3Switch: SentT3Switch? = null,
    val selectedThreadId: String? = null,
    val submitDraftAsNewSession: Boolean = false,
    val latestAlert: AgentAlert? = null,
    val alertReadOnly: Boolean = false,
    val localInventoryComplete: Boolean? = null,
    val transcript: Transcript? = null,
    val parkedLocalDrafts: List<ParkedLocalDraft> = emptyList(),
    val dismissedBrowserDrafts: Set<Pair<String, String>> = emptySet(),
    val draftLeaveConfirmation: DraftLeaveConfirmation? = null,
    val canRetryTranscript: Boolean = false,
    val chat: ChatSnapshot? = null,
    val openingChatThreadId: String? = null,
    val chatFeedback: Map<String, FeedbackRating> = emptyMap(),
    val feedbackPendingMessageId: String? = null,
    val pending: Boolean = false,
    val recording: Boolean = false,
    val transcribing: Boolean = false,
    val transcriptionElapsedMillis: Long? = null,
    val voiceLevel: Float = 0f,
    /** Display level for the dictation bars; [voiceLevel] stays the detector input. */
    val voiceMeter: Float = 0f,
    val error: String? = null,
    /** The selected chat's own opening failure (its history read failed); shown as long as it is the visible [error]. */
    val chatOpeningError: String? = null,
    /** The chat whose last open failed, also after leaving it (see AppPreferences.failedChatOpening). */
    val failedOpenThreadId: String? = null,
    val sendNotice: String? = null,
    val submittedTurns: List<SubmittedTurn> = emptyList(),
    val sendingDraft: SubmittedTurn? = null,
    /** Delivery id to the provisional draft id first displayed for that send. */
    val outgoingBubbleIds: Map<String, String> = emptyMap(),
    val canCheckTurnConfirmation: Boolean = false,
    /** UI-only ownership of a read-only receipt check; never holds the Send lock. */
    val checkingTurnRequestId: String? = null,
    /** Thread of the unconfirmed request behind [canCheckTurnConfirmation]; null for a new, not-yet-assigned thread. */
    val pendingTurnThreadId: String? = null,
    val transcriptionEngine: TranscriptionEngine = TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO,
    val approvalMode: ApprovalMode = ApprovalMode.ALERT_ONLY,
    val collapseUpdates: Boolean = true,
    val privateTestUpdates: Boolean = false,
    val popSoundEnabled: Boolean = true,
    val voiceLoop: io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase = io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase.IDLE,
    val speakingMessageId: String? = null,
    val readAloudStatus: String? = null,
    val readAloudSpeed: Float = 1f,
    val readAloudVolume: Float = 1f,
    val showReadAloudVolumeButtons: Boolean = false,
    val readRepliesAloud: Boolean = false,
    val readTurnUpdates: Boolean = false,
    val polishDictation: Boolean = true,
    val draftPolishSupported: Boolean = false,
    val watchCaptureEnabled: Boolean = !BuildConfig.PUBLIC_TRACK,
    val watchCapturePrivacyMask: Boolean = defaultWatchCapturePrivacyMask(BuildConfig.PUBLIC_TRACK),
    val watchCaptureDotAngleDeg: Float = 18f,
    val watchCaptureDefaultThreadId: String? = null,
    val watchCaptureDefaultThreadTitle: String? = null,
    val selectedModel: String? = null,
    val reasoningEffort: String = ReasoningEffortPolicy.DEFAULT,
    /** selectedModel/reasoningEffort are only the defaults for NEW chats; an existing chat's choice lives in its draft. */
    /** True when the connected bridge can keep a chat's own settings; older bridges reject a null effort. */
    val bridgeKeepsChatSettings: Boolean = false,
    val cloudChoice: io.github.sirbughunter.agenticwear.model.CloudSelectionRequest? = null,
    val cloudSelectionRefreshing: Boolean = false,
    val relayUrl: String = "",
    val appUpdate: UpdateUiState = UpdateUiState(),
    val showInstallPermissionPrompt: Boolean = false,
    val showSendModeOverlay: Boolean = false,
    val showErrorDetails: Boolean = false,
    val acknowledgedUnconfirmedKeys: Set<String> = emptySet(),
    val replyingFromChat: Boolean = false,
    /** Only the explicit "Type" reply opens the Watch keyboard on arrival. Editing a saved, failed or parked draft shows the editor itself. */
    val openKeyboardOnEntry: Boolean = false,
    /** Question item ids already answered from this watch; hides their buttons until a snapshot confirms. */
    val answeredQuestionItems: Set<String> = emptySet(),
    /** Set while the user composes a free-text answer to an agent question through the reply input. */
    val pendingQuestionReply: PendingQuestionReply? = null,
    val demo: Boolean = false,
    val demoVoiceActive: Boolean = false,
) {
    val selectedSession: AgentSession?
        get() = sessions.firstOrNull { it.id == selectedThreadId } ?: sessions.firstOrNull()
}

class AgenticWearViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AgenticWearRepository(application).apply { restoreUnconfirmedTurn() }
    private val preferences = AppPreferences(application)
    private val updateManager = AppUpdateManager(application)
    private val feedbackClient = io.github.sirbughunter.agenticwear.data.FeedbackClient(application)
    /** Kept here as well as in the state, because a reload rebuilds the state from what is stored. */
    private var sentT3Switch: SentT3Switch? = null

    private val _state = MutableStateFlow(readState())
    val state: StateFlow<WearUiState> = _state.asStateFlow()
    // Main.immediate collectors in init receive their first value during construction.
    private val _readAloudPlayback = MutableStateFlow<ReadAloudPlayback?>(null)
    /** Changes several times a second while reading, so it stays out of [state]. */
    internal val readAloudPlayback: StateFlow<ReadAloudPlayback?> = _readAloudPlayback

    private var deviceSpeech: DeviceSpeechController? = null
    private var retryTranscriptionJob: Job? = null
    private var retryTranscriptionRequestId: String? = null
    private var voiceAttemptGeneration = 0L
    private var recordingTimeoutJob: Job? = null
    private var transcriptionTimerJob: Job? = null
    private val chatPolling = VisibleChatPolling(::selectedChatForPolling, ::launchChatPoller)
    private var feedbackJob: Job? = null
    private var demoTourJob: Job? = null
    @Volatile private var chatAmbient = false
    private var chatOpenGeneration = 0
    private var sessionsRefreshJob: Job? = null
    private val sessionRefreshCadence = SessionRefreshCadence()
    private var sessionsRefreshWasExplicit = false
    @Volatile private var sessionsRefreshGeneration = 0L
    private var updateCheckJob: Job? = null
    private var updateCheckGeneration = 0L
    @Volatile private var lastUpdateCheckStartedAtElapsedRealtime: Long? = null
    @Volatile private var lastUpdateCheckSucceededAtElapsedRealtime: Long? = null
    @Volatile private var updateRetryJob: Job? = null
    /** One quiet retry per return to the foreground; an offline watch must not poll every 10 s. */
    @Volatile private var silentUpdateRetryAvailable = false
    @Volatile
    private var transcriptionStartedAtElapsedRealtime: Long? = null
    @Volatile
    private var frozenTranscriptionElapsedMillis: Long? = null
    private var downloadedUpdate: File? = null
    private var updateForeground = false
    private val listForeground = MutableStateFlow(false)
    private var autoInstallRequested = false
    private var awaitingInstallPermission = false
    // Retain this boundary across screen-off/on. A reply arriving while asleep must
    // still alert if a foreground refresh reaches it before its delayed push.
    private val foregroundStartedAtMillis = System.currentTimeMillis()
    private val relayRefreshRecovery = RelayRefreshRecovery()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = reload()
    }

    // All instance properties stay above init because viewModelScope runs Dispatchers.Main.immediate during construction.
    private var speaker: ReplySpeaker? = null
    private var loopTranscriptRequestId: String? = null

    private var loopJob: Job? = null
    private var waitJob: Job? = null
    private var bargeJob: Job? = null
    private var bargeMonitor: BargeInMonitor? = null
    private var loopSeenSubmissions: Set<String> = emptySet()
    private var loopSeenAnswers: Set<String> = emptySet()

    private var pendingAutoRead: io.github.sirbughunter.agenticwear.notification.ReplyArrived? = null

    private var readAloudPreviewGeneration = 0L
    private var readAloudPreviewActive = false

    private var readingGeneration = 0L
    /** The blocks of the reply that the current reading covers, in reading order. */
    private var readingBlocks: List<ReadAloudBlock> = emptyList()
    /** A reply being read while it is written: the sentences handed to the voice so far. */
    private data class StreamingReading(val threadId: String, val messageId: String, val generation: Long, val sent: List<String>)
    private var streamingReading: StreamingReading? = null
    /** Updates the pill, sheet and text highlight as the streamed reply grows. */
    private var growReading: ((ReadAloudScript) -> Unit)? = null
    private val unpairedReadHistory = ReadAloudHistory()
    private val readHistory get() = _state.value.feedbackPairingBinding?.let(::pairedReadAloudHistory) ?: unpairedReadHistory
    private val readSilence = ReadAloudSilence()

    private val turnUpdates = io.github.sirbughunter.agenticwear.notification.TurnUpdateWindow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            combine(_state.map { it.screen == WearScreen.SESSIONS && it.isPaired && !it.demo }.distinctUntilChanged(),
                listForeground) { visibleList, foreground -> visibleList && foreground }
                .distinctUntilChanged().collectLatest { visible ->
                    if (visible) io.github.sirbughunter.agenticwear.data.pollVisibleSessionInbox {
                        repository.refreshChatInbox()
                        refreshSessionsAutomatically()
                    }
                }
        }
        ContextCompat.registerReceiver(
            application,
            stateReceiver,
            IntentFilter(AgenticWearRepository.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        viewModelScope.launch {
            VoiceSessionService.sessionState.collect(::applyVoiceSessionState)
        }
        viewModelScope.launch {
            // Every path that ends a reading clears speakingMessageId; the playback follows it.
            _state.map { it.speakingMessageId }.distinctUntilChanged().collect { speaking ->
                // A reading moves from block to block of a reply; only its end clears the playback.
                _readAloudPlayback.update { current -> current?.takeIf { speaking != null } }
            }
        }
        viewModelScope.launch {
            // A reading left paused ends by itself, so its chip does not stay on the chat for good.
            _readAloudPlayback.map { it?.progress?.paused == true }.distinctUntilChanged().collectLatest { paused ->
                if (paused) {
                    delay(READ_ALOUD_PAUSED_END_MILLIS)
                    if (_readAloudPlayback.value?.progress?.paused == true) stopReadAloud()
                }
            }
        }
        viewModelScope.launch {
            io.github.sirbughunter.agenticwear.live.LiveVoiceService.state
                .map { it.phase }.distinctUntilChanged().collect { phase ->
                    if (phase in setOf("creating", "connecting", "live", "reconnecting")) {
                        speaker?.stop()
                        _readAloudPlayback.value = null
                    _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
                    }
                    if (phase == "live" && !_state.value.demo) {
                        relayRefreshRecovery.connected(::clearRelayRequestFailure)
                    }
                }
        }
        viewModelScope.launch {
            _state.map { it.transcript }.distinctUntilChanged().collect { t ->
                if (t != null && _state.value.voiceLoop == VoiceLoopPhase.LISTENING) {
                    if (t.editChoices.isNotEmpty()) dispatchVoiceLoop(VoiceLoopEvent.Fail("Couldn't understand clearly. Tap the orb to try again."))
                    else { loopTranscriptRequestId = t.requestId; dispatchVoiceLoop(VoiceLoopEvent.Heard(t.text)) }
                }
            }
        }
        viewModelScope.launch {
            _state.collect { s ->
                if (s.voiceLoop == VoiceLoopPhase.WAITING) {
                    // The turn submitTranscript created has its own request id: the newest one not present at send time.
                    val submission = s.submittedTurns.filter { it.requestId !in loopSeenSubmissions }.maxByOrNull { it.createdAtMillis }
                    val replyChat = s.chat?.takeIf { it.hasReadyHistory }
                    val fallback = replyChat?.messages?.lastOrNull {
                        it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER && it.id !in loopSeenAnswers
                    }?.takeIf { it.text.isNotBlank() }?.text
                    when {
                        submission != null && (submission.phase == SubmissionPhase.FAILED || submission.phase == SubmissionPhase.UNCERTAIN) ->
                            dispatchVoiceLoop(VoiceLoopEvent.Fail("The message wasn't delivered. Voice conversation stopped."))
                        else -> (finalReplyFor(submission, replyChat) ?: fallback)?.let { reply ->
                            dispatchVoiceLoop(VoiceLoopEvent.Reply(reply, quiet = !speechAllowedNow()))
                        }
                    }
                } else if (s.voiceLoop != VoiceLoopPhase.IDLE && s.error != null) {
                    dispatchVoiceLoop(VoiceLoopEvent.Fail(null))
                }
            }
        }
        viewModelScope.launch {
            io.github.sirbughunter.agenticwear.notification.ReplyArrivals.events.collect { arrival ->
                if (updateForeground && preferences.readRepliesAloud) { pendingAutoRead = arrival; autoReadIfReady() }
            }
        }
        viewModelScope.launch { _state.map { it.chat }.distinctUntilChanged().collect { autoReadIfReady() } }
        // Streaming read-aloud follows the answer as it is written, and lets go when you leave the chat.
        viewModelScope.launch {
            _state.map { Triple(it.chat, it.screen, it.selectedThreadId) to it.speakingMessageId }.distinctUntilChanged().collect {
                followStreamingReply()
                followTurnUpdates()
            }
        }
        // New in-app errors play the error tone once; an error restored from storage at start stays silent.
        viewModelScope.launch {
            var previousScreen = _state.value.screen
            _state.map { it.screen }.distinctUntilChanged().collect { nextScreen ->
                if (shouldStopReadAloudPreview(previousScreen, nextScreen)) stopReadAloudPreview()
                previousScreen = nextScreen
            }
        }
        val restoredError = _state.value.error
        viewModelScope.launch {
            _state.map { it.error }.distinctUntilChanged().collect { error ->
                if (error != null && error != restoredError && !_state.value.demo &&
                    io.github.sirbughunter.agenticwear.notification.AppForeground.isForeground) {
                    io.github.sirbughunter.agenticwear.notification.MessagePop.playErrorOnce(
                        application, preferences.popSoundEnabled, error)
                }
            }
        }
        viewModelScope.launch {
            io.github.sirbughunter.agenticwear.update.UpdateDownloadService.snapshot.collect { download ->
                if (!_state.value.demo && download.update.stage != UpdateStage.IDLE &&
                    (download.update.release?.let(updateManager::isReleaseEligible) != false)) {
                    downloadedUpdate = download.apk
                    _state.update { it.copy(appUpdate = download.update) }
                    if (download.update.stage == UpdateStage.READY && updateForeground && autoInstallRequested) {
                        autoInstallRequested = false
                        continueInstall()
                    }
                }
            }
        }
        if (updateManager.enabled) checkForUpdate(silent = true)
    }

    fun onForegrounded() {
        updateForeground = true
        listForeground.value = true
        chatPolling.foreground()
        if (_state.value.demo) return
        if (_state.value.screen in setOf(WearScreen.HOME, WearScreen.CHAT) && repository.isPaired) {
            preferences.selectedThreadId?.let { io.github.sirbughunter.agenticwear.live.DotVoicePreparation.open(getApplication(), it) }
        }
        if (repository.isPaired) refreshSessionsAutomatically()
        silentUpdateRetryAvailable = true
        if (updateManager.enabled && io.github.sirbughunter.agenticwear.update.UpdateCheckPolicy.shouldCheckOnForeground(
                SystemClock.elapsedRealtime(), lastUpdateCheckSucceededAtElapsedRealtime, lastUpdateCheckStartedAtElapsedRealtime)
        ) {
            checkForUpdate(silent = true)
        }
    }

    fun navigate(screen: WearScreen) {
        val enteringSessions = screen == WearScreen.SESSIONS && _state.value.screen != WearScreen.SESSIONS
        if (shouldStopReadAloudPreview(_state.value.screen, screen)) stopReadAloudPreview()
        if (_state.value.screen == WearScreen.CHAT && screen != WearScreen.CHAT) stopChatStream()
        if (screen != WearScreen.HOME) cancelRecording()
        _state.update { current ->
            current.copy(
                screen = if (!current.isPaired && screen != WearScreen.PAIR) WearScreen.PAIR else screen,
                error = null,
            )
        }
        if (enteringSessions && repository.isPaired) refreshSessionsAutomatically()
    }

    fun openAlert(eventId: String?, readOnly: Boolean = false) {
        if (shouldStopReadAloudPreview(_state.value.screen, WearScreen.ALERT)) stopReadAloudPreview()
        val alert = eventId?.let(preferences::alert) ?: preferences.latestAlert
        _state.update { current -> current.copy(screen = WearScreen.ALERT, latestAlert = alert,
            alertReadOnly = readOnly, error = null) }
    }

    fun pair(code: String, relayUrl: String) = launchTask {
        repository.pair(code, relayUrl)
        reload(WearScreen.HOME)
        checkForUpdate(silent = true)
    }

    /** The visible Refresh button always initiates a full inventory request. */
    fun refreshInbox() = startSessionRefresh(explicit = true)

    private fun refreshSessionsAutomatically() = startSessionRefresh(explicit = false)

    @Synchronized
    private fun startSessionRefresh(explicit: Boolean) {
        val previous = sessionsRefreshJob?.takeIf { it.isActive }
        // A tap supersedes quiet background work; any late correlated snapshot still applies.
        if (!canBeginSessionRefresh(previous != null, explicit, sessionsRefreshWasExplicit)) return
        if (!_state.value.demo && !sessionRefreshCadence.tryBegin(SystemClock.elapsedRealtime(), explicit)) return
        val generation = ++sessionsRefreshGeneration
        sessionsRefreshWasExplicit = explicit
        previous?.cancel()
        val showIndicator = showSessionRefreshIndicator(explicit, _state.value.sessionsUpdatedAtMillis)
        _state.update { it.copy(sessionsRefreshing = showIndicator, sessionsRefreshError = null) }
        if (_state.value.demo) {
            sessionsRefreshJob = viewModelScope.launch {
                delay(1_000)
                if (generation == sessionsRefreshGeneration) {
                    _state.update { it.copy(sessionsRefreshing = false, sessionsUpdatedAtMillis = System.currentTimeMillis()) }
                }
            }
            return
        }
        val attempt = relayRefreshRecovery.begin()
        sessionsRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val load: suspend () -> Boolean = {
                    repository.refreshInboxAndSessions(notify = true, notifyAfterMillis = foregroundStartedAtMillis)
                }
                val received = if (showIndicator) withRefreshIndicator(stop = {
                    if (generation == sessionsRefreshGeneration) _state.update { it.copy(sessionsRefreshing = false) }
                }, load = load) else load()
                if (generation == sessionsRefreshGeneration) {
                    relayRefreshRecovery.complete(attempt) {
                        if (received) clearRelayRequestFailure()
                        reload()
                    }
                    _state.update { it.copy(sessionsRefreshError = if (received) null else "No new list received. Tap to retry.") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // List failures are scoped to this refresh; keep drafts, calls and chat errors.
                if (generation == sessionsRefreshGeneration) {
                    _state.update { it.copy(sessionsRefreshError = "Couldn't refresh. Check connection and tap to retry.") }
                }
            } finally {
                if (generation == sessionsRefreshGeneration) _state.update { it.copy(sessionsRefreshing = false) }
            }
        }
    }

    private fun clearRelayRequestFailure() {
        val savedError = preferences.lastError
        val chatOwnsError = preferences.selectedThreadId?.let { preferences.isChatOpeningError(it, savedError) } == true
        if (!chatOwnsError && isRelayRequestFailure(savedError)) preferences.lastError = null
        _state.update { current ->
            if (!chatOwnsError && isRelayRequestFailure(current.error)) current.copy(error = null, showErrorDetails = false)
            else current
        }
    }

    /** Hides the Home warning for what it reported. Delivery state and saved messages do not change. */
    fun acknowledgeHomeUnconfirmed() {
        val keys = preferences.acknowledgeUnconfirmed(homeUnconfirmedKeys(_state.value))
        _state.update { it.copy(acknowledgedUnconfirmedKeys = keys) }
    }

    fun dismissHomeError(message: String) {
        // Dismiss this notice only; no retry, task submission or voice action.
        if (isRelayRequestFailure(message)) relayRefreshRecovery.connected(::clearRelayRequestFailure)
    }

    fun refreshSessionsForRecovery() {
        val current = _state.value
        val threadId = threadIdForDraftSubmission(current)
        if (threadId != null && current.sessions.any { it.id == threadId && it.source == "cloud" }) {
            launchTask(showPending = false) {
                repository.watchChat(threadId, refreshPicker = true)
                reload()
                refreshInbox()
            }
        } else refreshInbox()
    }

    /** Keeps the recorded draft and requires an explicit Send before creating a new thread. */
    fun startNewSessionForRecovery() {
        val current = _state.value
        val recovered = recoverDraftForNewSession(current)
        if (recovered === current) return
        preferences.selectedThreadId = null
        preferences.chatSnapshot = null
        preferences.transcript = recovered.transcript
        preferences.submitDraftAsNewSession = true
        _state.value = recovered
    }

    /** Chooses the T3 Code model for the open new-chat draft or existing T3 chat draft, or null to reset. */
    fun setT3NewChat(choice: io.github.sirbughunter.agenticwear.model.T3Choice?) {
        val current = _state.value
        val target = threadIdForDraftSubmission(current)
        val targetSource = current.sessions.firstOrNull { it.id == target }?.source
        if (current.transcript == null || current.pending || (target != null && targetSource != "t3") || draftTargetsDot(current)) return
        val offered = choice == null || current.t3Catalog?.providers?.any { provider ->
            provider.instanceId == choice.instanceId && provider.models.any { it.model == choice.model }
        } == true
        if (!offered) { showError("That T3 model is no longer offered. Your draft is kept."); return }
        val scoped = choice?.copy(threadId = target)
        preferences.t3NewChat = scoped
        _state.update { it.copy(t3NewChat = scoped, error = null) }
    }

    fun setT3PermissionMode(mode: String) {
        val current = _state.value
        val target = threadIdForDraftSubmission(current) ?: return
        val session = current.sessions.firstOrNull { it.id == target && it.source == "t3" } ?: return
        val info = session.t3 ?: return
        val previous = info.runtimeMode ?: return
        if (current.pending || mode == previous || current.t3Catalog?.providers?.none { it.instanceId == info.instanceId && mode in it.runtimeModes } != false) return
        preferences.lastError = errorAfterPermissionChange(preferences.lastError)
        launchTask {
            val snapshot = repository.setT3Permissions(target, info.instanceId, mode, previous)
            if (snapshot == null) error("Permission change unconfirmed. Refresh this chat before choosing again.")
            // Only the permission override is consumed; retain all text and other draft choices.
            preferences.t3NewChat?.takeIf { it.threadId == target && it.instanceId == info.instanceId }?.let {
                preferences.t3NewChat = it.copy(runtimeMode = null)
            }
            repository.refreshInboxAndSessions()
            reload()
        }
    }

    fun selectSession(threadId: String) {
        io.github.sirbughunter.agenticwear.live.DotVoicePreparation.cancel()
        preferences.selectedThreadId = threadId
        reload(WearScreen.HOME)
    }

    fun openSession(threadId: String) {
        val current = _state.value
        if (current.screen == WearScreen.TRANSCRIPT && current.transcript != null) {
            if (current.draftLeaveConfirmation != null) return
            if (!requestDraftReviewLeave(preserveOrdinaryDraft = true, openChatAfterLeave = threadId)) return
        }
        preferences.selectedThreadId = threadId
        openChat(threadId)
    }

    fun openSelectedChat() {
        val threadId = _state.value.selectedSession?.id ?: return showError("Choose a Codex session first")
        openChat(threadId)
    }

    fun setTranscriptionEngine(engine: TranscriptionEngine) {
        preferences.transcriptionEngine = engine
        reload()
    }

    fun setApprovalMode(mode: ApprovalMode) {
        preferences.approvalMode = mode
        _state.update { current -> current.copy(approvalMode = mode) }
    }

    fun setPrivateTestUpdates(enabled: Boolean) {
        updateCheckGeneration += 1
        updateCheckJob?.cancel()
        if (_state.value.appUpdate.stage == UpdateStage.DOWNLOADING)
            io.github.sirbughunter.agenticwear.update.UpdateDownloadService.cancel(getApplication())
        autoInstallRequested = false
        updateManager.setPrivateTestsEnabled(enabled)
        downloadedUpdate = null
        _state.update { it.copy(privateTestUpdates = updateManager.privateTestsEnabled,
            appUpdate = UpdateUiState(enabled = updateManager.enabled)) }
        checkForUpdate(silent = false, force = true)
    }

    fun setCollapseUpdates(enabled: Boolean) {
        preferences.collapseUpdates = enabled
        _state.update { current -> current.copy(collapseUpdates = enabled) }
    }

    fun setPopSoundEnabled(enabled: Boolean) {
        preferences.popSoundEnabled = enabled
        _state.update { current -> current.copy(popSoundEnabled = enabled) }
    }

    /** Existing local chat: the model chosen for THIS message only (null keeps the chat's own). New chat: the Watch default. */
    fun setModel(model: String?) {
        val selected = model?.trim()?.takeIf { it.isNotEmpty() }
        if (localChatTarget() != null) {
            val supported = _state.value.models.firstOrNull { it.model == selected }?.supportedReasoningEfforts
            // An effort chosen earlier that the new model does not offer falls back to "keep the chat's own".
            updateDraftChoice { draft -> draft.copy(chosenModel = selected, chosenEffort = draft.chosenEffort?.takeIf { supported == null || it in supported }) }
            return
        }
        preferences.selectedModel = selected
        _state.update { current ->
            current.copy(selectedModel = selected)
        }
    }

    /** The existing local Codex chat the draft is addressed to; null for a new chat and for every other kind of chat. */
    private fun localChatTarget(): String? {
        val current = _state.value
        val target = threadIdForDraftSubmission(current) ?: return null
        return target.takeIf { draftModelSelection(current).picker == io.github.sirbughunter.agenticwear.model.ModelPicker.MAC }
    }

    /** The choice belongs to the draft it is made for: it is persisted, parked and cleared together with that draft. */
    private fun updateDraftChoice(change: (io.github.sirbughunter.agenticwear.model.Transcript) -> io.github.sirbughunter.agenticwear.model.Transcript) {
        val draft = _state.value.transcript ?: return
        if (!draftActionAllowed(_state.value.pending, _state.value.recording, _state.value.transcribing)) return
        val updated = change(draft)
        preferences.transcript = updated
        _state.update { it.copy(transcript = updated) }
    }

    internal fun readAloudMediaVolume() = speaker().streamVolume

    private fun speaker(): ReplySpeaker = speaker ?: ReplySpeaker(getApplication()).also {
        if (preferences.hasFineReadAloudVolume) it.streamVolume.useFineGain()
        it.setReadAloudSpeed(_state.value.readAloudSpeed)
        it.setReadAloudVolume(_state.value.readAloudVolume)
        speaker = it
    }

    private fun speechAllowedNow(): Boolean {
        val nm = getApplication<Application>().getSystemService(android.content.Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        return io.github.sirbughunter.agenticwear.notification.shouldPlayPop(
            true,
            nm?.currentInterruptionFilter ?: android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            io.github.sirbughunter.agenticwear.notification.AppForeground.isForeground,
        )
    }

    /** Dot and cloud chats have no live call; the voice button runs a listen, send, wait, speak loop instead. */
    fun startVoiceLoop() {
        val session = _state.value.selectedSession ?: return
        if (session.source != "dot" && session.source != "cloud") return
        dispatchVoiceLoop(VoiceLoopEvent.Start)
    }

    fun stopVoiceLoop() = dispatchVoiceLoop(VoiceLoopEvent.Stop)
    fun interruptVoiceLoop() = dispatchVoiceLoop(VoiceLoopEvent.BargeIn)

    @Synchronized
    private fun dispatchVoiceLoop(event: VoiceLoopEvent) {
        val before = _state.value.voiceLoop
        val step = reduceVoiceLoop(before, event)
        if (step.phase == before && step.effect == VoiceLoopEffect.None) return
        if (step.phase != VoiceLoopPhase.STARTING && step.phase != VoiceLoopPhase.LISTENING) {
            loopJob?.cancel()
            loopJob = null
        }
        if (step.phase != VoiceLoopPhase.WAITING) { waitJob?.cancel(); waitJob = null }
        if (step.phase != VoiceLoopPhase.SPEAKING) stopBargeInMonitor()
        if (step.phase == VoiceLoopPhase.WAITING && before != VoiceLoopPhase.WAITING) {
            waitJob = viewModelScope.launch { delay(LOOP_WAIT_TIMEOUT_MS); dispatchVoiceLoop(VoiceLoopEvent.ReplyTimeout) }
        }
        _state.update { it.copy(voiceLoop = step.phase) }
        if (step.phase != before || step.effect != VoiceLoopEffect.None) {
            sendLoopTrace(step.phase, loopTraceReason(before, event))
        }
        when (val effect = step.effect) {
            VoiceLoopEffect.None -> Unit
            VoiceLoopEffect.Listen -> {
                _state.update { it.copy(speakingMessageId = null, readAloudStatus = null, error = null) }
                speaker?.stop()
                beginPushToTalk(fromLoop = true)
                loopJob?.cancel()
                loopJob = viewModelScope.launch { runLoopListening() }
            }
            VoiceLoopEffect.FinishListening -> finishPushToTalk(measureLatency = true)
            is VoiceLoopEffect.Submit -> {
                loopSeenSubmissions = _state.value.submittedTurns.map { it.requestId }.toSet()
                loopSeenAnswers = _state.value.chat?.messages
                    ?.filter { it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER }?.map { it.id }?.toSet().orEmpty()
                submitTranscript()
                dispatchVoiceLoop(VoiceLoopEvent.Submitted)
            }
            is VoiceLoopEffect.Speak -> {
                speaker().speak(
                speechPlainText(effect.text),
                started = {
                    if (_state.value.voiceLoop == VoiceLoopPhase.SPEAKING) {
                        sendLoopTrace(VoiceLoopPhase.SPEAKING, "playback_started")
                        startBargeInMonitor()
                    }
                },
                done = {
                    sendLoopTrace(VoiceLoopPhase.SPEAKING, "playback_done")
                    dispatchVoiceLoop(VoiceLoopEvent.SpeechDone)
                },
                failed = {
                    sendLoopTrace(VoiceLoopPhase.SPEAKING, "playback_failed")
                    dispatchVoiceLoop(VoiceLoopEvent.Fail("Couldn't read the reply aloud. Voice conversation stopped."))
                },
                )
            }
            VoiceLoopEffect.StopAll -> stopVoiceLoopWork()
            is VoiceLoopEffect.Fail -> {
                stopVoiceLoopWork()
                effect.message?.let(::showError)
            }
        }
    }

    /** While the reply is spoken, watch the mic; the user talking over it stops speech and starts a new turn. */
    private fun startBargeInMonitor() {
        stopBargeInMonitor()
        val monitor = BargeInMonitor().also { bargeMonitor = it }
        val detector = BargeInDetector()
        bargeJob = viewModelScope.launch(Dispatchers.IO) {
            val monitored = monitor.run { level ->
                if (detector.update(level, SystemClock.elapsedRealtime())) {
                    monitor.stop()
                    viewModelScope.launch { if (bargeMonitor === monitor) dispatchVoiceLoop(VoiceLoopEvent.BargeIn) }
                }
            }
            if (!monitored) viewModelScope.launch {
                if (bargeMonitor === monitor && _state.value.voiceLoop == VoiceLoopPhase.SPEAKING)
                    sendLoopTrace(VoiceLoopPhase.SPEAKING, "barge_in_unavailable")
            }
        }
    }

    private fun stopBargeInMonitor() {
        bargeMonitor?.stop()
        bargeMonitor = null
        bargeJob?.cancel()
        bargeJob = null
    }

    private fun loopTraceReason(before: VoiceLoopPhase, event: VoiceLoopEvent): String? = when (event) {
        VoiceLoopEvent.Start -> "start"
        VoiceLoopEvent.RecordingStarted -> "recording"
        VoiceLoopEvent.StartTimeout -> "start_timeout"
        is VoiceLoopEvent.EndOfSpeech -> if (event.maxLength) "max_length" else "end_of_speech"
        is VoiceLoopEvent.Heard -> "heard"
        VoiceLoopEvent.Submitted -> "submitted"
        is VoiceLoopEvent.Reply -> "reply_matched"
        VoiceLoopEvent.BargeIn -> "barge_in"
        VoiceLoopEvent.ReplyTimeout -> "reply_timeout"
        VoiceLoopEvent.SpeechDone -> "speech_done"
        VoiceLoopEvent.Stop -> "stopped"
        is VoiceLoopEvent.Fail -> if (before == VoiceLoopPhase.STARTING) "start_failed" else "failed"
    }

    /** Value-free diagnostics (phase and reason names only); never blocks the loop. */
    private fun sendLoopTrace(phase: VoiceLoopPhase, reason: String?) {
        if (_state.value.demo) return
        val at = System.currentTimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.sendVoiceLoopTraceBestEffort(phase.name.lowercase(), reason, at) }
        }
    }

    /** STARTING -> LISTENING only once recording is real; then ends the turn on silence or max length. */
    private suspend fun runLoopListening() {
        val started = withTimeoutOrNull(LOOP_START_TIMEOUT_MS) { _state.first { it.recording } }
        if (started == null) {
            dispatchVoiceLoop(VoiceLoopEvent.StartTimeout)
            return
        }
        dispatchVoiceLoop(VoiceLoopEvent.RecordingStarted)
        val detector = SpeechEndpointDetector(SystemClock.elapsedRealtime())
        while (_state.value.voiceLoop == VoiceLoopPhase.LISTENING && _state.value.recording) {
            delay(100)
            when (val decision = detector.update(_state.value.voiceLevel, SystemClock.elapsedRealtime())) {
                EndpointDecision.CONTINUE -> Unit
                else -> {
                    dispatchVoiceLoop(VoiceLoopEvent.EndOfSpeech(maxLength = decision == EndpointDecision.MAX_LENGTH))
                    return
                }
            }
        }
    }

    private fun stopVoiceLoopWork() {
        stopBargeInMonitor()
        speaker?.stop()
        if (_state.value.recording || _state.value.transcribing) cancelVoiceRequest(returnHome = false)
        loopTranscriptRequestId = null
    }

    /** Reads [script] from [sentence] on, then the rest of the reply. A reply already being read moves there and keeps the audio it has. */
    internal suspend fun loadChatVideo(threadId: String, imageId: String, target: java.io.File) =
        repository.loadChatVideo(threadId, imageId, target)

    internal suspend fun loadChatImage(threadId: String, imageId: String, thumbnail: Boolean) =
        repository.loadChatImage(threadId, imageId, thumbnail)

    internal fun readAloud(messageId: String, script: ReadAloudScript, sentence: Int) {
        val block = (readingBlocks.firstOrNull { it.messageId == messageId && it.script == script }
            // A reply read while written: its text keeps growing, so match it by message and stay within what is queued.
            ?: readingBlocks.firstOrNull { it.messageId == messageId && streamingReading?.messageId == messageId && sentence < it.script.size })
            ?.takeIf { _readAloudPlayback.value != null && _state.value.speakingMessageId != null }
        if (block != null) {
            if (sentence in script.sentences.indices) speaker?.seekReading(block.first + sentence)
        } else startReadAloud(messageId, script, sentence, quiet = false)
    }

    fun toggleReadAloudPause() {
        val current = _readAloudPlayback.value?.takeIf { it.messageId == _state.value.speakingMessageId } ?: return
        if (current.progress.paused) speaker?.resumeReading() else speaker?.pauseReading()
    }

    fun setPolishDictation(enabled: Boolean) {
        preferences.polishDictation = enabled
        _state.update { current -> current.copy(polishDictation = enabled) }
    }

    fun setShowReadAloudVolumeButtons(show: Boolean) {
        preferences.showReadAloudVolumeButtons = show
        _state.update { it.copy(showReadAloudVolumeButtons = show) }
    }

    fun setReadTurnUpdates(enabled: Boolean) {
        preferences.readTurnUpdates = enabled
        // Updates already in the chat are not read when the setting is switched on.
        turnUpdates.reset()
        _state.update { current -> current.copy(readTurnUpdates = enabled) }
        followTurnUpdates()
    }

    fun setReadRepliesAloud(enabled: Boolean) {
        preferences.readRepliesAloud = enabled
        if (!enabled) pendingAutoRead = null
        _state.update { current -> current.copy(readRepliesAloud = enabled) }
    }

    fun setWatchCaptureEnabled(enabled: Boolean) {
        preferences.watchCaptureEnabled = enabled
        _state.update { current -> current.copy(watchCaptureEnabled = enabled) }
    }

    fun setWatchCapturePrivacyMask(enabled: Boolean) {
        preferences.watchCapturePrivacyMask = enabled
        _state.update { current -> current.copy(watchCapturePrivacyMask = enabled) }
    }

    internal suspend fun submitPublicFeedback(
        note: String,
        screenLabel: String,
        privacyMasked: Boolean,
        media: CapturedWatchMedia?,
        beforePublish: () -> Unit = {},
    ): Result<io.github.sirbughunter.agenticwear.data.FeedbackSubmissionResult> {
        val model = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .map { it.orEmpty().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
        val publicTrackChannel = if (BuildConfig.PUBLIC_TRACK) "Beta" else BuildConfig.RELEASE_CHANNEL
        val metadata = io.github.sirbughunter.agenticwear.data.WatchFeedbackMetadata(
            appVersion = displayVersionLabel(BuildConfig.VERSION_NAME, publicTrackChannel, !BuildConfig.PUBLIC_TRACK),
            buildCode = BuildConfig.VERSION_CODE,
            releaseChannel = publicTrackChannel,
            watchModel = model,
            wearOsVersion = android.os.Build.VERSION.RELEASE.orEmpty(),
            sdkInt = android.os.Build.VERSION.SDK_INT,
            theme = if (AwTheme.light) "${AwTheme.theme.label} Light" else AwTheme.theme.label,
            amoled = AwTheme.amoled,
            textSize = TextSize.fromLabel(preferences.textSize).label,
            screen = screenLabel,
            privacyMasked = privacyMasked,
        )
        val seed = try {
            media?.captureId ?: kotlinx.coroutines.withContext(Dispatchers.IO) {
                FeedbackDraftStore(getApplication(), repository.pairingBinding).submissionSeed()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return Result.failure(error)
        }
        val submissionId = java.util.UUID.nameUUIDFromBytes((seed + "\u0000" + note.trim()).toByteArray(Charsets.UTF_8)).toString()
        return feedbackClient.submit(
            endpointUrl = BuildConfig.FEEDBACK_ENDPOINT_URL,
            note = note,
            metadata = metadata,
            attachmentFile = media?.file,
            attachmentMimeType = media?.mimeType,
            submissionId = submissionId,
            beforePublish = beforePublish,
        )
    }

    fun setWatchCaptureDotAngle(angleDeg: Float) {
        preferences.watchCaptureDotAngleDeg = angleDeg
        _state.update { current -> current.copy(watchCaptureDotAngleDeg = preferences.watchCaptureDotAngleDeg) }
    }

    fun setWatchCaptureDefaultThread(threadId: String?, title: String?) {
        preferences.watchCaptureDefaultThreadId = threadId
        preferences.watchCaptureDefaultThreadTitle = title
        _state.update { current ->
            current.copy(
                watchCaptureDefaultThreadId = preferences.watchCaptureDefaultThreadId,
                watchCaptureDefaultThreadTitle = preferences.watchCaptureDefaultThreadTitle,
            )
        }
    }

    internal fun prepareCaptureVoiceNote() {
        pendingAutoRead = null
        stopReadAloud()
        io.github.sirbughunter.agenticwear.live.DotVoicePreparation.cancel()
    }

    internal suspend fun uploadWatchCapture(
        media: CapturedWatchMedia,
        threadId: String?,
        screenLabel: String,
        noteText: String?,
        dictation: io.github.sirbughunter.agenticwear.data.DictationTraceLog.Entry?,
        followUpAction: FollowUpAction,
        t3Selection: io.github.sirbughunter.agenticwear.model.T3Choice?,
        bundle: CaptureBundle,
        beforeSendPart: (Boolean) -> Unit,
        onProgress: (Int, Int) -> Unit,
    ): Result<io.github.sirbughunter.agenticwear.data.WatchCaptureReplyResult> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching {
            val mediaBytes = media.file.readBytes()
            try {
                repository.uploadWatchCapture(
                    captureId = media.captureId,
                    bytes = mediaBytes,
                    mediaType = media.mimeType,
                    threadId = threadId,
                    screen = screenLabel,
                    textSize = TextSize.fromLabel(preferences.textSize).label,
                    width = media.width,
                    height = media.height,
                    durationMs = media.durationMs,
                    noteText = noteText?.trim()?.takeIf(String::isNotBlank),
                    dictation = dictation,
                    followUpAction = followUpAction,
                    beforeSendPart = beforeSendPart,
                    onProgress = onProgress,
                    t3Selection = t3Selection,
                    hold = bundle.hold,
                    attachmentIds = bundle.attachmentIds,
                ).also {
                    // The chat now runs on the chosen model: show its maker's mark before the bridge reports it.
                    val before = _state.value.sessions.firstOrNull { session -> session.id == threadId }?.t3
                    if (t3Selection != null && threadId != null && before != null) {
                        sentT3Switch = SentT3Switch(threadId, before.instanceId, before.model, t3Selection)
                        _state.update { state -> state.copy(sentT3Switch = sentT3Switch) }
                    }
                }
            } finally {
                mediaBytes.fill(0)
            }
        }
    }

    /** A watched reply is read once its full text has loaded; a stale or abandoned one is dropped. */
    private fun autoReadIfReady() {
        if (!updateForeground) return
        val arrival = pendingAutoRead ?: return
        if (!VoiceSessionService.captureReadAloud.allowsArrival(arrival.atMillis)) {
            pendingAutoRead = null
            return
        }
        val s = _state.value
        // A reply read while it was written is not read again; one whose text changed resumes where it changed.
        val streamed = readHistory.resumeAt(arrival.threadId, arrival.replyId)
        if (readHistory.contains(arrival.threadId, arrival.replyId) && streamed == null) { pendingAutoRead = null; return }
        when (val next = io.github.sirbughunter.agenticwear.notification.autoReadReply(
            arrival, s.chat, s.selectedThreadId, s.screen == WearScreen.CHAT, SystemClock.elapsedRealtime())) {
            io.github.sirbughunter.agenticwear.notification.AutoRead.Wait -> Unit
            io.github.sirbughunter.agenticwear.notification.AutoRead.Drop -> pendingAutoRead = null
            is io.github.sirbughunter.agenticwear.notification.AutoRead.Read -> {
                pendingAutoRead = null
                if (streamingReading?.messageId == next.message.id) return
                if (!readSilence.allows(arrival.threadId, next.message.turnId)) return
                val script = readAloudScriptOf(next.message)
                val from = readHistory.firstUnspoken(arrival.threadId, arrival.replyId, script.size) ?: return
                startReadAloud(next.message.id, script, from, quiet = true)
            }
        }
    }

    /** The chip swiped away: stop, and read nothing more of this turn on its own. */
    fun dismissReadAloud() {
        val s = _state.value
        s.chat?.let { chat ->
            readSilence.silence(chat.threadId, listOfNotNull(
                chat.messages.firstOrNull { it.id == s.speakingMessageId }?.turnId, chat.messages.lastOrNull()?.turnId))
        }
        pendingAutoRead = null
        stopReadAloud()
    }

    /** Ends the reading, for the chip's swipe or a reading left paused. Dismissing the sheet must not call this. */
    fun stopReadAloud() {
        // Stopped on purpose: the streamed reply is not resumed at the end of the turn.
        streamingReading = null
        growReading = null
        readingGeneration++
        speaker?.stop()
        _readAloudPlayback.value = null
        _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
    }

    fun setReadAloudSpeed(speed: Float) {
        val safe = normalizeReadAloudSpeed(speed)
        speaker?.setReadAloudSpeed(safe)
        if (_state.value.readAloudSpeed == safe) return
        preferences.readAloudSpeed = safe
        _state.update { it.copy(readAloudSpeed = safe) }
    }

    fun stopReadAloudPreview() {
        readAloudPreviewGeneration++
        if (!readAloudPreviewActive) return
        readAloudPreviewActive = false
        speaker?.stop()
    }

    fun setReadAloudVolume(volume: Float, preview: Boolean = false) {
        val safe = if (volume.isFinite()) volume.coerceIn(0f, 2f) else 1f
        speaker().streamVolume.useFineGain()
        if (preview) {
            preferences.readAloudVolume = safe
            readingGeneration++
            _state.update { it.copy(readAloudVolume = safe, speakingMessageId = null, readAloudStatus = null) }
            speaker?.setReadAloudVolume(safe)
        } else {
            // Apply live audio gain first so crown turns update loudness without waiting on storage or state emission.
            speaker?.setReadAloudVolume(safe)
            preferences.readAloudVolume = safe
            _state.update { it.copy(readAloudVolume = safe) }
        }
        val callActive = io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase in
            setOf("creating", "connecting", "live", "reconnecting")
        if (preview) {
            if (!callActive && speechAllowedNow()) {
                if (readAloudPreviewActive || safe == 0f) return
                val previewGen = ++readAloudPreviewGeneration
                readAloudPreviewActive = true
                speaker().speakReadAloudSample(
                    volume = safe,
                    done = { if (readAloudPreviewGeneration == previewGen) readAloudPreviewActive = false },
                    failed = { if (readAloudPreviewGeneration == previewGen) readAloudPreviewActive = false },
                )
            } else {
                stopReadAloudPreview()
            }
        }
    }

    /** [quiet] is an automatic reading: when speech is not possible now it is skipped without a notice. */
    private fun startReadAloud(messageId: String, script: ReadAloudScript, from: Int, quiet: Boolean, textComplete: Boolean = true,
        /** False reads only this message (an update during a turn), not the reply's later messages. */
        following: Boolean = true) {
        fun refuse(notice: String) { if (!quiet) _state.update { it.copy(sendNotice = notice) } }
        if (VoiceSessionService.captureReadAloud.recording || _state.value.voiceLoop != VoiceLoopPhase.IDLE ||
            _state.value.recording || _state.value.transcribing)
            return refuse("Finish the current voice session before reading aloud.")
        if (io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase in setOf("creating", "connecting", "live", "reconnecting"))
            return refuse("End the current call before reading aloud.")
        if (!speechAllowedNow()) return refuse("Read-aloud is muted by Do Not Disturb.")
        if (from !in script.sentences.indices) return
        // One reading runs through the reply's remaining blocks, so the audio of the next block is fetched while this one plays.
        // A reply still being written is read on its own; it grows through [growReading].
        val thread = _state.value.chat?.threadId ?: _state.value.selectedThreadId
        // Asking for a reading yourself brings automatic reading of that turn back.
        if (!quiet && thread != null) _state.value.chat?.messages?.firstOrNull { it.id == messageId }
            ?.let { readSilence.lift(thread, it.turnId) }
        // Going back while a reply is still being written: that reply is left out here and read as it grows afterwards.
        val growing = streamingReading?.messageId?.takeIf { it != messageId }
        if (growing != null) readHistory.forget(thread, growing)
        val candidates = if (textComplete && following) readAloudBlocks(_state.value.chat?.messages.orEmpty(), messageId, script)
            .takeWhile { it.messageId != growing }
            else listOf(ReadAloudBlock(messageId, script, 0))
        var blocks = readHistory.claim(thread, candidates, manual = !quiet)
        if (blocks.isEmpty()) return
        readAloudPreviewGeneration++
        readAloudPreviewActive = false
        val generation = ++readingGeneration
        val ids = blocks.mapTo(HashSet()) { it.messageId }
        growReading = null
        if (!textComplete) growReading = { grown ->
            blocks = listOf(ReadAloudBlock(messageId, grown, 0))
            readingBlocks = blocks
            _readAloudPlayback.value?.takeIf { it.messageId == messageId }?.let { _readAloudPlayback.value = it.copy(script = grown) }
        }
        fun reading(): Boolean = readingGeneration == generation && _state.value.speakingMessageId in ids
        readingBlocks = blocks
        _readAloudPlayback.value = ReadAloudPlayback(messageId, script,
            ReadAloudProgress(from, 0L, waiting = true, paused = false, durationsMs = emptyList()))
        _state.update { it.copy(speakingMessageId = messageId, readAloudStatus = "Preparing voice on Mac…") }
        speaker().readReply(blocks.flatMap { it.script.texts }, from,
            done = {
                if (reading()) {
                    _readAloudPlayback.value = null
                    _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
                    // Blocks that arrived, or finished loading, while this was read belong to the same reply.
                    val last = blocks.last()
                    if (following && _state.value.chat?.threadId == thread) readAloudBlocks(_state.value.chat?.messages.orEmpty(), last.messageId, last.script).drop(1)
                        .firstOrNull { !readHistory.contains(thread, it.messageId) }
                        ?.let { startReadAloud(it.messageId, it.script, 0, quiet = true) }
                }
            },
            failed = { interrupted ->
                if (reading()) {
                    _readAloudPlayback.value = null
                    _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
                    // A call, another sound or a voice session took the speaker: the reading just stops, it did not fail.
                    if (!interrupted) showError(READ_ALOUD_STOPPED)
                }
            },
            status = { label -> if (readingGeneration == generation) _state.update { s ->
                if (s.speakingMessageId in ids) s.copy(readAloudStatus = label) else s
            } },
            progress = { now -> if (reading() && _readAloudPlayback.value != null) {
                if (!now.waiting) forgetReadAloudError()
                // The text, pill and sheet show the block being read; the reading itself counts sentences across blocks.
                val block = blocks.blockAt(now.sentence)
                _readAloudPlayback.value = ReadAloudPlayback(block.messageId, block.script, block.progressOf(now))
                if (_state.value.speakingMessageId != block.messageId) _state.update { it.copy(speakingMessageId = block.messageId) }
            } },
            speed = _state.value.readAloudSpeed, volume = _state.value.readAloudVolume,
            canContinue = {
                reading() &&
                    _state.value.voiceLoop == VoiceLoopPhase.IDLE && !_state.value.recording &&
                    !_state.value.transcribing && speechAllowedNow()
            },
            textComplete = textComplete)
    }

    /** "Read updates during a turn": reads each message a T3 agent finishes mid-turn, one at a time, in order. */
    private fun followTurnUpdates() {
        val s = _state.value
        val chat = s.chat ?: return
        if (!preferences.readRepliesAloud || !preferences.readTurnUpdates) return
        val visible = updateForeground && s.screen == WearScreen.CHAT && s.selectedThreadId == chat.threadId
        val canRead = s.speakingMessageId == null && _readAloudPlayback.value == null
        val next = turnUpdates.next(chat, visible, canRead) { readHistory.contains(chat.threadId, it) } ?: return
        if (!readSilence.allows(chat.threadId, next.turnId)) return
        startReadAloud(next.id, readAloudScriptOf(next), 0, quiet = true, following = false)
    }

    private fun streamedScript(message: io.github.sirbughunter.agenticwear.model.ChatMessage, count: Int): ReadAloudScript =
        readAloudScriptOf(message).let { ReadAloudScript(it.sentences.take(count)) }

    /** Starts reading the answer of the open chat while it is written, then hands the voice each new sentence. */
    private fun followStreamingReply() {
        val s = _state.value
        val current = streamingReading
        if (current != null) {
            // The reading ended on its own (a call took the speaker, or no new text for minutes): like any interrupted
            // reading, it is not picked up again at the end of the turn.
            if (current.generation != readingGeneration || _state.value.speakingMessageId == null) {
                streamingReading = null; growReading = null
                return
            }
            val chat = s.chat?.takeIf { it.threadId == current.threadId }
            val message = chat?.messages?.firstOrNull { it.id == current.messageId }
            if (chat != null && s.selectedThreadId == current.threadId && s.screen == WearScreen.CHAT &&
                (chat.historyLoading || (chat.partial && message == null))) return
            if (chat == null || message == null || s.selectedThreadId != current.threadId || s.screen != WearScreen.CHAT ||
                !preferences.readRepliesAloud) {
                // You left the chat: what is queued is finished, nothing more is added.
                speaker?.sealReading()
                streamingReading = null; growReading = null
                return
            }
            val finished = io.github.sirbughunter.agenticwear.notification.liveAnswerFinished(chat, message)
            when (val step = io.github.sirbughunter.agenticwear.notification.planStreamingRead(
                current.sent, readAloudScriptOf(message).texts, finished)) {
                io.github.sirbughunter.agenticwear.notification.StreamStep.Wait -> Unit
                is io.github.sirbughunter.agenticwear.notification.StreamStep.Append -> {
                    val sent = current.sent + step.more
                    if (step.more.isNotEmpty()) {
                        speaker?.appendToReading(step.more)
                    }
                    if (step.more.isNotEmpty() || step.complete) {
                        growReading?.invoke(streamedScript(message, sent.size))
                    }
                    if (step.complete) {
                        speaker?.sealReading()
                        streamingReading = null
                        growReading = null
                    } else streamingReading = current.copy(sent = sent)
                }
                is io.github.sirbughunter.agenticwear.notification.StreamStep.Rewritten -> {
                    // What was already read changed: stop now and read the final text from there when the turn ends.
                    streamingReading = null
                    growReading = null
                    readingGeneration++
                    speaker?.stop()
                    _readAloudPlayback.value = null
                    _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
                    readHistory.rewritten(current.threadId, current.messageId, step.from)
                }
            }
            return
        }
        if (!updateForeground || !preferences.readRepliesAloud || s.speakingMessageId != null || _readAloudPlayback.value != null) return
        val chat = s.chat ?: return
        val message = io.github.sirbughunter.agenticwear.notification.liveAnswerToRead(
            chat, s.selectedThreadId, s.screen == WearScreen.CHAT) ?: return
        if (readHistory.contains(chat.threadId, message.id) || !readSilence.allows(chat.threadId, message.turnId)) return
        val first = io.github.sirbughunter.agenticwear.notification.planStreamingRead(
            emptyList(), readAloudScriptOf(message).texts, io.github.sirbughunter.agenticwear.notification.liveAnswerFinished(chat, message))
        if (first !is io.github.sirbughunter.agenticwear.notification.StreamStep.Append || first.more.isEmpty()) return
        // A fully written answer in a still-working turn is read the normal way.
        startReadAloud(message.id, streamedScript(message, first.more.size), 0, quiet = true, textComplete = first.complete)
        if (_state.value.speakingMessageId != message.id) return
        if (!first.complete) streamingReading = StreamingReading(chat.threadId, message.id, readingGeneration, first.more)
    }

    fun setCloudModel(threadId: String?, model: String) =
        _state.update { it.withCloudChoice(threadId, model = model).also { next -> preferences.cloudSelectionChoice = next.cloudChoice } }

    fun setCloudEffort(threadId: String?, index: Int) =
        _state.update { it.withCloudChoice(threadId, effort = index).also { next -> preferences.cloudSelectionChoice = next.cloudChoice } }

    fun useBrowserSettings() {
        _state.update { current -> current.withBrowserSettings().also { next ->
            preferences.cloudSelectionChoice = next.cloudChoice
            preferences.speedChoices = next.speedChoices
        } }
    }

    /** Existing local chat: the effort chosen for THIS message only (null keeps the chat's own). New chat: the Watch default. */
    fun setReasoningEffort(effort: String?) {
        val target = localChatTarget()
        if (target != null) {
            val normalized = effort?.let(ReasoningEffortPolicy::normalize)
            val chosenModel = _state.value.transcript?.chosenModel
            val offered = ReasoningEffortPolicy.options(_state.value.models.firstOrNull { it.model == chosenModel })
            if (normalized == null || normalized in offered) updateDraftChoice { it.copy(chosenEffort = normalized) }
            return
        }
        if (effort == null) return // the default for new chats always has an effort
        val modelOption = _state.value.models.firstOrNull { it.model == _state.value.selectedModel }
        val normalized = ReasoningEffortPolicy.normalize(effort)
        if (normalized in ReasoningEffortPolicy.options(modelOption)) {
            preferences.reasoningEffort = normalized
            _state.update { current -> current.copy(reasoningEffort = normalized) }
        }
    }

    fun beginPushToTalk() = beginPushToTalk(fromLoop = false)

    /** The voice loop ignores the shared [WearUiState.pending] busy flag; only real recording/transcribing blocks it. */
    private fun beginPushToTalk(fromLoop: Boolean) {
        if (_state.value.recording) return
        if (fromLoop) {
            if (_state.value.transcribing) return
        } else if (_state.value.pending) return
        if (io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase in setOf("creating", "connecting", "live", "reconnecting")) {
            _state.update { it.copy(error = "End live voice before starting dictation. Your draft is retained.") }
            return
        }
        speaker?.stop()
        _readAloudPlayback.value = null
        _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
        io.github.sirbughunter.agenticwear.live.DotVoicePreparation.cancel()
        cancelTranscriptionTimerJob()
        repository.clearRetryRecording()
        if (_state.value.transcriptionEngine.usesBridge) {
            runCatching {
                VoiceSessionService.begin(
                    context = getApplication(),
                    threadId = _state.value.selectedSession?.id,
                    notifyAfterMillis = foregroundStartedAtMillis,
                    polish = !fromLoop,
                )
            }
                .onSuccess {
                    _state.update { current ->
                        current.copy(
                            recording = true,
                            transcribing = false,
                            transcriptionElapsedMillis = null,
                            voiceLevel = 0f,
                            voiceMeter = 0f,
                            error = null,
                        )
                    }
                }
                .onFailure(::showError)
        } else {
            val attemptGeneration = ++voiceAttemptGeneration
            deviceSpeech?.destroy()
            val controller = DeviceSpeechController(
                getApplication(),
                onResult = { text ->
                    if (attemptGeneration == voiceAttemptGeneration) {
                        acceptDeviceTranscript(text)
                    }
                },
                onFailure = { message ->
                    if (attemptGeneration == voiceAttemptGeneration) showError(message)
                },
                onVoiceLevel = { level ->
                    if (attemptGeneration == voiceAttemptGeneration) updateVoiceLevel(level)
                },
            ).also { deviceSpeech = it }
            runCatching { controller.start() }
                .onSuccess {
                    _state.update { current ->
                        current.copy(
                            recording = true,
                            transcribing = false,
                            transcriptionElapsedMillis = null,
                            voiceLevel = 0f,
                            voiceMeter = 0f,
                            error = null,
                        )
                    }
                    startRecordingTimeout()
                }
                .onFailure(::showError)
        }
    }

    fun endPushToTalk() = finishPushToTalk(measureLatency = true)

    private fun finishPushToTalk(measureLatency: Boolean) {
        if (!_state.value.recording) return
        if (measureLatency) startTranscriptionTimer()
        _state.update { it.copy(recording = false, voiceLevel = 0f, voiceMeter = 0f) }
        if (_state.value.transcriptionEngine.usesBridge) {
            _state.update { it.copy(pending = true, transcribing = true) }
            VoiceSessionService.finish(getApplication(), transcriptionStartedAtElapsedRealtime ?: SystemClock.elapsedRealtime())
        } else {
            _state.update { it.copy(pending = true, transcribing = true) }
            deviceSpeech?.stop()
        }
    }

    fun cancelRecording() {
        if (!_state.value.recording && VoiceSessionService.sessionState.value.phase != VoiceSessionPhase.RECORDING) return
        cancelVoiceRequest(returnHome = false)
    }

    fun cancelVoiceRequest() = cancelVoiceRequest(returnHome = true)

    private fun cancelVoiceRequest(returnHome: Boolean) {
        val current = _state.value
        val voiceSession = VoiceSessionService.sessionState.value
        val active = current.recording || current.transcribing ||
            voiceSession.phase == VoiceSessionPhase.RECORDING ||
            voiceSession.phase == VoiceSessionPhase.TRANSCRIBING
        if (!active) return
        if (current.demo) {
            cancelTranscriptionTimerJob()
            _state.update {
                it.copy(
                    pending = false,
                    recording = false,
                    transcribing = false,
                    transcriptionElapsedMillis = null,
                    voiceLevel = 0f,
                    voiceMeter = 0f,
                    error = null,
                )
            }
            return
        }
        voiceAttemptGeneration += 1
        stopVoiceMonitoring()
        cancelTranscriptionTimerJob()
        repository.cancelTranscription(retryTranscriptionRequestId ?: voiceSession.transcriptionRequestId)
        retryTranscriptionJob?.cancel()
        retryTranscriptionJob = null
        retryTranscriptionRequestId = null
        if (_state.value.transcriptionEngine.usesBridge) {
            VoiceSessionService.cancel(getApplication())
        } else {
            deviceSpeech?.cancel()
        }
        val restoredTranscript = preferences.transcript
        _state.update {
            it.copy(
                screen = when {
                    restoredTranscript != null -> WearScreen.TRANSCRIPT
                    returnHome -> WearScreen.HOME
                    else -> it.screen
                },
                transcript = restoredTranscript,
                pending = false,
                recording = false,
                transcribing = false,
                transcriptionElapsedMillis = null,
                voiceLevel = 0f,
                voiceMeter = 0f,
                error = null,
            )
        }
    }

    fun onActivityStopped(preserveMedia: Boolean = false) {
        updateForeground = false
        pendingAutoRead = null
        turnUpdates.reset()
        listForeground.value = false
        chatPolling.background()
        if (preserveMedia) return
        io.github.sirbughunter.agenticwear.live.DotVoicePreparation.backgrounded()
        stopVoiceLoop()
        readAloudPreviewGeneration++
        readAloudPreviewActive = false
        speaker?.stop()
        _readAloudPlayback.value = null
        _state.update { it.copy(speakingMessageId = null, readAloudStatus = null) }
        if (shouldCancelRecordingWhenActivityStops(_state.value.transcriptionEngine)) cancelRecording()
    }

    fun updateTranscript(text: String) {
        val transcript = _state.value.transcript ?: return
        if (!draftActionAllowed(_state.value.pending, _state.value.recording, _state.value.transcribing)) return
        val updated = transcript.editedDraft(text)
        preferences.transcript = updated
        _state.update { it.copy(transcript = updated) }
    }

    fun undoTranscript() {
        val transcript = _state.value.transcript ?: return
        if (!draftActionAllowed(_state.value.pending, _state.value.recording, _state.value.transcribing)) return
        if (transcript.undoText == null) return
        val updated = transcript.undoDraft()
        preferences.transcript = updated
        _state.update { it.copy(transcript = updated) }
    }

    fun cancelPreparedEdit() {
        val base = preferences.revisionBase ?: return
        preferences.transcript = base
        preferences.revisionBase = null
        preferences.pending = false
        _state.update { it.copy(transcript = base, screen = WearScreen.TRANSCRIPT, pending = false) }
    }

    fun restoreOriginal() { _state.value.transcript?.rawText?.let(::updateTranscript) }

    fun setFastMode(value: Boolean?) {
        val current = _state.value
        if (current.pending || current.cloudSelectionRefreshing || current.recording || current.transcribing || pendingQuestionForDraft(current) != null) return
        val key = speedChoiceKey(current)
        val next = current.speedChoices.toMutableMap().apply { if (value == null) remove(key) else put(key, value) }
        preferences.speedChoices = next
        _state.update { it.copy(speedChoices = next) }
    }

    fun submitTranscript(followUpAction: FollowUpAction = FollowUpAction.DEFAULT) {
        submitTranscriptInternal(followUpAction, null)
    }

    internal fun submitSavedDraftAfterConfirmation(confirmation: SavedDraftSendConfirmation) {
        val current = _state.value
        if (!savedDraftConfirmationMatches(current, confirmation)) {
            showError("The draft, chat or settings changed. Review them before sending; your draft is kept.")
            return
        }
        submitTranscriptInternal(confirmation.action, SavedDraftSendIdentity(
            confirmation.transcript.savedBrowserDraftId, confirmation.transcript.requestId, confirmation.originalRequestId))
    }

    private fun submitTranscriptInternal(followUpAction: FollowUpAction, savedIdentity: SavedDraftSendIdentity?) {
        val transcript = _state.value.transcript ?: return
        val current = _state.value
        if (current.pending || current.cloudSelectionRefreshing || current.recording || current.transcribing || transcript.editChoices.isNotEmpty() || transcript.text.isBlank()) return
        if (draftNeedsDeliveryConfirmation(current) && (savedIdentity == null ||
                savedIdentity.archiveId != transcript.savedBrowserDraftId || savedIdentity.reviewId != transcript.requestId ||
                savedIdentity.originalRequestId != unconfirmedDraftAttempt(current)?.requestId)) {
            showError("Review the saved message and confirm before sending a new copy.")
            return
        }
        if (savedIdentity != null && (!draftNeedsDeliveryConfirmation(current) || pendingQuestionForDraft(current) != null)) {
            showError("This saved message no longer matches its original chat. Your draft is kept.")
            return
        }
        val question = pendingQuestionForDraft(current)
            ?.let { QuestionAnswer(it.threadId, it.questionItemId, it.questionIndex, it.question, transcript.text.trim()) }
        if (question != null) {
            submitQuestionAnswer(question, transcript.requestId)
            return
        }
        val draftText = transcript.text
        val targetThreadId = threadIdForDraftSubmission(current)
        val targetSource = current.sessions.firstOrNull { it.id == targetThreadId }?.source
        val cloudInfo = current.cloudInfoFor(targetThreadId)
        val picker = io.github.sirbughunter.agenticwear.model.modelPickerFor(targetSource, cloudInfo)
        val t3Choice = t3ChoiceForDraft(current)
        if (t3Choice != null && current.t3Catalog?.providers?.any { provider ->
                provider.instanceId == t3Choice.instanceId && provider.models.any { it.model == t3Choice.model } } != true) {
            showError("That T3 model is no longer offered. Pick another model or use Codex. Your draft is kept.")
            return
        }
        val modelChoiceApplies = picker == io.github.sirbughunter.agenticwear.model.ModelPicker.MAC && t3Choice == null
        val cloudSend = current.cloudChoice?.takeIf { it.threadId == targetThreadId }
        val selectionProblem = if (cloudSend != null && picker != io.github.sirbughunter.agenticwear.model.ModelPicker.CLOUD)
            "This target no longer exposes the requested browser picker. Your draft and settings are kept."
        else io.github.sirbughunter.agenticwear.model.cloudSelectionReviewProblem(cloudInfo, cloudSend, targetThreadId)
        if (selectionProblem != null) { showError(selectionProblem); return }
        // A local chat keeps its own model and effort unless one was chosen for this chat; a new chat starts from the Watch defaults.
        val localSelection = if (modelChoiceApplies) localSelectionFor(current, targetThreadId) else null
        if (localSelection != null && localSelectionProblem(current.models, localSelection)) {
            showError("The requested model or reasoning effort is not advertised for this target. Your draft and settings are kept.")
            return
        }
        if (localSelection != null && keepCannotBeSent(current, localSelection, targetThreadId)) {
            showError("This Mac companion cannot keep a chat's own settings yet. Update it, or refresh the chat list if you just did. Your draft is kept.")
            return
        }
        if (targetThreadId != null) {
            preferences.selectedThreadId = targetThreadId
        }
        fun markSending() {
            _state.update { it.copy(screen = WearScreen.CHAT, selectedThreadId = targetThreadId, pending = true, cloudSelectionRefreshing = false, error = null, sendNotice = null,
                sendingDraft = SubmittedTurn(transcript.requestId, targetThreadId, draftText, System.currentTimeMillis())) }
            if (targetThreadId != null) startChatStream(targetThreadId)
        }
        // Native/local sends retain their synchronous pending claim and existing flow.
        if (cloudSend == null) markSending()
        else _state.update { it.copy(cloudSelectionRefreshing = true, error = null) }
        launchTask(showPending = false) {
            try {
                val verifiedCloudSend = try {
                    if (cloudSend == null) null else {
                        stopChatStream(sendUnwatch = false)
                        io.github.sirbughunter.agenticwear.model.prepareCloudSelection(cloudInfo, cloudSend, requireNotNull(targetThreadId)) { exactThreadId ->
                            val snapshot = repository.watchChat(exactThreadId, refreshPicker = true)
                            check(snapshot?.threadId == exactThreadId && !snapshot.historyLoading) {
                                "Couldn't refresh this chat's picker. Your draft and settings are kept."
                            }
                            snapshot.cloud
                        }.also { verified ->
                            val latest = _state.value
                            check(latest.transcript == transcript && threadIdForDraftSubmission(latest) == targetThreadId && latest.cloudChoice == cloudSend && requestedFastMode(latest) == requestedFastMode(current) &&
                                latest.sessions.firstOrNull { it.id == targetThreadId }?.source == "cloud") {
                                "The draft or target changed while refreshing settings. Review it before sending; your draft is kept."
                            }
                            preferences.cloudSelectionChoice = verified
                            _state.update { it.copy(cloudChoice = verified) }
                        }
                    }
                } catch (error: Throwable) {
                    _state.update { it.copy(cloudSelectionRefreshing = false) }
                    throw error
                }
                if (cloudSend != null) markSending()
                val sendGeneration = chatOpenGeneration
                // Each send replaces the remembered switch: a message without one must not keep an older switch alive.
                sentT3Switch = if (t3Choice == null || targetThreadId == null) null else current.sessions.firstOrNull { it.id == targetThreadId }?.t3
                    ?.let { SentT3Switch(targetThreadId, it.instanceId, it.model, t3Choice) }
                _state.update { it.copy(sentT3Switch = sentT3Switch) }
                val threadId = try { repository.submitTurn(
                    threadId = targetThreadId,
                    text = draftText,
                    model = localSelection?.model,
                    effort = t3Choice?.effort ?: if (localSelection != null) localSelection.effort else ReasoningEffortPolicy.DEFAULT,
                    followUpAction = followUpAction,
                    cloudSelection = verifiedCloudSend,
                    savedDraftIdentity = savedIdentity,
                    fastMode = requestedFastMode(current),
                    t3Selection = t3Choice,
                    onPrepared = { deliveryId -> _state.update { preparedChatSend(it, transcript.requestId, deliveryId, preferences.submittedTurns) } },
                ) } catch (error: Throwable) {
                    // The switch did not go out, so the chat keeps its model and its own mark.
                    sentT3Switch = null
                    _state.update { it.copy(sentT3Switch = null) }
                    if (error !is CancellationException && settleUnconfirmedSend(transcript, targetThreadId)) return@launchTask
                    throw error
                }
                _state.update { finishForegroundSubmission(it, targetThreadId, threadId, preferences.pending) }
                if (!shouldFollowSubmittedChat(_state.value, sendGeneration, chatOpenGeneration, targetThreadId, threadId, transcript)) return@launchTask
                preferences.selectedThreadId = threadId
                preferences.submitDraftAsNewSession = false
                reload(WearScreen.CHAT)
                startChatStream(threadId)
                repository.watchChat(threadId)
                if (shouldFollowSubmittedChat(_state.value, sendGeneration, chatOpenGeneration, threadId, threadId, transcript)) reload(WearScreen.CHAT)
            } finally {
                _state.update { clearProvisionalDraft(it, transcript.requestId) }
            }
        }
    }

    /**
     * A send that ended unconfirmed is a message, not a draft: the chat shows it as "Delivery unconfirmed" with Check status
     * and Review draft. So the chat stays open and the untouched draft leaves the editor instead of reopening there with the
     * same text (which could then be saved as a second copy). Returns false, keeping the usual error, for anything else.
     */
    private fun settleUnconfirmedSend(sent: Transcript, threadId: String?): Boolean {
        val unconfirmed = preferences.submittedTurns.any { it.threadId == threadId &&
            it.phase == SubmissionPhase.UNCERTAIN && it.text.trim() == sent.text.trim() }
        // The repository usually released the draft already, when the unconfirmed result arrived.
        if (!unconfirmed || (preferences.transcript != null && preferences.transcript != sent) || preferences.pending) return false
        if (preferences.transcript == sent) preferences.transcript = null
        preferences.lastError = null
        if (_state.value.selectedThreadId == threadId) reload(WearScreen.CHAT) else reload()
        return true
    }

    /** A suggested option is an explicit answer; submit it directly through the guarded delivery path. */
    fun answerQuestion(message: ChatMessage, answer: String) {
        val question = questionChoiceForSend(_state.value, message, answer) ?: return
        submitQuestionAnswer(question, UUID.randomUUID().toString())
    }

    /** "Reply" on a question (button or notification): free-text answer through the usual reply input. */
    fun replyToQuestion(reply: PendingQuestionReply) {
        val needsChat = _state.value.chat?.threadId != reply.threadId
        preferences.selectedThreadId = reply.threadId
        _state.update { it.copy(screen = WearScreen.REPLY, selectedThreadId = reply.threadId, pendingQuestionReply = reply, error = null) }
        if (needsChat) {
            // Load the chat behind the reply input so Back lands on real content.
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { repository.watchChat(reply.threadId) }
                reload()
            }
        }
    }

    fun replyToQuestionFromChat(message: ChatMessage) {
        val threadId = _state.value.chat?.threadId ?: _state.value.selectedThreadId ?: return
        message.pendingQuestionReply(threadId)?.let(::replyToQuestion)
    }

    private fun submitQuestionAnswer(question: QuestionAnswer, requestId: String) {
        val threadId = question.threadId
        AgentNotifier.cancel(getApplication(), questionEventId(threadId, question.questionItemId))
        stopChatStream(sendUnwatch = false)
        _state.update { beginQuestionAnswer(it, question, requestId, System.currentTimeMillis()) }
        if (preferences.transcript?.requestId == requestId) {
            preferences.transcript = null
            preferences.revisionBase = null
        }
        startChatStream(threadId)
        launchTask(showPending = false) {
            try {
                repository.submitQuestionAnswer(question) { deliveryId ->
                    _state.update { preparedChatSend(it, requestId, deliveryId, preferences.submittedTurns) }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                _state.update { it.copy(answeredQuestionItems = it.answeredQuestionItems - question.questionItemId) }
                throw error
            }
            reload(WearScreen.CHAT)
            startChatStream(threadId)
            repository.watchChat(threadId)
            reload(WearScreen.CHAT)
        }
    }

    fun reviseTranscript(): Boolean {
        if (!draftActionAllowed(_state.value.pending, _state.value.recording, _state.value.transcribing) || preferences.revisionBase != null) return false
        val transcript = _state.value.transcript ?: return false
        if (!_state.value.transcriptionEngine.usesBridge) {
            discardTranscript()
            return true
        }
        stopVoiceMonitoring()
        cancelTranscriptionTimerJob()
        preferences.revisionBase = transcript
        preferences.transcript = null
        preferences.pending = false
        preferences.lastError = null
        // The draft stays on screen while the dictation screen fades in over it (Home used to flash through the fade).
        _state.update { current -> resetForNewTranscription(current).copy(screen = current.screen, transcript = current.transcript) }
        return true
    }

    fun discardTranscript() {
        retryTranscriptionJob?.cancel()
        retryTranscriptionJob = null
        retryTranscriptionRequestId = null
        repository.cancelTranscription()
        repository.clearRetryRecording()
        val returnToChat = _state.value.replyingFromChat
        val threadId = _state.value.transcript?.threadId
        stopVoiceMonitoring()
        cancelTranscriptionTimerJob()
        recordingTimeoutJob?.cancel()
        VoiceSessionService.cancel(getApplication())
        deviceSpeech?.cancel()
        preferences.transcript = null
        preferences.revisionBase = null
        preferences.submitDraftAsNewSession = false
        preferences.pending = false
        preferences.lastError = null
        _state.update { current ->
            resetForNewTranscription(current).copy(
                screen = if (returnToChat) WearScreen.CHAT else WearScreen.HOME,
                replyingFromChat = false,
                pendingQuestionReply = null,
            )
        }
        if (returnToChat && threadId != null) startChatStream(threadId)
    }

    /** A saved review asks before replacing the saved draft with its edits. */
    fun leaveDraftReview() { requestDraftReviewLeave(preserveOrdinaryDraft = false) }

    /** A swipe is never a destructive discard: persist the exact draft before leaving. */
    fun leaveDraftBySwipe(): Boolean = requestDraftReviewLeave(preserveOrdinaryDraft = true)

    private fun requestDraftReviewLeave(preserveOrdinaryDraft: Boolean, openChatAfterLeave: String? = null): Boolean {
        val current = _state.value
        val draft = current.transcript
        val savedReview = try { draft != null && (draft.savedBrowserDraftId != null || preferences.hasReviewBaseline(draft.requestId)) }
        catch (_: Exception) {
            showDraftReviewError("Couldn't safely check this saved draft. It is still open.")
            return false
        }
        // Opening a chat must resolve the editor before changing its selected recipient.
        if (draft != null && (savedReview || draft.text.isNotBlank() || openChatAfterLeave != null)) {
            if (!canSwitchReviewDraft(current)) {
                showDraftReviewError(if (savedReview) draftReviewBlockedMessage(current)
                    else "Wait for the current action to finish before leaving this draft.")
                return false
            }
            _state.update { it.copy(draftLeaveConfirmation = DraftLeaveConfirmation(draft, !savedReview, openChatAfterLeave)) }
            return false
        }
        return finishDraftReview(preserveOrdinaryDraft)
    }

    fun cancelDraftLeaveConfirmation() { _state.update { it.copy(draftLeaveConfirmation = null) } }

    fun resolveDraftLeaveConfirmation(keep: Boolean) {
        val current = _state.value
        val decision = current.draftLeaveConfirmation ?: return
        val expected = decision.draft
        if (current.screen != WearScreen.TRANSCRIPT || current.transcript != expected || !canSwitchReviewDraft(current)) {
            _state.update { it.copy(draftLeaveConfirmation = null) }
            return showDraftReviewError("The draft changed or is busy. Your draft is still open.")
        }
        if (keep) {
            cancelDraftLeaveConfirmation()
            if (!finishDraftReview(preserveOrdinaryDraft = true)) return
        } else if (decision.isNew) {
            cancelDraftLeaveConfirmation()
            discardTranscript()
        } else {
            val originalAvailable = current.chat?.let { chat -> chat.threadId == expected.threadId &&
                chat.savedBrowserDrafts.orEmpty().any { it.id == expected.savedBrowserDraftId } } == true
            try { preferences.discardSavedReview(expected, originalAvailable, dismissLinkedArchive = !current.submitDraftAsNewSession) }
            catch (_: Exception) {
                cancelDraftLeaveConfirmation()
                return showDraftReviewError("Couldn't safely remove this saved draft. Your review is still open.")
            }
            preferences.lastError = null
            val parked = preferences.parkedLocalDrafts()
            val dismissed = preferences.dismissedBrowserDrafts()
            val destination = draftSwipeDestination(current)
            _state.update { it.copy(screen = destination, transcript = null, parkedLocalDrafts = parked, dismissedBrowserDrafts = dismissed,
                draftLeaveConfirmation = null, submitDraftAsNewSession = false, replyingFromChat = false, error = null) }
            if (destination == WearScreen.CHAT) current.selectedThreadId?.let(::startChatStream)
        }
        decision.openChatAfterLeave?.let(::openSession)
    }

    private fun finishDraftReview(preserveOrdinaryDraft: Boolean): Boolean {
        val current = _state.value
        val draft = current.transcript
        if (draft == null || (!preserveOrdinaryDraft && draft.savedBrowserDraftId == null && current.parkedLocalDrafts.isEmpty())) {
            discardTranscript()
            return true
        }
        if (!canSwitchReviewDraft(current)) {
            showDraftReviewError("Wait for the current action to finish before leaving this draft.")
            return false
        }
        try { preferences.parkCurrentLocalDraft(draft) }
        catch (_: Exception) {
            showDraftReviewError("Couldn't safely save this draft. It is still open.")
            return false
        }
        preferences.lastError = null
        val parked = preferences.parkedLocalDrafts()
        val destination = if (preserveOrdinaryDraft) draftSwipeDestination(current) else WearScreen.CHAT
        _state.update { it.copy(screen = destination, transcript = null, parkedLocalDrafts = parked, draftLeaveConfirmation = null,
            submitDraftAsNewSession = false, replyingFromChat = false, error = null) }
        if (destination == WearScreen.CHAT) current.selectedThreadId?.let(::startChatStream)
        return true
    }

    /** Replay audio only; never opens the microphone or sends a Codex prompt. */
    fun retryTranscript() {
        val current = _state.value
        val draft = current.transcript ?: return
        if (!draftActionAllowed(current.pending, current.recording, current.transcribing) ||
            !current.transcriptionEngine.usesBridge) return
        if (!repository.canRetryTranscript(draft.requestId)) {
            _state.update { it.copy(canRetryTranscript = false, error = "Record once to enable Retry. Recordings expire after 30 minutes or an app restart.") }
            return
        }
        val requestId = UUID.randomUUID().toString()
        retryTranscriptionRequestId = requestId
        val startedAt = SystemClock.elapsedRealtime()
        startTranscriptionTimer(startedAt)
        preferences.revisionBase = draft
        preferences.transcript = null
        io.github.sirbughunter.agenticwear.voice.VoiceLatency.start(startedAt)
        io.github.sirbughunter.agenticwear.voice.VoiceLatency.duration("retry_start", startedAt)
        _state.update { it.copy(screen = WearScreen.HOME, transcript = null, pending = true, transcribing = true, error = null) }
        retryTranscriptionJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.retryTranscript(draft, requestId, foregroundStartedAtMillis)
                reload()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                // Even failures before upload preserve the editable review.
                if (retryTranscriptionRequestId == requestId) {
                    preferences.transcript = draft
                    preferences.revisionBase = null
                    preferences.pending = false
                    preferences.lastError = error.message
                    reload(WearScreen.TRANSCRIPT)
                }
            } finally {
                if (retryTranscriptionRequestId == requestId) {
                    retryTranscriptionRequestId = null
                    retryTranscriptionJob = null
                }
            }
        }
    }

    /** Clears the chat notice (auto after 8 s, or on tap); never sends anything. */
    fun dismissSendNotice() {
        preferences.lastSendNotice = null
        _state.update { if (it.sendNotice == null) it else it.copy(sendNotice = null) }
    }

    /** Removes only the local echo of a failed/uncertain send; never sends anything. */
    fun dismissSubmission(requestId: String) {
        preferences.dismissSubmittedTurn(requestId)
        _state.update {
            it.copy(
                submittedTurns = preferences.submittedTurns,
                canCheckTurnConfirmation = preferences.pendingTurnRequestId != null && preferences.pendingTurnEnvelope != null,
                pendingTurnThreadId = if (preferences.pendingTurnRequestId == null) null else it.pendingTurnThreadId,
                pending = preferences.pending,
                error = preferences.lastError,
            )
        }
    }

    fun retryChat() {
        val original = _state.value
        val saved = preferences.savedTurnDeliveries().filter { it.threadId == original.selectedThreadId }
        val activeId = preferences.pendingTurnRequestId
        val latestUncertainId = original.submittedTurns.lastOrNull {
            it.threadId == original.selectedThreadId && it.phase == SubmissionPhase.UNCERTAIN
        }?.requestId
        val delivery = saved.firstOrNull { it.requestId == latestUncertainId }
            ?: saved.firstOrNull { it.requestId == activeId }
        if (delivery != null) {
            // Checking a receipt is read-only, and must not disable Reply/Send.
            if (original.pending || original.checkingTurnRequestId != null) return
            val requestId = delivery.requestId
            val generation = chatOpenGeneration
            _state.update { beginReadOnlyDeliveryCheck(it, requestId) }
            viewModelScope.launch(Dispatchers.IO) {
                var failure: String? = null
                try {
                    val acceptedThread = repository.retryTurnConfirmation(original.selectedThreadId, requestId)
                    val current = _state.value
                    if (current.checkingTurnRequestId != requestId || current.pending || current.sendingDraft != null ||
                        !shouldFollowSubmittedChat(current, generation, chatOpenGeneration,
                            original.selectedThreadId, acceptedThread, original.transcript)) return@launch
                    repository.watchChat(acceptedThread)
                    val latest = _state.value
                    if (latest.checkingTurnRequestId == requestId && !latest.pending && latest.sendingDraft == null &&
                        shouldFollowSubmittedChat(latest, generation, chatOpenGeneration,
                            acceptedThread, acceptedThread, original.transcript)) reload(WearScreen.CHAT)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: io.github.sirbughunter.agenticwear.data.DeliveryStillUnconfirmed) {
                    // Nothing new: the message simply stays "Not confirmed" in the chat.
                } catch (error: Throwable) {
                    failure = error.message ?: "Could not check this message's delivery"
                } finally {
                    _state.update { endReadOnlyDeliveryCheck(it, requestId, original.selectedThreadId,
                        original.transcript, generation == chatOpenGeneration, failure) }
                }
            }
            return
        }
        val failed = failedDraftForReview(_state.value)
        if (failed != null) {
            val draft = Transcript(UUID.randomUUID().toString(), failed.text, failed.threadId)
            openReviewDraft(ParkedLocalDraft(draft, false), consumeParked = false)
            return
        }
        val threadId = _state.value.selectedSession?.id
            ?: _state.value.chat?.threadId
            ?: preferences.selectedThreadId
            ?: return
        openChat(threadId)
    }

    fun reviewSavedBrowserDraft(id: String) {
        val current = _state.value
        if (!canSwitchReviewDraft(current)) return showDraftReviewError(draftReviewBlockedMessage(current))
        val saved = savedBrowserDraftForReview(current, id) ?: return showDraftReviewError("This saved draft is no longer available. Refresh the chat and try again.")
        // Reopen an existing review of this exact archive rather than creating
        // another local copy every time the user returns to the chat.
        current.transcript?.takeIf { it.savedBrowserDraftId == id }?.let { existing ->
            stopChatStream()
            _state.update { prepareTextReply(it, existing) }
            return
        }
        reusableSavedBrowserReview(current, saved)?.let { parked ->
            openReviewDraft(parked, consumeParked = true)
            return
        }
        val draft = Transcript(UUID.randomUUID().toString(), saved.text, current.selectedThreadId, savedBrowserDraftId = saved.id)
        openReviewDraft(ParkedLocalDraft(draft, false), consumeParked = false)
    }

    /** The Review message button must open the failed text, not check another receipt. */
    fun reviewFailedChatMessage() {
        val failed = failedDraftForReview(_state.value)
            ?: return showError("This failed message is no longer available. Refresh the chat and try again.")
        openReviewDraft(ParkedLocalDraft(Transcript(UUID.randomUUID().toString(), failed.text, failed.threadId), false), consumeParked = false)
    }

    /** Open only the tapped uncertain request. Reading it never sends or clears a receipt. */
    fun reviewUnconfirmedChatMessage(requestId: String) {
        val current = _state.value
        if (!canSwitchReviewDraft(current)) return showDraftReviewError(draftReviewBlockedMessage(current))
        val review = unconfirmedMessageForReview(current, requestId)
            ?: return showDraftReviewError("This unconfirmed message is no longer available. Refresh the chat and try again.")
        openReviewDraft(review, consumeParked = current.parkedLocalDrafts.any { it == review })
    }

    fun reviewParkedLocalDraft(id: String) {
        val current = _state.value
        if (!canSwitchReviewDraft(current)) return showDraftReviewError(draftReviewBlockedMessage(current))
        val saved = current.parkedLocalDrafts.singleOrNull { it.transcript.requestId == id &&
            (it.selectedThreadId == current.selectedThreadId || it.submitAsNewSession) }
            ?: return showDraftReviewError("This saved Watch draft is no longer available.")
        openReviewDraft(saved, consumeParked = true)
    }

    private fun openReviewDraft(next: ParkedLocalDraft, consumeParked: Boolean) {
        val current = _state.value
        if (!canSwitchReviewDraft(current)) return showDraftReviewError(draftReviewBlockedMessage(current))
        try {
            preferences.switchLocalDraft(current.transcript, next, consumeParked)
        } catch (_: Exception) {
            return showDraftReviewError("Couldn't safely switch drafts. Your existing drafts are kept.")
        }
        stopChatStream()
        preferences.lastError = null
        val parked = preferences.parkedLocalDrafts()
        _state.update { prepareTextReply(it, next.transcript).copy(
            selectedThreadId = next.selectedThreadId,
            parkedLocalDrafts = parked, submitDraftAsNewSession = next.submitAsNewSession,
            pendingQuestionReply = null) }
    }

    fun replyFromChat() {
        _state.update { it.copy(screen = WearScreen.REPLY, error = null, pendingQuestionReply = null) }
    }

    fun cancelReplyFromChat() {
        _state.update { it.copy(screen = WearScreen.CHAT, error = null, pendingQuestionReply = null) }
    }

    fun replyWithVoiceFromChat() {
        stopChatStream()
        _state.update { it.copy(screen = WearScreen.HOME, error = null) }
    }

    fun replyWithTextFromChat() {
        val threadId = _state.value.chat?.threadId
            ?: _state.value.selectedSession?.id
            ?: preferences.selectedThreadId
            ?: return showError("Choose a Codex session first")
        stopChatStream()
        val draft = Transcript(UUID.randomUUID().toString(), "", threadId)
        preferences.selectedThreadId = threadId
        preferences.transcript = draft
        preferences.revisionBase = null
        preferences.pending = false
        preferences.lastError = null
        _state.update { prepareTypedReply(it, draft) }
    }

    fun respondToApproval(approve: Boolean, expectedApprovalId: String?) {
        val current = _state.value
        if (current.pending || !canRespondToAlert(current.latestAlert, current.approvalMode, current.alertReadOnly)) return
        val approvalId = current.latestAlert?.approvalId?.takeIf { it == expectedApprovalId } ?: return
        val threadId = current.latestAlert?.threadId ?: return
        launchTask {
            repository.respondToApproval(approvalId, approve, threadId)
            reload(WearScreen.HOME)
        }
    }

    /** [grant] ("session" or "always") remembers an allow; it is sent only if the bridge offered it on this very card. */
    fun respondToChatPermission(message: ChatMessage, approve: Boolean, grant: String? = null) {
        val current = _state.value
        val chat = current.chat ?: return
        val threadId = chat.threadId
        if (current.pending || current.selectedThreadId != threadId ||
            chat.messages.none { it == message }) return
        val approvalId = message.approvalId ?: return
        if (message.resolved || !message.canControl || _state.value.approvalMode != ApprovalMode.ALLOW_CONTROLS) return
        if (grant != null && (!approve || grant !in message.approvalGrants)) return
        launchTask {
            repository.respondToApproval(approvalId, approve, threadId, message.approvalScope, grant)
            reload(WearScreen.CHAT)
        }
    }

    fun rateChatMessage(message: ChatMessage, rating: FeedbackRating) {
        val current = _state.value
        val chat = current.chat ?: return
        if (message.role != ChatRole.ASSISTANT ||
            current.feedbackPendingMessageId != null ||
            current.chatFeedback[message.id] == rating
        ) return
        _state.update { state -> state.copy(feedbackPendingMessageId = message.id, error = null) }
        feedbackJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.submitFeedback(chat.threadId, message.turnId, message.id, rating)
                _state.update { state ->
                    if (state.feedbackPendingMessageId == message.id) state.copy(chatFeedback = preferences.chatFeedback,
                        feedbackPendingMessageId = null) else state
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { state ->
                    if (state.feedbackPendingMessageId == message.id) state.copy(
                        feedbackPendingMessageId = null,
                        error = if (state.chat?.threadId == chat.threadId) error.message ?: "Could not confirm feedback" else state.error,
                    ) else state
                }
            } finally {
                _state.update { state ->
                    if (state.feedbackPendingMessageId == message.id) state.copy(feedbackPendingMessageId = null) else state
                }
            }
        }
    }

    /** Looks for a newer build without ever starting a download or an install. */
    fun refreshUpdateStatus() {
        val update = _state.value.appUpdate
        if (_state.value.demo) return
        if (update.stage == UpdateStage.IDLE || update.stage == UpdateStage.CURRENT ||
            (update.stage == UpdateStage.ERROR && update.release == null)) checkForUpdate(silent = false)
    }

    fun onUpdateAction() {
        when (_state.value.appUpdate.stage) {
            UpdateStage.IDLE, UpdateStage.CURRENT -> checkForUpdate(silent = false)
            UpdateStage.ERROR -> _state.value.appUpdate.release?.let(::downloadUpdate) ?: checkForUpdate(silent = false)
            UpdateStage.AVAILABLE -> _state.value.appUpdate.release?.let(::downloadUpdate)
            UpdateStage.READY -> continueInstall()
            UpdateStage.CHECKING -> checkForUpdate(silent = false, force = true)
            UpdateStage.DOWNLOADING -> io.github.sirbughunter.agenticwear.update.UpdateDownloadService.cancel(getApplication())
        }
    }

    fun dismissInstallPermissionPrompt() {
        awaitingInstallPermission = false
        _state.update { current -> current.copy(showInstallPermissionPrompt = false) }
    }

    fun continueInstallAfterWarning() {
        _state.update { current -> current.copy(showInstallPermissionPrompt = false) }
        launchDownloadedInstaller()
    }

    fun resumePendingInstallAfterPermission() {
        if (!awaitingInstallPermission || !updateManager.canRequestInstalls()) return
        awaitingInstallPermission = false
        launchDownloadedInstaller()
    }

    fun disconnect() {
        feedbackJob?.cancel()
        feedbackJob = null
        setPrivateTestUpdates(false)
        cancelRecording()
        cancelTranscriptionTimerJob()
        _state.update { current ->
            current.copy(
                pending = false,
                recording = false,
                transcribing = false,
                transcriptionElapsedMillis = null,
                voiceLevel = 0f,
                voiceMeter = 0f,
                feedbackPendingMessageId = null,
            )
        }
        repository.disconnect()
        reload(WearScreen.PAIR)
    }

    fun showDemo(stateName: String?) {
        if (!BuildConfig.DEBUG || stateName.isNullOrBlank()) return
        cancelTranscriptionTimerJob()
        updateCheckGeneration += 1
        updateCheckJob?.cancel()
        updateManager.cancelActiveChecks()
        val now = System.currentTimeMillis()
        val sessions = listOf(
            AgentSession("demo-build", "Build Agentic Wear Alpha 0.4", now, SessionStatus.ACTIVE, true, true),
            AgentSession("demo-qa", "Review watch interface", now - 318_000, SessionStatus.NOT_LOADED, false, false),
            AgentSession("demo-docs", "Prepare open-source launch", now - 1_460_000, SessionStatus.ERROR, false, false),
        )
        val models = listOf(
            ModelOption(
                id = "gpt-5.6-sol",
                displayName = "GPT-5.6-Sol",
                model = "gpt-5.6-sol",
                defaultReasoningEffort = "low",
                supportedReasoningEfforts = listOf("low", "medium", "high", "xhigh", "max", "ultra"),
            ),
            ModelOption(
                id = "gpt-5.6-terra",
                displayName = "GPT-5.6-Terra",
                model = "gpt-5.6-terra",
                defaultReasoningEffort = "medium",
                supportedReasoningEfforts = ReasoningEffortPolicy.FALLBACK_OPTIONS,
            ),
        )
        demoTourJob?.cancel()
        if (stateName.lowercase() == "dot-tour") {
            // Debug tour of a Dot chat: idle, thinking, working, searching, a reply, needs-you, asleep, every 5 s.
            demoTourJob = viewModelScope.launch {
                var stage = 0
                while (isActive) { _state.value = dotTourState(stage % 7, models); delay(5_000); stage++ }
            }
            return
        }
        val voiceDemo = stateName.lowercase().endsWith("-voice")
        val normalized = stateName.lowercase().removeSuffix("-voice")
        if (normalized == "sessions-t3" || normalized == "t3-draft" || normalized == "t3-draft-picker") {
            // Debug-only: T3 Code chats in the list, and a new-chat draft with the T3 model picker.
            val t3 = io.github.sirbughunter.agenticwear.model.T3ChatInfo("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5", "Life Organizer")
            val t3Sessions = listOf(
                AgentSession("t3:demo-1", "Refactor the sync layer", now - 90_000, SessionStatus.ACTIVE, false, true, source = "t3", t3 = t3),
                AgentSession("t3:demo-2", "Explain the build cache", now - 3_600_000, SessionStatus.IDLE, false, true, source = "t3",
                    t3 = io.github.sirbughunter.agenticwear.model.T3ChatInfo("antigravity", "Antigravity", "gemini-4-argon-high", "Gemini 4 Argon (High)", "Life Organizer")),
            )
            val catalog = io.github.sirbughunter.agenticwear.model.T3Catalog(listOf(
                io.github.sirbughunter.agenticwear.model.T3Provider("codex", "Codex", listOf(
                    io.github.sirbughunter.agenticwear.model.T3Model("gpt-6-astra", "GPT-6 Astra"), io.github.sirbughunter.agenticwear.model.T3Model("gpt-6.1-sol", "GPT-6.1 Sol"))),
                io.github.sirbughunter.agenticwear.model.T3Provider("claudeAgent", "Claude", listOf(
                    io.github.sirbughunter.agenticwear.model.T3Model("claude-opus-5-5", "Claude Opus 5.5"), io.github.sirbughunter.agenticwear.model.T3Model("claude-sonnet-5-5", "Claude Sonnet 5.5"))),
                io.github.sirbughunter.agenticwear.model.T3Provider("antigravity", "Antigravity", listOf(
                    io.github.sirbughunter.agenticwear.model.T3Model("gemini-3.8-flash-high", "Gemini 3.8 Flash (High)"))),
            ), "Life Organizer")
            val draft = normalized != "sessions-t3"
            _state.value = WearUiState(
                demo = true, screen = if (draft) WearScreen.TRANSCRIPT else WearScreen.SESSIONS, isPaired = true,
                sessions = t3Sessions + sessions, sessionsUpdatedAtMillis = now - 60_000, models = models, t3Catalog = catalog,
                submitDraftAsNewSession = draft, selectedThreadId = null,
                transcript = if (draft) Transcript("demo-transcript", "Plan the release notes for build 214.", null) else null,
                t3NewChat = if (draft) io.github.sirbughunter.agenticwear.model.T3Choice("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5") else null,
            )
            return
        }
        if (normalized.startsWith("send-")) {
            val phase = when (normalized) {
                "send-queued" -> SubmissionPhase.QUEUED
                "send-accepted" -> SubmissionPhase.ACCEPTED
                "send-working" -> SubmissionPhase.RUNNING
                "send-completed", "send-final" -> SubmissionPhase.COMPLETED
                "send-uncertain", "send-confirming" -> SubmissionPhase.UNCERTAIN
                "send-failed" -> SubmissionPhase.FAILED
                else -> SubmissionPhase.SENDING
            }
            val sent = SubmittedTurn("demo-request", "demo-build", "This is just a test.", now, phase,
                nativeTurnId = if (phase == SubmissionPhase.COMPLETED) "demo-turn" else null)
            val messages = if (normalized == "send-final") listOf(
                ChatMessage("demo-native-user", "demo-turn", ChatRole.USER, sent.text, io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN, watchRequestId = sent.requestId),
                ChatMessage("demo-native-answer", "demo-turn", ChatRole.ASSISTANT, "Received your test message from the paired watch.", io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER),
            ) else emptyList()
            _state.value = WearUiState(demo = true, screen = WearScreen.CHAT, isPaired = true, sessions = sessions,
                selectedThreadId = "demo-build", submittedTurns = listOf(sent),
                pending = normalized in setOf("send-sending", "send-confirming"),
                canCheckTurnConfirmation = phase == SubmissionPhase.UNCERTAIN,
                pendingTurnThreadId = "demo-build",
                error = if (phase == SubmissionPhase.FAILED) "The request failed. Review your preserved message before sending again." else null,
                chat = if (normalized == "send-sending") null else io.github.sirbughunter.agenticwear.model.ChatSnapshot(
                    "demo-build", "Watch text test", SessionStatus.ACTIVE, emptyList(), now, messages = messages))
            return
        }
        val updatePermissionDemo = normalized == "update-permission"
        val homeUpdateDemo = normalized == "home-update"
        val homeUpdateDownloadingDemo = normalized == "home-update-downloading"
        val homeUpdateReadyDemo = normalized == "home-update-ready"
        val homeErrorDemo = normalized == "home-error"
        val chatDemo = normalized in setOf("chat", "chat-idle", "chat-roles", "chat-error", "chat-permission", "chat-question", "sync-error")
        val alert = when (normalized) {
            "home-update", "home-update-downloading", "home-update-ready" -> AgentAlert("qa-update-alert", AlertKind.COMPLETE, "demo-build", "Update layout QA", "Synthetic retained alert", now)
            "home-alert" -> AgentAlert("demo-home-alert", AlertKind.COMPLETE, "demo-build", sessions[0].title, "The latest Watch prompt completed successfully.", now)
            "approval" -> AgentAlert("demo-approval", AlertKind.PERMISSION, "demo-build", sessions[0].title, "Allow this command once?\nCommand:\n./gradlew :wear:assembleRelease\nDirectory:\n~/Projects/agentic-wear\nReason: Resolve new dependencies\nScope: this exact command in this turn only. No session or future permission.", now, "demo-approval-id", true)
            "complete" -> AgentAlert("demo-complete", AlertKind.COMPLETE, "demo-build", sessions[0].title, "All checks passed. Release APK is ready for review.", now)
            "error" -> AgentAlert("demo-error", AlertKind.ERROR, "demo-docs", sessions[2].title, "The agent stopped after a build error.", now)
            else -> null
        }
        val transcript = if (normalized in setOf("transcript", "text-reply", "transcript-foreign-error", "send-mode")) {
            Transcript(
                "demo-transcript",
                if (normalized == "text-reply") "" else "Make the completion state calmer and verify the release build.",
                "demo-build",
            )
        } else null
        _state.value = WearUiState(
            screen = when (normalized) {
                "pair" -> WearScreen.PAIR
                "sessions", "sessions-refreshing", "sessions-refresh-error" -> WearScreen.SESSIONS
                "transcript", "text-reply", "transcript-foreign-error", "send-mode" -> WearScreen.TRANSCRIPT
                "reply" -> WearScreen.REPLY
                "chat", "chat-idle", "chat-roles", "chat-error", "chat-permission", "chat-question", "sync-error" -> WearScreen.CHAT
                "approval", "complete", "error" -> WearScreen.ALERT
                "settings", "update-disabled", "update-idle", "update-current", "update-available", "update-permission", "update-checking", "update-downloading", "update-ready", "update-error" -> WearScreen.SETTINGS
                "activity" -> WearScreen.ACTIVITY
                else -> WearScreen.HOME
            },
            isPaired = normalized != "pair",
            sessions = sessions,
            sessionsRefreshing = normalized == "sessions-refreshing",
            sessionsRefreshError = if (normalized == "sessions-refresh-error") "Couldn't refresh. Check connection and tap to retry." else null,
            sessionsUpdatedAtMillis = now - 60_000,
            models = models,
            selectedThreadId = "demo-build",
            latestAlert = alert,
            transcript = transcript,
            chat = if (chatDemo && normalized != "sync-error") {
                io.github.sirbughunter.agenticwear.model.ChatSnapshot(
                    threadId = "demo-build",
                    title = sessions[0].title,
                    status = if (normalized in setOf("chat-idle", "chat-roles", "chat-question")) SessionStatus.IDLE else SessionStatus.ACTIVE,
                    paragraphs = listOf(
                        io.github.sirbughunter.agenticwear.model.ChatParagraph(
                            "demo-chat-1",
                            "I’ve isolated the delivery race and am validating the repaired bridge handshake now.",
                            io.github.sirbughunter.agenticwear.model.ChatPhase.COMMENTARY,
                        ),
                        io.github.sirbughunter.agenticwear.model.ChatParagraph(
                            "demo-chat-2",
                            "The prompt is accepted and the draft remains recoverable.",
                            io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER,
                        ),
                    ),
                    generatedAtMillis = now,
                    messages = if (normalized == "chat-roles") {
                        listOf(
                            ChatMessage(
                                id = "demo-role-user",
                                turnId = "demo-role-turn",
                                role = ChatRole.USER,
                                text = "Make chat roles unmistakable.",
                                phase = io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN,
                            ),
                            ChatMessage(
                                id = "demo-role-agent",
                                turnId = "demo-role-turn",
                                role = ChatRole.ASSISTANT,
                                text = "Done — user and agent messages are distinct at a glance.",
                                phase = io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER,
                            ),
                        )
                    } else if (normalized == "chat-question") {
                        listOf(
                            ChatMessage("demo-q-user", "demo-q-turn", ChatRole.USER, "Set up the release pipeline.",
                                io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN),
                            ChatMessage("demo-q-agent", "demo-q-turn", ChatRole.ASSISTANT,
                                "I can wire the release job two ways. Which should I use?",
                                io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER,
                                questions = listOf(io.github.sirbughunter.agenticwear.model.ChatQuestion(
                                    "Where should signed builds be published?",
                                    listOf("GitHub prerelease + OTA manifest", "Private paired update route only", "Both, private first"),
                                )),
                                questionItemId = "demo-q-item"),
                        )
                    } else if (normalized == "chat-idle") {
                        listOf(
                            ChatMessage(
                                id = "demo-chat-idle",
                                turnId = "demo-turn-idle",
                                role = ChatRole.ASSISTANT,
                                text = "The latest response is ready to read.",
                                phase = io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER,
                            ),
                        )
                    } else listOf(
                        ChatMessage(
                            id = "demo-user-1",
                            turnId = "demo-turn-1",
                            role = ChatRole.USER,
                            text = "Please **ship this carefully** and keep my message visible on the watch.",
                            phase = io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN,
                        ),
                        ChatMessage(
                            id = "demo-chat-1",
                            turnId = "demo-turn-1",
                            role = ChatRole.ASSISTANT,
                            text = "I’ve isolated the delivery race and am validating:\n\n- Model sync\n- Permission handling",
                            phase = io.github.sirbughunter.agenticwear.model.ChatPhase.COMMENTARY,
                        ),
                        ChatMessage(
                            id = "demo-chat-2",
                            turnId = "demo-turn-1",
                            role = ChatRole.ASSISTANT,
                            text = "## Ready for testing\n\nThe prompt is **accepted**, the draft stays recoverable, and `Markdown` renders cleanly.",
                            phase = io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER,
                        ),
                    ) + if (normalized == "chat-permission") {
                        listOf(
                            ChatMessage(
                                id = "demo-permission-1",
                                turnId = "demo-turn-2",
                                role = ChatRole.ASSISTANT,
                                text = "Allow this command once?\nCommand:\n./gradlew :wear:assembleRelease --offline=false\nDirectory:\n~/Projects/agentic-wear\nReason: Resolve new dependencies for the release build\nScope: this exact command in this turn only. No session or future permission.",
                                phase = io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN,
                                kind = io.github.sirbughunter.agenticwear.model.ChatMessageKind.PERMISSION,
                                approvalId = "demo-permission-1",
                                canControl = true,
                            ),
                        )
                    } else {
                        emptyList()
                    },
                )
            } else null,
            pending = normalized == "home-transcribing",
            recording = normalized == "home-listening" || normalized == "home-speaking",
            transcribing = normalized == "home-transcribing",
            transcriptionElapsedMillis = when (normalized) {
                "home-transcribing" -> 3_400L
                "transcript" -> 5_200L
                else -> null
            },
            voiceLevel = if (normalized == "home-speaking") 0.72f else 0f,
            voiceMeter = if (normalized == "home-speaking") 0.72f else 0f,
            approvalMode = if (normalized == "approval" || normalized == "chat-permission") {
                ApprovalMode.ALLOW_CONTROLS
            } else {
                ApprovalMode.ALERT_ONLY
            },
            collapseUpdates = preferences.collapseUpdates,
            popSoundEnabled = preferences.popSoundEnabled,
            showReadAloudVolumeButtons = preferences.showReadAloudVolumeButtons,
            readRepliesAloud = preferences.readRepliesAloud,
            readTurnUpdates = preferences.readTurnUpdates,
            polishDictation = preferences.polishDictation,
            draftPolishSupported = preferences.draftPolishSupported,
            watchCaptureEnabled = preferences.watchCaptureEnabled,
            watchCapturePrivacyMask = preferences.watchCapturePrivacyMask,
            watchCaptureDotAngleDeg = preferences.watchCaptureDotAngleDeg,
            watchCaptureDefaultThreadId = preferences.watchCaptureDefaultThreadId,
            watchCaptureDefaultThreadTitle = preferences.watchCaptureDefaultThreadTitle,
            readAloudSpeed = preferences.readAloudSpeed,
            readAloudVolume = preferences.readAloudVolume,
            selectedModel = if (normalized == "transcript") models.first().model else null,
            reasoningEffort = if (normalized == "transcript") "high" else ReasoningEffortPolicy.DEFAULT,
            relayUrl = "https://relay.example.workers.dev",
            appUpdate = when {
                normalized == "update-disabled" -> UpdateUiState(enabled = false)
                normalized == "update-idle" -> UpdateUiState(enabled = true)
                normalized == "update-current" -> UpdateUiState(enabled = true, stage = UpdateStage.CURRENT)
                normalized == "update-available" -> UpdateUiState(enabled = true, stage = UpdateStage.AVAILABLE, release = AppRelease(70, "0.6.44-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null))
                normalized == "update-checking" -> UpdateUiState(enabled = true, stage = UpdateStage.CHECKING)
                normalized == "update-error" -> UpdateUiState(enabled = true, stage = UpdateStage.ERROR, message = "Connection interrupted · tap to resume")
                normalized == "update-downloading" -> UpdateUiState(enabled = true, stage = UpdateStage.DOWNLOADING, progress = 64, release = AppRelease(65, "0.6.38-live-voice-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null))
                normalized == "update-ready" -> UpdateUiState(enabled = true, stage = UpdateStage.READY, progress = 100, release = AppRelease(65, "0.6.38-live-voice-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null))
                updatePermissionDemo -> UpdateUiState(
                    enabled = true,
                    stage = UpdateStage.READY,
                    release = AppRelease(8, "0.1.7", "https://example.com/agentic-wear.apk", "0".repeat(64), null),
                    progress = 100,
                    message = "One-time permission needed",
                )
                homeUpdateDemo -> UpdateUiState(
                    enabled = true,
                    stage = UpdateStage.AVAILABLE,
                    release = AppRelease(65, "0.6.38-live-voice-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null),
                )
                homeUpdateDownloadingDemo -> UpdateUiState(
                    enabled = true,
                    stage = UpdateStage.DOWNLOADING,
                    release = AppRelease(65, "0.6.38-live-voice-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null),
                    progress = 64,
                )
                homeUpdateReadyDemo -> UpdateUiState(
                    enabled = true,
                    stage = UpdateStage.READY,
                    release = AppRelease(65, "0.6.38-live-voice-private", "https://example.com/agentic-wear.apk", "0".repeat(64), null),
                    progress = 100,
                    message = "Ready to install",
                )
                else -> UpdateUiState(enabled = updateManager.enabled)
            },
            showInstallPermissionPrompt = updatePermissionDemo,
            showSendModeOverlay = normalized == "send-mode",
            showErrorDetails = normalized in setOf("sync-error", "error-detail", "error-details"),
            replyingFromChat = normalized == "text-reply",
            openKeyboardOnEntry = normalized == "text-reply",
            error = when {
                homeErrorDemo -> "I didn't catch enough audio. Tap and try again."
                normalized in setOf("sync-error", "error-detail", "error-details") -> "Codex could not synchronize this session after retrying. Agentic Wear did not queue or send your message, and your draft remains on the watch. Refresh sessions and retry."
                normalized == "chat-error" -> "The bridge could not load this session after resyncing. Agentic Wear kept your selection. Refresh sessions and retry; choose another chat only if this one no longer appears."
                normalized == "transcript-foreign-error" -> "Codex still owns this session in another client. Agentic Wear did not queue or send your prompt; the complete draft remains on this watch. Refresh sessions to re-check ownership, then retry only after the other client finishes. If it remains busy, choose Start new; your draft will stay on this watch and nothing is created or sent until you explicitly tap Send."
                else -> null
            },
            demo = true,
            demoVoiceActive = voiceDemo,
        )
    }

    private fun acceptDeviceTranscript(text: String) {
        stopVoiceMonitoring()
        val elapsedMillis = freezeTranscriptionTimer()
        val transcript = Transcript(UUID.randomUUID().toString(), text, _state.value.selectedSession?.id)
        preferences.revisionBase = null
        preferences.transcript = transcript
        preferences.pending = false
        preferences.lastError = null
        _state.update {
            it.copy(
                recording = false,
                pending = false,
                transcribing = false,
                transcriptionElapsedMillis = elapsedMillis ?: it.transcriptionElapsedMillis,
                voiceLevel = 0f,
                voiceMeter = 0f,
                transcript = transcript,
                screen = if (it.voiceLoop != VoiceLoopPhase.IDLE) it.screen else WearScreen.TRANSCRIPT,
            )
        }
    }

    private fun startRecordingTimeout() {
        recordingTimeoutJob?.cancel()
        recordingTimeoutJob = viewModelScope.launch {
            delay(MAX_RECORDING_DURATION_MS)
            if (_state.value.recording) finishPushToTalk(measureLatency = false)
        }
    }

    @Synchronized
    private fun startTranscriptionTimer(startedAt: Long = SystemClock.elapsedRealtime()) {
        cancelTranscriptionTimerJob()
        transcriptionStartedAtElapsedRealtime = startedAt
        _state.update { current -> current.copy(transcriptionElapsedMillis = 0L) }
        transcriptionTimerJob = viewModelScope.launch {
            while (isActive && transcriptionStartedAtElapsedRealtime == startedAt) {
                delay(TRANSCRIPTION_TIMER_INTERVAL_MS)
                if (transcriptionStartedAtElapsedRealtime != startedAt) break
                val elapsedMillis = elapsedRealtimeDelta(startedAt, SystemClock.elapsedRealtime())
                _state.update { current ->
                    if (current.transcriptionElapsedMillis == elapsedMillis) {
                        current
                    } else {
                        current.copy(transcriptionElapsedMillis = elapsedMillis)
                    }
                }
            }
        }
    }

    @Synchronized
    private fun freezeTranscriptionTimer(): Long? {
        frozenTranscriptionElapsedMillis?.let { return it }
        val startedAt = transcriptionStartedAtElapsedRealtime ?: return null
        val elapsedMillis = elapsedRealtimeDelta(startedAt, SystemClock.elapsedRealtime())
        frozenTranscriptionElapsedMillis = elapsedMillis
        cancelTranscriptionTimerJob(clearFrozenElapsed = false)
        return elapsedMillis
    }

    @Synchronized
    private fun cancelTranscriptionTimerJob(clearFrozenElapsed: Boolean = true) {
        transcriptionStartedAtElapsedRealtime = null
        transcriptionTimerJob?.cancel()
        transcriptionTimerJob = null
        if (clearFrozenElapsed) frozenTranscriptionElapsedMillis = null
    }

    private fun stopVoiceMonitoring() {
        recordingTimeoutJob?.cancel()
        recordingTimeoutJob = null
    }

    private fun applyVoiceSessionState(session: VoiceSessionSnapshot) {
        when (session.phase) {
            VoiceSessionPhase.RECORDING -> _state.update { current ->
                current.copy(
                    recording = true,
                    transcribing = false,
                    voiceLevel = session.voiceLevel,
                    voiceMeter = session.meterLevel,
                    error = null,
                )
            }
            VoiceSessionPhase.TRANSCRIBING -> {
                val startedAt = session.transcriptionStartedAtElapsedRealtime
                if (startedAt != null && transcriptionStartedAtElapsedRealtime != startedAt) {
                    startTranscriptionTimer(startedAt)
                }
                _state.update { current ->
                    current.copy(recording = false, pending = true, transcribing = true, voiceLevel = 0f, voiceMeter = 0f, error = null)
                }
            }
            VoiceSessionPhase.ERROR -> {
                cancelTranscriptionTimerJob()
                _state.update { current ->
                    current.copy(
                        recording = false,
                        pending = false,
                        transcribing = false,
                        transcriptionElapsedMillis = null,
                        voiceLevel = 0f,
                        voiceMeter = 0f,
                        error = session.error ?: "Voice recording stopped unexpectedly",
                    )
                }
            }
            VoiceSessionPhase.IDLE -> _state.update { current ->
                current.copy(recording = false, voiceLevel = 0f, voiceMeter = 0f)
            }
        }
    }

    private fun updateVoiceLevel(level: Float) {
        _state.update { current ->
            // Device speech reports a decibel-based level already, so it drives the bars directly.
            if (current.recording) current.copy(voiceLevel = level.coerceIn(0f, 1f), voiceMeter = level.coerceIn(0f, 1f)) else current
        }
    }

    private fun scheduleSilentUpdateRetry() {
        if (!silentUpdateRetryAvailable || updateRetryJob?.isActive == true) return
        silentUpdateRetryAvailable = false
        updateRetryJob = viewModelScope.launch {
            delay(io.github.sirbughunter.agenticwear.update.UpdateCheckPolicy.SILENT_FAILURE_RETRY_MS)
            if (updateForeground && updateCheckJob?.isActive != true) checkForUpdate(silent = true)
        }
    }

    private fun checkForUpdate(silent: Boolean, force: Boolean = false) {
        if (!updateManager.enabled || _state.value.appUpdate.stage in setOf(UpdateStage.DOWNLOADING, UpdateStage.READY)) return
        if (updateCheckJob?.isActive == true) {
            if (!force) return
            updateCheckGeneration += 1
            updateCheckJob?.cancel()
            updateManager.cancelActiveChecks()
        }
        val generation = ++updateCheckGeneration
        val cached = updateManager.cachedRelease()
        if (!silent || cached == null) {
            _state.update { current ->
                current.copy(appUpdate = current.appUpdate.copy(enabled = true, stage = UpdateStage.CHECKING, progress = 0, message = null))
            }
        } else {
            _state.update { current ->
                current.copy(appUpdate = UpdateUiState(enabled = true, stage = UpdateStage.AVAILABLE, release = cached))
            }
        }
        lastUpdateCheckStartedAtElapsedRealtime = SystemClock.elapsedRealtime()
        updateCheckJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching(updateManager::checkForUpdate)
                .onSuccess { release ->
                    if (generation != updateCheckGeneration) return@onSuccess
                    lastUpdateCheckSucceededAtElapsedRealtime = SystemClock.elapsedRealtime()
                    _state.update { current ->
                        current.copy(
                            appUpdate = UpdateUiState(
                                enabled = true,
                                stage = if (release == null) UpdateStage.CURRENT else UpdateStage.AVAILABLE,
                                release = release,
                                message = if (release == null) "Agentic Wear is up to date" else null,
                            ),
                        )
                    }
                }
                .onFailure { error ->
                    if (generation != updateCheckGeneration) return@onFailure
                    // A quiet check often fails just after the screen wakes, before Wi-Fi is back.
                    // Retry once shortly instead of hiding a new release until the next foreground.
                    if (silent) scheduleSilentUpdateRetry()
                    val verified = updateManager.cachedRelease()
                    _state.update { current ->
                        val update = when {
                            verified != null -> UpdateUiState(
                                enabled = true,
                                stage = UpdateStage.AVAILABLE,
                                release = verified,
                                message = "Showing the last verified update",
                            )
                            silent -> UpdateUiState(enabled = true)
                            else -> current.appUpdate.copy(
                                stage = UpdateStage.ERROR,
                                message = updateErrorMessage(error),
                            )
                        }
                        current.copy(appUpdate = update)
                    }
                }
            if (generation == updateCheckGeneration) updateCheckJob = null
        }
    }

    private fun openChat(threadId: String) {
        val generation = ++chatOpenGeneration
        preferences.markChatOpened(threadId)
        stopChatStream(sendUnwatch = false)
        _state.update { current -> beginOpeningChat(current, threadId) }
        viewModelScope.launch(Dispatchers.IO) {
            var ready: ChatSnapshot? = null
            try {
                val snapshot = repository.watchChat(threadId)
                if (generation != chatOpenGeneration || _state.value.selectedThreadId != threadId || _state.value.screen != WearScreen.CHAT) return@launch
                if (snapshot == null) {
                    val message = preferences.lastError ?: "The bridge did not return complete history for this chat. Keep Codex running, then tap Retry."
                    showChatReadFailure(threadId, message)
                    // Keep receiving after a bounded read fails; a visible preview is not ready history.
                    startChatStream(threadId, firstPollImmediately = true)
                } else {
                    ready = snapshot
                    reload(WearScreen.CHAT)
                    startChatStream(threadId)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                if (generation == chatOpenGeneration && _state.value.selectedThreadId == threadId) {
                    // Delivery may have recovered before the failed waiter resumes.
                    if (preferences.lastError == null && preferences.chatSnapshot?.takeIf { it.threadId == threadId }?.hasReadyHistory == true) {
                        reload(WearScreen.CHAT)
                    } else {
                        val message = error.message ?: "Could not load this Codex chat"
                        showChatReadFailure(threadId, message)
                    }
                    startChatStream(threadId, firstPollImmediately = true)
                }
            } finally {
                _state.update { current -> if (generation == chatOpenGeneration && current.selectedThreadId == threadId)
                    finishOpeningChat(current, ready) else current }
            }
        }
    }

    /** History read failures belong to the selected chat; a voice call or preserved send is unaffected. */
    private fun showChatReadFailure(threadId: String, message: String) {
        _state.update { current -> chatReadFailureState(current, threadId, message) }
    }

    private fun chatStreamFast(threadId: String): Boolean {
        val s = _state.value
        return chatStatusObservation(s)?.status == SessionStatus.ACTIVE || s.pending || s.sendingDraft?.threadId == threadId ||
            s.submittedTurns.any {
                it.threadId == threadId && (it.phase == SubmissionPhase.SENDING || it.phase == SubmissionPhase.ACCEPTED || it.phase == SubmissionPhase.RUNNING)
            }
    }

    private fun dotTourState(stage: Int, models: List<ModelOption>): WearUiState {
        val now = System.currentTimeMillis()
        val phase = io.github.sirbughunter.agenticwear.model.ChatPhase.COMMENTARY
        val final = io.github.sirbughunter.agenticwear.model.ChatPhase.FINAL_ANSWER
        val user = io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN
        val base = listOf(
            ChatMessage("tour-u1", "tour-t1", ChatRole.USER, "Plan a calm week for me?", user),
            ChatMessage("tour-a1", "tour-t1", ChatRole.ASSISTANT, "Here is a calm plan with two focus mornings.", final),
            ChatMessage("tour-u2", "tour-t2", ChatRole.USER, "Can you also fix the calendar script?", user),
        )
        val update = when (stage) {
            1 -> "Let me think about the best approach first."
            2 -> "Editing `calendar.py` and running the tests."
            3 -> "Searching the web for this year's holiday dates."
            else -> null
        }
        val messages = when (stage) {
            0 -> base.take(2)
            1, 2, 3 -> base + ChatMessage("tour-c$stage", "tour-t2", ChatRole.ASSISTANT, update!!, phase)
            else -> base + ChatMessage("tour-a2", "tour-t2", ChatRole.ASSISTANT, "Done. The script now skips holidays.", final) +
                listOfNotNull(if (stage == 5) ChatMessage("tour-p", "tour-t3", ChatRole.ASSISTANT,
                    "Allow this command once?\nCommand:\npython3 calendar.py --sync\nDirectory:\n~/notes", io.github.sirbughunter.agenticwear.model.ChatPhase.UNKNOWN,
                    kind = io.github.sirbughunter.agenticwear.model.ChatMessageKind.PERMISSION, approvalId = "tour-p") else null)
        }
        val busy = stage in 1..3
        val updated = if (stage == 6) now - 40 * 60_000L else now
        val session = AgentSession("dot:lumen", "Lumen", updated, if (busy) SessionStatus.ACTIVE else SessionStatus.IDLE, false, false, source = "dot")
        return WearUiState(demo = true, screen = WearScreen.CHAT, isPaired = true, sessions = listOf(session), models = models,
            selectedThreadId = session.id, chat = io.github.sirbughunter.agenticwear.model.ChatSnapshot(session.id, "Lumen",
                session.status, emptyList(), now, messages = messages))
    }

    private fun selectedChatForPolling(): String? {
        val state = _state.value
        if (state.demo || !state.isPaired || state.screen != WearScreen.CHAT) return null
        return state.selectedThreadId ?: state.openingChatThreadId ?: state.chat?.threadId
    }

    private fun startChatStream(threadId: String, firstPollImmediately: Boolean = false) =
        chatPolling.request(threadId, firstPollImmediately)

    private fun launchChatPoller(threadId: String, firstPollImmediately: Boolean): Job =
        viewModelScope.launch(Dispatchers.IO) {
            repository.withChatConnection {
                var failures = 0
                var transientError: String? = null
                var lastRefreshAt = if (firstPollImmediately) Long.MIN_VALUE / 2 else SystemClock.elapsedRealtime()
                var first = firstPollImmediately
                while (isActive && selectedChatForPolling() == threadId) {
                    val cadence = chatPollCadence(chatStreamFast(threadId), chatAmbient, failures)
                    if (!first) delay(cadence.pollMs)
                    if (selectedChatForPolling() != threadId) break
                    first = false
                    try {
                        repository.refreshChatInbox()
                        failures = 0
                        transientError?.let { recovered ->
                            transientError = null
                            _state.update { current ->
                                if (current.screen == WearScreen.CHAT && current.selectedThreadId == threadId && current.error == recovered) {
                                    current.copy(error = preferences.lastError,
                                        chatOpeningError = preferences.chatOpeningErrorMessage(threadId))
                                } else current
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Throwable) {
                        failures += 1
                        val previous = transientError
                        val message = error.message ?: "Chat connection interrupted; retrying"
                        transientError = message
                        _state.update { current ->
                            if (current.screen == WearScreen.CHAT && current.selectedThreadId == threadId &&
                                preferences.lastError == null && (current.error == null || current.error == previous)
                            ) current.copy(error = message) else current
                        }
                    }
                    if (!isActive || selectedChatForPolling() != threadId) break
                    val now = SystemClock.elapsedRealtime()
                    val refreshMs = chatPollCadence(chatStreamFast(threadId), chatAmbient, failures).refreshMs
                    if (now - lastRefreshAt >= refreshMs) {
                        lastRefreshAt = now
                        try {
                            repository.requestChatRefresh(threadId)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    /** Ambient flag from the root composable; the chat poll loop reads it every tick. */
    fun setAmbient(ambient: Boolean) {
        val wasAmbient = chatAmbient
        chatAmbient = ambient
        if (wasAmbient && !ambient) chatPolling.refresh()
    }

    private fun stopChatStream(sendUnwatch: Boolean = true) {
        chatPolling.stop()
        val threadId = _state.value.chat?.threadId ?: _state.value.selectedSession?.id
        if (sendUnwatch && threadId != null && repository.isPaired) {
            viewModelScope.launch(Dispatchers.IO) { runCatching { repository.unwatchChat(threadId) } }
        }
    }

    private fun downloadUpdate(release: AppRelease) {
        autoInstallRequested = true
        runCatching { io.github.sirbughunter.agenticwear.update.UpdateDownloadService.begin(getApplication(), release) }
            .onFailure { error -> autoInstallRequested = false; _state.update { it.copy(appUpdate = it.appUpdate.copy(stage = UpdateStage.ERROR, message = updateErrorMessage(error))) } }
    }

    private fun continueInstall() {
        val release = _state.value.appUpdate.release
        if (release == null || !updateManager.isReleaseEligible(release)) {
            downloadedUpdate = null
            _state.update { it.copy(appUpdate = UpdateUiState(enabled = updateManager.enabled, stage = UpdateStage.ERROR,
                message = "Update expired or its channel is disabled. Check again.")) }
            return
        }
        val apk = downloadedUpdate
        if (apk == null || !apk.isFile) {
            _state.update { current ->
                current.copy(appUpdate = current.appUpdate.copy(stage = UpdateStage.ERROR, message = "Download the update again"))
            }
            return
        }
        if (!updateManager.canRequestInstalls()) {
            _state.update { current ->
                current.copy(
                    showInstallPermissionPrompt = true,
                    appUpdate = current.appUpdate.copy(message = "One-time permission needed"),
                )
            }
            return
        }
        launchDownloadedInstaller()
    }

    private fun launchDownloadedInstaller() {
        val release = _state.value.appUpdate.release
        if (release == null || !updateManager.isReleaseEligible(release)) {
            downloadedUpdate = null
            _state.update { it.copy(appUpdate = UpdateUiState(enabled = updateManager.enabled, stage = UpdateStage.ERROR,
                message = "Update expired or its channel is disabled. Check again.")) }
            return
        }
        val apk = downloadedUpdate
        if (apk == null || !apk.isFile) {
            _state.update { current ->
                current.copy(appUpdate = current.appUpdate.copy(stage = UpdateStage.ERROR, message = "Download the update again"))
            }
            return
        }
        val canRequestInstalls = updateManager.canRequestInstalls()
        awaitingInstallPermission = !canRequestInstalls
        if (updateManager.launchInstaller(apk)) {
            _state.update { current ->
                current.copy(
                    appUpdate = current.appUpdate.copy(
                        message = if (canRequestInstalls) {
                            "Confirm the update on the system screen"
                        } else {
                            "Allow Agentic Wear in Settings; the installer will resume automatically"
                        },
                    ),
                )
            }
        } else {
            awaitingInstallPermission = false
            _state.update { current ->
                current.copy(appUpdate = current.appUpdate.copy(stage = UpdateStage.ERROR, message = "System installer is unavailable"))
            }
        }
    }

    private fun updateErrorMessage(error: Throwable): String =
        error.message ?: "Could not prepare the update"

    private fun showError(error: Throwable) {
        if (error is CancellationException) return
        showError(error.message ?: "Something went wrong")
    }

    private fun showDraftReviewError(message: String) {
        _state.update { draftReviewFailureState(it, message) }
    }

    fun callsUnavailableForT3() = showError("Calls aren't available for T3 chats. Dictate or type a reply instead.")

    /** A reading that plays again shows the Mac is reachable: an earlier "read-aloud stopped" error no longer applies. */
    private fun forgetReadAloudError() {
        if (_state.value.error != READ_ALOUD_STOPPED) return
        if (preferences.lastError == READ_ALOUD_STOPPED) preferences.lastError = null
        _state.update { if (it.error == READ_ALOUD_STOPPED) it.copy(error = null, showErrorDetails = false) else it }
    }

    private fun showError(message: String, preserveChatOpeningError: Boolean = false) {
        if (message.contains("was cancelled", ignoreCase = true) ||
            message.contains("CancellationException", ignoreCase = true)
        ) {
            return
        }
        if (!preserveChatOpeningError) preferences.lastError = message
        voiceAttemptGeneration += 1
        stopVoiceMonitoring()
        cancelTranscriptionTimerJob()
        VoiceSessionService.cancel(getApplication())
        deviceSpeech?.cancel()
        cancelPreparedEdit()
        _state.update {
            it.copy(
                recording = false,
                pending = false,
                transcribing = false,
                transcriptionElapsedMillis = null,
                voiceLevel = 0f,
                voiceMeter = 0f,
                error = message,
                sendingDraft = it.sendingDraft?.progress(SubmissionPhase.FAILED),
                showErrorDetails = false,
            )
        }
    }

    private fun launchTask(showPending: Boolean = true, block: suspend () -> Unit) {
        if (showPending) _state.update { it.copy(pending = true, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
                if (showPending) _state.update { it.copy(pending = false) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                showError(error)
            }
        }
    }

    private fun reload(screen: WearScreen? = null) {
        if (_state.value.demo) return
        val current = _state.value
        val effectiveScreen = screen ?: if (current.screen == WearScreen.TRANSCRIPT && preferences.transcript == null) {
            WearScreen.CHAT
        } else {
            current.screen
        }
        val restored = readState(effectiveScreen)
        val transcriptReady = restored.transcript != null
        val transcriptDismissed = current.transcript != null && restored.transcript == null
        val transcriptionFailed = restored.error != null
        val elapsedMillis = when {
            transcriptReady -> freezeTranscriptionTimer() ?: current.transcriptionElapsedMillis
            transcriptDismissed -> {
                cancelTranscriptionTimerJob()
                null
            }
            transcriptionFailed -> {
                cancelTranscriptionTimerJob()
                null
            }
            else -> current.transcriptionElapsedMillis
        }
        _state.update { latest -> mergeReloadState(current, latest, restored, effectiveScreen, transcriptReady, transcriptionFailed, elapsedMillis) }
    }

    private fun readState(screen: WearScreen? = null): WearUiState {
        val pairingBinding = repository.pairingBinding
        val paired = pairingBinding != null
        val transcript = preferences.transcript
        val destination = restoredDraftScreen(
            paired = paired,
            hasTranscript = transcript != null,
            awaitingTurn = preferences.pendingTurnRequestId != null && preferences.submittedTurns.any { it.requestId == preferences.pendingTurnRequestId },
            operationPending = preferences.pending,
            requestedScreen = screen,
        )
        val savedError = preferences.lastError
        val parked = runCatching { preferences.parkedLocalDrafts() }
        val dismissed = runCatching { preferences.dismissedBrowserDrafts() }
        // The T3 model belongs to one open draft; it must not carry over to the next new chat.
        if (transcript == null && preferences.t3NewChat != null) preferences.t3NewChat = null
        return WearUiState(
            screen = destination,
            isPaired = paired,
            feedbackPairingBinding = pairingBinding,
            privateTestUpdates = updateManager.privateTestsEnabled,
            sessions = preferences.sessions,
            sessionsUpdatedAtMillis = preferences.sessionsUpdatedAtMillis,
            sessionsGeneratedAtMillis = preferences.sessionsGeneratedAtMillis,
            localInventoryComplete = preferences.localInventoryComplete,
            models = preferences.models,
            speedChoices = preferences.speedChoices,
            fastModeSupported = preferences.fastModeSupported,
            fastModeEligible = preferences.fastModeEligible,
            t3Catalog = preferences.t3Catalog,
            t3Problem = preferences.t3Problem,
            t3NewChat = preferences.t3NewChat,
            sentT3Switch = sentT3Switch,
            selectedThreadId = preferences.selectedThreadId,
            submitDraftAsNewSession = preferences.submitDraftAsNewSession,
            latestAlert = preferences.latestAlert,
            transcript = transcript,
            parkedLocalDrafts = parked.getOrDefault(emptyList()),
            dismissedBrowserDrafts = dismissed.getOrDefault(emptySet()),
            canRetryTranscript = transcript?.let { repository.canRetryTranscript(it.requestId) } == true,
            chat = preferences.chatSnapshot,
            chatFeedback = preferences.chatFeedback,
            pending = preferences.pending,
            error = errorForSessionList(destination, savedError ?: when {
                parked.isFailure -> "Saved Watch drafts couldn't be loaded. They are kept on the Watch."
                dismissed.isFailure -> "Saved draft preferences couldn't be loaded. Your delivery records are kept."
                else -> null
            }),
            chatOpeningError = preferences.selectedThreadId?.let(preferences::chatOpeningErrorMessage),
            failedOpenThreadId = preferences.failedChatOpening(),
            sendNotice = preferences.lastSendNotice,
            submittedTurns = preferences.submittedTurns,
            canCheckTurnConfirmation = preferences.pendingTurnRequestId != null && preferences.pendingTurnEnvelope != null,
            pendingTurnThreadId = preferences.pendingTurnRequestId?.let { id ->
                preferences.submittedTurns.lastOrNull { it.requestId == id }?.threadId
            },
            acknowledgedUnconfirmedKeys = preferences.acknowledgedUnconfirmed,
            transcriptionEngine = preferences.transcriptionEngine,
            approvalMode = preferences.approvalMode,
            collapseUpdates = preferences.collapseUpdates,
            popSoundEnabled = preferences.popSoundEnabled,
            showReadAloudVolumeButtons = preferences.showReadAloudVolumeButtons,
            readRepliesAloud = preferences.readRepliesAloud,
            readTurnUpdates = preferences.readTurnUpdates,
            polishDictation = preferences.polishDictation,
            draftPolishSupported = preferences.draftPolishSupported,
            watchCaptureEnabled = preferences.watchCaptureEnabled,
            watchCapturePrivacyMask = preferences.watchCapturePrivacyMask,
            watchCaptureDotAngleDeg = preferences.watchCaptureDotAngleDeg,
            watchCaptureDefaultThreadId = preferences.watchCaptureDefaultThreadId,
            watchCaptureDefaultThreadTitle = preferences.watchCaptureDefaultThreadTitle,
            readAloudSpeed = preferences.readAloudSpeed,
            readAloudVolume = preferences.readAloudVolume,
            selectedModel = preferences.selectedModel,
            reasoningEffort = preferences.reasoningEffort,
            bridgeKeepsChatSettings = preferences.chatSettingsInherit,
            cloudChoice = preferences.cloudSelectionChoice,
            relayUrl = preferences.relayUrl,
            appUpdate = updateManager.cachedRelease()?.let { release ->
                UpdateUiState(enabled = true, stage = UpdateStage.AVAILABLE, release = release)
            } ?: UpdateUiState(enabled = updateManager.enabled),
        )
    }

    override fun onCleared() {
        if (retryTranscriptionRequestId != null) repository.cancelTranscription(retryTranscriptionRequestId)
        retryTranscriptionJob?.cancel()
        stopVoiceMonitoring()
        cancelTranscriptionTimerJob()
        updateCheckGeneration += 1
        updateCheckJob?.cancel()
        updateManager.cancelActiveChecks()
        deviceSpeech?.destroy()
        speaker?.shutdown()
        stopChatStream()
        getApplication<Application>().unregisterReceiver(stateReceiver)
        super.onCleared()
    }

    companion object {
        internal const val READ_ALOUD_STOPPED = "Read-aloud stopped. Try again when your Mac is online."
        private const val TRANSCRIPTION_TIMER_INTERVAL_MS = 100L
        private const val MAX_RECORDING_DURATION_MS = 4L * 60L * 1_000L
    }
}

internal data class ChatPollCadence(val pollMs: Long, val refreshMs: Long)

private const val CHAT_POLL_FAST_MS = 1_000L
private const val CHAT_POLL_IDLE_MS = 3_000L
// A live turn still surfaces within a few seconds of raising the wrist; idle chats stay slow in ambient.
private const val CHAT_POLL_AMBIENT_FAST_MS = 3_000L
private const val CHAT_POLL_AMBIENT_IDLE_MS = 15_000L
private const val CHAT_POLL_MAX_BACKOFF_MS = 15_000L

/** Poll/refresh-request spacing: fast while a turn is live, slower idle and in ambient, exponential backoff on failures. */
internal fun chatPollCadence(fast: Boolean, ambient: Boolean, failures: Int): ChatPollCadence {
    val base = when {
        ambient -> if (fast) CHAT_POLL_AMBIENT_FAST_MS else CHAT_POLL_AMBIENT_IDLE_MS
        else -> if (fast) CHAT_POLL_FAST_MS else CHAT_POLL_IDLE_MS
    }
    val refresh = when {
        ambient -> if (fast) 20_000L else 60_000L
        else -> if (fast) 2_000L else 15_000L
    }
    val backoff = base shl failures.coerceIn(0, 4)
    return ChatPollCadence(backoff.coerceAtMost(maxOf(base, CHAT_POLL_MAX_BACKOFF_MS)), refresh)
}

internal fun resetForNewTranscription(current: WearUiState): WearUiState = current.copy(
    screen = WearScreen.HOME,
    transcript = null,
    canRetryTranscript = false,
    pending = false,
    recording = false,
    transcribing = false,
    transcriptionElapsedMillis = null,
    voiceLevel = 0f,
    voiceMeter = 0f,
    error = null,
    submitDraftAsNewSession = false,
)

internal fun shouldCancelRecordingWhenActivityStops(engine: TranscriptionEngine): Boolean =
    engine == TranscriptionEngine.DEVICE_SPEECH

internal fun shouldStopReadAloudPreview(previousScreen: WearScreen, nextScreen: WearScreen): Boolean =
    previousScreen == WearScreen.CHAT && nextScreen != WearScreen.CHAT

internal fun prepareTextReply(current: WearUiState, draft: Transcript): WearUiState = current.copy(
    screen = WearScreen.TRANSCRIPT,
    selectedThreadId = draft.threadId,
    transcript = draft,
    pending = false,
    error = null,
    replyingFromChat = true,
    openKeyboardOnEntry = false,
    sendingDraft = null,
)

/** The user chose "Type": the editor opens with the Watch keyboard up. Every other way into the editor does not. */
internal fun prepareTypedReply(current: WearUiState, draft: Transcript): WearUiState =
    prepareTextReply(current, draft).copy(openKeyboardOnEntry = true)

/** Cloud model options for [threadId]: the session's report, else the open chat's. */
internal fun WearUiState.cloudInfoFor(threadId: String?): CloudModelInfo? =
    listOfNotNull(sessions.firstOrNull { it.id == threadId }?.cloud, chat?.takeIf { it.threadId == threadId }?.cloud)
        .maxByOrNull { it.capabilities?.observedAt ?: 0L }

internal fun WearUiState.withCloudChoice(threadId: String?, model: String? = null, effort: Int? = null): WearUiState {
    if (threadId == null) return this
    val previous = cloudChoice?.takeIf { it.threadId == threadId }
    val cap = cloudInfoFor(threadId)?.capabilities
    val requestedModel = model ?: previous?.model ?: previous?.capability?.scope?.model ?: cap?.ref?.scope?.model
    val chosenModel = requestedModel?.let { cap?.resolveModelName(it) ?: it }
    val choices = if (cap?.modelEfforts != null) chosenModel?.let { cap.effortsFor(it) } else cap?.efforts
    val chosenEffort = if (effort != null) choices?.firstOrNull { it.index == effort }
        else if (cap?.modelEfforts != null) {
            if (previous?.effort != null) choices?.firstOrNull { it.value == previous.effort.value && it.label == previous.effort.label }
            else choices?.firstOrNull { it.value == ReasoningEffortPolicy.DEFAULT } ?: choices?.firstOrNull()
        } else previous?.effort
    return copy(cloudChoice = io.github.sirbughunter.agenticwear.model.CloudSelectionRequest(
        threadId, cap?.ref ?: previous?.capability, chosenModel, chosenEffort,
        if (effort != null) effort.takeIf { chosenEffort == null } else previous?.unresolvedEffortIndex,
    ))
}

/** Both the button and its handler must use only the selected chat's submissions. */
internal fun chatSubmissions(state: WearUiState): List<SubmittedTurn> =
    io.github.sirbughunter.agenticwear.model.visibleSubmissions(state.submittedTurns.filter {
        it.threadId == state.selectedThreadId && !(it.phase in setOf(SubmissionPhase.UNCERTAIN, SubmissionPhase.FAILED) &&
            state.chat?.takeIf { chat -> chat.threadId == state.selectedThreadId }?.savedBrowserDrafts.orEmpty()
                .any { draft -> draft.retired && draft.watchRequestId == it.requestId })
    }) +
        listOfNotNull(state.sendingDraft?.takeIf { it.threadId == state.selectedThreadId })

/** Stable review identity reopens prior edits instead of creating extra drafts. */
internal fun unconfirmedMessageForReview(state: WearUiState, requestId: String): ParkedLocalDraft? {
    if (!canSwitchReviewDraft(state)) return null
    val original = chatSubmissions(state).singleOrNull {
        it.requestId == requestId && it.phase == SubmissionPhase.UNCERTAIN
    } ?: return null
    val reviewId = UUID.nameUUIDFromBytes("submission-review:${original.threadId}:${original.requestId}".toByteArray(Charsets.UTF_8)).toString()
    state.transcript?.takeIf { it.requestId == reviewId && it.threadId == original.threadId }?.let {
        return ParkedLocalDraft(it, false)
    }
    state.parkedLocalDrafts.singleOrNull { it.transcript.requestId == reviewId &&
        it.selectedThreadId == original.threadId && !it.submitAsNewSession }?.let { return it }
    return ParkedLocalDraft(Transcript(reviewId, original.text, original.threadId), false)
}

internal fun failedDraftForReview(state: WearUiState): SubmittedTurn? =
    io.github.sirbughunter.agenticwear.model.currentSubmission(
        state.chat?.takeIf { it.threadId == state.selectedThreadId }, chatSubmissions(state))
        ?.takeIf { it.phase == SubmissionPhase.FAILED }

/** Review never submits; switching persists the foreground draft before replacing it. */
internal fun canSwitchReviewDraft(state: WearUiState): Boolean =
    !state.pending && !state.recording && !state.transcribing && !state.cloudSelectionRefreshing &&
        state.sendingDraft == null && state.pendingQuestionReply == null

internal fun reusableSavedBrowserReview(state: WearUiState, saved: io.github.sirbughunter.agenticwear.model.SavedBrowserDraft): ParkedLocalDraft? =
    state.parkedLocalDrafts.firstOrNull { it.selectedThreadId == state.selectedThreadId && !it.submitAsNewSession &&
        it.transcript.savedBrowserDraftId == saved.id && it.transcript.text == saved.text }

internal fun savedBrowserDraftForReview(state: WearUiState, id: String): io.github.sirbughunter.agenticwear.model.SavedBrowserDraft? {
    if (!canSwitchReviewDraft(state)) return null
    val threadId = state.selectedThreadId ?: return null
    if ((threadId to id) in state.dismissedBrowserDrafts) return null
    return state.chat?.takeIf { it.threadId == state.selectedThreadId }?.savedBrowserDrafts?.singleOrNull { it.id == id }
}
