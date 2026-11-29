package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.State
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.LocalScreenIsActive
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.RotaryScrollableBehavior
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.timeTextCurvedText
import androidx.wear.compose.foundation.CurvedTextStyle

/**
 * Agentic Wear design tokens: an OLED-black, neutral-grey palette with white
 * primary actions and status colours used only for small signals.
 */
internal object Aw {
    // Theme-driven surfaces and text (see AwTheme.kt); Graphite on AMOLED black is the original palette.
    val Bg: Color get() = AwTheme.palette.bg
    val Surface: Color get() = AwTheme.palette.surface
    val SurfaceRaised: Color get() = AwTheme.palette.surfaceRaised
    val SurfaceHigh: Color get() = AwTheme.palette.surfaceHigh
    val Line: Color get() = AwTheme.palette.line
    val LineStrong: Color get() = AwTheme.palette.lineStrong
    val Text: Color get() = AwTheme.palette.text
    val TextSecondary: Color get() = AwTheme.palette.textSecondary
    val TextTertiary: Color get() = AwTheme.palette.textTertiary
    /** Primary actions (edge button, selected controls); white in Graphite, the accent in other themes. */
    val Primary: Color get() = AwTheme.palette.primary
    val OnPrimary: Color get() = AwTheme.palette.onPrimary
    val AccentText: Color get() = AwTheme.palette.accentText
    val AccentSoft: Color get() = AwTheme.palette.accentSoft
    // Status colours keep high contrast on both dark/tinted and Light themes.
    val Working: Color get() = if (AwTheme.isLight) Color(0xFF2563EB) else Color(0xFF8AB4FF)
    val Ready: Color get() = if (AwTheme.isLight) Color(0xFF16A34A) else Color(0xFF5AD08C)
    val ReadyText: Color get() = if (AwTheme.isLight) Color(0xFF15803D) else Color(0xFF86E3AD)
    val Attention: Color get() = if (AwTheme.isLight) Color(0xFFD97706) else Color(0xFFF2B24A)
    val Error: Color get() = if (AwTheme.isLight) Color(0xFFDC2626) else Color(0xFFFF6B6B)
    val ErrorText: Color get() = if (AwTheme.isLight) Color(0xFFB91C1C) else Color(0xFFFF9A9A)
    val End: Color get() = if (AwTheme.isLight) Color(0xFFDC2626) else Color(0xFFE5484D)
    val ErrorSurface: Color get() = if (AwTheme.isLight) Color(0xFFFDE8EA) else Color(0xFF2A1416)
    val ErrorSoft: Color get() = if (AwTheme.isLight) Color(0xFF991B1B) else Color(0xFFFFC2C2)
    val AttentionSurface: Color get() = if (AwTheme.isLight) Color(0xFFFEF3C7) else Color(0xFF1C1710)

    val CardShape = RoundedCornerShape(22.dp)
    val PillShape = RoundedCornerShape(50)
    val MotionDuration = 340
}

internal object AwType {
    // Getters, so text follows the active theme.
    val Title: TextStyle get() = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = Aw.Text)
    val Body: TextStyle get() = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, color = Aw.Text)
    val Row: TextStyle get() = TextStyle(fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, color = Aw.Text)
    val Label: TextStyle get() = TextStyle(fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, color = Aw.TextSecondary)
    val Caption: TextStyle get() = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, color = Aw.TextSecondary)
    val Micro: TextStyle get() = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, color = Aw.TextTertiary)
}

/**
 * Scales a pressed control with a springy press and a small bounce on release, and lays a faint
 * white highlight over it while held. Scale runs in a GPU layer and the highlight in the draw
 * phase, so presses never recompose or relayout.
 */
