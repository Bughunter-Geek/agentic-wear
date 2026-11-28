package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Text

/**
 * The chat name on Home's chip. A name too long for the chip scrolls right to left in a loop, pausing at
 * its start so it can be read from the beginning each time. Ambient and reduced motion show a still,
 * ellipsized name.
 */
@Composable
internal fun ChipTitle(title: String, modifier: Modifier = Modifier) {
    if (LocalPrivacyMask.current) {
        MaskedTextBlock(title, singleLine = true, lineHeight = 9.dp, modifier = modifier.padding(vertical = 2.dp))
        return
    }
    val still = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    val style = AwType.Label.copy(color = Aw.Text)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val textWidth = remember(title, style) { measurer.measure(title, style, maxLines = 1, softWrap = false).size.width }
        val scrolls = !still && textWidth > constraints.maxWidth
        Text(
            title,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = if (scrolls) TextOverflow.Clip else TextOverflow.Ellipsis,
            modifier = Modifier
                // The edge fade wraps the marquee, so it stays put over the visible window.
                .graphicsLayer {
                    compositingStrategy = if (scrolls) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                }
                .drawWithContent {
                    drawContent()
                    if (scrolls) {
                        val edge = (10.dp.toPx() / size.width).coerceIn(0f, .3f)
                        drawRect(
                            Brush.horizontalGradient(0f to Color.Transparent, edge to Color.Black, 1f - edge to Color.Black, 1f to Color.Transparent),
                            blendMode = BlendMode.DstIn,
                        )
                    }
                }
                .then(
                    if (scrolls) Modifier.basicMarquee(
                        iterations = Int.MAX_VALUE,
                        initialDelayMillis = 1_500,
                        repeatDelayMillis = 1_800,
                        spacing = MarqueeSpacing(28.dp),
                        velocity = 24.dp,
                    ) else Modifier
                ),
        )
    }
}

/**
 * Where a chat can grow out of: Home's chat chip ([rect], reported as it lays out; its chat also folds back into
 * it) and the chat-list row tapped last ([row], its chat id and bounds, recorded at the tap).
 */
internal class ChipBounds {
    var rect by mutableStateOf<Rect?>(null)
    var row: Pair<String, Rect>? = null
}

/** The rounded rect a chat grows out of; [corner] is its corner radius, null for a pill. */
internal data class GrowOrigin(val rect: Rect, val corner: Dp? = null, val fromRow: Boolean = false)

internal val LocalChipBounds = staticCompositionLocalOf<ChipBounds?> { null }

internal fun Modifier.reportChipBounds(sink: ChipBounds?): Modifier =
    if (sink == null) this else onGloballyPositioned { sink.rect = it.boundsInRoot() }

/**
 * The chat grows out of Home's chip or a chat row: as [progress] goes 0 → 1 its clip expands from that rounded rect
 * to the whole screen (a circle on round watches), starting in the surface colour. One clip per frame, no relayout.
 */
internal fun Modifier.growFromChip(from: GrowOrigin, round: Boolean, progress: () -> Float): Modifier =
    graphicsLayer {
        val p = progress()
        clip = p < 1f
        if (p < 1f) shape = GrowShape(from, p, round)
    }.drawWithContent {
        drawContent()
        val tint = (1f - progress() * 1.7f).coerceIn(0f, 1f)
        if (tint > 0f) drawRect(Aw.Surface.copy(alpha = tint))
    }

private class GrowShape(private val origin: GrowOrigin, private val p: Float, private val round: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        fun mix(a: Float, b: Float) = a + (b - a) * p
        val from = origin.rect
        val endRadius = if (round) size.minDimension / 2f else with(density) { 22.dp.toPx() }
        val startRadius = origin.corner?.let { with(density) { it.toPx() } }?.coerceAtMost(from.minDimension / 2f) ?: (from.height / 2f)
        return Outline.Rounded(RoundRect(
            mix(from.left, 0f), mix(from.top, 0f), mix(from.right, size.width), mix(from.bottom, size.height),
            CornerRadius(mix(startRadius, endRadius)),
        ))
    }
}
