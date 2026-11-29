package io.github.sirbughunter.agenticwear.ui

import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import kotlinx.coroutines.launch
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import io.github.sirbughunter.agenticwear.voice.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.voice.speechPlainText
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

internal val READ_ALOUD_SPEEDS = READ_ALOUD_SPEED_STOPS

/** A reading left paused this long ends by itself, and its chip leaves the chat. */
internal const val READ_ALOUD_PAUSED_END_MILLIS = 3 * 60_000L

/** A sideways swipe ends the reading once the chip is pulled 40 % of its width, or flung that way. */
internal fun readAloudChipSwipeEnds(offsetPx: Float, widthPx: Float, velocityPx: Float, flingPx: Float): Boolean =
    offsetPx != 0f && (abs(offsetPx) >= widthPx * 0.4f || (abs(velocityPx) >= flingPx && (velocityPx > 0f) == (offsetPx > 0f)))

internal fun nextReadAloudSpeed(current: Float): Float =
    READ_ALOUD_SPEEDS[(READ_ALOUD_SPEEDS.indexOfFirst { abs(it - current) < 0.01f } + 1) % READ_ALOUD_SPEEDS.size]

/** The opening words of a reply, so the sheet shows which one it reads. */
internal fun readAloudPreview(text: String, limit: Int = 110): String {
    val clean = text.replace(Regex("\\s+"), " ").trim()
    return if (clean.length <= limit) clean else clean.take(limit).trimEnd() + "…"
}

/** The line under the controls: what is happening now, else which voice reads. */
internal fun readAloudCaption(status: String?): String = when {
    status == null -> "Paradee · Mac"
    status.startsWith("Preparing") || status.startsWith("Waiting") -> status
    status.contains("Watch voice") -> "Watch voice"
    else -> "Paradee · Mac"
}