@Composable
internal fun Modifier.pressScale(interactions: MutableInteractionSource, pressedScale: Float = 0.96f, shape: Shape = RectangleShape): Modifier {
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) pressedScale else 1f,
        if (pressed) spring(dampingRatio = .6f, stiffness = 900f) else spring(dampingRatio = .45f, stiffness = 500f),
        label = "press",
    )
    val isLight = AwTheme.isLight
    val highlight by animateFloatAsState(if (pressed) .06f else 0f, tween(120), label = "press highlight")
    return graphicsLayer { scaleX = scale; scaleY = scale }
        .drawWithContent {
            drawContent()
            if (highlight > .001f) {
                val ink = if (isLight) Color.Black else Color.White
                val alpha = if (isLight) highlight * 1.5f else highlight
                drawOutline(shape.createOutline(size, layoutDirection, this), ink, alpha = alpha)
            }
        }
}

/**
 * Fades scrolled content into the bezel at the top and bottom of the round screen. A list's motion [blur] is drawn on
 * this same layer, so scrolling never adds a second full-screen layer.
 */
internal fun Modifier.fadeEdges(
    top: Dp = 42.dp, bottom: Dp = 30.dp, blur: ScrollBlur? = null, contentAlpha: (() -> Float)? = null,
): Modifier =
    graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
        renderEffect = blur?.effect()
        alpha = contentAlpha?.invoke() ?: 1f
    }
        .drawWithCache {
            val h = size.height
            val mask = Brush.verticalGradient(
                0f to Color.Transparent,
                (top.toPx() * 0.5f / h).coerceIn(0f, .5f) to Color.Transparent,
                (top.toPx() / h).coerceIn(0f, .5f) to Color.Black,
                (1f - bottom.toPx() / h).coerceIn(.5f, 1f) to Color.Black,
                1f to Color.Transparent,
            )
            onDrawWithContent {
                drawContent()
                drawRect(mask, blendMode = BlendMode.DstIn)
            }
        }

