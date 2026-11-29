package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.T3Choice
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** The maker's mark shown beside "Thinking" while a chat works. */
internal enum class ProviderMark { CLAUDE, GEMINI }

/**
 * Which mark a working chat shows; null keeps the plain orb. The model decides first, because one provider can run
 * another maker's model (Antigravity offers Claude models). Without a telling model name the provider decides:
 * Claude for the Claude provider, Gemini for Antigravity.
 */
internal fun providerMarkFor(model: String?, provider: String?, instanceId: String? = null): ProviderMark? {
    val name = model.orEmpty().lowercase()
    if ("claude" in name) return ProviderMark.CLAUDE
    if ("gemini" in name) return ProviderMark.GEMINI
    val source = listOf(provider, instanceId).joinToString(" ") { it.orEmpty().lowercase() }
    return when {
        "claude" in source -> ProviderMark.CLAUDE
        "antigravity" in source || "gemini" in source -> ProviderMark.GEMINI
        else -> null
    }
}

/**
 * A model switch the Watch has just sent for a T3 chat. The bridge needs a moment to report the chat's new model, and
 * until then the chat still names the model it had at the time of sending ([fromInstanceId], [fromModel]).
 */
data class SentT3Switch(val threadId: String, val fromInstanceId: String?, val fromModel: String?, val to: T3Choice)

/**
 * The mark for the open chat. A switch sent from the Watch decides for as long as the chat still reports the model it
 * was switched away from, so the old maker's mark never plays for the new model; once the chat reports anything else,
 * the chat's own report decides again.
 */
internal fun thinkingMarkFor(session: AgentSession?, sent: SentT3Switch?): ProviderMark? {
    val t3 = session?.t3 ?: return null
    if (sent != null && sent.threadId == session.id && t3.instanceId == sent.fromInstanceId && t3.model == sent.fromModel) {
        return providerMarkFor(sent.to.model, sent.to.provider, sent.to.instanceId)
    }
    return providerMarkFor(t3.model, t3.provider, t3.instanceId)
}

/** The Thinking indicator: the maker's animated mark when known, else the orb. Decorative; the row carries the description. */
@Composable
internal fun ThinkingMark(palette: OrbPalette, mark: ProviderMark?, modifier: Modifier = Modifier) {
    if (mark == null) CloudOrb(palette, OrbMode.Thinking, 0f, 0f, modifier) else ProviderMarkFigure(mark, working = true, modifier)
}

/**
 * The maker's mark on its own: moving while [working], otherwise the still drawn shape. Decorative. [seconds], when
 * given, is the shared clock a Thinking label's light also follows, so the two keep one beat.
 */
@Composable
internal fun ProviderMarkFigure(mark: ProviderMark, working: Boolean, modifier: Modifier = Modifier, seconds: State<Float>? = null) {
    val reducedMotion = !ValueAnimator.areAnimatorsEnabled()
    val paused = LocalMotionPaused.current
    val clock = remember { mutableFloatStateOf(0f) }
    // Same ~30 fps grid as the Thinking orb; a still mark when idle, with reduced motion or in ambient mode.
    LaunchedEffect(reducedMotion, paused, working, seconds == null) {
        if (seconds != null || reducedMotion || paused || !working) return@LaunchedEffect
        var last = 0L
        while (true) {
            val previous = last
            last = awaitGridFrame(previous) { now ->
                if (previous != 0L) clock.floatValue = (clock.floatValue + ((now - previous) / 1_000_000_000f).coerceAtMost(0.08f)) % 1_000f
            }
        }
    }
    Canvas(modifier) {
        val moving = working && !reducedMotion && !paused
        val time = seconds?.value ?: clock.floatValue
        when (mark) {
            ProviderMark.CLAUDE -> claudeSpark(time, moving)
            ProviderMark.GEMINI -> geminiStar(time, moving)
        }
    }
}

private val ClaudeClay = Color(0xFFD97757)
private const val SPARK_ARMS = 12
private const val SPARK_CYCLE_S = 2.2f
/** Share of each cycle spent turning; the rest of it the spark sits still. */
private const val SPARK_TURN_SHARE = .38f
// The hand-drawn spark, traced arm by arm: direction in degrees clockwise from the right, length as a share of the
// longest arm, and half-width at the tip as a share of that same length.
private val SparkAngle = floatArrayOf(-115f, -82f, -51f, -11f, 10f, 41f, 62f, 96f, 125f, 150f, 182f, 215f)
private val SparkLength = floatArrayOf(1f, .89f, .90f, .89f, .91f, .91f, .87f, .90f, .92f, .87f, .96f, .97f)
private val SparkWidth = floatArrayOf(.12f, .085f, .11f, .065f, .075f, .045f, .08f, .065f, .055f, .075f, .05f, .105f)
/** Each arm's own pace for reaching out, so the arms never move in step. */
private val SparkPace = FloatArray(SPARK_ARMS) { .55f + .5f * ((it * 7) % SPARK_ARMS) / SPARK_ARMS }