/** Dismissal belongs to the sheet, never to the speech session or chat navigation. */
@Composable
internal fun ReadAloudSheet(
    message: ChatMessage,
    playback: State<ReadAloudPlayback?>,
    status: String?,
    controls: ReadAloudControls,
    onReadFrom: (ReadAloudScript, Int) -> Unit,
    onTogglePause: () -> Unit,
    onDismiss: () -> Unit,
) {
    val script = remember(message.text) { readAloudScriptOf(message) }
    val current = playback.value?.takeIf { it.messageId == message.id }
    var scrub by remember(message.id) { mutableStateOf<ReadAloudScrub?>(null) }
    val spoken = current?.progress
    val sentence = scrub?.sentence ?: spoken?.sentence ?: 0
    val preview = script.sentences.getOrNull(sentence)?.spoken.orEmpty()
    val shownTime = scrub?.timeMs ?: script.positionMs(spoken)
    val total = scrub?.totalMs ?: script.totalMs(spoken)
    val latestDismiss by rememberUpdatedState(onDismiss)
    // A volume sample started from the crown must not outlive the controls that started it.
    DisposableEffect(Unit) { onDispose { controls.stopPreview() } }
    Dialog(onDismissRequest = { latestDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The sheet is its own window: while it is open the activity has no focus and drops its screen hold,
        // so the sheet holds the screen itself for as long as the reply is being read.
        val sheetView = androidx.compose.ui.platform.LocalView.current
        val keepAwake = current != null && !current.progress.paused
        DisposableEffect(sheetView, keepAwake) { sheetView.keepScreenOn = keepAwake; onDispose { sheetView.keepScreenOn = false } }
        BackHandler { latestDismiss() }
        var tempoOpen by remember(message.id) { mutableStateOf(false) }
        var tempoDragPreview by remember(message.id) { mutableStateOf(false) }
        var isDraggingTempo by remember(message.id) { mutableStateOf(false) }
        var draftSpeed by remember(message.id) { mutableFloatStateOf(normalizeReadAloudSpeed(controls.speed)) }
        var lastCommittedSpeed by remember(message.id) { mutableFloatStateOf(normalizeReadAloudSpeed(controls.speed)) }
        var snappedStop by remember(message.id) {
            mutableStateOf(READ_ALOUD_SPEED_STOPS.firstOrNull { abs(it - controls.speed) < 0.01f })
        }
        val thumbFraction = remember(message.id) { Animatable(readAloudSpeedToFraction(controls.speed)) }
        val detentPulse = remember(message.id) { Animatable(1f) }

        LaunchedEffect(controls.speed) {
            if (!isDraggingTempo) {
                val norm = normalizeReadAloudSpeed(controls.speed)
                draftSpeed = norm
                lastCommittedSpeed = norm
                snappedStop = READ_ALOUD_SPEED_STOPS.firstOrNull { abs(it - norm) < 0.01f }
                thumbFraction.snapTo(readAloudSpeedToFraction(norm))
            }
        }
        BackHandler(enabled = tempoOpen) {
            tempoOpen = false
            tempoDragPreview = false
            isDraggingTempo = false
        }
        AwSwipeScreen(onDismissed = { latestDismiss(); true }, userSwipeEnabled = !tempoOpen) { background ->
            if (!background) {
                val haptics = LocalHapticFeedback.current
                val sheetScope = rememberCoroutineScope()
                val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
                val focus = remember { FocusRequester() }
                var rotary by remember { mutableFloatStateOf(0f) }
                var volumeShown by remember { mutableStateOf(false) }
                var volumeGeneration by remember { mutableIntStateOf(0) }
                var draftVolume by remember { mutableFloatStateOf(controls.volume) }
                val mediaController = remember(controls.mediaVolume) { controls.mediaVolume?.invoke() }
                var mediaLevel by rememberReadAloudMediaLevel(mediaController)
                val volumePercent = readAloudPercent(draftVolume, mediaLevel)
                fun adjustVolume(steps: Int) {
                    adjustReadAloudLevel(draftVolume, mediaController?.mediaLevel(), steps, { next ->
                        draftVolume = next
                        controls.setVolume(next)
                    }, { delta -> mediaController?.stepMediaVolume(delta) })
                    mediaLevel = mediaController?.mediaLevel()
                    volumeShown = true
                    volumeGeneration++
                }
                LaunchedEffect(controls.volume) { draftVolume = controls.volume }
                LaunchedEffect(Unit) { focus.requestFocus() }
                LaunchedEffect(volumeGeneration) {
                    if (volumeGeneration > 0) { delay(1500); volumeShown = false }
                }

                val isPlaying = current != null && !current.progress.paused
                val isLight = AwTheme.isLight
                val isGraphiteAmoled = !isLight && AwTheme.amoled && AwTheme.theme == AwThemeId.GRAPHITE
                val accent = Aw.Primary
                val onAccent = Aw.OnPrimary
                val accentText = Aw.AccentText
                val sideBg = when {
                    isLight -> Aw.SurfaceRaised
                    AwTheme.amoled && !isGraphiteAmoled -> accent.copy(alpha = 0.09f).compositeOver(Aw.SurfaceHigh)
                    else -> Aw.SurfaceHigh
                }
                val sideBorder = if (isLight) Aw.LineStrong else Aw.Text.copy(alpha = if (AwTheme.amoled) 0.30f else 0.28f)
                val pillBg = accent.copy(alpha = if (isLight) 0.14f else if (isGraphiteAmoled) 0.14f else 0.15f).compositeOver(Aw.Surface)
                val pillBorder = if (isGraphiteAmoled) Color.White.copy(alpha = 0.42f) else accent.copy(alpha = if (isLight) 0.50f else if (AwTheme.amoled) 0.62f else 0.58f)
                val baseAuraAlpha = when {
                    isGraphiteAmoled -> 0.10f
                    AwTheme.amoled -> 0.16f
                    isLight -> 0.16f
                    else -> 0.26f
                }
                val animatedAuraAlpha by animateFloatAsState(
                    if (isPlaying) baseAuraAlpha else baseAuraAlpha * 0.55f,
                    tween(if (still) 0 else 320, easing = AwEase),
                    label = "sheetAura",
                )

                val paraStarts = remember(script) { script.paragraphStarts() }
                val paraCount = paraStarts.size
                val paraNumber = remember(script, sentence) { script.paragraphNumber(sentence) }
                val positionInSentenceMs = spoken?.takeIf { it.sentence == sentence }?.positionMs ?: 0L
                val prevTarget = remember(script, sentence, positionInSentenceMs, spoken) {
                    script.previousParagraphSentence(sentence, positionInSentenceMs, spoken)
                }
                val nextTarget = remember(script, sentence) { script.nextParagraphSentence(sentence) }

                fun updateTempo(point: ReadAloudMeterPoint, targetVisualFraction: Float, draggingNow: Boolean) {
                    val prevStop = snappedStop
                    val prevSpeed = draftSpeed
                    draftSpeed = point.speed
                    snappedStop = point.snappedStop
                    // Every 0.1x level ticks lightly; the five main stops click strongly. (Many watches ignore TextHandleMove.)
                    when (readAloudTempoHaptic(prevSpeed, point.speed)) {
                        TempoHaptic.STOP -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        TempoHaptic.TICK -> haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        TempoHaptic.NONE -> Unit
                    }
                    if (point.snappedStop != null && point.snappedStop != prevStop) {
                        if (!still) {
                            sheetScope.launch {
                                detentPulse.snapTo(0f)
                                detentPulse.animateTo(1f, tween(320, easing = AwEase))
                            }
                        }
                    }
                    sheetScope.launch {
                        if (draggingNow || still) {
                            thumbFraction.snapTo(targetVisualFraction)
                        } else {
                            thumbFraction.animateTo(targetVisualFraction, spring(dampingRatio = 0.72f, stiffness = 750f))
                        }
                    }
                    if (!draggingNow || abs(point.speed - lastCommittedSpeed) >= 0.05f) {
                        lastCommittedSpeed = point.speed
                        controls.setSpeed(point.speed)
                    }
                }

                fun settleTempoDrag() {
                    isDraggingTempo = false
                    val settledFrac = readAloudSpeedToFraction(draftSpeed)
                    if (abs(draftSpeed - lastCommittedSpeed) >= 0.01f) {
                        lastCommittedSpeed = draftSpeed
                    }
                    controls.setSpeed(draftSpeed)
                    sheetScope.launch {
                        if (still) thumbFraction.snapTo(settledFrac)
                        else thumbFraction.animateTo(settledFrac, spring(dampingRatio = 0.72f, stiffness = 750f))
                    }
                }

                val playerAlpha by animateFloatAsState(
                    if (tempoOpen) 0.62f else 1f,
                    tween(if (still) 0 else 200, easing = AwEase),
                    label = "playerFade",
                )
                val playerScale by animateFloatAsState(
                    if (tempoOpen) 0.95f else 1f,
                    tween(if (still) 0 else 220, easing = AwEase),
                    label = "playerScale",
                )
                val tempoBlurProgress by animateFloatAsState(
                    if (tempoOpen) 1f else 0f,
                    tween(if (still) 0 else 220, easing = AwEase),
                    label = "tempoBlur",
                )

                val playInteractions = remember { MutableInteractionSource() }
                val playPressed by playInteractions.collectIsPressedAsState()
                val playScale by animateFloatAsState(
                    if (playPressed) 0.85f else 1f,
                    if (still) snap() else if (playPressed) spring(dampingRatio = 0.65f, stiffness = 900f) else spring(dampingRatio = 0.45f, stiffness = 500f),
                    label = "playScale",
                )
                val playCorner by animateDpAsState(
                    if (isPlaying) 16.dp else 25.dp,
                    if (still) snap() else spring(dampingRatio = 0.65f, stiffness = 500f),
                    label = "playCorner",
                )
                val playGlowScale by animateFloatAsState(
                    when {
                        playPressed -> 1.26f
                        isPlaying -> 1.06f
                        else -> 0.94f
                    },
                    if (still) snap() else spring(dampingRatio = 0.55f, stiffness = 450f),
                    label = "playGlowScale",
                )
                val playGlowAlpha by animateFloatAsState(
                    when {
                        playPressed -> 0.58f
                        isPlaying -> if (AwTheme.amoled) 0.30f else 0.36f
                        else -> 0.16f
                    },
                    tween(if (still) 0 else 180),
                    label = "playGlowAlpha",
                )
                val playPressTint by animateFloatAsState(
                    if (playPressed) 0.22f else 0f,
                    tween(if (still) 0 else 90),
                    label = "playPressTint",
                )
                val playTapRing = remember(message.id) { Animatable(1f) }

                val prevInteractions = remember { MutableInteractionSource() }
                val nextInteractions = remember { MutableInteractionSource() }
                val prevNudge = remember(message.id) { Animatable(0f) }
                val nextNudge = remember(message.id) { Animatable(0f) }
                val canPrev = script.size > 0 && prevTarget != null
                val canNext = script.size > 0 && nextTarget != null
                val prevAlpha by animateFloatAsState(if (canPrev) 1f else 0.36f, tween(if (still) 0 else 180), label = "prevAlpha")
                val nextAlpha by animateFloatAsState(if (canNext) 1f else 0.36f, tween(if (still) 0 else 180), label = "nextAlpha")

                var pillPressed by remember(message.id) { mutableStateOf(false) }
                val pillScale by animateFloatAsState(
                    if (pillPressed) 0.90f else 1f,
                    if (still) snap() else if (pillPressed) spring(dampingRatio = 0.65f, stiffness = 900f) else spring(dampingRatio = 0.50f, stiffness = 520f),
                    label = "pillScale",
                )

                val volumeAlpha by animateFloatAsState(if (volumeShown) 1f else 0f, tween(if (still) 0 else 180), label = "volumeAlpha")
                val volumeSweep by animateFloatAsState(
                    volumePercent / 200f,
                    if (still) snap() else spring(dampingRatio = 0.70f, stiffness = 600f),
                    label = "volumeSweep",
                )

                Box(Modifier.fillMaxSize().background(Aw.Bg)
                    .drawBehind {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(accent.copy(alpha = animatedAuraAlpha), Color.Transparent),
                                center = Offset(size.width / 2f, size.height * 0.48f),
                                radius = size.minDimension * 0.62f,
                            ),
                            radius = size.minDimension * 0.62f,
                            center = Offset(size.width / 2f, size.height * 0.48f),
                        )
                    }
                    .onRotaryScrollEvent { event ->
                        rotary = readAloudCrownRemainder(rotary, event.verticalScrollPixels, ::adjustVolume) { up ->
                            val current = readAloudPercent(draftVolume, mediaLevel)
                            if (up) current == MAX_READ_ALOUD_PERCENT else current == 0
                        }
                        true
                    }.focusRequester(focus).focusable(), contentAlignment = Alignment.Center) {
                    val sheetScroll = rememberScrollState()
                    val scrollBlur = rememberScrollBlur(sheetScroll)
                    val density = LocalDensity.current
                    val maxTempoBlurPx = with(density) { 10.dp.toPx() }
                    val tempoBlurCache = remember(maxTempoBlurPx) { arrayOfNulls<RenderEffect>(25) }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = playerAlpha
                                scaleX = playerScale
                                scaleY = playerScale
                                val step = (tempoBlurProgress * 24f).roundToInt().coerceIn(0, 24)
                                renderEffect = if (step > 0) {
                                    val r = maxTempoBlurPx * (step / 24f)
                                    tempoBlurCache[step] ?: BlurEffect(r, r, TileMode.Clamp).also { tempoBlurCache[step] = it }
                                } else {
                                    scrollBlur?.effect()
                                }
                            }
                            .verticalScroll(sheetScroll)
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val paraSuffix = if (paraCount > 1) " · ¶ $paraNumber/$paraCount" else ""
                        Text(readAloudClock((shownTime / draftSpeed).toLong()) + " / " +
                            (if (script.isExact(spoken)) "" else "~ ") + readAloudClock((total / draftSpeed).toLong()) + paraSuffix,
                            color = Aw.TextSecondary, fontSize = 9.5.sp, maxLines = 1)
                        AnimatedContent(
                            targetState = preview,
                            transitionSpec = {
                                if (still) EnterTransition.None togetherWith ExitTransition.None
                                else (fadeIn(tween(180, easing = AwEase)) + slideInVertically(tween(180, easing = AwEase)) { it / 6 }) togetherWith
                                    (fadeOut(tween(130, easing = AwEase)) + slideOutVertically(tween(130, easing = AwEase)) { -it / 6 })
                            },
                            label = "sentencePreview",
                        ) { shownSentence ->
                            Text(if (LocalPrivacyMask.current) captureSampleText(shownSentence) else shownSentence, modifier = Modifier.fillMaxWidth().height(38.dp),
                                color = Aw.Text, fontSize = 10.5.sp, lineHeight = 13.sp,
                                maxLines = 3, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .pressScale(prevInteractions, 0.87f, CircleShape)
                                    .graphicsLayer { alpha = prevAlpha }
                                    .clip(CircleShape)
                                    .background(sideBg)
                                    .border(1.25.dp, sideBorder, CircleShape)
                                    .clickable(interactionSource = prevInteractions, indication = null, enabled = canPrev, role = Role.Button) {
                                        prevTarget?.let { target ->
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            if (!still) sheetScope.launch {
                                                prevNudge.snapTo(-3.5f)
                                                prevNudge.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 550f))
                                            }
                                            onReadFrom(script, target)
                                        }
                                    }
                                    .semantics { contentDescription = "Previous paragraph" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.SkipPrevious, null, tint = Aw.Text,
                                    modifier = Modifier.size(20.dp).graphicsLayer { translationX = prevNudge.value.dp.toPx() })
                            }
                            Box(
                                Modifier
                                    .size(50.dp)
                                    .drawBehind {
                                        drawCircle(
                                            brush = Brush.radialGradient(
                                                colors = listOf(accent.copy(alpha = playGlowAlpha), Color.Transparent),
                                            ),
                                            radius = size.minDimension * 0.72f * playGlowScale,
                                        )
                                        val ring = playTapRing.value
                                        if (ring in 0.001f..0.999f) {
                                            drawCircle(
                                                color = accent.copy(alpha = 0.65f * (1f - ring)),
                                                radius = size.minDimension * (0.50f + 0.24f * ring),
                                                style = Stroke(width = 2.dp.toPx()),
                                            )
                                        }
                                    }
                                    .graphicsLayer {
                                        scaleX = playScale
                                        scaleY = playScale
                                    }
                                    .clip(RoundedCornerShape(playCorner))
                                    .background(accent)
                                    .drawBehind {
                                        if (playPressTint > 0.001f) {
                                            val tintColor = if (isLight) Aw.OnPrimary else Color.White
                                            drawRect(tintColor.copy(alpha = playPressTint))
                                        }
                                    }
                                    .clickable(interactionSource = playInteractions, indication = null, role = Role.Button) {
                                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                        if (!still) sheetScope.launch {
                                            playTapRing.snapTo(0f)
                                            playTapRing.animateTo(1f, tween(340, easing = AwEase))
                                        }
                                        if (current != null) onTogglePause() else if (script.size > 0) onReadFrom(script, 0)
                                    }
                                    .semantics { contentDescription = if (isPlaying) "Pause reading aloud" else "Read aloud" },
                                contentAlignment = Alignment.Center,
                            ) {
                                PlayPauseMorphIcon(isPlaying = isPlaying, tint = onAccent, still = still)
                            }
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .pressScale(nextInteractions, 0.87f, CircleShape)
                                    .graphicsLayer { alpha = nextAlpha }
                                    .clip(CircleShape)
                                    .background(sideBg)
                                    .border(1.25.dp, sideBorder, CircleShape)
                                    .clickable(interactionSource = nextInteractions, indication = null, enabled = canNext, role = Role.Button) {
                                        nextTarget?.let { target ->
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            if (!still) sheetScope.launch {
                                                nextNudge.snapTo(3.5f)
                                                nextNudge.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 550f))
                                            }
                                            onReadFrom(script, target)
                                        }
                                    }
                                    .semantics { contentDescription = "Next paragraph" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.SkipNext, null, tint = Aw.Text,
                                    modifier = Modifier.size(20.dp).graphicsLayer { translationX = nextNudge.value.dp.toPx() })
                            }
                        }
                        ReadAloudTimeline(script, spoken, accent = accent, still = still, onPreview = { scrub = it }) { index -> onReadFrom(script, index) }
                        // Compact Tempo Pill: tap to open meter, or press and slide up/down smoothly right from the pill.
                        Row(
                            Modifier
                                .height(25.dp)
                                .graphicsLayer {
                                    scaleX = pillScale
                                    scaleY = pillScale
                                }
                                .clip(RoundedCornerShape(50))
                                .background(pillBg)
                                .border(1.25.dp, if (pillPressed) accent else pillBorder, RoundedCornerShape(50))
                                .pointerInput(message.id) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        pillPressed = true
                                        val startY = down.position.y
                                        val startFraction = readAloudSpeedToFraction(draftSpeed)
                                        var dragging = false
                                        val slop = 6.dp.toPx()
                                        val spanPx = 135.dp.toPx()
                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                    ?: event.changes.firstOrNull { it.pressed }
                                                    ?: break
                                                if (!change.pressed) break
                                                val deltaY = startY - change.position.y
                                                if (!dragging && abs(deltaY) >= slop) {
                                                    dragging = true
                                                    tempoDragPreview = true
                                                    tempoOpen = true
                                                    isDraggingTempo = true
                                                }
                                                if (dragging) {
                                                    change.consume()
                                                    val rawFrac = startFraction + deltaY / spanPx
                                                    val pt = readAloudFractionToMeter(rawFrac)
                                                    val visual = readAloudDragVisualFraction(rawFrac, pt)
                                                    updateTempo(pt, visual, draggingNow = true)
                                                }
                                            }
                                            if (dragging) {
                                                settleTempoDrag()
                                                if (tempoDragPreview) {
                                                    tempoOpen = false
                                                    tempoDragPreview = false
                                                }
                                            } else {
                                                tempoDragPreview = false
                                                tempoOpen = true
                                            }
                                        } finally {
                                            pillPressed = false
                                            if (isDraggingTempo) settleTempoDrag()
                                        }
                                    }
                                }
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = "Playback tempo ${formatReadAloudSpeedCompact(draftSpeed)}; tap or slide vertically to adjust"
                                }
                                .padding(horizontal = 11.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                formatReadAloudSpeedCompact(draftSpeed),
                                color = accentText,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Canvas(Modifier.size(9.dp)) {
                                val w = size.width
                                val h = size.height
                                val up = Path().apply {
                                    moveTo(w / 2f, h * 0.08f)
                                    lineTo(w * 0.16f, h * 0.42f)
                                    lineTo(w * 0.84f, h * 0.42f)
                                    close()
                                }
                                val down = Path().apply {
                                    moveTo(w / 2f, h * 0.92f)
                                    lineTo(w * 0.16f, h * 0.58f)
                                    lineTo(w * 0.84f, h * 0.58f)
                                    close()
                                }
                                drawPath(up, accentText.copy(alpha = 0.9f))
                                drawPath(down, accentText.copy(alpha = 0.9f))
                            }
                        }
                        val captionText = if (volumeShown) null else if (spoken?.waiting == true)
                            spoken.startupMs?.let { "Buffering · ~${readAloudClock(it)}" } ?: "Preparing audio…" else readAloudCaption(status)
                        AnimatedContent(
                            targetState = captionText,
                            transitionSpec = {
                                if (still) EnterTransition.None togetherWith ExitTransition.None
                                else fadeIn(tween(160, easing = AwEase)) togetherWith fadeOut(tween(120, easing = AwEase))
                            },
                            label = "captionFade",
                        ) { shownCaption ->
                            Text(shownCaption ?: "$volumePercent%", color = Aw.TextSecondary, fontSize = 8.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (controls.showVolumeButtons) {
                            ReadAloudMediaVolumeRow(
                                canLower = volumePercent > 0,
                                canRaise = volumePercent < MAX_READ_ALOUD_PERCENT,
                                onStep = ::adjustVolume,
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = tempoOpen,
                        enter = if (still) EnterTransition.None else fadeIn(tween(220, easing = AwEase)) +
                            scaleIn(tween(240, easing = AwEase), initialScale = 0.94f),
                        exit = if (still) ExitTransition.None else fadeOut(tween(180, easing = AwEase)) +
                            scaleOut(tween(180, easing = AwEase), targetScale = 0.96f),
                    ) {
                        val remainingMs = ((total - shownTime).coerceAtLeast(0L) / draftSpeed).toLong()
                        ReadAloudTempoOverlay(
                            speed = draftSpeed,
                            snappedStop = snappedStop,
                            remainingMs = remainingMs,
                            accent = accent,
                            accentText = accentText,
                            sideBg = sideBg,
                            sideBorder = sideBorder,
                            pillBg = pillBg,
                            pillBorder = pillBorder,
                            interactive = tempoOpen,
                            still = still,
                            thumbFractionProvider = { thumbFraction.value },
                            detentPulseProvider = { detentPulse.value },
                            onDragStateChange = { dragging ->
                                if (dragging) isDraggingTempo = true else settleTempoDrag()
                            },
                            onChangePoint = { pt, visualFrac, draggingNow ->
                                updateTempo(pt, visualFrac, draggingNow)
                            },
                            onDone = {
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                settleTempoDrag()
                                tempoDragPreview = false
                                tempoOpen = false
                            },
                        )
                    }
                    if (volumeAlpha > 0.01f) Canvas(Modifier.fillMaxSize().padding(3.dp).graphicsLayer { alpha = volumeAlpha }) {
                        val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                        drawArc(Aw.SurfaceHigh, -25f, 50f, false, style = stroke)
                        val sweep = 50f * volumeSweep
                        drawArc(accent, 25f - sweep, sweep, false, style = stroke)
                    }
                }
            }
        }
    }
}