@Composable
internal fun AwTimeText(working: Boolean = false, label: String = "Working") {
    val palette = AwTheme.palette
    TimeText(backgroundColor = palette.surface) { time ->
        val clockStyle = CurvedTextStyle(fontSize = 12.sp, color = palette.text)
        timeTextCurvedText(if (working) "$time · " else time, clockStyle)
        if (working) timeTextCurvedText(label,
            CurvedTextStyle(fontSize = 12.sp, color = palette.accentText, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
internal fun roundHorizontalPadding(): Dp {
    val config = LocalConfiguration.current
    return if (config.isScreenRound) (config.screenWidthDp * 0.085f).dp else 12.dp
}

/** Height of [AwEdgeButton]; it also sits 3 dp above the bottom edge. */
@Composable
internal fun awEdgeButtonHeight(): Dp = (LocalConfiguration.current.screenHeightDp * 0.21f).dp.coerceAtLeast(44.dp)

/** Label top is this far above the edge button on square screens (round keeps 30 dp). */
internal val homeLabelGap = 21.dp

/** Where Home draws its orb or Dot; the Dot call uses the same slot so the figure never moves between them. */
internal data class HomeFigureSlot(val size: Dp, val centerY: Dp)

/**
 * Round screens keep the approved 40 % orb at 42.5 % height. Square screens have no curve to spare, so the
 * figure is sized to sit between the chat chip and the edge button with room for the label under it.
 */
@Composable
internal fun homeFigureSlot(width: Dp, height: Dp): HomeFigureSlot {
    if (LocalConfiguration.current.isScreenRound) return HomeFigureSlot(width * .4f, height * .425f)
    val chipBottom = awHeaderTop(height) + 30.dp
    val edgeTop = height - 3.dp - awEdgeButtonHeight()
    // Orb 3 dp under the chip; the label (see [homeLabelCap]) sits ~7 dp under it, 21 dp above the edge button.
    val size = minOf(width * .4f, (edgeTop - homeLabelGap - 10.dp - chipBottom) / .84f).coerceAtLeast(36.dp)
    return HomeFigureSlot(size, chipBottom + 3.dp + size * .41f)
}

/** Top inset for headers under TimeText: proportional on round, never under the flat time row on square. */
@Composable
internal fun awHeaderTop(height: Dp): Dp =
    if (LocalConfiguration.current.isScreenRound) height * 0.105f else maxOf(height * 0.105f, 24.dp)

/** A crown-scrollable, edge-faded column for detail screens and dialogs. */
@Composable
internal fun AwScrollColumn(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    topPadding: Dp = 32.dp,
    bottomPadding: Dp = 64.dp,
    spacing: Dp = 6.dp,
    horizontalAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    focusRequester: FocusRequester? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val defaultFocus = remember { FocusRequester() }
    val focus = focusRequester ?: defaultFocus
    val rotary = rememberAwRotaryBehavior(scrollState)
    TakeCrownBack(focus)
    Column(
        modifier
            .fillMaxSize()
            .fadeEdges(blur = rememberScrollBlur(scrollState))
            .requestFocusOnHierarchyActive()
            .rotaryScrollable(rotary, focus)
            .verticalScroll(scrollState)
            .padding(horizontal = roundHorizontalPadding())
            .padding(top = topPadding, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        horizontalAlignment = horizontalAlignment,
    ) { content() }
}

/** A crown-scrollable, edge-faded lazy list; rows smear with the motion while it scrolls fast (see MotionBlur.kt). */
@Composable
internal fun AwLazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    topPadding: Dp = 32.dp,
    bottomPadding: Dp = 64.dp,
    spacing: Dp = 6.dp,
    contentAlpha: (() -> Float)? = null,
    focus: FocusRequester = remember { FocusRequester() },
    content: LazyListScope.() -> Unit,
) {
    val rotary = rememberAwRotaryBehavior(state)
    TakeCrownBack(focus)
    LazyColumn(
        modifier
            .fillMaxSize()
            .fadeEdges(blur = rememberScrollBlur(state), contentAlpha = contentAlpha)
            .requestFocusOnHierarchyActive()
            .rotaryScrollable(rotary, focus),
        state = state,
        contentPadding = PaddingValues(
            start = roundHorizontalPadding(),
            end = roundHorizontalPadding(),
            top = topPadding,
            bottom = bottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(spacing),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

/**
 * The crown follows focus. A dialog's own list takes focus while it is open, and when the dialog leaves nothing gave it
 * back, so the crown stopped working (for example after "Don't keep" on a draft). Each dialog that leaves bumps this
 * count, and the scrollable list still on screen then takes the crown again.
 */
internal class CrownFocus {
    var returns by mutableIntStateOf(0)
    var overlays = 0
    var chatHistory: FocusRequester? = null

    fun restoreChatFocus(): Boolean = overlays == 0 && chatHistory?.requestFocus() == true
}
internal val LocalCrownFocus = staticCompositionLocalOf { CrownFocus() }

@Composable
internal fun ReserveOverlayCrown() {
    val crown = LocalCrownFocus.current
    DisposableEffect(crown) {
        crown.overlays++
        onDispose {
            crown.overlays--
            crown.returns++
        }
    }
}

@Composable
private fun TakeCrownBack(focus: FocusRequester) {
    val returns = LocalCrownFocus.current.returns
    val active = LocalScreenIsActive.current
    LaunchedEffect(returns) { if (active && returns > 0) runCatching { focus.requestFocus() } }
}

/** Wear 1.6.2 creates a new velocity/animation accumulator on each behavior() call.
 * Keep the live accumulator across content, padding and status recompositions. */
@Composable
internal fun rememberAwRotaryBehavior(state: ScrollableState): RotaryScrollableBehavior {
    val candidate = RotaryScrollableDefaults.behavior(state)
    return remember(state) { candidate }
}

@Composable
internal fun AwScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = AwType.Title,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
    )
}

@Composable
internal fun AwSectionLabel(text: String) {
    Text(
        text,
        style = AwType.Micro.copy(fontWeight = FontWeight.SemiBold, fontSize = 10.5.sp),
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 1.dp),
    )
}

/**
 * Edge button outline: rounded top corners, with a bottom arc concentric with
 * the round display so the gap to the bezel stays even all the way around.
 */
/**
 * The edge button's outline on a round screen: rounded top corners, sides that turn into the screen's own curve
 * through round fillets tangent to both (no pinched corners), and a bottom arc concentric with the bezel.
 */
internal class EdgeButtonShape(private val screenRadiusPx: Float, private val bottomInsetPx: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val rr = screenRadiusPx - bottomInsetPx
        val cy = h - rr
        val fillet = minOf(h * 0.36f, w * 0.18f)
        // Fillet centre: `fillet` in from the side and internally tangent to the bezel circle.
        val reach = (rr - fillet) * (rr - fillet) - (cx - fillet) * (cx - fillet)
        if (rr <= cx || reach <= 0f) return Outline.Rounded(RoundRect(0f, 0f, w, h, CornerRadius(minOf(h, w) / 2f)))
        val filletY = cy + sqrt(reach)
        // Clamp the top corner radius to the fillet's start so the side line never runs backwards.
        val top = minOf(h * 0.42f, w * 0.2f, filletY)
        if (top < 1f || filletY > h) return Outline.Rounded(RoundRect(0f, 0f, w, h, CornerRadius(minOf(h, w) / 2f)))
        // Direction from the bezel centre to the right fillet centre; the tangent point lies along it.
        val towards = Math.toDegrees(atan2((filletY - cy).toDouble(), (w - fillet - cx).toDouble())).toFloat()
        val path = Path().apply {
            moveTo(0f, top)
            arcTo(Rect(0f, 0f, 2f * top, 2f * top), 180f, 90f, false)
            lineTo(w - top, 0f)
            arcTo(Rect(w - 2f * top, 0f, w, 2f * top), 270f, 90f, false)
            lineTo(w, filletY)
            arcTo(Rect(w - 2f * fillet, filletY - fillet, w, filletY + fillet), 0f, towards, false)
            arcTo(Rect(cx - rr, cy - rr, cx + rr, cy + rr), towards, 180f - 2f * towards, false)
            arcTo(Rect(0f, filletY - fillet, 2f * fillet, filletY + fillet), 180f - towards, towards, false)
            close()
        }
        return Outline.Generic(path)
    }
}

/**
 * The single most important action on a screen, hugging the bottom bezel.
 * Supports an optional long press (Send uses it for Steer/Queue).
 */
@Composable
internal fun BoxScope.AwEdgeButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = true,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    /** A softer main action in the theme's accent tint (Home's Dictate); ignored when [primary]. */
    tonal: Boolean = false,
    fadeExtra: Dp = 26.dp,
) {
    val config = LocalConfiguration.current
    // Square screens have no bezel curve to follow: a wide bar along the bottom edge, its corners echoing the display's.
    val width = (config.screenWidthDp * if (config.isScreenRound) 0.58f else 0.9f).dp
    val height = awEdgeButtonHeight()
    val density = LocalDensity.current
    val shape: Shape = remember(config.screenWidthDp, config.isScreenRound, density) {
        if (config.isScreenRound) with(density) { EdgeButtonShape((config.screenWidthDp / 2f).dp.toPx(), 3.dp.toPx()) }
        else RoundedCornerShape(topStart = height * 0.5f, topEnd = height * 0.5f, bottomStart = 18.dp, bottomEnd = 18.dp)
    }
    val interactions = remember { MutableInteractionSource() }
    val haptics = LocalHapticFeedback.current
    val container = when {
        !enabled -> Aw.SurfaceHigh
        primary -> Aw.Primary
        tonal -> Aw.AccentSoft.compositeOver(Aw.Bg)
        else -> Aw.SurfaceRaised
    }
    val content = when {
        !enabled -> Aw.TextTertiary
        primary -> Aw.OnPrimary
        tonal -> Aw.AccentText
        else -> Aw.Text
    }
    // Bottom fade so scrolled content never collides with the action.
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(height + fadeExtra)
            .background(Brush.verticalGradient(0f to Color.Transparent, .38f to Aw.Bg.copy(alpha = .94f), 1f to Aw.Bg)),
    )
    Row(
        modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = 3.dp)
            .size(width, height)
            .pressScale(interactions, shape = shape)
            .clip(shape)
            .background(container)
            .then(if (!primary && !tonal && enabled) Modifier.border(1.dp, Aw.Line, shape) else Modifier)
            .combinedClickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onLongClickLabel = onLongClickLabel,
                onLongClick = onLongClick?.let { long -> { haptics.performHapticFeedback(HapticFeedbackType.LongPress); long() } },
                onClick = onClick,
            )
            .padding(bottom = if (config.isScreenRound) height * 0.14f else 0.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(label, color = content, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A full-width tappable row card used for chats, activity and settings. */
@Composable
internal fun AwRowCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 52.dp,
    container: Color = Aw.Surface,
    onLongClick: (() -> Unit)? = null,
    horizontalPadding: Dp = 12.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .pressScale(interactions, 0.97f, Aw.CardShape)
            .clip(Aw.CardShape)
            .background(container)
            .then(if (selected) Modifier.border(1.dp, Aw.LineStrong, Aw.CardShape) else Modifier)
            .combinedClickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        content = content,
    )
}

/** Destructive row that needs a second tap within 3 s before [onConfirm] runs. */
@Composable
internal fun AwConfirmRow(label: String, confirmLabel: String, enabled: Boolean = true, onConfirm: () -> Unit) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { kotlinx.coroutines.delay(3000); armed = false } }
    AwRowCard(
        onClick = {
            if (armed) { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); armed = false; onConfirm() }
            else { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.GestureThresholdActivate); armed = true }
        },
        enabled = enabled,
        container = if (armed) Aw.ErrorText.copy(alpha = .22f) else Color.Transparent,
        minHeight = 44.dp,
    ) {
        Spacer(Modifier.weight(1f))
        Text(if (armed) confirmLabel else label, color = Aw.ErrorText, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
    }
}

