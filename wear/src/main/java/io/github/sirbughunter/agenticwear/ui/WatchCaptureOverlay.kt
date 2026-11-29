package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.FollowUpAction
import androidx.compose.foundation.layout.Spacer
import io.github.sirbughunter.agenticwear.data.AppPreferences
import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import io.github.sirbughunter.agenticwear.data.forDestination
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.data.UnconfirmedWatchCapture
import io.github.sirbughunter.agenticwear.data.watchTimings
import io.github.sirbughunter.agenticwear.data.WatchCaptureReplyResult
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.voice.CaptureNotePhase
import io.github.sirbughunter.agenticwear.voice.VoiceLoopPhase
import io.github.sirbughunter.agenticwear.voice.VoiceSessionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun WatchCaptureOverlay(
    state: WearUiState,
    onDotAngleChanged: (Float) -> Unit,
    onPrepareVoiceNote: () -> Unit,
    onUploadCapture: suspend (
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
    ) -> Result<WatchCaptureReplyResult>,
    privacyMaskEnabled: Boolean = state.watchCapturePrivacyMask,
    onPrivacyMaskActiveChanged: (Boolean) -> Unit = {},
    feedbackCaptureMode: Boolean = false,
    onCancelFeedbackCapture: () -> Unit = {},
    onFeedbackCaptureReady: (CapturedWatchMedia, String) -> Unit = { _, _ -> },
    onSubmitFeedback: suspend (
        note: String,
        screenLabel: String,
        privacyMasked: Boolean,
        media: CapturedWatchMedia,
        beforePublish: () -> Unit,
    ) -> Result<io.github.sirbughunter.agenticwear.data.FeedbackSubmissionResult> = { _, _, _, _, _ -> Result.failure(IllegalStateException("Unavailable")) },
) {
    if (!feedbackCaptureMode && (!state.isPaired || !state.watchCaptureEnabled)) {
        return
    }
    val context = LocalContext.current
    val activity = remember(context) { context.findWatchActivity() }
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val view = LocalView.current
    var maskFrame by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Unit>?>(null) }
    val maskedWindow = LocalPrivacyMask.current
    DisposableEffect(maskedWindow, maskFrame, view) {
        val pending = maskFrame
        val observer = view.viewTreeObserver
        val timeout = Runnable { pending?.completeExceptionally(IllegalStateException("Private frame did not render")) }
        val committed = Runnable {
            view.removeCallbacks(timeout)
            pending?.complete(Unit)
        }
        if (maskedWindow && pending != null) {
            observer.registerFrameCommitCallback(committed)
            view.postDelayed(timeout, 2_000L)
            view.invalidate()
        }
        onDispose {
            view.removeCallbacks(timeout)
            if (observer.isAlive) observer.unregisterFrameCommitCallback(committed)
        }
    }
    fun setCaptureMask(enabled: Boolean): kotlinx.coroutines.CompletableDeferred<Unit>? {
        maskFrame?.cancel()
        val pending = if (enabled) {
            check(view.isHardwareAccelerated) { "Private capture needs a hardware-rendered window" }
            kotlinx.coroutines.CompletableDeferred<Unit>()
        } else null
        maskFrame = pending
        onPrivacyMaskActiveChanged(enabled)
        return pending
    }
    val scope = rememberCoroutineScope()

    val dotAngleState = remember {
        mutableFloatStateOf(normalizeWatchCaptureDotAngleDeg(state.watchCaptureDotAngleDeg))
    }
    var dotAngleDeg by dotAngleState
    LaunchedEffect(state.watchCaptureDotAngleDeg) {
        dotAngleState.floatValue = normalizeWatchCaptureDotAngleDeg(state.watchCaptureDotAngleDeg)
    }
    var dotFocused by remember { mutableStateOf(false) }
    var shutterHidden by remember { mutableStateOf(false) }
    var flashAlpha by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }

    var clipRecorder by remember { mutableStateOf<WatchClipRecorder?>(null) }
    var recordingClip by remember { mutableStateOf(false) }
    var recordingMasked by remember { mutableStateOf(false) }
    var recordingStartMs by remember { mutableLongStateOf(0L) }
    var recordingElapsedMs by remember { mutableLongStateOf(0L) }

    var pendingCapture by remember { mutableStateOf<CapturedWatchMedia?>(null) }
    // Captures added before the newest one; they all go in the same message.
    var earlierCaptures by remember { mutableStateOf(emptyList<CapturedWatchMedia>()) }
    // The sheet steps aside while you take the next one.
    var addingCapture by remember { mutableStateOf(false) }
    var browsingAttachments by remember { mutableStateOf(false) }
    var viewingAttachment by remember { mutableStateOf<CapturedWatchMedia?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    // Captures the Mac already holds from an interrupted send; a retry does not upload them again.
    var heldIds by remember { mutableStateOf(emptySet<String>()) }
    // Stays the same while captures are added, so choices made for this message survive.
    var draftId by remember { mutableStateOf("") }
    // The chat this capture goes to when you picked one; null keeps the default (the open chat, else the fallback).
    var chosenDest by remember { mutableStateOf<WatchCaptureDestination?>(null) }
    var pickingDest by remember { mutableStateOf(false) }
    var showAllDest by remember { mutableStateOf(false) }
    var voiceNoteText by remember { mutableStateOf<String?>(null) }
    var noteError by remember { mutableStateOf<String?>(null) }
    var noteNotice by remember { mutableStateOf<String?>(null) }
    var voiceEditing by remember { mutableStateOf(false) }
    var editChoices by remember { mutableStateOf<List<String>>(emptyList()) }
    // While you dictate, a capture waits: its sheet opens once the dictation is done, with that dictation attached.
    val dictating = state.recording || state.transcribing
    var capturedAtWallMs by remember { mutableLongStateOf(0L) }
    var capturedScreenLabel by remember { mutableStateOf<String?>(null) }
    var attachedDictation by remember { mutableStateOf<io.github.sirbughunter.agenticwear.data.DictationTraceLog.Entry?>(null) }
    var viewingDictation by remember { mutableStateOf(false) }

    var activeSend by remember { mutableStateOf<WatchCaptureSend?>(null) }
    val sending = activeSend != null
    var unconfirmedDestination by remember { mutableStateOf<String?>(null) }
    var confirmNewVoiceNote by remember { mutableStateOf(false) }
    var sendProgress by remember { mutableStateOf("") }
    var uploadError by remember { mutableStateOf<String?>(null) }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var confirmationMessage by remember { mutableStateOf("") }
    var confirmationVisible by remember { mutableStateOf(false) }
    var confirmationEvent by remember { mutableLongStateOf(0L) }

    val captureNote by VoiceSessionService.captureNoteState.collectAsStateWithLifecycle()
    var transcribingElapsedMs by remember { mutableStateOf<Long?>(null) }

    val latestState by rememberUpdatedState(state)
    // The dot's gesture handler outlives recompositions. Captures must follow the current
    // feedback mode and mask setting, not the values from when the dot first appeared.
    val feedbackMode by rememberUpdatedState(feedbackCaptureMode)
    val maskCaptures by rememberUpdatedState(privacyMaskEnabled)
    val deliverFeedbackCapture by rememberUpdatedState(onFeedbackCaptureReady)
    val destinations = remember(
        state.screen,
        state.selectedThreadId,
        state.chat?.title,
        state.watchCaptureDefaultThreadId,
        state.watchCaptureDefaultThreadTitle,
        state.sessions,
        pendingCapture,
    ) {
        resolveWatchCaptureDestinations(
            screen = state.screen,
            openThreadId = state.selectedThreadId,
            openChatTitle = state.chat?.title,
            defaultThreadId = state.watchCaptureDefaultThreadId,
            defaultThreadTitle = state.watchCaptureDefaultThreadTitle,
            sessions = state.sessions,
        )
    }
    val activeDest = chosenDest ?: destinations.first
    var crossChatConfirmed by remember(draftId, attachedDictation?.requestId, activeDest.threadId) { mutableStateOf(false) }
    // A model switch for this capture only; another destination or capture starts from the chat's own model again.
    var captureModel by remember(draftId, activeDest.threadId) {
        mutableStateOf<io.github.sirbughunter.agenticwear.model.T3Choice?>(null)
    }
    var pickingModel by remember(draftId, activeDest.threadId) { mutableStateOf(false) }
    val bundleOffer = remember(draftId, addingCapture) { AppPreferences(context).captureAttachmentLimit }
    val attachmentLimit = captureAttachmentLimit(activeDest,
        state.sessions.firstOrNull { it.id == activeDest.threadId }?.source, bundleOffer)
    val modelChat = state.sessions.firstOrNull { it.id == activeDest.threadId && it.source == "t3" }?.t3
    // Permissions are left to the chat: this picker changes the model, effort and speed of the next turn only.
    val modelCatalog = state.t3Catalog?.takeIf { it.captureSelection && modelChat != null }
        ?.let { catalog -> catalog.copy(providers = catalog.providers.map { it.copy(runtimeModes = emptyList()) }) }

    fun cleanupPending() {
        VoiceSessionService.cancelCaptureNote(context)
        VoiceSessionService.clearCaptureNote()
        voiceNoteText = null
        noteError = null
        noteNotice = null
        voiceEditing = false
        editChoices = emptyList()
        attachedDictation = null
        viewingDictation = false
        capturedScreenLabel = null
        pendingCapture?.cleanup()
        pendingCapture = null
        earlierCaptures.forEach { it.cleanup() }
        earlierCaptures = emptyList()
        addingCapture = false; browsingAttachments = false; viewingAttachment = null; confirmDiscard = false
        heldIds = emptySet()
        confirmNewVoiceNote = false
        unconfirmedDestination = null
        uploadError = null
        sendProgress = ""
        chosenDest = null; pickingDest = false; showAllDest = false
    }

    fun showToast(message: String) {
        confirmationVisible = false
        toastMessage = message
    }

    fun showConfirmation(message: String) {
        toastMessage = null
        confirmationMessage = message
        confirmationVisible = true
        confirmationEvent++
    }

    LaunchedEffect(confirmationEvent) {
        if (confirmationEvent != 0L) {
            delay(1_700L)
            confirmationVisible = false
        }
    }

    val keepAwake = recordingClip || sending ||
        captureNote.phase == CaptureNotePhase.RECORDING ||
        captureNote.phase == CaptureNotePhase.TRANSCRIBING
    DisposableEffect(view, keepAwake) {
        val prev = view.keepScreenOn
        if (keepAwake) view.keepScreenOn = true
        onDispose { view.keepScreenOn = prev }
    }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(2_200L)
            toastMessage = null
        }
    }

    LaunchedEffect(recordingClip) {
        if (recordingClip) {
            while (recordingClip) {
                recordingElapsedMs = (SystemClock.elapsedRealtime() - recordingStartMs).coerceIn(0L, WATCH_CAPTURE_MAX_DURATION_MS)
                delay(120L)
            }
        } else {
            recordingElapsedMs = 0L
        }
    }

    LaunchedEffect(captureNote.phase, captureNote.startedAtElapsedRealtime) {
        if (captureNote.phase == CaptureNotePhase.TRANSCRIBING) {
            val start = captureNote.startedAtElapsedRealtime ?: SystemClock.elapsedRealtime()
            while (true) {
                transcribingElapsedMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                delay(100L)
            }
        } else {
            transcribingElapsedMs = null
        }
    }

    LaunchedEffect(pendingCapture, captureNote.phase, captureNote.requestId) {
        if (pendingCapture == null) return@LaunchedEffect
        when (captureNote.phase) {
            CaptureNotePhase.READY -> {
                val result = captureNote.text?.trim()?.takeIf(String::isNotBlank)
                var changed = true
                noteNotice = null
                when {
                    captureNote.edited && captureNote.choices.isNotEmpty() -> editChoices = captureNote.choices
                    captureNote.edited && (result == null || result == voiceNoteText?.trim()) -> {
                        changed = false
                        noteNotice = captureNote.notice ?: "No change made. Try saying what to change."
                    }
                    result != null -> voiceNoteText = result
                }
                noteError = null
                VoiceSessionService.clearCaptureNote()
                haptics.performHapticFeedback(if (changed) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
            }
            CaptureNotePhase.ERROR -> {
                noteError = captureNote.error ?: "Could not transcribe voice note"
                VoiceSessionService.clearCaptureNote()
                haptics.performHapticFeedback(HapticFeedbackType.Reject)
            }
            else -> Unit
        }
    }

    fun screenLabel(screen: WearScreen): String = when (screen) {
        WearScreen.CHAT -> "Chat"
        WearScreen.SETTINGS, WearScreen.SETTINGS_APPEARANCE, WearScreen.SETTINGS_VOICE, WearScreen.SETTINGS_ALERTS,
        WearScreen.SETTINGS_DOT, WearScreen.SETTINGS_UPDATES, WearScreen.SETTINGS_CHANGELOG,
        WearScreen.SETTINGS_CHANGELOG_RELEASE, WearScreen.SETTINGS_FEEDBACK, WearScreen.SETTINGS_ABOUT -> "Settings"
        WearScreen.HOME -> "Home"
        WearScreen.SESSIONS -> "Chats"
        WearScreen.ACTIVITY -> "Activity"
        WearScreen.TRANSCRIPT -> "Draft"
        WearScreen.REPLY -> "Reply"
        WearScreen.ALERT -> "Alert"
        WearScreen.PAIR -> "Pair"
    }

    fun currentScreenLabel(): String = when {
        latestState.voiceLoop != VoiceLoopPhase.IDLE -> "Voice chat"
        latestState.recording -> "Dictation · recording"
        latestState.transcribing -> "Dictation · transcribing"
        else -> screenLabel(latestState.screen)
    }

    /** A new capture: remembers when and where it was taken, and says when its sheet waits for the dictation. */
    fun holdCapture(captured: CapturedWatchMedia, presetDestination: WatchCaptureDestination? = null) {
        val labelled = captured.copy(screenLabel = currentScreenLabel())
        val previous = pendingCapture
        if (addingCapture && previous != null) {
            // One more for the same message: destination, note and model stay as they are.
            earlierCaptures = earlierCaptures + previous
            pendingCapture = labelled
            addingCapture = false
            uploadError = null
            if (latestState.recording || latestState.transcribing) showToast("Captured · review after dictation")
            return
        }
        draftId = labelled.captureId
        chosenDest = presetDestination; pickingDest = false; showAllDest = false
        voiceNoteText = null
        noteError = null
        noteNotice = null
        voiceEditing = false
        editChoices = emptyList()
        attachedDictation = null
        capturedAtWallMs = System.currentTimeMillis()
        capturedScreenLabel = labelled.screenLabel
        pendingCapture = labelled
        if (latestState.recording || latestState.transcribing) showToast("Captured · review after dictation")
    }

    LaunchedEffect(pendingCapture, dictating) {
        val captured = pendingCapture ?: return@LaunchedEffect
        if (dictating || earlierCaptures.isNotEmpty()) return@LaunchedEffect
        attachedDictation = dictationForCapture(
            io.github.sirbughunter.agenticwear.data.DictationTraceLog.latest()?.takeIf {
                it.pairBinding != null && it.pairBinding == latestState.feedbackPairingBinding
            },
            capturedAtWallMs,
            captured.privacyMasked,
            feedback = false,
        )
    }


    DisposableEffect(Unit) {
        onDispose {
            clipRecorder?.stopSampling()
            setCaptureMask(false)
            activeSend?.cancel()
            clipRecorder?.cancel()
            clipRecorder = null
            if (pendingCapture != null && VoiceSessionService.captureNoteState.value.phase in setOf(CaptureNotePhase.RECORDING, CaptureNotePhase.TRANSCRIBING)) {
                VoiceSessionService.cancelCaptureNote(context)
                VoiceSessionService.clearCaptureNote()
            }
            pendingCapture?.cleanup()
            pendingCapture = null
            earlierCaptures.forEach { it.cleanup() }
            earlierCaptures = emptyList()
        }
    }

    fun stopClipAndConfirm() {
        val active = clipRecorder ?: return
        val maskedAtStart = recordingMasked
        active.stopSampling()
        clipRecorder = null
        recordingClip = false
        recordingMasked = false
        setCaptureMask(false)
        busy = true
        scope.launch {
            try {
                val captured = active.stop().copy(privacyMasked = maskedAtStart)
                if (feedbackMode) {
                    deliverFeedbackCapture(captured, currentScreenLabel())
                } else {
                    holdCapture(captured)
                }
            } catch (error: Throwable) {
                showToast(error.message ?: "Clip capture failed")
            } finally {
                busy = false
            }
        }
    }

    fun startClipRecording() {
        if (busy || recordingClip || (pendingCapture != null && !addingCapture) || activity == null) return
        val maskClip = maskCaptures
        recordingMasked = maskClip
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        try {
            val committed = setCaptureMask(maskClip)
            lateinit var holder: WatchClipRecorder
            holder = WatchClipRecorder(context, activity, captureAudio = !maskClip) {
                if (clipRecorder === holder) stopClipAndConfirm()
            }
            clipRecorder = holder
            recordingStartMs = SystemClock.elapsedRealtime()
            recordingClip = true
            holder.start(committed)
        } catch (error: Throwable) {
            clipRecorder?.cancel()
            clipRecorder = null
            recordingClip = false
            recordingMasked = false
            setCaptureMask(false)
            showToast(error.message ?: "Could not start recording")
        }
    }

    fun snapScreenshot(
        forceMask: Boolean = maskCaptures,
        presetDestination: WatchCaptureDestination? = null,
        afterOverlayExitMs: Long = 0L,
    ) {
        if (busy || recordingClip || (pendingCapture != null && !addingCapture) || activity == null) return
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        busy = true
        scope.launch {
            try {
                shutterHidden = true
                val committed = setCaptureMask(forceMask)
                if (afterOverlayExitMs > 0L) delay(afterOverlayExitMs)
                if (committed != null) {
                    kotlinx.coroutines.withTimeout(2_000L) { committed.await() }
                } else {
                    withFrameNanos { }
                    withFrameNanos { }
                }
                val captured = captureWatchScreenshot(context, activity).copy(privacyMasked = forceMask)
                setCaptureMask(false)
                shutterHidden = false
                if (feedbackMode) {
                    deliverFeedbackCapture(captured, currentScreenLabel())
                } else {
                    flashAlpha = 0.55f
                    holdCapture(captured, presetDestination)
                    delay(140L)
                    flashAlpha = 0f
                }
            } catch (error: Throwable) {
                setCaptureMask(false)
                shutterHidden = false
                flashAlpha = 0f
                showToast(error.message ?: "Screenshot failed")
            } finally {
                busy = false
            }
        }
    }

    fun retakeMaskedForFeedback() {
        val old = pendingCapture ?: return
        if (busy || recordingClip || sending) return
        pendingCapture = null
        old.cleanup()
        snapScreenshot(forceMask = true, presetDestination = feedbackCaptureDestination(), afterOverlayExitMs = 200L)
    }

    fun sendCurrentCapture(action: FollowUpAction = FollowUpAction.DEFAULT) {
        val captured = pendingCapture ?: return
        if (activeSend != null || unconfirmedDestination != null) return
        val dest = activeDest
        val earlier = earlierCaptures
        if (earlier.size + 1 > attachmentLimit) {
            uploadError = "This destination takes one attachment. Open the stack and remove the others."
            return
        }
        val attempt = WatchCaptureSend(dest.label)
        activeSend = attempt
        uploadError = null
        sendProgress = if (isFeedbackDestination(dest)) "Posting publicly…" else "Sending…"
        val attachedNote = voiceNoteText
        val screenName = captured.screenLabel ?: capturedScreenLabel ?: currentScreenLabel()
        val dictation = attachedDictation?.takeUnless { isFeedbackDestination(dest) }?.forDestination(dest.threadId, crossChatConfirmed)
        val chosenModel = captureModel?.takeIf { modelCatalog != null }
        attempt.start(scope) {
            if (isFeedbackDestination(dest)) {
                val result = onSubmitFeedback(
                    attachedNote.orEmpty(),
                    screenName,
                    captured.privacyMasked,
                    captured,
                    { attempt.beforeSendPart(true) },
                )
                if (activeSend !== attempt) return@start
                activeSend = null
                result.onSuccess { posted ->
                    cleanupPending()
                    val num = posted.issueNumber?.let { " (#$it)" }.orEmpty()
                    showConfirmation("Posted publicly$num")
                }.onFailure { error ->
                    sendProgress = ""
                    if (error is io.github.sirbughunter.agenticwear.data.FeedbackDeliveryUnconfirmed) unconfirmedDestination = dest.label
                    else uploadError = error.message ?: "Could not post feedback"
                }
                return@start
            }
            val count = earlier.size + 1
            // The earlier captures wait on the Mac; only the last upload delivers anything.
            for ((position, item) in earlier.withIndex()) {
                if (item.captureId in heldIds) continue
                sendProgress = "Sending ${position + 1} of $count…"
                val held = onUploadCapture(item, null, item.screenLabel ?: screenName, null, null, FollowUpAction.DEFAULT,
                    null, CaptureBundle(hold = true), { attempt.beforeSendPart(false) }) { _, _ -> }
                if (activeSend !== attempt) return@start
                held.exceptionOrNull()?.let { error ->
                    activeSend = null
                    sendProgress = ""
                    uploadError = error.message ?: "Could not send capture"
                    return@start
                }
                heldIds = heldIds + item.captureId
            }
            if (count > 1) sendProgress = "Sending $count of $count…"
            val result = onUploadCapture(
                captured,
                dest.threadId,
                screenName,
                attachedNote,
                dictation,
                action,
                chosenModel,
                CaptureBundle(attachmentIds = earlier.map { it.captureId }),
                attempt::beforeSendPart,
            ) { index, total ->
                scope.launch {
                    if (activeSend === attempt) {
                        sendProgress = if (count > 1) "Sending $count of $count…"
                            else if (total > 1) "Sending $index/$total…" else "Sending…"
                    }
                }
            }
            if (activeSend !== attempt) return@start
            activeSend = null
            result.onSuccess { reply ->
                cleanupPending()
                showConfirmation(if (reply.delivered) "Sent to ${dest.label}" else "Saved on Mac")
            }.onFailure { error ->
                sendProgress = ""
                // The Mac may have refused because it no longer holds one: the next try uploads them all again.
                heldIds = emptySet()
                if (error is UnconfirmedWatchCapture) {
                    unconfirmedDestination = dest.label
                } else uploadError = error.message ?: "Could not send capture"
            }
        }
    }

    fun dismissCapture() {
        val attempt = activeSend
        if (attempt == null) {
            cleanupPending()
            return
        }
        activeSend = null
        if (attempt.cancel()) {
            sendProgress = ""
            unconfirmedDestination = attempt.destination
        } else {
            cleanupPending()
            showToast("Send cancelled")
        }
    }

    /** Closing a message with several captures asks first: one swipe should not lose them all. */
    fun requestDismiss() {
        if (activeSend == null && unconfirmedDestination == null && earlierCaptures.isNotEmpty()) confirmDiscard = true
        else dismissCapture()
    }

    fun removeAttachment(item: CapturedWatchMedia) {
        if (activeSend != null) return
        if (item.captureId == pendingCapture?.captureId) {
            val previous = earlierCaptures.lastOrNull() ?: return cleanupPending()
            earlierCaptures = earlierCaptures.dropLast(1)
            pendingCapture = previous
        } else earlierCaptures = earlierCaptures.filterNot { it.captureId == item.captureId }
        item.cleanup()
        uploadError = null
        if (earlierCaptures.isEmpty()) browsingAttachments = false
    }

    fun beginVoiceNote(edit: Boolean) {
        if (pendingCapture == null || sending || captureNote.phase == CaptureNotePhase.RECORDING || captureNote.phase == CaptureNotePhase.TRANSCRIBING) return
        val editBase = if (edit) voiceNoteText?.takeIf(String::isNotBlank) ?: return else null
        onPrepareVoiceNote()
        noteError = null
        noteNotice = null
        uploadError = null
        voiceEditing = edit
        runCatching {
            VoiceSessionService.beginCaptureNote(context, editBase = editBase)
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }.onFailure { error ->
            noteError = error.message ?: "Microphone unavailable"
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
        }
    }

    var permissionForEdit by remember { mutableStateOf(false) }
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginVoiceNote(permissionForEdit) else noteError = "Allow microphone access to use a voice note"
    }

    fun launchVoiceNote(edit: Boolean) {
        permissionForEdit = edit
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) beginVoiceNote(edit) else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val dotSizeDp = 30.dp
        val dotSizePx = with(density) { dotSizeDp.toPx() }
        val rimRadiusPx = (minOf(widthPx, heightPx) / 2f - with(density) { 21.dp.toPx() }).coerceAtLeast(36f)
        val cx = widthPx / 2f
        val cy = heightPx / 2f

        // Recording progress ring + REC pill (non-blocking so user can keep interacting with app)
        if (recordingClip) {
            val progress = (recordingElapsedMs.toFloat() / WATCH_CAPTURE_MAX_DURATION_MS.toFloat()).coerceIn(0f, 1f)
            Canvas(Modifier.fillMaxSize()) {
                val inset = 2.5.dp.toPx()
                val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
                drawArc(
                    color = Color(0x40FF5C5C),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = 4.dp.toPx()),
                )
                drawArc(
                    color = Color(0xFFFF5C5C),
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(CircleShape)
                    .background(Color(0xE8240B0D))
                    .border(1.dp, Color(0x99FF5C5C), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFFF5C5C)))
                Text(
                    if (recordingMasked) "PRIVATE REC ${formatCaptureDuration(recordingElapsedMs)}"
                    else "REC ${formatCaptureDuration(recordingElapsedMs)}",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFFFD0D0),
                )
            }
        }

        if (feedbackCaptureMode && !recordingClip && pendingCapture == null && !shutterHidden) {
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(CircleShape)
                    .background(Aw.Surface)
                    .border(1.dp, Aw.Working.copy(alpha = 0.6f), CircleShape)
                    .clickable(role = Role.Button) { onCancelFeedbackCapture() }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Rounded.PhotoCamera, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(11.dp))
                Text("Feedback · tap shot / hold clip · ✕", fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Text, maxLines = 1)
            }
        }

        if (addingCapture && !recordingClip && !shutterHidden) {
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(CircleShape)
                    .background(Aw.Surface)
                    .border(1.dp, Aw.Working.copy(alpha = 0.6f), CircleShape)
                    .clickable(role = Role.Button) { addingCapture = false }
                    .semantics { contentDescription = "Stop adding and go back" }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Rounded.PhotoCamera, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(11.dp))
                Text("Add · tap shot / hold clip · ✕", fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Text, maxLines = 1)
            }
        }

        // Movable dimmed edge dot (taps for shot, holds for up to 60s clip, drags around rim)
        if ((pendingCapture == null || addingCapture) && !shutterHidden && widthPx > 0f && heightPx > 0f) {
            val dragThresholdPx = with(density) { 6.dp.toPx() }
            val safeAngleDeg = normalizeWatchCaptureDotAngleDeg(dotAngleDeg)
            val rad = Math.toRadians(safeAngleDeg.toDouble())
            val targetX = (cx + rimRadiusPx * cos(rad).toFloat()).coerceIn(dotSizePx / 2f, (widthPx - dotSizePx / 2f).coerceAtLeast(dotSizePx / 2f))
            val targetY = (cy + rimRadiusPx * sin(rad).toFloat()).coerceIn(dotSizePx / 2f, (heightPx - dotSizePx / 2f).coerceAtLeast(dotSizePx / 2f))
            val pulseAlpha = if (recordingClip && !LocalMotionPaused.current) {
                val tr = rememberInfiniteTransition(label = "recDotPulse")
                val v by tr.animateFloat(
                    initialValue = 0.78f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(700, easing = LinearEasing), RepeatMode.Reverse),
                    label = "recAlpha",
                )
                v
            } else if (recordingClip || dotFocused) 1f else 0.56f

            Box(
                Modifier
                    .offset {
                        IntOffset(
                            (targetX - dotSizePx / 2f).roundToInt(),
                            (targetY - dotSizePx / 2f).roundToInt(),
                        )
                    }
                    .size(dotSizeDp)
                    // Input lives on the dot itself: a full-screen sibling layer would win every hit
                    // test and block the Watch screen underneath. The finger is tracked in screen space
                    // by summing per-event deltas, which stay correct while this node moves with the dot.
                    .pointerInput(rimRadiusPx, cx, cy, widthPx, heightPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            dotFocused = true
                            val startAngle = normalizeWatchCaptureDotAngleDeg(dotAngleState.floatValue)
                            val startRad = Math.toRadians(startAngle.toDouble())
                            val dotCenterX = (cx + rimRadiusPx * cos(startRad).toFloat()).coerceIn(dotSizePx / 2f, (widthPx - dotSizePx / 2f).coerceAtLeast(dotSizePx / 2f))
                            val dotCenterY = (cy + rimRadiusPx * sin(startRad).toFloat()).coerceIn(dotSizePx / 2f, (heightPx - dotSizePx / 2f).coerceAtLeast(dotSizePx / 2f))
                            val grabOffsetX = down.position.x - dotSizePx / 2f
                            val grabOffsetY = down.position.y - dotSizePx / 2f
                            val startX = dotCenterX + grabOffsetX
                            val startY = dotCenterY + grabOffsetY
                            var fingerX = startX
                            var fingerY = startY
                            var maxNetMove = 0f
                            var dragged = false
                            var held = false
                            val holdJob = scope.launch {
                                delay(340L)
                                if (!dragged && !recordingClip) {
                                    held = true
                                    startClipRecording()
                                }
                            }
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    fingerX += change.position.x - change.previousPosition.x
                                    fingerY += change.position.y - change.previousPosition.y
                                    if (!held) {
                                        val netMove = hypot(fingerX - startX, fingerY - startY)
                                        if (netMove > maxNetMove) maxNetMove = netMove
                                        if (!dragged && maxNetMove > dragThresholdPx) {
                                            dragged = true
                                            holdJob.cancel()
                                        }
                                        if (dragged) {
                                            change.consume()
                                            dotAngleState.floatValue = computeWatchCaptureDotAngleFromFinger(
                                                fingerScreenX = fingerX,
                                                fingerScreenY = fingerY,
                                                grabOffsetX = grabOffsetX,
                                                grabOffsetY = grabOffsetY,
                                                centerX = cx,
                                                centerY = cy,
                                                currentAngleDeg = dotAngleState.floatValue,
                                            )
                                        }
                                    }
                                }
                            } finally {
                                holdJob.cancel()
                                dotFocused = false
                            }
                            if (dragged) {
                                val settledAngle = normalizeWatchCaptureDotAngleDeg(dotAngleState.floatValue)
                                dotAngleState.floatValue = settledAngle
                                onDotAngleChanged(settledAngle)
                            } else if (!held) {
                                if (recordingClip) stopClipAndConfirm() else snapScreenshot()
                            }
                        }
                    }
                    .graphicsLayer { alpha = pulseAlpha }
                    .clip(CircleShape)
                    .background(if (recordingClip) Color(0xEBFF5C5C) else Color(0xC81C1D22))
                    .border(
                        1.2.dp,
                        if (recordingClip) Color(0xFFFFD8D8) else Color(0x66FFFFFF),
                        CircleShape,
                    )
                    .semantics {
                        contentDescription = if (recordingClip) "Stop screen recording" else "Capture screen dot"
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (recordingClip) Icons.Rounded.Stop else Icons.Rounded.PhotoCamera,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // Crisp shutter flash on still capture
        if (flashAlpha > 0f) {
            Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = flashAlpha)))
        }

        // Confirmation & FluidVoice note flow inside Watch
        val currentCapture = pendingCapture
        AnimatedVisibility(
            visible = currentCapture != null && !dictating && !addingCapture,
            enter = fadeIn(tween(180)) + scaleIn(tween(240, easing = AwEase), initialScale = 0.94f),
            exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.96f),
        ) {
            if (currentCapture != null) {
                val target = activeDest.threadId
                val source = state.sessions.firstOrNull { it.id == target }?.source
                val canChooseAction = target != null && !isFeedbackDestination(activeDest) &&
                    !target.startsWith("dot:") && source != "dot" && source != "cloud"
                var choosingAction by remember(currentCapture.captureId, target) { mutableStateOf(false) }
                var viewingCapture by remember(currentCapture.captureId) { mutableStateOf(false) }
                val isDictatingNote = captureNote.phase == CaptureNotePhase.RECORDING ||
                    captureNote.phase == CaptureNotePhase.TRANSCRIBING
                ReserveOverlayCrown()
                BackHandler(enabled = !addingCapture && !isDictatingNote && !viewingCapture) { requestDismiss() }

                Box(Modifier.fillMaxSize().background(Aw.Bg)) {
                    if (unconfirmedDestination != null) {
                        AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp) {
                            AwScreenTitle("Delivery unconfirmed")
                            Text("Check ${unconfirmedDestination} before taking another capture.", color = Aw.Text)
                            AwOption("Done", null, false, onClick = { cleanupPending() })
                        }
                    } else if (confirmDiscard) {
                        BackHandler { confirmDiscard = false }
                        AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp, spacing = 8.dp) {
                            AwScreenTitle("Discard ${earlierCaptures.size + 1} attachments?")
                            AwPillButton("Keep them", { confirmDiscard = false }, modifier = Modifier.fillMaxWidth())
                            AwOption("Discard all", null, false, onClick = { cleanupPending() })
                        }
                    } else if (browsingAttachments && earlierCaptures.isNotEmpty() && !sending) {
                        BackHandler { browsingAttachments = false }
                        CaptureAttachmentList(earlierCaptures + currentCapture, onView = { viewingAttachment = it },
                            onRemove = { removeAttachment(it) }, onDone = { browsingAttachments = false })
                    } else if (confirmNewVoiceNote) {
                        NewVoiceNoteConfirmation(
                            existingNoteNotice = if (voiceNoteText.isNullOrBlank()) null
                                else "The new recording will replace your current note once it’s transcribed.",
                            onRecord = {
                                confirmNewVoiceNote = false
                                launchVoiceNote(edit = false)
                            },
                            onDismiss = { confirmNewVoiceNote = false },
                        )
                    } else if (editChoices.isNotEmpty() && !sending) {
                        BackHandler { editChoices = emptyList() }
                        AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp, spacing = 8.dp) {
                            AwScreenTitle("Which one?")
                            Text("That edit fits more than one place. Choose the version to keep.", style = AwType.Caption, textAlign = TextAlign.Center)
                            editChoices.forEachIndexed { index, choice ->
                                Box(Modifier.maskCaptureContent()) {
                                    ChoiceCard("Match ${index + 1}", choice, enabled = true) {
                                        voiceNoteText = choice
                                        editChoices = emptyList()
                                    }
                                }
                            }
                            AwPillButton("Keep note", { editChoices = emptyList() }, modifier = Modifier.fillMaxWidth())
                        }
                    } else if (pickingDest && !isDictatingNote && !sending) {
                        val activity = remember(pickingDest) { AppPreferences(context).chatActivity() }
                        val ordered = remember(state.sessions, activity) {
                            newestSessions(state.sessions, activity.lastOpened, System.currentTimeMillis(), activity.interactions)
                        }
                        CaptureDestinationPicker(
                            choices = watchCaptureChoices(destinations.first.takeIf { it.isCurrentChat }, ordered),
                            selectedId = activeDest.threadId,
                            showAll = showAllDest,
                            onShowAll = { showAllDest = true },
                            onPick = { chosen -> chosenDest = chosen; pickingDest = false; showAllDest = false },
                            onClose = { pickingDest = false; showAllDest = false },
                        )
                    } else if (pickingModel && modelCatalog != null && !isDictatingNote && !sending) {
                        BackHandler { pickingModel = false }
                        T3ModelDialog(activeDest.threadId, activeDest.label, modelCatalog, captureModel, modelChat,
                            newChat = false, onChoose = { captureModel = it }, onDone = { pickingModel = false })
                    } else if (viewingDictation && attachedDictation != null && !sending) {
                        BackHandler { viewingDictation = false }
                        CaptureDictationDetail(
                            entry = attachedDictation!!,
                            onKeep = { viewingDictation = false },
                            onRemove = { attachedDictation = null; viewingDictation = false },
                        )
                    } else if (isDictatingNote) {
                        DictationScreen(
                            recording = captureNote.phase == CaptureNotePhase.RECORDING,
                            transcribing = captureNote.phase == CaptureNotePhase.TRANSCRIBING,
                            level = captureNote.meterLevel,
                            transcriptionElapsedMillis = transcribingElapsedMs,
                            lead = if (voiceEditing) "Edit note by voice" else "Voice note",
                            target = activeDest.label,
                            engine = TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO,
                            onFinish = { VoiceSessionService.finishCaptureNote(context) },
                            onCancel = { VoiceSessionService.cancelCaptureNote(context) },
                        )
                    } else {
                        val scrollState = rememberScrollState()
                        val activeError = uploadError ?: noteError
                        val hasExtraContent = activeError != null || !voiceNoteText.isNullOrBlank()
                        LaunchedEffect(activeError, voiceNoteText) {
                            if (hasExtraContent) {
                                withFrameNanos { }
                                scrollState.animateScrollTo(scrollState.maxValue)
                            }
                        }
                        AwScrollColumn(
                            scrollState = scrollState,
                            topPadding = 24.dp,
                            bottomPadding = 40.dp,
                            spacing = 7.dp,
                        ) {
                            val isFeedbackDest = isFeedbackDestination(activeDest)
                            val title = if (earlierCaptures.isNotEmpty()) {
                                "${earlierCaptures.size + 1} attachments · ${formatCaptureSize((earlierCaptures + currentCapture).sumOf { it.byteLength })}"
                            } else if (currentCapture.kind == WatchCaptureKind.VIDEO) {
                                "Clip · ${formatCaptureDuration(currentCapture.durationMs)} · ${formatCaptureSize(currentCapture.byteLength)}"
                            } else {
                                "Shot · ${formatCaptureSize(currentCapture.byteLength)}"
                            }
                            Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Aw.Working, maxLines = 1)
                            if (isFeedbackDest) {
                                Text("Posts publicly on GitHub", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Attention, maxLines = 1)
                            }

                            val attached = earlierCaptures + currentCapture
                            CaptureAttachmentRow(
                                captures = attached,
                                size = if (hasExtraContent) 42.dp else 60.dp,
                                canAdd = attached.size < attachmentLimit,
                                offersMore = attachmentLimit > 1,
                                enabled = !sending,
                                onOpen = { if (attached.size > 1) browsingAttachments = true else viewingCapture = true },
                                onAdd = { uploadError = null; addingCapture = true },
                            )
                            if (attached.size > attachmentLimit) {
                                Text("This destination takes one attachment", fontSize = 10.5.sp, color = Aw.Attention,
                                    textAlign = TextAlign.Center)
                            }

                            // Destination pill: opens the picker (open chat, recently used chats, all chats, Mac only).
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(CircleShape)
                                    .background(Aw.SurfaceRaised)
                                    .border(1.dp, Aw.Line, CircleShape)
                                    .clickable(enabled = !sending, role = Role.Button, onClickLabel = "Choose chat") {
                                        pickingDest = true
                                        uploadError = null
                                    }
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "→ ${activeDest.label}",
                                    fontSize = 11.sp,
                                    color = Aw.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                    textAlign = TextAlign.Center,
                                )
                                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(14.dp))
                            }

                            // Model pill, T3 chats only: the model and effort this capture will be answered with.
                            if (modelCatalog != null && modelChat != null && !isFeedbackDest) {
                                val modelName = captureModel?.label ?: modelChat.modelLabel
                                val effort = (if (captureModel != null) captureModel?.effort else modelChat.effort)
                                    ?.let { ReasoningEffortPolicy.label(it) }
                                val summary = listOfNotNull(modelName, effort).joinToString(" · ")
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(CircleShape)
                                        .background(Aw.SurfaceRaised)
                                        .border(1.dp, Aw.Line, CircleShape)
                                        .clickable(enabled = !sending, role = Role.Button, onClickLabel = "Change model") {
                                            pickingModel = true
                                            uploadError = null
                                        }
                                        .semantics(mergeDescendants = true) { contentDescription = "Model $summary. Change" }
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(summary, fontSize = 11.sp, color = if (captureModel != null) Aw.AccentText else Aw.TextSecondary,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                                        textAlign = TextAlign.Center)
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(14.dp))
                                }
                            }

                            val dictation = attachedDictation
                            if (dictation != null && !isFeedbackDest) {
                                val include = dictation.forDestination(activeDest.threadId, crossChatConfirmed) != null
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(CircleShape)
                                        .background(Aw.SurfaceRaised)
                                        .border(1.dp, Aw.Working.copy(alpha = 0.4f), CircleShape)
                                        // Opens what the capture carries: what was heard, the result, timings.
                                        .clickable(enabled = !sending, role = Role.Button,
                                            onClickLabel = if (include) "Show dictation" else "Include dictation in this chat") {
                                            if (include) viewingDictation = true else crossChatConfirmed = true
                                        }
                                        .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(Icons.Rounded.Mic, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(12.dp))
                                    Text(
                                        if (!include) "Add dictation to this chat" else if (dictation.voiceEdit) "+ Voice edit: audio, text, timings" else "+ Dictation: audio, text, timings",
                                        fontSize = 10.5.sp,
                                        color = Aw.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(13.dp))
                                    Box(
                                        Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = !sending, role = Role.Button) { attachedDictation = null }
                                            .semantics { contentDescription = "Don't include the dictation" },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(12.dp))
                                    }
                                }
                            }

                            val note = voiceNoteText?.takeIf(String::isNotBlank)
                            if (note != null) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Aw.SurfaceRaised)
                                        .border(1.dp, Aw.Working.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("Fluid Speech Pro", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Working)
                                        Box(
                                            Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .clickable(enabled = !sending, role = Role.Button) { voiceNoteText = null; noteNotice = null }
                                                .semantics { contentDescription = "Remove voice note" },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(13.dp))
                                        }
                                    }
                                    Text(
                                        note,
                                        modifier = Modifier.fillMaxWidth().maskCaptureContent(),
                                        fontSize = 11.5.sp,
                                        lineHeight = 15.sp,
                                        color = Aw.Text,
                                        textAlign = TextAlign.Start,
                                    )
                                    ComposerChip(
                                        label = "Edit by voice",
                                        icon = Icons.Rounded.Mic,
                                        enabled = !sending,
                                        onClick = { launchVoiceNote(edit = true) },
                                        modifier = Modifier.align(Alignment.End),
                                    )
                                }
                            }
                            noteNotice?.let { notice ->
                                Text(notice, fontSize = 10.5.sp, color = Aw.TextSecondary, textAlign = TextAlign.Center)
                            }

                            if (isFeedbackDestination(activeDest)) {
                                if (currentCapture.privacyMasked) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = Aw.ReadyText, modifier = Modifier.size(12.dp))
                                        Text("Private text masked", fontSize = 10.5.sp, color = Aw.ReadyText, fontWeight = FontWeight.Medium)
                                    }
                                } else {
                                    Column(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Aw.AttentionSurface)
                                            .border(1.dp, Aw.Attention.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Aw.Attention, modifier = Modifier.size(12.dp))
                                            Text("Real screen text is visible", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Attention)
                                        }
                                        Text(
                                            "This will post publicly on GitHub. Use a throwaway chat if possible.",
                                            fontSize = 10.sp,
                                            lineHeight = 13.sp,
                                            color = Aw.Attention,
                                            textAlign = TextAlign.Center,
                                        )
                                        if (currentCapture.kind == WatchCaptureKind.IMAGE) {
                                            Row(
                                                Modifier
                                                    .clip(CircleShape)
                                                    .background(Aw.SurfaceRaised)
                                                    .border(1.dp, Aw.Attention.copy(alpha = 0.6f), CircleShape)
                                                    .clickable(enabled = !sending, role = Role.Button) { retakeMaskedForFeedback() }
                                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Icon(Icons.Rounded.Lock, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(11.dp))
                                                Text("Hide text & retake", fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = Aw.Text)
                                            }
                                        }
                                    }
                                }
                            }

                            if (sending) {
                                ShimmerText(sendProgress, fontSize = 11.5.sp)
                            }

                            if (activeError != null) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Aw.ErrorSurface)
                                        .border(1.dp, Aw.Error.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = Aw.ErrorText, modifier = Modifier.size(13.dp))
                                        Text(
                                            if (uploadError != null) "Couldn't send" else "Voice note",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Aw.ErrorText,
                                        )
                                    }
                                    Text(
                                        activeError,
                                        fontSize = 11.5.sp,
                                        lineHeight = 15.sp,
                                        color = Aw.ErrorSoft,
                                        textAlign = TextAlign.Start,
                                    )
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    Modifier
                                        .heightIn(min = 36.dp)
                                        .clip(CircleShape)
                                        .background(if (sending) Aw.SurfaceHigh else Aw.Primary)
                                        .combinedClickable(
                                            enabled = !sending,
                                            role = Role.Button,
                                            onLongClickLabel = if (canChooseAction) "Choose Steer or Queue" else null,
                                            onLongClick = if (canChooseAction) ({ choosingAction = true }) else null,
                                            onClick = { sendCurrentCapture() },
                                        )
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        when {
                                            uploadError != null -> Icons.Rounded.Refresh
                                            isFeedbackDestination(activeDest) -> Icons.Rounded.ArrowUpward
                                            else -> Icons.Rounded.Check
                                        },
                                        contentDescription = null,
                                        tint = if (sending) Aw.TextSecondary else Aw.OnPrimary,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        when {
                                            uploadError != null -> "Retry"
                                            isFeedbackDestination(activeDest) -> "Post publicly"
                                            else -> "Send"
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (sending) Aw.TextSecondary else Aw.OnPrimary,
                                        maxLines = 1,
                                    )
                                }

                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Aw.SurfaceRaised)
                                        .border(1.dp, Aw.Line, CircleShape)
                                        .clickable(enabled = !sending, role = Role.Button) { confirmNewVoiceNote = true }
                                        .semantics { contentDescription = "New voice note" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Rounded.Mic,
                                        contentDescription = null,
                                        tint = Aw.Text,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }

                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Aw.SurfaceRaised)
                                        .clickable(role = Role.Button) { requestDismiss() }
                                        .semantics { contentDescription = if (sending) "Cancel upload" else "Discard capture" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
                FollowUpSendDialog(choosingAction && canChooseAction && !sending, !sending, { choosingAction = false }) { action ->
                    choosingAction = false
                    sendCurrentCapture(action)
                }
                if (viewingCapture && !sending) {
                    FeedbackCaptureViewer(currentCapture) { viewingCapture = false }
                }
                viewingAttachment?.takeIf { !sending }?.let { shown ->
                    FeedbackCaptureViewer(shown) { viewingAttachment = null }
                }
            }
        }

        // Brief notices for capture errors and other non-success events.
        AnimatedVisibility(
            visible = toastMessage != null,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 26.dp),
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(Color(0xEE18261D))
                    .border(1.dp, Color(0x885AD08C), CircleShape)
                    .padding(horizontal = 11.dp, vertical = 4.dp),
            ) {
                Text(
                    toastMessage.orEmpty(),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFDFF9EA),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Draw over the current screen without changing its layout or intercepting its gestures.
        // Keep the notice out of the next screenshot or recording.
        if (!shutterHidden && !maskedWindow && !recordingClip && pendingCapture == null) {
            val animate = !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
            AnimatedVisibility(
                visible = confirmationVisible,
                modifier = Modifier.fillMaxSize(),
                enter = fadeIn(tween(if (animate) 220 else 0, easing = AwEase)),
                exit = fadeOut(tween(if (animate) 220 else 0, easing = AwEase)),
            ) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = .78f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth(.80f)
                            .animateEnterExit(
                                enter = scaleIn(tween(if (animate) 280 else 0, easing = AwEase), initialScale = .94f),
                                exit = scaleOut(tween(if (animate) 220 else 0, easing = AwEase), targetScale = .96f),
                            )
                            .clip(Aw.CardShape)
                            .background(Aw.SurfaceRaised)
                            .border(1.dp, Aw.LineStrong, Aw.CardShape)
                            .padding(horizontal = 14.dp, vertical = 14.dp)
                            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = Aw.Ready, modifier = Modifier.size(24.dp))
                        Text(
                            confirmationMessage,
                            style = AwType.Title,
                            textAlign = TextAlign.Center,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** What a capture's dictation carries, as the Watch knows it: what was heard, the result, and the Watch's timings. */
@Composable
private fun CaptureDictationDetail(
    entry: io.github.sirbughunter.agenticwear.data.DictationTraceLog.Entry,
    onKeep: () -> Unit,
    onRemove: () -> Unit,
) {
    AwScrollColumn(topPadding = 30.dp, bottomPadding = 40.dp, spacing = 5.dp) {
        AwScreenTitle(if (entry.voiceEdit) "Voice edit" else "Dictation")
        Text("Sent with this capture", fontSize = 10.5.sp, color = Aw.TextSecondary, textAlign = TextAlign.Center)
        entry.before?.let { CaptureDictationField("Draft before", it) }
        entry.heard?.let { CaptureDictationField("Heard", it) }
        when {
            entry.result != null -> CaptureDictationField(
                when {
                    entry.voiceEdit -> "Edited"
                    entry.heard == null -> "Heard and kept"
                    else -> "Result"
                },
                entry.result,
            )
            entry.error != null -> CaptureDictationField("Failed", entry.error, error = true)
            else -> CaptureDictationField("Result", "No result reached the Watch. The Mac adds what it has.")
        }
        CaptureDictationField("Watch timings", entry.watchTimings())
        Text("The Mac adds your audio and its own steps.", fontSize = 10.sp, lineHeight = 13.sp, color = Aw.TextSecondary, textAlign = TextAlign.Center)
        AwOption("Keep it", null, false, onClick = onKeep)
        AwOption("Don't include", null, false, onClick = onRemove)
    }
}

@Composable
private fun CaptureDictationField(label: String, text: String, error: Boolean = false) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (error) Aw.ErrorSurface else Aw.SurfaceRaised)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = if (error) Aw.ErrorText else Aw.Working)
        // A polished list keeps its lines, shown with bullets as in the draft.
        Text(draftBullets(text), fontSize = 11.5.sp, lineHeight = 15.sp, color = Aw.Text, textAlign = TextAlign.Start)
    }
}

