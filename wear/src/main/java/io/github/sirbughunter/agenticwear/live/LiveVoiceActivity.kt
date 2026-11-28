package io.github.sirbughunter.agenticwear.live

import android.Manifest
import android.app.Activity
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.MainActivity
import io.github.sirbughunter.agenticwear.data.AgenticWearRepository
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.ui.Aw
import io.github.sirbughunter.agenticwear.ui.AwCircleButton
import io.github.sirbughunter.agenticwear.ui.AwDialog
import io.github.sirbughunter.agenticwear.ui.AwEdgeButton
import io.github.sirbughunter.agenticwear.ui.AwPillButton
import io.github.sirbughunter.agenticwear.ui.AwRowCard
import io.github.sirbughunter.agenticwear.ui.AwRowText
import io.github.sirbughunter.agenticwear.ui.AwScrollColumn
import io.github.sirbughunter.agenticwear.ui.AwSectionLabel
import io.github.sirbughunter.agenticwear.ui.AwTimeText
import io.github.sirbughunter.agenticwear.ui.AwType
import io.github.sirbughunter.agenticwear.ui.AgenticWearTheme
import io.github.sirbughunter.agenticwear.ui.CloudOrb
import io.github.sirbughunter.agenticwear.ui.OrbMode
import io.github.sirbughunter.agenticwear.ui.ShimmerText
import io.github.sirbughunter.agenticwear.ui.StatusIndicator
import io.github.sirbughunter.agenticwear.ui.StatusKind
import io.github.sirbughunter.agenticwear.ui.callActive
import io.github.sirbughunter.agenticwear.ui.orbMode
import io.github.sirbughunter.agenticwear.ui.orbPalette
import io.github.sirbughunter.agenticwear.ui.toDotMood
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class LiveVoiceActivity : ComponentActivity() {
    private var startNewAfterPermission = false
    private var permissionPending = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionPending = false
        val startNew = startNewAfterPermission
        startNewAfterPermission = false
        if (granted && !isFinishing) connect(startNew)
        else LiveVoiceService.state.value = LiveVoiceState("error", "Microphone access is needed to talk; no task was created")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cross-fade with the home screen rather than sliding, so a selected Dot appears to stay in place.
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, android.R.anim.fade_in, android.R.anim.fade_out)
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, android.R.anim.fade_in, android.R.anim.fade_out)
        }
        startNewAfterPermission = savedInstanceState?.getBoolean("start-new-after-permission") ?: false
        permissionPending = savedInstanceState?.getBoolean("permission-pending") ?: false
        val autoConnect = intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)
        setContent {
            // Same ambient wiring as MainActivity: call-screen animations pause in ambient mode.
            val ambientModeManager = androidx.wear.compose.foundation.rememberAmbientModeManager()
            val ambient = ambientModeManager?.currentAmbientMode is androidx.wear.compose.foundation.AmbientMode.Ambient
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.wear.compose.foundation.LocalAmbientModeManager provides ambientModeManager,
                io.github.sirbughunter.agenticwear.ui.LocalMotionPaused provides ambient,
            ) {
            ObserveLiveLevelSurface("live_activity", needed = !ambient)
            AgenticWearTheme {
                val liveState by LiveVoiceService.state.collectAsState()
                var preview by remember { mutableStateOf(demoState(intent.getStringExtra(MainActivity.EXTRA_DEMO_STATE))) }
                LaunchedEffect(Unit) {
                    val demo = intent.getStringExtra(MainActivity.EXTRA_DEMO_STATE)
                    if (BuildConfig.DEBUG && demo in setOf("live-bounce", "live-output-bounce")) {
                        for (level in listOf(0f, .8f, 0f, .3f, 1f, 0f)) {
                            preview = if (demo == "live-output-bounce") preview?.copy(outputLevel = level) else preview?.copy(inputLevel = level)
                            kotlinx.coroutines.delay(700)
                        }
                    }
                }
                val state = preview ?: liveState
                val preferences = remember { AppPreferences(this) }
                val demoColour = if (BuildConfig.DEBUG && preview != null) intent.getStringExtra(EXTRA_DEMO_COLOUR) else null
                val palette = remember { io.github.sirbughunter.agenticwear.ui.appOrbPalette(preferences, demoColour ?: preferences.liveVoiceColour) }
                val scope = rememberCoroutineScope()
                val repository = remember { AgenticWearRepository(this) }
                val creating = state.phase == "creating"
                var selectedThread by remember { mutableStateOf(preferences.selectedThreadId) }
                LaunchedEffect(state.taskId) { if (state.taskId.isNotBlank()) selectedThread = state.taskId }
                val thread = selectedThread
                val taskToOpen = state.taskToOpen(thread)
                var dismissedApprovalId by remember { mutableStateOf<String?>(null) }
                val title = state.taskTitle.ifBlank { preferences.sessions.firstOrNull { it.id == thread }?.title ?: "No chat selected" }
                var cooldownSeconds by remember(thread) {
                    mutableIntStateOf(nativeCallCooldownSeconds(NativeCallCooldownStore.remainingMs(this@LiveVoiceActivity, thread)))
                }
                LaunchedEffect(thread, state.phase) {
                    while (true) {
                        cooldownSeconds = nativeCallCooldownSeconds(NativeCallCooldownStore.remainingMs(this@LiveVoiceActivity, thread))
                        if (cooldownSeconds == 0) break
                        kotlinx.coroutines.delay(250)
                    }
                }
                // A Dot call is known from the selected chat before the call's task id arrives.
                val isDotCall = state.taskId.ifBlank { thread.orEmpty() }.startsWith("dot:")
                val dotLook = remember(isDotCall) { if (isDotCall) io.github.sirbughunter.agenticwear.ui.DotAvatar.fromLabel(preferences.dotAvatar) else null }
                val callPalette = remember(dotLook) { dotLook?.orbPalette() ?: palette }
                val callDot = if (preferences.dotCallVisual == "Orb") null else dotLook
                val canConnect = BuildConfig.LIVE_VOICE_RUNTIME && thread != null && state.phase != "ending" && !creating && cooldownSeconds == 0

                fun start() {
                    if (preview == null) requestConnection(startNew = false)
                }
                LaunchedEffect(Unit) {
                    if (autoConnect && preview == null && !state.callActive() && canConnect) start()
                }
                fun openTask() {
                    if (preview == null) cancelPendingStart()
                    val target = Intent(this, MainActivity::class.java)
                    if (preview != null) target.putExtra(MainActivity.EXTRA_DEMO_STATE, "chat")
                    else target.putExtra(MainActivity.EXTRA_THREAD_ID, taskToOpen)
                    startActivity(target)
                }
                fun decide(approve: Boolean) {
                    val id = state.decisionRequestId() ?: return
                    if (preview != null) {
                        preview = preview?.copy(approvalId = null, approvalDetail = "", canApprove = false, deciding = false,
                            taskPhase = "completed", taskDetail = if (approve) "Demo approved locally · nothing sent" else "Demo declined locally · nothing sent")
                        return
                    }
                    val current = LiveVoiceService.state.value
                    if (current.decisionRequestId() != id || current.taskId.isBlank() || current.taskId != state.taskId || current.approvalScope != state.approvalScope ||
                        preferences.approvalMode != ApprovalMode.ALLOW_CONTROLS) return
                    LiveVoiceService.state.value = LiveVoiceService.state.value.copy(deciding = true)
                    scope.launch {
                        try { repository.respondToApproval(id, approve, current.taskId, current.approvalScope) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            if (LiveVoiceService.state.value.approvalId == id)
                                LiveVoiceService.state.value = LiveVoiceService.state.value.copy(deciding = false,
                                    taskDetail = error.message ?: "Decision was not acknowledged. Open the task in Codex.")
                        }
                    }
                }
                fun createTask() {
                    if (preview == null) requestConnection(startNew = true)
                }

                val hasDot = callDot != null
                // The surrounding UI rises in on first composition; the Dot is visible from the first frame.
                val entered = remember { MutableTransitionState(!hasDot).apply { targetState = true } }
                Box(Modifier.fillMaxSize().background(Aw.Bg)) {
                    if (callDot != null && state.approvalId == null) CallDotLayer(callDot, state)
                    AnimatedVisibility(
                        visibleState = entered,
                        enter = if (hasDot) fadeIn(tween(420, easing = FastOutSlowInEasing)) +
                            slideInVertically(tween(420, easing = FastOutSlowInEasing)) { it / 10 } else EnterTransition.None,
                        exit = androidx.compose.animation.ExitTransition.None,
                    ) {
                    AnimatedContent(
                        targetState = state.callActive(),
                        transitionSpec = {
                            if (hasDot) (fadeIn(tween(420, easing = FastOutSlowInEasing)) +
                                slideInVertically(tween(420, easing = FastOutSlowInEasing)) { it / 10 }) togetherWith fadeOut(tween(260))
                            else fadeIn(tween(300)) togetherWith fadeOut(tween(200))
                        },
                        label = "call layout",
                    ) { active ->
                        if (active) {
                            CallInProgress(
                                state = state,
                                title = title,
                                palette = callPalette,
                                hasDot = hasDot,
                                controlsEnabled = true,
                                canOpenTask = taskToOpen != null,
                                onOpenTask = ::openTask,
                                onReviewApproval = { dismissedApprovalId = null },
                                playbackGain = state.playbackGain,
                                pinVolume = BuildConfig.DEBUG && intent.getStringExtra(MainActivity.EXTRA_DEMO_STATE) in setOf("live-volume", "live-volume-max", "live-volume-low"),
                                onHome = {
                                    // Home keeps the call running and shows its return-to-call pill.
                                    val home = Intent(this@LiveVoiceActivity, MainActivity::class.java)
                                    if (preview != null) home.putExtra(MainActivity.EXTRA_DEMO_STATE, "home-alert")
                                    startActivity(home)
                                    finish()
                                },
                                onPlaybackGain = { gain ->
                                    if (preview != null) preview = preview?.copy(playbackGain = gain)
                                    else LiveVoiceService.setPlaybackGain(this@LiveVoiceActivity, gain)
                                },
                                onMute = {
                                    if (preview != null) preview = preview?.copy(muted = !state.muted)
                                    else LiveVoiceService.mute(this@LiveVoiceActivity)
                                },
                                onEnd = {
                                    if (preview != null) preview = LiveVoiceState(detail = "Demo ended · nothing sent")
                                    else { LiveVoiceService.end(this@LiveVoiceActivity); finish() }
                                },
                            )
                        } else {
                            CallIdle(
                                state = state,
                                title = title,
                                palette = callPalette,
                                hasDot = hasDot,
                                canConnect = canConnect,
                                cooldownSeconds = cooldownSeconds,
                                creating = creating,
                                cloudChat = preferences.sessions.firstOrNull { it.id == thread }?.source == "cloud",
                                canCreate = BuildConfig.LIVE_VOICE_RUNTIME && !creating && !preferences.pending && state.phase != "ending",
                                canOpenTask = taskToOpen != null,
                                onStart = ::start,
                                onCreateTask = ::createTask,
                                onOpenTask = ::openTask,
                                onUsePhonon = {
                                    preferences.transcriptionEngine = TranscriptionEngine.BRIDGE_PHONON
                                    sendBroadcast(Intent(AgenticWearRepository.ACTION_STATE_CHANGED).setPackage(packageName))
                                    finish()
                                },
                            )
                        }
                    }
                    }
                    AwDialog(visible = state.approvalId != null && state.approvalId != dismissedApprovalId,
                        onDismiss = { dismissedApprovalId = state.approvalId }) {
                        val controls = state.hasCurrentApproval() && (preview != null || preferences.approvalMode == ApprovalMode.ALLOW_CONTROLS)
                        AwScrollColumn(topPadding = 34.dp, bottomPadding = 30.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Icon(Icons.Rounded.Security, contentDescription = null, tint = Aw.Attention, modifier = Modifier.size(15.dp))
                                Text(if (state.deciding) "Confirming decision" else "Approval needed", color = Aw.Attention, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Text(state.approvalDetail, style = AwType.Body.copy(fontSize = 12.5.sp, lineHeight = 17.sp), textAlign = TextAlign.Center)
                            if (controls) {
                                Spacer(Modifier.height(4.dp))
                                if (state.approvalScope == "conversation") {
                                    AwPillButton(if (state.deciding) "Sending…" else "Allow for this chat", { decide(true) }, primary = true, enabled = !state.deciding, modifier = Modifier.fillMaxWidth())
                                    AwPillButton("Decline", { decide(false) }, enabled = !state.deciding, modifier = Modifier.fillMaxWidth())
                                } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AwPillButton("Decline", { decide(false) }, enabled = !state.deciding, modifier = Modifier.weight(1f))
                                    AwPillButton(if (state.deciding) "Sending…" else "Allow", { decide(true) }, primary = true,
                                        enabled = !state.deciding, modifier = Modifier.weight(1f))
                                }
                                Text(if (state.approvalScope == "conversation") "App access for this conversation" else "Only this request", style = AwType.Micro)
                            } else {
                                Text(
                                    when {
                                        state.deciding -> "Waiting for Codex to confirm your decision."
                                        state.canApprove -> "Decide in Codex, or allow watch controls in Settings › Approvals."
                                        state.phase != "live" -> "Read only while disconnected. Open the task in Codex."
                                        else -> "This request needs a decision in Codex."
                                    },
                                    style = AwType.Caption, textAlign = TextAlign.Center,
                                )
                            }
                            AwRowCard(onClick = { dismissedApprovalId = state.approvalId },
                                container = Color.Transparent, minHeight = 42.dp) {
                                Spacer(Modifier.weight(1f))
                                Text("Back to call", style = AwType.Label)
                                Spacer(Modifier.weight(1f))
                            }
                            AwRowCard(onClick = ::openTask, enabled = taskToOpen != null, container = Color.Transparent, minHeight = 42.dp) {
                                Spacer(Modifier.weight(1f))
                                Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(14.dp))
                                Text("Open task", style = AwType.Label.copy(color = Aw.Text))
                                Spacer(Modifier.weight(1f))
                            }
                            AwRowCard(onClick = { LiveVoiceService.end(this@LiveVoiceActivity); finish() }, enabled = preview == null,
                                container = Color.Transparent, minHeight = 42.dp) {
                                Spacer(Modifier.weight(1f))
                                Text("End call", color = Aw.ErrorText, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    AwTimeText()
                }
            }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("start-new-after-permission", startNewAfterPermission)
        outState.putBoolean("permission-pending", permissionPending)
        super.onSaveInstanceState(outState)
    }

    private fun requestConnection(startNew: Boolean) {
        if (!startNew && NativeCallCooldownStore.remainingMs(this, AppPreferences(this).selectedThreadId) > 0) return
        if (!canRequestVoiceStart(LiveVoiceService.state.value.phase, permissionPending)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) connect(startNew)
        else {
            permissionPending = true
            startNewAfterPermission = startNew
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun cancelPendingStart() {
        startNewAfterPermission = false
        if (LiveVoiceService.state.value.phase in setOf("creating", "connecting")) LiveVoiceService.end(this)
    }

    override fun onStop() {
        if (isFinishing) cancelPendingStart()
        super.onStop()
    }

    private fun connect(startNew: Boolean = false) {
        val thread = AppPreferences(this).selectedThreadId
        if (!startNew && thread == null) return
        runCatching { if (startNew) LiveVoiceService.beginNew(this) else LiveVoiceService.begin(this, thread!!) }.onFailure {
            LiveVoiceService.state.value = LiveVoiceState("error", it.message ?: "Could not start live voice")
        }
    }

    private fun demoState(name: String?): LiveVoiceState? = if (!BuildConfig.DEBUG) null else when (name) {
        "live-working" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", taskContext = "/tmp/demo\ngpt-6.1-sol · high",
            taskPhase = "working", taskDetail = "Running a command")
        "live-volume", "live-volume-max", "live-volume-low" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", mediaActivity = "speaking", outputLevel = 0.3f,
            playbackGain = when (name) { "live-volume-max" -> 1f; "live-volume-low" -> .25f; else -> .7f },
            caption = "Backoff now caps at thirty seconds, with jitter.")
        "live-speaking", "live-output-bounce" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", mediaActivity = "speaking", outputLevel = 0.3f,
            caption = "Backoff now caps at thirty seconds, with jitter.")
        "live-permission" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", taskPhase = "approval",
            approvalId = "demo-only", approvalDetail = "Read the requested test folder?\nFolder: /tmp/demo\nRequested permissions for this turn: read /tmp/demo", canApprove = true)
        "live-reconnecting-permission" -> LiveVoiceState(phase = "reconnecting", detail = "Connection interrupted…", taskTitle = "Voice with Codex", taskPhase = "approval",
            approvalId = "demo-only", approvalDetail = "Previous request: read /tmp/demo", canApprove = false)
        "live-listening", "live-bounce" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", mediaActivity = "listening", inputLevel = .25f)
        "live-muted-volume" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", mediaActivity = "speaking", outputLevel = 0.3f, muted = true,
            caption = "Backoff now caps at thirty seconds, with jitter.")
        "live-muted" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex", mediaActivity = "listening", muted = true, inputLevel = 1f)
        "live-creating" -> LiveVoiceState(phase = "creating", detail = "Creating local voice task…", taskTitle = "New voice task")
        "live-connecting" -> LiveVoiceState(phase = "connecting", detail = "Connecting…", taskTitle = "Voice with Codex")
        "live-reconnecting" -> LiveVoiceState(phase = "reconnecting", detail = "Connection interrupted…", taskTitle = "Voice with Codex")
        "live-connected" -> LiveVoiceState(phase = "live", taskTitle = "Voice with Codex")
        "live-muted-speaking" -> LiveVoiceState(phase = "live", muted = true, outputLevel = .6f, mediaActivity = "speaking")
        "live-idle", "live-ready" -> LiveVoiceState(taskTitle = "Voice with Codex")
        else -> null
    }?.let { if (it.phase == "creating") it else it.copy(taskId = "demo-build") }

    companion object {
        internal val DEMO_STATES = setOf("live-creating", "live-connecting", "live-reconnecting", "live-ready", "live-connected", "live-idle",
            "live-working", "live-speaking", "live-output-bounce", "live-permission", "live-reconnecting-permission",
            "live-listening", "live-bounce", "live-muted", "live-muted-speaking", "live-volume", "live-muted-volume", "live-volume-max", "live-volume-low")
        const val EXTRA_DEMO_COLOUR = "io.github.sirbughunter.agenticwear.DEMO_ORB_COLOUR"
        const val EXTRA_AUTO_CONNECT = "io.github.sirbughunter.agenticwear.LIVE_AUTO_CONNECT"
    }
}