@Composable
internal fun AwRowText(title: String, subtitle: String?, modifier: Modifier = Modifier, subtitleColor: Color = Aw.TextSecondary, titleLines: Int = 2) {
    Column(modifier) {
        Text(title, style = AwType.Row, maxLines = titleLines, overflow = TextOverflow.Ellipsis)
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = AwType.Caption.copy(color = subtitleColor), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A single-choice option row with a radio indicator. */
@Composable
internal fun AwOption(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit, icon: ImageVector? = null) {
    val haptics = LocalHapticFeedback.current
    AwRowCard(
        onClick = { haptics.performHapticFeedback(HapticFeedbackType.ToggleOn); onClick() },
        selected = selected,
        container = if (selected) Aw.SurfaceRaised else Aw.Surface,
        minHeight = 50.dp,
        modifier = Modifier.semantics(mergeDescendants = true) {
            this.selected = selected
            stateDescription = if (selected) "Selected" else "Not selected"
        },
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(17.dp))
        AwRowText(title, subtitle, Modifier.weight(1f))
        RadioDot(selected)
    }
}

@Composable
internal fun RadioDot(selected: Boolean) {
    Box(
        Modifier
            .size(18.dp)
            .clip(CircleShape)
            .background(if (selected) Aw.Primary else Color.Transparent)
            .border(1.5.dp, if (selected) Aw.Primary else Aw.LineStrong, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Box(Modifier.size(6.dp).clip(CircleShape).background(Aw.OnPrimary))
    }
}

@Composable
internal fun AwToggleRow(title: String, subtitle: String?, checked: Boolean, onToggle: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    AwRowCard(
        onClick = { haptics.performHapticFeedback(HapticFeedbackType.ToggleOn); onToggle(!checked) },
        minHeight = 50.dp,
        modifier = Modifier.semantics(mergeDescendants = true) { stateDescription = if (checked) "On" else "Off" },
    ) {
        AwRowText(title, subtitle, Modifier.weight(1f))
        val knob by animateFloatAsState(if (checked) 1f else 0f, spring(dampingRatio = .6f, stiffness = 500f), label = "toggle")
        Box(
            Modifier
                .size(34.dp, 20.dp)
                .clip(Aw.PillShape)
                .background(if (checked) Aw.Primary else if (AwTheme.isLight) Aw.SurfaceHigh else Color(0xFF3A3A3A)),
        ) {
            Box(
                Modifier
                    .offset(x = (2 + 14 * knob).dp, y = 2.dp)
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(if (checked) Aw.OnPrimary else if (AwTheme.isLight) Color.White else Aw.Text),
            )
        }
    }
}

/** A pill button for secondary or paired actions (Allow / Decline). */
@Composable
internal fun AwPillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    height: Dp = 40.dp,
    destructive: Boolean = false,
    touchHeight: Dp = 0.dp,
) {
    val interactions = remember { MutableInteractionSource() }
    val container = when {
        destructive -> Aw.End
        primary -> Aw.Primary
        else -> Aw.SurfaceHigh
    }
    val content = when {
        destructive -> Color.White
        primary -> Aw.OnPrimary
        else -> Aw.Text
    }
    val click = Modifier.clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
    // Taller touch area (e.g. 48 dp) around the visual pill: the outer box takes the click, the pill stays `height`.
    val wide = touchHeight > height
    Box(if (wide) modifier.heightIn(min = touchHeight).then(click) else modifier, contentAlignment = Alignment.Center) {
    Row(
        (if (wide) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = height)
            .pressScale(interactions, shape = Aw.PillShape)
            .graphicsLayer { alpha = if (enabled) 1f else .45f }
            .clip(Aw.PillShape)
            .background(container)
            .then(if (wide) Modifier else click)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(label, color = content, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
    }
}

/** A circular icon button; sizes stay at or above the 48 dp touch target. */
@Composable
internal fun AwCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    container: Color = Aw.SurfaceRaised,
    content: Color = Aw.Text,
    enabled: Boolean = true,
    bordered: Boolean = true,
    badge: Color? = null,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    Box(
        modifier
            .size(maxOf(size, 48.dp))
            .combinedClickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onLongClickLabel = onLongClickLabel, onLongClick = onLongClick, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(size)
                .pressScale(interactions, 0.92f, CircleShape)
                .graphicsLayer { alpha = if (enabled) 1f else .45f }
                .clip(CircleShape)
                .background(container)
                .then(if (bordered) Modifier.border(1.dp, Aw.Line, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(size * 0.45f))
        }
        if (badge != null) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .offset(x = size * 0.32f, y = -size * 0.32f)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(Aw.SurfaceRaised)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(badge),
            )
        }
    }
}