/** How far through its turn the spark is at [seconds]: 0 at rest, rising to 1 during the turning share of a cycle. */
internal fun sparkTurnProgress(seconds: Float): Float = ((seconds / SPARK_CYCLE_S) % 1f / SPARK_TURN_SHARE).coerceIn(0f, 1f)

/**
 * How far arm [arm] is stretched (+) or drawn in (-) at [seconds], within -1..1. Every arm keeps swaying in and out
 * at its own pace, more strongly at some times than at others, and now and then reaches right out.
 */
internal fun sparkStretch(arm: Int, seconds: Float): Float {
    val strength = .55f + .45f * sin(seconds * .37f + arm * 1.9f)
    val sway = .6f * strength * sin(seconds * SparkPace[arm] * 2.2f + arm * 2.4f)
    val reach = sin(seconds * SparkPace[arm] + arm * 2.4f).coerceAtLeast(0f).pow(6)
    return (sway + reach).coerceIn(-1f, 1f)
}

/**
 * The Claude spark as drawn: twelve rounded arms of differing thickness around a full centre. While working it keeps
 * drifting round and breathing, and once a cycle turns a fifth of a circle in one eased step, swelling as it turns.
 * All the while its arms stretch and draw in along their own direction, each at its own pace; they never swing sideways. Still, it is the drawn shape.
 */
private fun DrawScope.claudeSpark(seconds: Float, moving: Boolean) {
    // The longest arm, fully stretched at the height of the swell, still ends inside the canvas.
    val unit = min(size.width, size.height) / 2f * .76f
    val progress = if (moving) sparkTurnProgress(seconds) else 0f
    val eased = progress * progress * (3f - 2f * progress)
    val turn = if (moving) ((seconds / SPARK_CYCLE_S).toInt() + eased) * 72f + seconds * 10f else 0f
    val swell = if (moving) 1f + .14f * sin(progress * PI.toFloat()) + .03f * sin(seconds * 2.4f) else 1f
    scale(swell, center) {
        for (arm in 0 until SPARK_ARMS) {
            val tip = unit * SparkWidth[arm]; val inner = tip * .45f
            val length = unit * (SparkLength[arm] + if (moving) .12f * sparkStretch(arm, seconds) else 0f)
            // Drawn pointing right, narrow at the centre and round at the tip, then rotated into place.
            val shape = Path().apply {
                moveTo(center.x, center.y - inner)
                lineTo(center.x + length - tip, center.y - tip)
                arcTo(Rect(Offset(center.x + length - tip, center.y), tip), -90f, 180f, false)
                lineTo(center.x, center.y + inner)
                close()
            }
            rotate(turn + SparkAngle[arm], center) { drawPath(shape, ClaudeClay) }
        }
        drawCircle(ClaudeClay, unit * .20f, center)
    }
}

private val GeminiBlue = Color(0xFF3186FF)
private val GeminiRed = Color(0xFFFA4442)
private val GeminiYellow = Color(0xFFF2BF17)
private val GeminiGreen = Color(0xFF16BE6A)

private const val STAR_CYCLE_S = 2.6f
/** Share of each cycle in which the light crosses the star; for the rest of it the small star shows. */
private const val STAR_SWEEP_SHARE = .4f

/** How far the light has crossed the star at [seconds]: 0 before it enters, 1 once it has left. */
internal fun starSweepProgress(seconds: Float): Float = ((seconds / STAR_CYCLE_S) % 1f / STAR_SWEEP_SHARE).coerceIn(0f, 1f)

/** How visible the small star is at [seconds], 0..1: absent while the light crosses, then fading smoothly in and out. */
internal fun starTwinkle(seconds: Float): Float {
    val rest = ((seconds / STAR_CYCLE_S) % 1f - STAR_SWEEP_SHARE) / (1f - STAR_SWEEP_SHARE)
    return if (rest <= 0f) 0f else sin(PI.toFloat() * rest).pow(2)
}

/**
 * The Gemini star as in the Android app, with a small second star at its upper right. The star itself never turns.
 * While working, a soft light glides across it and it swells a touch; then, while it rests, the small star fades in
 * and out again.
 */
