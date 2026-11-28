package io.github.sirbughunter.agenticwear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import io.github.sirbughunter.agenticwear.model.PendingQuestionReply
import io.github.sirbughunter.agenticwear.ui.AgenticWearApp
import io.github.sirbughunter.agenticwear.live.LiveVoiceActivity
import io.github.sirbughunter.agenticwear.ui.AgenticWearTheme
import io.github.sirbughunter.agenticwear.ui.AgenticWearViewModel
import io.github.sirbughunter.agenticwear.ui.extractPairingCode
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

import io.github.sirbughunter.agenticwear.ui.CrownFocus
import io.github.sirbughunter.agenticwear.ui.LocalCrownFocus

class MainActivity : ComponentActivity() {
    internal val crownFocus = CrownFocus()
    private val viewModel by viewModels<AgenticWearViewModel>()
    private var pairingCodePrefill by mutableStateOf("")
    private var requestingMicrophonePermission = false
    private var notificationPermissionRequested = false
    private val chatReadingWindow = ChatReadingWindow()
    private var chatReadingTimeout: Job? = null
    private var resumed = false
    private var ambient = false
    private var wristRaised = true
    private val wristMonitor by lazy { WristPoseMonitor(this) { raised -> wristRaised = raised; updateScreenAwakePolicy() } }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        requestingMicrophonePermission = false
        if (granted) viewModel.beginPushToTalk() else viewModel.cancelPreparedEdit()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (openLiveVoiceDemo(intent)) { finish(); return }
        handleIntent(intent)
        setContent {
            val ambientModeManager = rememberAmbientModeManager()
            val inAmbient = ambientModeManager?.currentAmbientMode is androidx.wear.compose.foundation.AmbientMode.Ambient
            LaunchedEffect(inAmbient) {
                ambient = inAmbient
                updateScreenAwakePolicy()
            }
            CompositionLocalProvider(LocalAmbientModeManager provides ambientModeManager,
                LocalCrownFocus provides crownFocus) {
                AgenticWearTheme {
                    AgenticWearApp(
                        viewModel = viewModel,
                        onPushToTalk = ::togglePushToTalk,
                        pairingCodePrefill = pairingCodePrefill,
                    )
                }
            }
        }
        observeScreenAwakePolicy()
        observeNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        io.github.sirbughunter.agenticwear.notification.AppForeground.isForeground = true
        viewModel.onForegrounded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (openLiveVoiceDemo(intent)) return
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateScreenAwakePolicy()
        viewModel.resumePendingInstallAfterPermission()
    }

    override fun onPause() {
        resumed = false
        updateScreenAwakePolicy()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        updateScreenAwakePolicy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        updateScreenAwakePolicy(userInteraction = true)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL) updateScreenAwakePolicy(userInteraction = true)
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        // The window already offered this event to its focused controls. Recover the first
        // unhandled crown turn in chat using the list's normal Wear rotary handler.
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) &&
            hasWindowFocus() && crownFocus.restoreChatFocus()) {
            return window.superDispatchGenericMotionEvent(event)
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onStop() {
        viewModel.onActivityStopped(preserveMedia = isChangingConfigurations || requestingMicrophonePermission)
        super.onStop()
        io.github.sirbughunter.agenticwear.notification.AppForeground.isForeground = false
    }

    override fun onDestroy() {
        wristMonitor.stop()
        setKeepScreenOn(false)
        super.onDestroy()
    }

    private data class ScreenAwakeKey(
        val screen: io.github.sirbughunter.agenticwear.ui.WearScreen,
        val threadId: String?,
        val activeMedia: Boolean,
        val working: Boolean,
        val contentMark: Pair<String, Int>?,
    )

    private fun observeScreenAwakePolicy() {
        lifecycleScope.launch {
            viewModel.state.combine(viewModel.readAloudPlayback) { state, reading ->
                    ScreenAwakeKey(
                        screen = state.screen,
                        threadId = state.openingChatThreadId ?: state.selectedThreadId ?: state.chat?.threadId,
                        activeMedia = keepScreenOnForReadAloud(state.speakingMessageId, reading?.messageId, reading?.progress?.paused == true) ||
                            keepScreenOnForVoiceSession(state.recording, state.transcribing, state.transcriptionElapsedMillis) ||
                            state.appUpdate.stage == io.github.sirbughunter.agenticwear.update.UpdateStage.DOWNLOADING,
                        working = state.chat?.status == io.github.sirbughunter.agenticwear.model.SessionStatus.ACTIVE,
                        contentMark = chatContentMark(state.chat),
                    )
                }
                .distinctUntilChanged()
                .collect { mark ->
                    // New text in the open chat restarts the reading minute.
                    val content = mark.contentMark
                    val newContent = content != lastChatContent && lastChatContent != null
                    lastChatContent = content
                    updateScreenAwakePolicy(newContent = newContent)
                }
        }
    }

    private var lastChatContent: Pair<String, Int>? = null

    private fun updateScreenAwakePolicy(userInteraction: Boolean = false, newContent: Boolean = false) {
        val state = viewModel.state.value
        val foreground = resumed && hasWindowFocus() && !ambient &&
            getSystemService(PowerManager::class.java).isInteractive
        val chatId = when (state.screen) {
            io.github.sirbughunter.agenticwear.ui.WearScreen.CHAT ->
                state.openingChatThreadId ?: state.selectedThreadId ?: state.chat?.threadId ?: "chat"
            // Reading your own draft before sending counts as reading too.
            io.github.sirbughunter.agenticwear.ui.WearScreen.TRANSCRIPT -> "draft"
            else -> null
        }
        // A touch proves the screen is being read, whatever the arm is doing; otherwise a lowered wrist ends the reading
        // window, so the held screen-on request no longer overrides Wear OS turning the display off.
        if (userInteraction) { wristRaised = true; wristMonitor.markRaised() }
        val now = SystemClock.elapsedRealtime()
        chatReadingWindow.update(chatId, foreground && wristRaised, now)
        if (userInteraction) chatReadingWindow.onInteraction(now)
        if (newContent && chatId != null && chatId != "draft") chatReadingWindow.onNewContent(now)
        val working = chatId != null && chatId != "draft" &&
            state.chat?.status == io.github.sirbughunter.agenticwear.model.SessionStatus.ACTIVE
        val remaining = chatReadingWindow.remainingMillis(now, working)
        val voiceOrUpdate = keepScreenOnForVoiceSession(
            state.recording, state.transcribing, state.transcriptionElapsedMillis,
        ) || state.appUpdate.stage == io.github.sirbughunter.agenticwear.update.UpdateStage.DOWNLOADING
        val reading = viewModel.readAloudPlayback.value
        val readAloud = keepScreenOnForReadAloud(state.speakingMessageId, reading?.messageId, reading?.progress?.paused == true)
        // Playback (including network buffering) must outlive the ordinary reading timeout and lowered wrist.
        setKeepScreenOn(foreground && (readAloud || voiceOrUpdate || remaining > 0L))
        if (chatId != null && foreground) wristMonitor.start() else { wristMonitor.stop(); wristRaised = true }
        chatReadingTimeout?.cancel()
        chatReadingTimeout = if (remaining > 0L) lifecycleScope.launch {
            delay(remaining)
            updateScreenAwakePolicy()
        } else null
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (enabled) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun togglePushToTalk() {
        if (io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value.phase in setOf("creating", "connecting", "live", "reconnecting")) {
            startActivity(Intent(this, io.github.sirbughunter.agenticwear.live.LiveVoiceActivity::class.java))
            return
        }
        if (viewModel.state.value.recording) {
            viewModel.endPushToTalk()
            return
        }
        if (viewModel.state.value.pending) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.beginPushToTalk()
        } else {
            requestingMicrophonePermission = true
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun openLiveVoiceDemo(source: Intent?): Boolean {
        val demo = source?.getStringExtra(EXTRA_DEMO_STATE)
        if (!BuildConfig.DEBUG || demo !in LiveVoiceActivity.DEMO_STATES) return false
        startActivity(Intent(this, LiveVoiceActivity::class.java)
            .putExtra(EXTRA_DEMO_STATE, demo)
            .putExtra(LiveVoiceActivity.EXTRA_DEMO_COLOUR, source?.getStringExtra(LiveVoiceActivity.EXTRA_DEMO_COLOUR)))
        return true
    }

    private fun observeNotificationPermission() {
        lifecycleScope.launch {
            viewModel.state
                .map { it.isPaired && !it.demo }
                .distinctUntilChanged()
                .collect { ready ->
                    if (ready) requestNotificationPermission()
                }
        }
    }

    private fun requestNotificationPermission() {
        val state = viewModel.state.value
        val alreadyGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (shouldRequestNotificationPermission(
                sdkInt = Build.VERSION.SDK_INT,
                isPaired = state.isPaired,
                isDemo = state.demo,
                alreadyGranted = alreadyGranted,
                alreadyRequested = notificationPermissionRequested,
            )
        ) {
            notificationPermissionRequested = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun handleIntent(intent: Intent?) {
        viewModel.showDemo(intent?.getStringExtra(EXTRA_DEMO_STATE))
        intent?.getStringExtra(EXTRA_PAIRING_CODE)?.let { value ->
            extractPairingCode(value)?.let { pairingCodePrefill = it }
        }
        if (intent != null && (intent.hasExtra(EXTRA_ALERT_EVENT_ID) || intent.hasExtra(EXTRA_QUESTION_REPLY) ||
                intent.hasExtra(io.github.sirbughunter.agenticwear.notification.AgentNotifier.EXTRA_PAIR_BINDING)) &&
            io.github.sirbughunter.agenticwear.notification.AgentNotifier.currentBinding(this, intent) == null) return
        if (handleQuestionIntent(intent)) return
        if (intent?.hasExtra(EXTRA_THREAD_ID) == true) {
            intent.getStringExtra(EXTRA_THREAD_ID)?.let { threadId ->
                intent.removeExtra(EXTRA_THREAD_ID)
                viewModel.openSession(threadId)
            }
        } else if (intent?.hasExtra(EXTRA_ALERT_EVENT_ID) == true) {
            viewModel.openAlert(intent.getStringExtra(EXTRA_ALERT_EVENT_ID), intent.getBooleanExtra(EXTRA_ALERT_READ_ONLY, false))
        }
    }

    /**
     * Only the "Reply" action lands here, and it sends nothing. MainActivity is exported, so it never
     * sends an answer from intent extras; option answers go through [QuestionActionActivity].
     */
    private fun handleQuestionIntent(intent: Intent?): Boolean {
        val source = intent ?: return false
        if (!source.getBooleanExtra(EXTRA_QUESTION_REPLY, false)) return false
        val eventId = source.getStringExtra(EXTRA_ALERT_EVENT_ID) ?: return true
        val alert = io.github.sirbughunter.agenticwear.data.AppPreferences(this).alert(eventId) ?: return true
        if (alert.kind != io.github.sirbughunter.agenticwear.model.AlertKind.QUESTION ||
            alert.questionItemId != source.getStringExtra(EXTRA_QUESTION_ITEM_ID) ||
            alert.threadId != source.getStringExtra(EXTRA_THREAD_ID) || alert.options.isNotEmpty()) return true
        val reply = parseQuestionReplyIntent(
            source.getStringExtra(EXTRA_THREAD_ID),
            source.getStringExtra(EXTRA_QUESTION_ITEM_ID),
            source.getBooleanExtra(EXTRA_QUESTION_REPLY, false),
            alert.questionIndex,
            alert.detail.take(1_000),
        ) ?: return false
        // Consume once: the intent is replayed when the activity is recreated.
        listOf(EXTRA_QUESTION_REPLY, EXTRA_QUESTION_ITEM_ID, EXTRA_QUESTION_INDEX, EXTRA_QUESTION_TEXT, EXTRA_QUESTION_ANSWER)
            .forEach(source::removeExtra)
        viewModel.replyToQuestion(reply)
        return true
    }

    companion object {
        const val EXTRA_QUESTION_ITEM_ID = "io.github.sirbughunter.agenticwear.QUESTION_ITEM_ID"
        const val EXTRA_QUESTION_INDEX = "io.github.sirbughunter.agenticwear.QUESTION_INDEX"
        const val EXTRA_QUESTION_ANSWER = "io.github.sirbughunter.agenticwear.QUESTION_ANSWER"
        const val EXTRA_QUESTION_TEXT = "io.github.sirbughunter.agenticwear.QUESTION_TEXT"
        const val EXTRA_QUESTION_REPLY = "io.github.sirbughunter.agenticwear.QUESTION_REPLY"
        const val EXTRA_DEMO_STATE = "io.github.sirbughunter.agenticwear.DEMO_STATE"
        const val EXTRA_ALERT_EVENT_ID = "io.github.sirbughunter.agenticwear.ALERT_EVENT_ID"
        const val EXTRA_ALERT_READ_ONLY = "io.github.sirbughunter.agenticwear.ALERT_READ_ONLY"
        const val EXTRA_PAIRING_CODE = "io.github.sirbughunter.agenticwear.PAIRING_CODE"
        const val EXTRA_THREAD_ID = "io.github.sirbughunter.agenticwear.THREAD_ID"
    }
}

internal const val TRANSCRIBING_SCREEN_AWAKE_LIMIT_MS = 30_000L

internal fun keepScreenOnForVoiceSession(
    recording: Boolean,
    transcribing: Boolean,
    transcriptionElapsedMillis: Long?,
): Boolean = recording || (
    transcribing && (transcriptionElapsedMillis ?: 0L) < TRANSCRIBING_SCREEN_AWAKE_LIMIT_MS
)

/** Pure: opens the reply input only for an explicit reply request; any answer extra is ignored. */
internal fun parseQuestionReplyIntent(
    threadId: String?,
    itemId: String?,
    reply: Boolean,
    index: Int,
    question: String,
): PendingQuestionReply? {
    if (!reply || threadId.isNullOrBlank() || itemId.isNullOrBlank()) return null
    return PendingQuestionReply(threadId, itemId, index.coerceIn(0, 9), question.take(1_000))
}

/** Active playback owns screen-awake independently of the bounded manual reading window. */
internal fun keepScreenOnForReadAloud(speakingMessageId: String?, playbackMessageId: String?, paused: Boolean): Boolean =
    speakingMessageId != null && speakingMessageId == playbackMessageId && !paused

/** Requests notification permission only after pairing succeeds (never on the initial pair screen). */
internal fun shouldRequestNotificationPermission(
    sdkInt: Int,
    isPaired: Boolean,
    isDemo: Boolean,
    alreadyGranted: Boolean,
    alreadyRequested: Boolean,
): Boolean = sdkInt >= 33 && isPaired && !isDemo && !alreadyGranted && !alreadyRequested

/** Changes when new text reaches the open chat: its newest message and how long that message is. */
internal fun chatContentMark(chat: io.github.sirbughunter.agenticwear.model.ChatSnapshot?): Pair<String, Int>? =
    chat?.messages?.lastOrNull()?.let { (chat.threadId + " " + it.id) to it.text.length }