/** True in ambient mode: infinite animations render a static frame and stop requesting frames. */
internal val LocalMotionPaused = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Shared ~30 fps grid. Throttled motion advances on the same vsyncs so redraws coalesce. */
internal const val MOTION_GRID_NANOS = 33_333_333L

/**
 * Suspends until the first frame in a later [stepNanos] slot than [lastNanos], sleeping between slots
 * instead of waking on every vsync. Runs [onFrame] inside that frame and returns its time.
 */
internal suspend inline fun awaitGridFrame(lastNanos: Long, stepNanos: Long = MOTION_GRID_NANOS, crossinline onFrame: (Long) -> Unit = {}): Long {
    while (true) {
        var advanced = false
        val now = withFrameNanos { now ->
            if (lastNanos == 0L || now / stepNanos != lastNanos / stepNanos) { advanced = true; onFrame(now) }
            now
        }
        if (advanced) return now
        val waitMs = (stepNanos - now % stepNanos) / 1_000_000L - 2L
        if (waitMs > 0L) delay(waitMs)
    }
}

/** One frame callback per composition while at least one visible indicator uses the grid. */
internal class GridSecondsClock(private val scope: CoroutineScope) {
    private val time = mutableFloatStateOf(0f)
    val seconds: State<Float> get() = time
    private var users = 0
    private var job: Job? = null