internal data class ReadAloudPlayback(val messageId: String, val script: ReadAloudScript, val progress: ReadAloudProgress)

internal fun scriptFor(rendered: AnnotatedString): ReadAloudScript = readAloudScript(rendered.text,
    rendered.getStringAnnotations(READ_ALOUD_CODE, 0, rendered.length).map { it.start until it.end })

internal fun readAloudScriptOf(message: ChatMessage): ReadAloudScript =
    scriptFor(markdownToAnnotatedString(questionMessageBody(message)))

/**
 * Resolves the spoken sentence onto [displayedScript] even when streaming chunks or preview hydration
 * causes minor script differences vs. [playback].
 */
internal fun resolveHighlightedSentence(
    playback: ReadAloudPlayback?,
    messageId: String,
    displayedScript: ReadAloudScript,
    displayedLength: Int,
): ReadAloudSentence? {
    val active = playback?.takeIf { it.messageId == messageId } ?: return null
    val spoken = active.script.sentences.getOrNull(active.progress.sentence) ?: return null
    fun valid(sentence: ReadAloudSentence?): ReadAloudSentence? =
        sentence?.takeIf { it.start in 0 until displayedLength && it.end in (it.start + 1)..displayedLength }
    if (active.script == displayedScript) return valid(spoken)
    val sameIndex = displayedScript.sentences.getOrNull(active.progress.sentence)
    if (sameIndex != null && sameIndex.spoken == spoken.spoken) return valid(sameIndex)
    val exactMatch = displayedScript.sentences
        .withIndex()
        .filter { it.value.spoken == spoken.spoken }
        .minByOrNull { abs(it.index - active.progress.sentence) }
        ?.value
    if (exactMatch != null) return valid(exactMatch)
    val normSpoken = spoken.spoken.trim()
    if (normSpoken.length >= 6) {
        val prefixMatch = displayedScript.sentences
            .withIndex()
            .filter {
                val cand = it.value.spoken.trim()
                cand.startsWith(normSpoken) || normSpoken.startsWith(cand)
            }
            .minByOrNull { abs(it.index - active.progress.sentence) }
            ?.value
        if (prefixMatch != null) return valid(prefixMatch)
    }
    return null
}