@Composable
private fun CallInProgress(
    state: LiveVoiceState,
    title: String,
    palette: io.github.sirbughunter.agenticwear.ui.OrbPalette,
    hasDot: Boolean,
    controlsEnabled: Boolean,
    canOpenTask: Boolean,
    onOpenTask: () -> Unit,
    onReviewApproval: () -> Unit,
    playbackGain: Float,
    onPlaybackGain: (Float) -> Unit,
    onMute: () -> Unit,
    onEnd: () -> Unit,
    onHome: () -> Unit,
    pinVolume: Boolean = false,
) {
    val haptics = LocalHapticFeedback.current
    // Playback volume: the right-edge button and the crown show a level indicator that fades after 2 s.
    var gain by remember { mutableFloatStateOf(clampPlaybackGain(playbackGain)) }
    var indicatorShown by remember { mutableStateOf(pinVolume) }
    var bump by remember { mutableIntStateOf(0) }
    LaunchedEffect(indicatorShown, bump) { if (indicatorShown && !pinVolume) { kotlinx.coroutines.delay(2000); indicatorShown = false } }
    val indicatorAlpha by androidx.compose.animation.core.animateFloatAsState(if (indicatorShown) 1f else 0f,
        androidx.compose.animation.core.tween(if (indicatorShown) 150 else 250), label = "volume indicator")
    val setGain: (Float) -> Unit = { requested ->
        val g = clampPlaybackGain(requested)
        if (g != gain) { gain = g; onPlaybackGain(g) }
        indicatorShown = true; bump++
    }
    val percent = (gain * 100f).roundToInt()
    val crownFocus = remember { FocusRequester() }
    var crownTravel by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) { runCatching { crownFocus.requestFocus() } }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .onRotaryScrollEvent { event ->
                crownTravel += event.verticalScrollPixels
                val steps = (crownTravel / CROWN_STEP_PX).toInt()
                if (steps != 0) { crownTravel -= steps * CROWN_STEP_PX; setGain(stepPlaybackGain(gain, steps)) }
                true
            }
            .focusRequester(crownFocus).focusable(),
    ) {
        val w = maxWidth
        val h = maxHeight
        // A Dot call keeps the figure exactly where the home screen draws it (see CallDotLayer).
        val round = androidx.compose.ui.platform.LocalConfiguration.current.isScreenRound
        val headerTop = io.github.sirbughunter.agenticwear.ui.awHeaderTop(h)
        // Square screens have no bezel curve at the bottom, so the call row can sit lower.
        val controlsBottom = if (round) h * 0.12f else h * 0.05f
        val controlsTop = h - controlsBottom - 48.dp
        val dotSlot = io.github.sirbughunter.agenticwear.ui.homeFigureSlot(w, h)
        // Caption, or the task in progress, under the orb.
        val under = when {
            state.caption.isNotBlank() -> state.caption
            state.taskDetail.isNotBlank() && state.taskDetail != state.activityLabel() -> state.taskDetail
            else -> ""
        }
        // The orb fills the free height between the header block and the caption/controls (40 dp floor, 0.3 w cap);
        // with a caption it leaves room for it, without one it grows back and glides.
        val withCaption = under.isNotBlank() && state.approvalId == null
        val orbFit = if (withCaption) controlsTop - 4.dp - 15.dp - 6.dp - (headerTop + 30.dp) else controlsTop - (headerTop + 34.dp) - 12.dp
        val orbTargetSize = if (hasDot) dotSlot.size * .86f else minOf(w * 0.3f, orbFit).coerceAtLeast(40.dp)
        val orb by androidx.compose.animation.core.animateDpAsState(orbTargetSize,
            androidx.compose.animation.core.tween(450, easing = io.github.sirbughunter.agenticwear.ui.AwEase), label = "orb size")
        // The orb sits centred between the header and the call controls, and glides up only as far as a caption needs.
        val centred = (headerTop + 36.dp + controlsTop) / 2
        val orbTarget = when {
            hasDot -> dotSlot.centerY - 6.dp
            under.isNotBlank() && state.approvalId == null ->
                maxOf(minOf(centred, controlsTop - 4.dp - 15.dp - 6.dp - orb / 2), headerTop + 30.dp + orb / 2)
            else -> centred
        }
        val orbCenterY by androidx.compose.animation.core.animateDpAsState(orbTarget,
            androidx.compose.animation.core.tween(450, easing = io.github.sirbughunter.agenticwear.ui.AwEase), label = "orb centre")
        Column(
            Modifier.align(Alignment.TopCenter).padding(top = headerTop).padding(horizontal = w * 0.17f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The header is the labelled Open task action now that the call row has no fourth button.
            Text(title, style = AwType.Title.copy(fontSize = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                modifier = Modifier.clickable(enabled = canOpenTask, role = Role.Button, onClickLabel = "Open task", onClick = onOpenTask))
            if (state.postsSpeechToChat) Text("Speech is posted to this chat", style = AwType.Micro)
            CallDurationText(state)
            val label = state.activityLabel()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                when {
                    state.phase == "reconnecting" -> { StatusIndicator(StatusKind.Attention); Text("Reconnecting…", color = Aw.Attention, fontSize = 11.sp) }
                    state.phase == "creating" -> ShimmerText("Creating task", fontSize = 11.sp)
                    state.phase == "connecting" -> ShimmerText("Connecting", fontSize = 11.sp)
                    state.labelShimmers() -> ShimmerText(label, fontSize = 11.sp)
                    else -> Text(label, style = AwType.Caption, maxLines = 1)
                }
            }
        }
        if (!hasDot && state.approvalId == null) CloudOrb(
            palette = palette,
            mode = state.orbMode(),
            userLevel = if (state.muted) 0f else state.inputLevel,
            agentLevel = state.outputLevel,
            description = state.activityLabel(),
            modifier = Modifier.offset(x = (w - orb) / 2, y = orbCenterY - orb / 2).size(orb),
        )
        // The permission button and the caption fade in and out rather than popping.
        androidx.compose.animation.AnimatedVisibility(
            visible = state.approvalId != null,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = w * .12f),
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240)) +
                androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(320, easing = io.github.sirbughunter.agenticwear.ui.AwEase), initialScale = .92f),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
        ) { AwPillButton("Review permission", onReviewApproval) }
        val lastUnder = remember { arrayOf("") }
        if (under.isNotBlank()) lastUnder[0] = under
        androidx.compose.animation.AnimatedVisibility(
            visible = state.approvalId == null && under.isNotBlank(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = minOf(orbCenterY + orb / 2 + 6.dp, controlsTop - 4.dp - 15.dp)).padding(horizontal = w * 0.15f),
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(260)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(220)),
        ) {
            Text(
                lastUnder[0],
                color = if (state.outputLevel > .01f || state.mediaActivity == "speaking") Aw.Text else Aw.TextSecondary,
                fontSize = 11.5.sp, lineHeight = 14.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
        }
        // Volume level centred on the left edge; its toggle button sits on the right, level with the orb.
        if (indicatorAlpha > .001f) LiveVolumeIndicator(gain, round, h / 2, Modifier.fillMaxSize().graphicsLayer { alpha = indicatorAlpha })
        val volumeInset = 14.dp // the 40 dp circle's right edge is 14 dp in (its 48 dp touch box reaches 10 dp)
        AwCircleButton(
            if (gain <= 0f) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
            (if (gain <= 0f) "Playback off, Playback volume 0 percent" else "Playback volume $percent percent") + if (state.muted) ", microphone muted" else "",
            onClick = { if (indicatorShown) indicatorShown = false else { indicatorShown = true; bump++ } },
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onMute()
            },
            onLongClickLabel = if (state.muted) "Unmute microphone" else "Mute microphone",
            modifier = Modifier.offset(x = w - volumeInset - 44.dp, y = orbCenterY - 24.dp),
            size = 40.dp, container = if (indicatorShown) Aw.Text else Aw.SurfaceHigh, content = if (indicatorShown) Aw.OnPrimary else Aw.Text,
            bordered = false, enabled = controlsEnabled && state.phase != "creating",
        )
        // Muted badge on the button's top-left edge (overlaps it by about a third).
        androidx.compose.animation.AnimatedVisibility(
            visible = state.muted,
            modifier = Modifier.offset(x = w - volumeInset - 40.dp - 2.dp, y = orbCenterY - 22.dp),
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(150)) + androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(150)),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150)) + androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(150)),
        ) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(Aw.Text), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.MicOff, contentDescription = null, tint = Aw.OnPrimary, modifier = Modifier.size(11.dp))
            }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).padding(bottom = controlsBottom),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AwCircleButton(
                Icons.Rounded.CallEnd, if (state.phase in setOf("creating", "connecting")) "Cancel voice startup" else "End call",
                onClick = { haptics.performHapticFeedback(HapticFeedbackType.Reject); onEnd() },
                size = 48.dp, container = Aw.End, content = Color.White, bordered = false, enabled = controlsEnabled,
            )
            AwCircleButton(
                Icons.Rounded.Home, "Go to Home, call continues",
                onClick = { haptics.performHapticFeedback(HapticFeedbackType.ToggleOn); onHome() },
                size = 48.dp, container = Aw.SurfaceHigh, content = Aw.Text, bordered = false,
            )
        }
    }
}