    fun attach() {
        if (++users != 1) return
        job = scope.launch {
            var last = 0L
            while (true) last = awaitGridFrame(last) { now -> time.floatValue = (now % 1_000_000_000_000L) / 1_000_000_000f }
        }
    }

    fun detach() {
        if (--users != 0) return
        job?.cancel()
        job = null
        time.floatValue = 0f
    }
}

internal val LocalGridSecondsClock = staticCompositionLocalOf<GridSecondsClock?> { null }

/** Frame-time seconds on the shared grid while motion runs; null when motion is paused/reduced. */
@Composable
internal fun rememberGridSeconds(): State<Float>? {
    val reduced = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    if (reduced) return null
    val clock = LocalGridSecondsClock.current ?: run {
        val scope = rememberCoroutineScope()
        remember(scope) { GridSecondsClock(scope) }
    }
    DisposableEffect(clock) {
        clock.attach()
        onDispose { clock.detach() }
    }
    return clock.seconds
}

/** [Approval] is the amber dot with its outward ring: a decision waits. [Attention] is the plain amber dot (not connected, reconnecting). */
internal enum class StatusKind { Ready, Working, Approval, Attention, Error, Idle, Live, Dot }

/** A quiet error surface: the card colour with a faint red glow from the leading edge and no hard outline. */
internal fun Modifier.errorSurface(shape: Shape): Modifier = clip(shape)
    .background(Aw.Surface)
    .background(Brush.horizontalGradient(0f to Aw.Error.copy(alpha = .17f), .65f to Aw.Error.copy(alpha = .05f), 1f to Color.Transparent))