@Composable
internal fun ReadAloudReplyText(body: String, messageId: String, playback: State<ReadAloudPlayback?>,
    onReadFrom: (ReadAloudScript, Int) -> Unit, modifier: Modifier = Modifier) {
    val rendered = rememberChatMarkdown(body, Aw.Text, Aw.Text, Aw.SurfaceRaised, 12.5.sp)
    val scriptCache = remember(rendered) { arrayOfNulls<ReadAloudScript>(1) }
    fun resolveScript(): ReadAloudScript = scriptCache[0] ?: scriptFor(rendered).also { scriptCache[0] = it }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val follow = LocalReadAloudFollow.current
    DisposableEffect(follow, messageId) { onDispose { follow?.forget(messageId) } }
    val reading by remember(playback) { derivedStateOf(structuralEqualityPolicy()) { playback.value != null } }
    val activeSentence by remember(playback, messageId, rendered) {
        derivedStateOf(structuralEqualityPolicy()) {
            resolveHighlightedSentence(playback.value, messageId, resolveScript(), rendered.length)
        }
    }
    val isLight = AwTheme.isLight
    val dimColor = readAloudDim(AwTheme.palette)
    val activeTextColor = if (isLight) Aw.Text else Color(0xFFF2F5FA)
    val highlightBoxColor = readAloudHighlight(AwTheme.theme, AwTheme.amoled, AwTheme.palette)
    val quoteFlashColor = Aw.Primary.copy(alpha = if (isLight) 0.28f else 0.32f)
    val displayed = if (LocalPrivacyMask.current) remember(rendered) { AnnotatedString(captureSampleText(rendered.text)) } else rendered
    val highlighted = if (!reading) displayed else remember(displayed, activeSentence, dimColor, activeTextColor) {
        AnnotatedString.Builder(displayed).apply {
            addStyle(SpanStyle(color = dimColor), 0, rendered.length)
            activeSentence?.let {
                addStyle(SpanStyle(background = Color.Transparent, color = activeTextColor), it.start, it.end)
            }
        }.toAnnotatedString()
    }
    // Subscribe to text layout only while something on this row needs highlight geometry.
    val highlightRects = if (activeSentence == null) emptyList() else remember(layout, activeSentence, displayed) {
        val result = layout
        val sentence = activeSentence
        if (result == null || sentence == null || result.layoutInput.text.text != displayed.text) emptyList()
        else textRangeRects(result, sentence.start, sentence.end)
    }
    // A tapped quote lands here: its words glow softly once, then fade.
    val flash = follow?.flash?.takeIf { it.id == messageId }
    val flashAlpha = if (flash == null) null else {
        val alpha = remember(messageId) { androidx.compose.animation.core.Animatable(0f) }
        LaunchedEffect(flash.serial) {
            alpha.snapTo(0f)
            alpha.animateTo(1f, androidx.compose.animation.core.tween(240))
            delay(900)
            alpha.animateTo(0f, androidx.compose.animation.core.tween(900))
        }
        alpha
    }
    val flashRects = if (flash == null) emptyList() else remember(layout, flash) {
        val result = layout
        if (result == null || flash.start !in 0 until result.layoutInput.text.length || flash.end > result.layoutInput.text.length) emptyList()
        else textRangeRects(result, flash.start, flash.end)
    }
    val latestRead by rememberUpdatedState(onReadFrom)
    val decoration = if (flash == null && activeSentence == null) Modifier else Modifier.drawBehind {
        val padding = 1.5.dp.toPx()
        val glow = flashAlpha?.value ?: 0f
        if (glow > 0f) for (rect in flashRects) {
            val left = (rect.left - padding).coerceIn(0f, size.width)
            val right = (rect.right + padding).coerceIn(left, size.width)
            drawRoundRect(quoteFlashColor.copy(alpha = quoteFlashColor.alpha * glow), topLeft = Offset(left, rect.top),
                size = Size(right - left, rect.height), cornerRadius = CornerRadius(4.dp.toPx()))
        }
        for (rect in highlightRects) {
            val left = (rect.left - padding).coerceIn(0f, size.width)
            val right = (rect.right + padding).coerceIn(left, size.width)
            drawRoundRect(highlightBoxColor, topLeft = Offset(left, rect.top),
                size = Size(right - left, rect.height), cornerRadius = CornerRadius(4.dp.toPx()))
        }
    }
    Text(highlighted, color = Aw.Text, fontSize = 12.5.sp, lineHeight = 18.sp,
        onTextLayout = { layout = it; follow?.layout(messageId, it) }, modifier = modifier.then(decoration)
            .onGloballyPositioned { follow?.coordinates(messageId, it) }.pointerInput(rendered) {
            detectTapGestures(onLongPress = { point ->
                val activeScript = resolveScript()
                layout?.let { result -> activeScript.sentenceAt(result.getOffsetForPosition(point)).takeIf { it >= 0 }
                    ?.let { latestRead(activeScript, it) } }
            })
        })
}