/** Crown travel, in pixels, that moves playback by one tenth; physical tuning remains pending. */
private const val CROWN_STEP_PX = 30f

/** Left-edge volume level: a bezel arc on round, a straight line on square; top = max. Even 3.5 dp stroke, fill grows upward from a rounded bottom. */
@Composable
private fun LiveVolumeIndicator(gain: Float, round: Boolean, centreY: Dp, modifier: Modifier) {
    androidx.compose.foundation.Canvas(modifier) {
        val stroke = 3.5.dp.toPx()
        val trackColor = Color(0xFF5C5C5C)
        val fillColor = Color(0xFFE8E8E8)
        fun geo(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(x, y)
        if (round) {
            // Left bezel arc, concentric, centreline 6 dp in, 44° sweep; angles run clockwise so 158°-mid is the bottom end.
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = cx - 6.dp.toPx()
            val mid = Math.toDegrees(kotlin.math.asin(((centreY.toPx() - cy) / r).toDouble().coerceIn(-1.0, 1.0))).toFloat()
            val topLeft = androidx.compose.ui.geometry.Offset(cx - r, cy - r)
            val arcSize = androidx.compose.ui.geometry.Size(2f * r, 2f * r)
            fun endAt(deg: Float) = androidx.compose.ui.geometry.Offset(
                cx + r * kotlin.math.cos(Math.toRadians(deg.toDouble())).toFloat(), cy + r * kotlin.math.sin(Math.toRadians(deg.toDouble())).toFloat())
            drawArc(trackColor, 158f - mid, 44f, false, topLeft, arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            if (gain > 0f) {
                // Flat moving end, rounded fixed bottom end (and rounded top when full) so it matches the track's caps.
                drawArc(fillColor, 158f - mid, 44f * gain, false, topLeft, arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Butt))
                drawCircle(fillColor, stroke / 2f, endAt(158f - mid))
                if (gain >= 1f) drawCircle(fillColor, stroke / 2f, endAt(202f - mid))
            }
            return@Canvas
        }
        val len = size.height * .36f
        val top = centreY.toPx() - len / 2f
        val x = 8.dp.toPx()
        val cxs = x + stroke / 2f
        drawRoundRect(trackColor, geo(x, top), androidx.compose.ui.geometry.Size(stroke, len), androidx.compose.ui.geometry.CornerRadius(stroke / 2f))
        if (gain > 0f) {
            val fillTop = top + (len - stroke) * (1f - gain) + stroke / 2f
            val bottomCentre = top + len - stroke / 2f
            if (bottomCentre > fillTop) drawRect(fillColor, geo(x, fillTop), androidx.compose.ui.geometry.Size(stroke, bottomCentre - fillTop))
            drawCircle(fillColor, stroke / 2f, geo(cxs, bottomCentre))
            if (gain >= 1f) drawCircle(fillColor, stroke / 2f, geo(cxs, top + stroke / 2f))
        }
    }
}

@Composable
private fun CallIdle(
    state: LiveVoiceState,
    title: String,
    palette: io.github.sirbughunter.agenticwear.ui.OrbPalette,
    hasDot: Boolean,
    canConnect: Boolean,
    cooldownSeconds: Int,
    creating: Boolean,
    canCreate: Boolean,
    cloudChat: Boolean,
    canOpenTask: Boolean,
    onStart: () -> Unit,
    onCreateTask: () -> Unit,
    onOpenTask: () -> Unit,
    onUsePhonon: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A Dot is drawn by CallDotLayer at the home screen's position; leave room for it here.
        val dotSlot = io.github.sirbughunter.agenticwear.ui.homeFigureSlot(maxWidth, maxHeight)
        val dotBottom = dotSlot.centerY + dotSlot.size * .86f / 2 + 14.dp
        val headerTop = maxHeight * .105f
        AwScrollColumn(topPadding = if (hasDot) headerTop else 30.dp, bottomPadding = 76.dp) {
            if (hasDot) {
                Text(title, style = AwType.Title.copy(fontSize = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                Spacer(Modifier.height((dotBottom - headerTop - 24.dp).coerceAtLeast(0.dp)))
            } else {
                Text("Live voice", style = AwType.Title)
                Text(title, style = AwType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                CloudOrb(palette, if (state.phase == "error") OrbMode.Disabled else OrbMode.Idle, 0f, 0f, Modifier.padding(vertical = 4.dp).size(58.dp))
            }
            val message = when {
                cooldownSeconds > 0 -> "Please wait ${cooldownSeconds}s before reconnecting. Browser readiness is checked when connecting."
                !BuildConfig.LIVE_VOICE_RUNTIME -> "This build doesn’t include the live voice runtime."
                state.phase == "error" -> state.detail
                state.phase == "ending" -> "Ending call…"
                else -> state.detail
            }
            CallDurationText(state)
            Text(message, color = if (state.phase == "error" && cooldownSeconds == 0) Aw.ErrorText else Aw.TextSecondary, fontSize = 11.sp, lineHeight = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            AwSectionLabel("Options")
            AwRowCard(onClick = onCreateTask, enabled = canCreate) {
                Icon(Icons.Rounded.Add, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(17.dp))
                AwRowText(if (creating) "Creating task…" else "New voice task", "Empty Codex task in the bridge’s default folder", Modifier.weight(1f))
            }
            AwRowCard(onClick = onOpenTask, enabled = canOpenTask) {
                Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(16.dp))
                AwRowText("Open task", null, Modifier.weight(1f))
            }
            AwRowCard(onClick = onUsePhonon) {
                Icon(Icons.Rounded.Mic, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(16.dp))
                AwRowText("Use Phonon dictation", "Runs on your Mac when live voice is unavailable", Modifier.weight(1f))
            }
            Text(if (cloudChat) "In companion mode, your spoken words are posted to this chat." else "Uses Codex’s live voice connection. Account availability is checked when connecting. Your dot isn’t linked to this connection.",
                style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
        }
        AwEdgeButton(
            label = if (cooldownSeconds > 0) "Check in ${cooldownSeconds}s" else if (state.phase == "error") "Try again" else "Start call",
            enabled = canConnect,
            onClick = onStart,
        )
    }
}

/**
 * The call's Dot, drawn once above the cross-fading idle/in-progress layouts so it never fades or
 * resizes. It sits exactly where the home screen draws it: 0.4 × 0.86 of the width, centred at 42.5% height.
 */
@Composable
private fun CallDotLayer(avatar: io.github.sirbughunter.agenticwear.ui.DotAvatar, state: LiveVoiceState) {
    val mode = state.orbMode()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val slot = io.github.sirbughunter.agenticwear.ui.homeFigureSlot(maxWidth, maxHeight)
        val figure = slot.size * .86f
        io.github.sirbughunter.agenticwear.ui.DotCallFigure(
            avatar = avatar,
            mood = mode.toDotMood(),
            connecting = mode == OrbMode.Connecting || mode == OrbMode.Reconnecting,
            userLevel = if (state.muted) 0f else state.inputLevel,
            agentLevel = state.outputLevel,
            modifier = Modifier.offset(x = (maxWidth - figure) / 2, y = slot.centerY - figure / 2).size(figure)
                .semantics { contentDescription = state.activityLabel() },
        )
    }
}

/** UI-only ticker: no service wakeup or network request is added. */
@Composable
private fun CallDurationText(state: LiveVoiceState) {
    var now by remember(state.connectedAtElapsedMs) { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(state.connectedAtElapsedMs, state.finishedDurationMs) {
        if (state.connectedAtElapsedMs == null || state.finishedDurationMs != null) return@LaunchedEffect
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(1000)
        }
    }
    liveCallDurationMs(state.connectedAtElapsedMs, state.finishedDurationMs, now)?.let {
        Text("${if (state.finishedDurationMs != null) "Last call · " else ""}${formatLiveCallDuration(it)}",
            style = AwType.Caption, fontSize = 11.sp, maxLines = 1, textAlign = TextAlign.Center)
    }
}