/** The error mark inside an [errorSurface]: the icon in a softly tinted disc. */
@Composable
internal fun ErrorGlyph(size: Dp = 20.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Aw.Error.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = Aw.ErrorText, modifier = Modifier.size(size * .62f))
    }
}

/** Small status signal: a dot, a pulsing dot, or a spinner for active work. */
@Composable
internal fun StatusIndicator(kind: StatusKind, modifier: Modifier = Modifier, drawIn: Boolean = false) {
    // True only when this indicator changes into a new state while on screen, so lists do not replay it on scroll.
    // [drawIn]: the caller knows this indicator appears because its chat just changed state (e.g. finished work).
    val last = remember { arrayOf<StatusKind?>(null) }
    val entered = remember(kind) { val changed = if (last[0] == null) drawIn else last[0] != kind; last[0] = kind; changed }
    when (kind) {
        StatusKind.Working -> {
            val clock = rememberGridSeconds()
            Canvas(modifier.size(10.dp).graphicsLayer { rotationZ = clock?.let { (it.value % 0.9f) / 0.9f * 360f } ?: 0f }) {
                val stroke = 2.dp.toPx()
                drawCircle(Aw.Working.copy(alpha = .25f), radius = size.minDimension / 2 - stroke / 2, style = Stroke(stroke))
                drawArc(Aw.Working, -90f, 90f, false, style = Stroke(stroke, cap = StrokeCap.Round),
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke))
            }
        }
        StatusKind.Approval, StatusKind.Attention, StatusKind.Live -> {
            val clock = rememberGridSeconds()
            // Only an approval sends a soft amber ring outward, on the same shared clock as the breathing dot.
            Box(modifier.size(8.dp).drawBehind {
                if (kind == StatusKind.Approval) clock?.let {
                    val x = 1f - (1f - (it.value % 1.6f) / 1.6f).let { r -> r * r }   // eases out as it spreads
                    drawCircle(Aw.Attention.copy(alpha = .8f * (1f - x)), radius = size.minDimension / 2f * (1f + 1.5f * x),
                        style = Stroke(1.5.dp.toPx()))
                }
            }.graphicsLayer {
                this.alpha = clock?.let { val x = (it.value % 1.6f) / 1.6f; .675f + .325f * cos(2 * PI * x).toFloat() } ?: 1f
            }.clip(CircleShape)
                .background(if (kind == StatusKind.Live) Aw.Ready else Aw.Attention))
        }
        StatusKind.Idle -> Box(modifier.size(8.dp).clip(CircleShape).border(1.5.dp, Aw.TextTertiary, CircleShape))
        StatusKind.Dot -> Box(modifier.size(8.dp).clip(CircleShape).background(Aw.Text))
        StatusKind.Ready -> ReadyCheck(entered, modifier)
        StatusKind.Error -> {
            // One small shake when a chat turns to Error, never on every recomposition or scroll.
            val shake = remember { androidx.compose.animation.core.Animatable(0f) }
            val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
            LaunchedEffect(entered) {
                if (entered && !still)
                    for (x in listOf(-3f, 2.5f, -1.5f, 0f)) shake.animateTo(x, tween(90))
            }
            Box(modifier.graphicsLayer { translationX = shake.value.dp.toPx() }.size(8.dp).clip(CircleShape).background(Aw.Error))
        }
    }
}