/** Highlight boxes for characters [rangeStart, rangeEnd), one per visual run of each line. */
internal fun textRangeRects(result: TextLayoutResult, rangeStart: Int, rangeEnd: Int): List<Rect> {
    val len = result.layoutInput.text.length
    if (len == 0 || rangeStart !in 0 until len) return emptyList()
    val sentence = object { val start = rangeStart; val end = minOf(rangeEnd, len) }
    return buildList {
            if (sentence.end > sentence.start) {
                val first = result.getLineForOffset(sentence.start)
                val last = result.getLineForOffset(sentence.end - 1)
                for (line in first..last) {
                    val start = maxOf(sentence.start, result.getLineStart(line))
                    val end = minOf(sentence.end, result.getLineEnd(line, visibleEnd = true))
                    // Visual boxes, rather than start/end cursor positions, also handle RTL runs.
                    val boxes = (start until end).map { result.getBoundingBox(it) }
                        .filter { it.width > 0f }.sortedBy { it.left }
                    var run: Rect? = null
                    for (box in boxes) {
                        val previous = run
                        if (previous != null && box.left <= previous.right + 0.5f)
                            run = Rect(previous.left, result.getLineTop(line), maxOf(previous.right, box.right), result.getLineBottom(line))
                        else {
                            run?.let { add(it) }
                            run = Rect(box.left, result.getLineTop(line), box.right, result.getLineBottom(line))
                        }
                    }
                    run?.let { add(it) }
                }
            }
    }
}

