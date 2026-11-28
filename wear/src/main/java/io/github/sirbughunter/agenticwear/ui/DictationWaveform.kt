package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

private const val LiveBars = 7
/** Gap between bars as a share of a bar's width. */
private const val GapRatio = 13f / 15f
/** The centre bar is tallest; the outer ones follow at these shares. */
private val LiveProfile = floatArrayOf(0.42f, 0.66f, 0.86f, 1f, 0.86f, 0.66f, 0.42f)

/** The height each bar heads for at one meter reading: the level shaped by the profile, with a small per-reading sway. */
internal fun liveBarTargets(level: Float, reading: Int): FloatArray = FloatArray(LiveBars) { i ->
    val sway = 0.82f + 0.18f * abs(sin(reading * 0.9f + i * 1.7f))
    (level.coerceIn(0f, 1f) * LiveProfile[i] * sway).coerceIn(0f, 1f)
}

/** One frame of easing toward [target]: quick to rise, slower to fall; snaps once close, so motion ends. */
internal fun easeBar(current: Float, target: Float): Float {
    val next = current + (target - current) * (if (target > current) 0.35f else 0.14f)
    return if (abs(next - target) < 0.004f) target else next
}

/**
 * Dictation waveform: seven bars that breathe from the centre with your voice right now. Each meter reading (80 ms)
 * sets new heights and the bars ease toward them frame by frame; once they arrive, and in silence, nothing redraws
 * until the level changes. While transcribing, the bars rest low and a soft pulse travels across them.
 */
@Composable
internal fun DictationWaveform(level: Float, transcribing: Boolean, modifier: Modifier = Modifier) {
    val reducedMotion = !ValueAnimator.areAnimatorsEnabled()
    val bars = remember { mutableStateListOf<Float>().apply { repeat(LiveBars) { add(0f) } } }
    // Quantized, so the meter's tiny decay steps in silence don't keep the bars (and the screen) busy.
    val latest = rememberUpdatedState(((level.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f) * 200f).roundToInt() / 200f)
    val paused = LocalMotionPaused.current
    LaunchedEffect(transcribing, paused) {
        if (paused) return@LaunchedEffect
        if (transcribing) {
            // Recording ended: the bars ease down to their resting dots, then the transcribing pulse fades in.
            while (bars.any { it != 0f }) {
                for (i in bars.indices) bars[i] = if (reducedMotion) 0f else easeBar(bars[i], 0f)
                withFrameNanos { }
            }
            return@LaunchedEffect
        }
        // A new recording starts flat, never with bars left from an earlier one.
        for (i in bars.indices) bars[i] = 0f
        var reading = 0
        var seen = Float.NaN
        var targets = FloatArray(LiveBars)
        while (true) {
            val now = latest.value
            if (now != seen) {
                seen = now
                reading += 1
                targets = liveBarTargets(now, reading)
            }
            var moving = false
            for (i in 0 until LiveBars) {
                val next = if (reducedMotion) targets[i] else easeBar(bars[i], targets[i])
                if (next != bars[i]) { bars[i] = next; moving = true }
            }
            if (moving) withFrameNanos { } else snapshotFlow { latest.value }.first { it != seen }
        }
    }
    val pulse = if (transcribing && !reducedMotion && !paused) {
        val transition = rememberInfiniteTransition(label = "transcribing pulse")
        transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1300, easing = LinearEasing)), label = "pulse").value
    } else 0f
    // The pulse only appears once the bars have come to rest, and fades in, so nothing jumps.
    val rested = transcribing && bars.all { it == 0f }
    val pulseIn by animateFloatAsState(if (rested) 1f else 0f, tween(if (rested) 420 else 0), label = "pulse in")
    Canvas(modifier) {
        val barWidth = size.width / (LiveBars + (LiveBars - 1) * GapRatio)
        val gap = barWidth * GapRatio
        val mid = size.height / 2f
        for (i in 0 until LiveBars) {
            val x = i * (barWidth + gap) + barWidth / 2f
            val wave = if (transcribing && !reducedMotion) sin(((i / LiveBars.toFloat()) - pulse) * 2f * PI.toFloat()).coerceAtLeast(0f) else 0f
            // One continuous shape: live (or settling) bars plus the pulse as it fades in.
            val fraction = 0.1f + 0.9f * bars[i] + 0.14f * wave * pulseIn
            // Round caps: a resting bar is a dot, a speaking bar a pill.
            val length = maxOf(barWidth, size.height * fraction)
            val half = (length - barWidth) / 2f
            if (half <= 0.5f) {
                drawCircle(Aw.Text, radius = barWidth / 2f, center = Offset(x, mid))
            } else {
                drawLine(
                    color = Aw.Text,
                    start = Offset(x, mid - half),
                    end = Offset(x, mid + half),
                    strokeWidth = barWidth,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