/** Ready is a green check; it draws itself when a chat becomes ready, and appears complete otherwise. */
@Composable
private fun ReadyCheck(entered: Boolean, modifier: Modifier) {
    val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    val drawn = remember { androidx.compose.animation.core.Animatable(if (entered && !still) 0f else 1f) }
    LaunchedEffect(Unit) { drawn.animateTo(1f, tween(320, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    Canvas(modifier.size(10.dp)) {
        val w = size.width
        val path = Path().apply { moveTo(w * .14f, w * .54f); lineTo(w * .4f, w * .78f); lineTo(w * .88f, w * .24f) }
        val measure = androidx.compose.ui.graphics.PathMeasure().apply { setPath(path, false) }
        val part = Path()
        measure.getSegment(0f, measure.length * drawn.value, part, true)
        drawPath(part, Aw.Ready, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
    }
}

internal fun shimmerSweepPosition(seconds: Float): Float? {
    val wrapped = ((seconds % 3.2f) + 3.2f) % 3.2f
    val p = -1f + 3f * (wrapped / 3.2f)
    return if (p > -0.25f && p < 1.25f) p else null
}

/**
 * ChatGPT-style shimmering label for work in progress; the sweep is applied in the draw phase so the text is laid out
 * once. [sweepAt] places the light for a clock time (null: no light); by default it crosses every 3.2 s.
 */
@Composable
internal fun ShimmerText(text: String, modifier: Modifier = Modifier, fontSize: TextUnit = 12.sp, fontWeight: FontWeight = FontWeight.Medium, maxLines: Int = 1,
    sweepAt: (Float) -> Float? = ::shimmerSweepPosition) {
    val reduced = !android.animation.ValueAnimator.areAnimatorsEnabled() || LocalMotionPaused.current
    if (reduced) {
        Text(text, modifier = modifier, maxLines = maxLines, style = TextStyle(fontSize = fontSize, fontWeight = fontWeight, color = Aw.TextSecondary))
        return
    }
    val clock = rememberGridSeconds()
    val base = Aw.TextTertiary
    val sweep = remember(clock, sweepAt) { derivedStateOf { clock?.let { sweepAt(it.value) } } }
    Text(
        text,
        modifier = modifier
            .graphicsLayer {
                compositingStrategy = if (sweep.value != null) CompositingStrategy.Offscreen else CompositingStrategy.Auto
            }
            .drawWithContent {
                drawContent()
                val p = sweep.value ?: return@drawWithContent
                drawRect(
                    brush = Brush.horizontalGradient(
                        0f to base,
                        (p - .25f).coerceIn(0f, 1f) to base,
                        p.coerceIn(0f, 1f) to Aw.Text,
                        (p + .25f).coerceIn(0f, 1f) to base,
                        1f to base,
                        startX = 0f, endX = size.width,
                    ),
                    blendMode = BlendMode.SrcIn,
                )
            },
        maxLines = maxLines,
        style = TextStyle(fontSize = fontSize, fontWeight = fontWeight, color = base),
    )
}