@Composable
internal fun ReadAloudPill(playback: State<ReadAloudPlayback?>, speed: Float, messageId: String?, messages: List<ChatMessage>,
    onOpen: () -> Unit, onSkip: (ReadAloudSkip) -> Unit, onRestart: () -> Unit, onStop: () -> Unit,
    modifier: Modifier = Modifier, backdrop: ChatBackdrop? = null) {
    val active = playback.value?.takeIf { it.messageId == messageId }
    val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    AnimatedVisibility(
        visible = active != null,
        modifier = modifier,
        enter = if (still) EnterTransition.None else fadeIn(tween(220, easing = AwEase)),
        exit = if (still) ExitTransition.None else fadeOut(tween(240, easing = AwEase)),
    ) {
        // Playback clears immediately on completion. Keep the last displayed frame for the fade.
        val last = remember { arrayOf(active) }
        SideEffect { if (active != null) last[0] = active }
        val shown = active ?: last[0] ?: return@AnimatedVisibility
        key(shown.messageId) {
            ReadAloudPillContent(shown, speed, active != null, messages, onOpen, onSkip, onRestart, onStop, backdrop)
        }
    }
}

internal val CHIP_SHADOW_ROOM = 12.dp

@Composable
private fun ReadAloudPillContent(current: ReadAloudPlayback, speed: Float, interactive: Boolean, messages: List<ChatMessage>,
    onOpen: () -> Unit, onSkip: (ReadAloudSkip) -> Unit, onRestart: () -> Unit, onStop: () -> Unit, backdrop: ChatBackdrop?) {
    val scope = rememberCoroutineScope()
    // Looked up once per sentence, not on every playback tick.
    val ahead = remember(current.messageId, current.script, current.progress.sentence, messages) {
        readAloudSkipForward(current, messages)
    }
    val offset = remember { Animatable(0f) }
    val latestStop by rememberUpdatedState(onStop)
    val canInteract by rememberUpdatedState(interactive)
    LaunchedEffect(interactive) { if (interactive) offset.snapTo(0f) }
    val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    // Swiped sideways like a notification, the chip ends the reading. Touch is read before the
    // chip moves, so the drag follows the finger rather than the moving chip.
    // The outer room keeps the shadow inside the chip's own bounds while it fades in and out.
    Row(Modifier.padding(CHIP_SHADOW_ROOM).pointerInput(interactive, still) {
            if (!interactive) return@pointerInput
            val tracker = VelocityTracker()
            fun settle() = scope.launch {
                val width = size.width.toFloat()
                if (readAloudChipSwipeEnds(offset.value, width, tracker.calculateVelocity().x, 600.dp.toPx())) {
                    if (!still) offset.animateTo(if (offset.value > 0f) width else -width, tween(140))
                    if (canInteract) latestStop()
                } else if (still) offset.snapTo(0f) else offset.animateTo(0f, spring())
            }
            detectHorizontalDragGestures(
                onDragStart = { tracker.resetTracking() },
                onDragEnd = { settle() },
                onDragCancel = { scope.launch { offset.snapTo(0f) } },
                onHorizontalDrag = { change, amount ->
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    scope.launch { offset.snapTo(offset.value + amount) }
                },
            )
        }.graphicsLayer {
            compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
            translationX = offset.value
            alpha = 1f - 0.7f * (abs(offset.value) / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
        }.semantics {
            if (interactive) customActions = listOf(CustomAccessibilityAction("Stop reading aloud") {
                if (canInteract) { latestStop(); true } else false
            })
        }
        .floatingChip(backdrop, 18.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // The clock gives way first, so both skip buttons keep their size on a small screen.
        Row(Modifier.weight(1f, fill = false).clickable(enabled = interactive, role = Role.Button, onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            ReadAloudBars(active = !current.progress.paused && !current.progress.waiting, animateEnabled = interactive)
            Text(if (current.progress.paused) "Paused" else if (current.progress.waiting) "Buffering…" else
                readAloudClock((current.script.positionMs(current.progress) / speed).toLong()),
                color = Aw.Text, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.width(1.dp).height(16.dp).background(Aw.TextTertiary.copy(alpha = 0.3f)))
        Box(Modifier.combinedClickable(enabled = interactive, role = Role.Button, onLongClickLabel = "Read from beginning",
                onLongClick = onRestart,
                onClick = { onSkip(readAloudSkipBack(current, messages)) })
            .semantics { contentDescription = "Previous paragraph" }.padding(horizontal = 9.dp, vertical = 8.dp)) {
            Icon(Icons.Rounded.SkipPrevious, null, tint = Aw.Text, modifier = Modifier.size(18.dp))
        }
        Box(Modifier.clickable(enabled = interactive && ahead != null, role = Role.Button) { ahead?.let(onSkip) }
            .semantics { contentDescription = "Next paragraph" }.padding(horizontal = 9.dp, vertical = 8.dp)) {
            Icon(Icons.Rounded.SkipNext, null, tint = if (ahead != null) Aw.Text else Aw.Text.copy(alpha = 0.35f),
                modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ReadAloudBars(active: Boolean, animateEnabled: Boolean = true) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val foreground = lifecycle.currentStateFlow.collectAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val animate = animateEnabled && active && foreground && !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
    // Kept across pause/buffering: cancelling the frame loop freezes the exact current shape.
    var phase by remember { mutableFloatStateOf(0.4f) }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        var previous = 0L
        while (true) withFrameNanos { now ->
            if (previous == 0L) previous = now
            else if (now - previous >= 33_000_000L) {
                phase = (phase + (now - previous) / 1_000_000_000f * 5f) % (2f * PI.toFloat())
                previous = now
            }
        }
    }
    val activeBarColor = if (!AwTheme.isLight && AwTheme.theme == AwThemeId.GRAPHITE) Color(0xFF8BB5FF) else Aw.Primary
    // Their own layer: the moving bars must not redraw the blurred surface behind them.
    Canvas(Modifier.size(width = 13.dp, height = 16.dp).graphicsLayer {}) {
        val color = if (active) activeBarColor else Aw.TextTertiary
        // Animation state is read only during drawing, never by the surrounding chat composition.
        val currentPhase = phase
        for (bar in 0..2) {
            val height = size.height * (0.3f + 0.7f * (sin(currentPhase + bar * 1.2f) + 1f) / 2f)
            drawRoundRect(color, topLeft = Offset(bar * 5.dp.toPx(), (size.height - height) / 2f),
                size = Size(3.dp.toPx(), height), cornerRadius = CornerRadius(1.5.dp.toPx()))
        }
    }
}

private data class ReadAloudScrub(val timeMs: Long, val totalMs: Long, val sentence: Int)

@Composable
private fun PlayPauseMorphIcon(isPlaying: Boolean, tint: Color, still: Boolean) {
    val morph by animateFloatAsState(
        if (isPlaying) 1f else 0f,
        if (still) snap() else spring(dampingRatio = 0.72f, stiffness = 520f),
        label = "playPauseIcon",
    )
    Canvas(Modifier.size(24.dp)) {
        val t = morph.coerceIn(0f, 1f)
        val w = size.width
        val h = size.height
        fun lx(a: Float, b: Float) = w * (a + (b - a) * t)
        fun ly(a: Float, b: Float) = h * (a + (b - a) * t)

        // Two halves split seamlessly across the vertical center: left triangle half -> left bar; right tip -> right bar.
        val left = Path().apply {
            moveTo(lx(0.26f, 0.22f), ly(0.19f, 0.20f))
            lineTo(lx(0.55f, 0.41f), ly(0.355f, 0.20f))
            lineTo(lx(0.55f, 0.41f), ly(0.645f, 0.80f))
            lineTo(lx(0.26f, 0.22f), ly(0.81f, 0.80f))
            close()
        }
        val right = Path().apply {
            moveTo(lx(0.53f, 0.59f), ly(0.345f, 0.20f))
            lineTo(lx(0.84f, 0.78f), ly(0.50f, 0.20f))
            lineTo(lx(0.84f, 0.78f), ly(0.50f, 0.80f))
            lineTo(lx(0.53f, 0.59f), ly(0.655f, 0.80f))
            close()
        }
        val roundStroke = Stroke(width = 2.4.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round)
        drawPath(left, tint, style = Fill)
        drawPath(left, tint, style = roundStroke)
        drawPath(right, tint, style = Fill)
        drawPath(right, tint, style = roundStroke)
    }
}

@Composable
private fun ReadAloudTimeline(script: ReadAloudScript, progress: ReadAloudProgress?, accent: Color = Aw.Primary,
    still: Boolean = false, onPreview: (ReadAloudScrub?) -> Unit, onSeek: (Int) -> Unit) {
    val total = script.totalMs(progress).coerceAtLeast(1L)
    val position = script.positionMs(progress)
    val boundaryFractions = remember(script, progress, total) { script.paragraphBoundaryFractions(progress) }
    val latestSeek by rememberUpdatedState(onSeek)
    val latestPreview by rememberUpdatedState(onPreview)
    val latestProgress by rememberUpdatedState(progress)
    val latestTotal by rememberUpdatedState(total)
    var dragFraction by remember(script) { mutableStateOf<Float?>(null) }
    var dragTime by remember(script) { mutableLongStateOf(0L) }
    val targetProgress = (position.toFloat() / total).coerceIn(0f, 1f)
    val smoothProgress by animateFloatAsState(
        targetProgress,
        if (still) snap() else tween(190, easing = AwEase),
        label = "timelineProgress",
    )
    val shownFraction = dragFraction ?: smoothProgress
    val thumbRadius by animateDpAsState(
        if (dragFraction != null) 8.dp else 5.5.dp,
        if (still) snap() else spring(dampingRatio = 0.62f, stiffness = 700f),
        label = "timelineThumb",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().height(20.dp).semantics { contentDescription = "Tap or drag timeline to skip to a sentence" }
            // Only horizontal motion over the timeline claims a drag. Vertical scrolling and
            // the screen-edge dismiss gesture keep their own touch areas and slop handling.
            .pointerInput(script) {
                var gestureTotal = 1L
                var gestureProgress: ReadAloudProgress? = null
                detectHorizontalDragGestures(
                    onDragStart = { point ->
                        gestureTotal = latestTotal
                        gestureProgress = latestProgress
                        dragFraction = (point.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragTime = (gestureTotal * checkNotNull(dragFraction)).toLong()
                        latestPreview(ReadAloudScrub(dragTime, gestureTotal, script.sentenceAtMs(dragTime, gestureProgress)))
                    },
                    onHorizontalDrag = { change, _ ->
                        dragFraction = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragTime = (gestureTotal * checkNotNull(dragFraction)).toLong()
                        latestPreview(ReadAloudScrub(dragTime, gestureTotal, script.sentenceAtMs(dragTime, gestureProgress)))
                    },
                    onDragEnd = {
                        // Preview is local: one seek is sent on release, never while scrubbing.
                        if (dragFraction != null && script.size > 0)
                            latestSeek(script.sentenceAtMs(dragTime, gestureProgress))
                        dragFraction = null; latestPreview(null)
                    },
                    onDragCancel = { dragFraction = null; latestPreview(null) },
                )
            }
            .pointerInput(script) {
                detectTapGestures { point ->
                    if (script.size > 0) latestSeek(script.sentenceAtMs(
                        (latestTotal * (point.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)).toLong(), latestProgress))
                }
            }) {
            val y = size.height / 2
            val x = size.width * shownFraction
            drawLine(Aw.SurfaceHigh, Offset(0f, y), Offset(size.width, y), 5.5.dp.toPx(), StrokeCap.Round)
            drawLine(accent, Offset(0f, y), Offset(x, y), 5.5.dp.toPx(), StrokeCap.Round)
            for (frac in boundaryFractions) {
                val px = (size.width * frac).coerceIn(3.dp.toPx(), size.width - 3.dp.toPx())
                drawLine(Aw.Bg.copy(alpha = 0.85f), Offset(px, y - 3.5.dp.toPx()), Offset(px, y + 3.5.dp.toPx()), 1.8.dp.toPx())
            }
            if (dragFraction != null) {
                drawCircle(accent.copy(alpha = 0.28f), radius = (thumbRadius + 4.dp).toPx(), center = Offset(x, y))
            }
            drawCircle(accent, radius = thumbRadius.toPx(), center = Offset(x, y))
        }
    }
}

@Composable
private fun ReadAloudTempoOverlay(
    speed: Float,
    snappedStop: Float?,
    remainingMs: Long,
    accent: Color,
    accentText: Color,
    sideBg: Color,
    sideBorder: Color,
    pillBg: Color,
    pillBorder: Color,
    interactive: Boolean,
    still: Boolean,
    thumbFractionProvider: () -> Float,
    detentPulseProvider: () -> Float,
    onDragStateChange: (Boolean) -> Unit,
    onChangePoint: (ReadAloudMeterPoint, Float, Boolean) -> Unit,
    onDone: () -> Unit,
) {
    val latestOnChange by rememberUpdatedState(onChangePoint)
    val latestOnDragState by rememberUpdatedState(onDragStateChange)
    val latestSpeed by rememberUpdatedState(speed)
    val doneInteractions = remember { MutableInteractionSource() }
    val isLight = AwTheme.isLight
    val scrimAlpha = if (isLight) 0.54f else if (AwTheme.amoled) 0.48f else 0.44f

    Box(
        Modifier
            .fillMaxSize()
            .background(Aw.Bg.copy(alpha = scrimAlpha))
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(accent.copy(alpha = if (isLight) 0.14f else 0.18f), Color.Transparent),
                        center = Offset(size.width * 0.72f, size.height * 0.5f),
                        radius = size.minDimension * 0.50f,
                    ),
                )
            }
            .then(if (interactive) Modifier.pointerInput(Unit) { detectTapGestures { } } else Modifier),
    ) {
        Column(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = 20.dp)
                .width(96.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "TEMPO",
                color = Aw.TextSecondary,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
            )
            Text(
                formatReadAloudSpeedMeter(speed),
                color = if (snappedStop != null) accentText else Aw.Text,
                fontSize = 27.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .graphicsLayer {
                        val p = detentPulseProvider()
                        val pop = if (!still && p > 0f && p < 1f) 1f + 0.08f * sin(PI * p).toFloat() else 1f
                        scaleX = pop
                        scaleY = pop
                    }
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            Text(readAloudPaceLabel(speed), color = accentText, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            Text("~${readAloudClock(remainingMs)} left", color = Aw.TextSecondary, fontSize = 9.5.sp)
            Spacer(Modifier.height(5.dp))
            Row(
                Modifier
                    .pressScale(doneInteractions, 0.90f, RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .background(sideBg.copy(alpha = 0.92f))
                    .border(1.25.dp, sideBorder, RoundedCornerShape(50))
                    .clickable(interactionSource = doneInteractions, indication = null, enabled = interactive, role = Role.Button, onClick = onDone)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Check, null, tint = Aw.Text, modifier = Modifier.size(12.dp))
                Text("Done", color = Aw.Text, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Single unified swipe & tap zone covering both rail and stop labels so drags started anywhere respond instantly.
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 12.dp, top = 28.dp, bottom = 28.dp)
                .width(92.dp)
                .fillMaxHeight()
                .then(
                    if (interactive) {
                        Modifier.pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                val pad = 12.dp.toPx()
                                val railH = (size.height - pad * 2f).coerceAtLeast(1f)
                                val startY = down.position.y
                                var dragged = false
                                val slop = 3.dp.toPx()
                                latestOnDragState(true)
                                try {
                                    val initialFrac = 1f - ((startY - pad) / railH)
                                    val initialPt = readAloudFractionToMeter(initialFrac)
                                    latestOnChange(initialPt, readAloudDragVisualFraction(initialFrac, initialPt), false)
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                            ?: event.changes.firstOrNull { it.pressed }
                                            ?: break
                                        if (!change.pressed) break
                                        if (!dragged && abs(change.position.y - startY) >= slop) {
                                            dragged = true
                                        }
                                        if (change.positionChanged()) {
                                            change.consume()
                                            val rawFrac = 1f - ((change.position.y - pad) / railH)
                                            val pt = readAloudFractionToMeter(rawFrac)
                                            val visual = if (dragged) readAloudDragVisualFraction(rawFrac, pt) else pt.visualFraction
                                            latestOnChange(pt, visual, dragged)
                                        }
                                    }
                                } finally {
                                    latestOnDragState(false)
                                }
                            }
                        }
                    } else {
                        Modifier
                    }
                )
                .semantics {
                    contentDescription = "Vertical tempo slider, ${formatReadAloudSpeedMeter(speed)}, swipe up to speed up, down to slow down"
                    customActions = listOf(
                        CustomAccessibilityAction("Faster") {
                            val next = normalizeReadAloudSpeed(latestSpeed + 0.1f)
                            val pt = readAloudFractionToMeter(readAloudSpeedToFraction(next), magnetRadius = 0f)
                            latestOnChange(pt, pt.visualFraction, false)
                            true
                        },
                        CustomAccessibilityAction("Slower") {
                            val prev = normalizeReadAloudSpeed(latestSpeed - 0.1f)
                            val pt = readAloudFractionToMeter(readAloudSpeedToFraction(prev), magnetRadius = 0f)
                            latestOnChange(pt, pt.visualFraction, false)
                            true
                        },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val railX = 18.dp.toPx()
                val topY = 12.dp.toPx()
                val bottomY = size.height - 12.dp.toPx()
                val railH = (bottomY - topY).coerceAtLeast(1f)
                val fraction = thumbFractionProvider().coerceIn(0f, 1f)
                val thumbY = bottomY - railH * fraction
                val stroke = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                drawLine(Aw.SurfaceHigh, Offset(railX, topY), Offset(railX, bottomY), stroke.width, StrokeCap.Round)
                drawLine(accent, Offset(railX, bottomY), Offset(railX, thumbY), stroke.width, StrokeCap.Round)

                val n = READ_ALOUD_SPEED_STOPS.size - 1
                READ_ALOUD_SPEED_STOPS.forEachIndexed { idx, stopVal ->
                    val sy = bottomY - railH * (idx.toFloat() / n)
                    val active = abs(speed - stopVal) < 0.05f
                    val reached = speed + 0.01f >= stopVal
                    val tickHalf = if (active) 9.5.dp.toPx() else 7.dp.toPx()
                    val tickColor = when {
                        active -> accent
                        reached -> pillBorder
                        else -> sideBorder
                    }
                    drawLine(tickColor, Offset(railX - tickHalf, sy), Offset(railX + tickHalf, sy), 2.dp.toPx(), StrokeCap.Round)
                }

                val pulse = detentPulseProvider()
                if (!still && pulse in 0.001f..0.999f) {
                    drawCircle(
                        accent.copy(alpha = 0.72f * (1f - pulse)),
                        radius = (8f + 12f * pulse).dp.toPx(),
                        center = Offset(railX, thumbY),
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
                drawCircle(accent.copy(alpha = 0.28f), radius = 12.dp.toPx(), center = Offset(railX, thumbY))
                drawCircle(Color.White, radius = 8.dp.toPx(), center = Offset(railX, thumbY))
                drawCircle(accent, radius = 8.dp.toPx(), center = Offset(railX, thumbY), style = Stroke(width = 3.dp.toPx()))
            }

            // Visual stop labels aligned beside each tick mark; touch events are handled by the unified rail container.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val n = READ_ALOUD_SPEED_STOPS.size - 1
                val topPad = 12.dp
                val usableH = (maxHeight - 24.dp).coerceAtLeast(1.dp)
                READ_ALOUD_SPEED_STOPS.forEachIndexed { idx, stopVal ->
                    val frac = idx.toFloat() / n
                    val centerY = topPad + usableH * (1f - frac)
                    val isCurrent = abs(speed - stopVal) < 0.05f
                    Box(
                        Modifier
                            .offset(x = 30.dp, y = (centerY - 10.dp).coerceIn(0.dp, maxHeight - 20.dp))
                            .height(20.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .then(
                                if (isCurrent) Modifier.background(pillBg).border(1.dp, pillBorder, RoundedCornerShape(6.dp))
                                else Modifier
                            )
                            .padding(horizontal = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            formatReadAloudSpeedCompact(stopVal),
                            color = if (isCurrent) accentText else Aw.Text.copy(alpha = 0.78f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}