private fun DrawScope.geminiStar(seconds: Float, moving: Boolean) {
    val radius = min(size.width, size.height) / 2f
    val sweep = if (moving) starSweepProgress(seconds) else 1f
    val twinkle = if (moving) starTwinkle(seconds) else 1f
    fourPointStar(Offset(center.x - radius * .14f, center.y + radius * .14f), radius * .80f * (1f + .05f * sin(sweep * PI.toFloat())), 1f, sweep)
    if (twinkle > 0f) fourPointStar(Offset(center.x + radius * .66f, center.y - radius * .66f), radius * .30f * (.75f + .25f * twinkle), twinkle, 1f)
}

/**
 * One star, measured from the Gemini app icon: edges that bow in to .385 of the radius on the diagonals, and round
 * tips. Its colours run round the middle (red top, yellow left, green bottom) under a blue field that fills the right
 * arm and reaches past the middle. [sweep] places the band of light, which is outside the star at both 0 and 1.
 */
private fun DrawScope.fourPointStar(middle: Offset, radius: Float, alpha: Float, sweep: Float) {
    fun at(x: Float, y: Float) = Offset(middle.x + x * radius, middle.y + y * radius)
    val star = Path().apply {
        // One arm: a round cap over the tip, then the bowed edge to the next arm; repeated a quarter turn on each time.
        var cos = 1f; var sin = 0f
        fun turned(x: Float, y: Float) = at(x * cos - y * sin, x * sin + y * cos)
        turned(-.065f, -.90f).let { moveTo(it.x, it.y) }
        repeat(4) {
            val c1 = turned(-.05f, -1.035f); val c2 = turned(.05f, -1.035f); val capEnd = turned(.065f, -.90f)
            cubicTo(c1.x, c1.y, c2.x, c2.y, capEnd.x, capEnd.y)
            val bow = turned(.288f, -.288f); val edgeEnd = turned(.90f, -.065f)
            quadraticTo(bow.x, bow.y, edgeEnd.x, edgeEnd.y)
            cos = -sin.also { sin = cos }
        }
        close()
    }
    val blueCore = at(.25f, 0f); val blueArm = at(.8f, 0f)
    clipPath(star) {
        // Angles run clockwise from the right-hand arm.
        drawRect(Brush.sweepGradient(
            0f to GeminiBlue, .22f to GeminiGreen, .28f to GeminiGreen, .47f to GeminiYellow, .53f to GeminiYellow,
            .72f to GeminiRed, .80f to GeminiRed, 1f to GeminiBlue, center = middle), alpha = alpha)
        drawCircle(Brush.radialGradient(
            0f to GeminiBlue, .31f to GeminiBlue, .40f to GeminiBlue.copy(alpha = .8f), .54f to GeminiBlue.copy(alpha = .5f),
            .78f to GeminiBlue.copy(alpha = .2f), 1f to GeminiBlue.copy(alpha = 0f), center = blueCore, radius = radius * .9f),
            radius * .9f, blueCore, alpha)
        drawCircle(Brush.radialGradient(
            0f to GeminiBlue, .67f to GeminiBlue, 1f to GeminiBlue.copy(alpha = 0f), center = blueArm, radius = radius * .75f),
            radius * .75f, blueArm, alpha)
        if (sweep > 0f && sweep < 1f) {
            // A faint band of light travelling from the bottom left to the top right.
            val along = (sweep * 2f - 1f) * 1.6f
            drawRect(Brush.linearGradient(
                listOf(Color.Transparent, Color.White.copy(alpha = .3f), Color.Transparent),
                at(along - .5f, -along + .5f), at(along + .5f, -along - .5f)))
        }
    }
}

/** Seconds in one beat of a working mark: the spark's turn cycle, the star's light cycle, or the orb's breath. */
internal fun thinkingBeatSeconds(mark: ProviderMark?): Float = when (mark) {
    ProviderMark.CLAUDE -> SPARK_CYCLE_S
    ProviderMark.GEMINI -> STAR_CYCLE_S
    null -> ORB_THINKING_BREATH_S
}

/** Share of each beat in which the Thinking label's light crosses it: it sets off as the mark moves and rests with it. */
private const val BEAT_SWEEP_SHARE = .6f

/**
 * Where the Thinking label's light is at [seconds] for a mark beating every [beat] seconds, in [ShimmerText]'s terms
 * (-0.25 to 1.25 across the label), or null while it rests.
 */
internal fun beatShimmerPosition(seconds: Float, beat: Float): Float? {
    val phase = ((seconds / beat) % 1f + 1f) % 1f
    return if (phase < BEAT_SWEEP_SHARE) -.25f + 1.5f * phase / BEAT_SWEEP_SHARE else null
}
