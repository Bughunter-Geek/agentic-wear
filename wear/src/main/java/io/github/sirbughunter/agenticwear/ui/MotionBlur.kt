package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.flow.filter
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A soft shutter (90°): a frame records a quarter of the frame's motion, so a row that moved d pixels since the last
 * frame smears over d/4 along the scroll instead of strobing. Still or slowly gliding lists (reading, streamed text)
 * stay sharp; the smear grows with speed up to a light cap and settles back to sharp as the list stops.
 * (The first version used 180° and a 24 px cap: too heavy on the Pixel Watch 3, and costly to draw.)
 */
internal fun shutterBlurRadius(pixelsThisFrame: Float): Float {
    val smear = abs(pixelsThisFrame) * SHUTTER_FRACTION
    // A smear of length L is a box blur with standard deviation L/√12; the platform blur's radius r has sigma ≈ 0.577 r + 0.5.
    val radius = (smear / sqrt(12f) - 0.5f) / 0.57735f
    return if (radius < MIN_BLUR_RADIUS_PX) 0f else radius.coerceAtMost(MAX_BLUR_RADIUS_PX)
}

private const val SHUTTER_FRACTION = 0.25f           // 90° of 360°
private const val MIN_BLUR_RADIUS_PX = 1.5f          // below this the smear is barely visible; no effect is drawn at all
private const val MAX_BLUR_RADIUS_PX = 8f
private const val RADIUS_STEP_PX = 0.5f

/**
 * The current smear of one scrolling list. The effect is drawn on the list's existing edge-fade layer (no extra
 * full-screen layer), and its radius moves in half-pixel steps, so each step's effect is made once and reused.
 */
internal class ScrollBlur {
    internal val radius = mutableFloatStateOf(0f)
    private val effects = arrayOfNulls<RenderEffect>((MAX_BLUR_RADIUS_PX / RADIUS_STEP_PX).toInt() + 1)

    /** Read only while drawing a layer: a radius change redraws the layer, never recomposes the list. */
    fun effect(): RenderEffect? {
        val step = (radius.floatValue / RADIUS_STEP_PX).roundToInt()
        if (step <= 0) return null
        return effects[step] ?: BlurEffect(0.01f, step * RADIUS_STEP_PX, TileMode.Decal).also { effects[step] = it }
    }
}

/** The smear of a lazy list, from how far its rows moved since the previous frame; null when motion is reduced. */
@Composable
internal fun rememberScrollBlur(state: LazyListState): ScrollBlur? {
    val previous = remember(state) { HashMap<Any, Int>() }
    return rememberScrollBlur(isMoving = { state.isScrollInProgress }) {
        val visible = state.layoutInfo.visibleItemsInfo
        // Any row on screen in both frames tells the distance, even when the list moved more than a row.
        val moved = visible.firstNotNullOfOrNull { item -> previous[item.key]?.let { (it - item.offset).toFloat() } } ?: 0f
        previous.clear()
        visible.forEach { previous[it.key] = it.offset }
        moved
    }
}

/** The smear of a scrolling column; null when motion is reduced. */
@Composable
internal fun rememberScrollBlur(state: ScrollState): ScrollBlur? {
    val previous = remember(state) { intArrayOf(state.value) }
    return rememberScrollBlur(isMoving = { state.isScrollInProgress }) {
        val moved = (state.value - previous[0]).toFloat()
        previous[0] = state.value
        moved
    }
}

/** For a scrolling column without the edge fade (the read-aloud sheet): its own layer carries the smear. */
@Composable
internal fun Modifier.scrollMotionBlur(state: ScrollState): Modifier {
    val blur = rememberScrollBlur(state) ?: return this
    return graphicsLayer { renderEffect = blur.effect() }
}

@Composable
private fun rememberScrollBlur(isMoving: () -> Boolean, movedSinceLastFrame: () -> Float): ScrollBlur? {
    val still = LocalMotionPaused.current || !ValueAnimator.areAnimatorsEnabled()
    val blur = remember { ScrollBlur() }
    LaunchedEffect(still) {
        blur.radius.floatValue = 0f
        if (still) return@LaunchedEffect
        snapshotFlow { isMoving() }.filter { it }.collect { followUntilSharp(blur, isMoving, movedSinceLastFrame) }
    }
    return if (still) null else blur
}

/** Tracks the list frame by frame while it moves, then lets the smear fade back to sharp. */
private suspend fun followUntilSharp(blur: ScrollBlur, isMoving: () -> Boolean, movedSinceLastFrame: () -> Float) {
    movedSinceLastFrame() // the baseline: no smear for the motion before this frame
    var current = 0f
    while (true) {
        withFrameNanos { }
        val target = shutterBlurRadius(movedSinceLastFrame())
        // Rises with the motion at once and eases out over a few frames, so it never flickers between frames.
        current = if (target >= current) target else current * 0.55f + target * 0.45f
        if (current < MIN_BLUR_RADIUS_PX) current = 0f
        blur.radius.floatValue = current
        if (current == 0f && !isMoving()) return
    }
}