/** Where a capture goes: the open chat, your most recently used chats, every chat on request, or only your Mac. */
@Composable
private fun CaptureDestinationPicker(
    choices: WatchCaptureChoices,
    selectedId: String?,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onPick: (WatchCaptureDestination) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    AwScrollColumn(topPadding = 30.dp, bottomPadding = 40.dp) {
        AwScreenTitle("Send to")
        val feedbackDest = feedbackCaptureDestination()
        val openFirst = choices.recent.firstOrNull { it.isCurrentChat }
        if (openFirst != null) {
            AwSectionLabel("Open")
            AwOption(openFirst.label, "Open chat", openFirst.threadId == selectedId, onClick = { onPick(openFirst) })
        }
        AwSectionLabel("Feedback")
        AwOption(feedbackDest.label, feedbackDest.detail, feedbackDest.threadId == selectedId, onClick = { onPick(feedbackDest) })
        val otherRecent = if (openFirst != null) choices.recent.drop(1) else choices.recent
        if (otherRecent.isNotEmpty()) {
            AwSectionLabel("Recent")
            otherRecent.forEach { dest ->
                AwOption(dest.label, dest.detail, dest.threadId == selectedId, onClick = { onPick(dest) })
            }
        }
        if (choices.more.isNotEmpty()) {
            if (!showAll) AwRowCard(onClick = onShowAll, container = Color.Transparent, minHeight = 44.dp) {
                Spacer(Modifier.weight(1f))
                Text("Show all chats", style = AwType.Label.copy(color = Aw.Text))
                Spacer(Modifier.weight(1f))
            } else {
                AwSectionLabel("All chats")
                choices.more.forEach { dest -> AwOption(dest.label, dest.detail, dest.threadId == selectedId, onClick = { onPick(dest) }) }
            }
        }
        AwOption("Mac only", "Saved on your Mac, not sent to a chat", selectedId == null,
            onClick = { onPick(WatchCaptureDestination(null, "Mac only (no chat)", isCurrentChat = false)) })
    }
}
