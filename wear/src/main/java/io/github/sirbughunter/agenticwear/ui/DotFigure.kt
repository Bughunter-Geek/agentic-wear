package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import io.github.sirbughunter.agenticwear.R
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** The felt dot figures; the user picks the one that matches their Dot in Settings. */
/** [sleepRes] is the same figure with closed eyes, where one exists. */
internal enum class DotAvatar(val label: String, @param:DrawableRes val res: Int, val glow: Color, @param:DrawableRes val sleepRes: Int? = null) {
    EMBER("Ember", R.drawable.dot_ember, Color(0xFFE8643C)),
    FELIPE("Felipe", R.drawable.dot_felipe, Color(0xFF3BA0E8), R.drawable.dot_felipe_sleep),
    ALFRED("Alfred", R.drawable.dot_alfred, Color(0xFFF2C94C)),
    IGGY("Iggy", R.drawable.dot_iggy, Color(0xFFC94BD8)),
    TODD("Todd", R.drawable.dot_todd, Color(0xFFC6E85A)),
    SUNNY("Sunny", R.drawable.dot_sunny, Color(0xFFF0D84A)),
    GEM("Gem", R.drawable.dot_gem, Color(0xFF4A90E8)),
    BUN("Bun", R.drawable.dot_bun, Color(0xFFF08CA0));

    companion object {
        fun fromLabel(label: String?): DotAvatar = entries.firstOrNull { it.label == label } ?: FELIPE
    }
}

internal enum class DotMood { IDLE, THINKING, WORKING, SEARCHING, RESPONDING, NEEDS, FROZEN, LISTENING, SPEAKING, SLEEPING, CELEBRATING, GREETING }

/**
 * The emoji a Dot can react with (ChatGPT's react_to_user_message set). The figure floats one
 * beside itself, bobbing and glowing like the desktop companion's lamp.
 */
internal val DOT_REACTIONS = listOf("👍", "✅", "💡", "🔍", "🚀", "🤝", "🙌", "🎉", "❤️", "🤔", "👀", "😂", "🙏", "🔥", "✨", "🫡", "🪄", "🧪", "🐛", "🫠", "🍳", "🧹")

/** An orb palette in the Dot's own colour, so an orb shown for a Dot matches it. */
internal fun DotAvatar.orbPalette(): OrbPalette = orbPaletteOf(glow)

/** The Dot mood that matches a live-call orb mode. */
internal fun OrbMode.toDotMood(): DotMood = when (this) {
    OrbMode.Listening -> DotMood.LISTENING
    OrbMode.Speaking -> DotMood.SPEAKING
    OrbMode.Thinking -> DotMood.THINKING
    OrbMode.Approval -> DotMood.NEEDS
    OrbMode.Muted, OrbMode.Reconnecting, OrbMode.Disabled -> DotMood.FROZEN
    else -> DotMood.IDLE
}

/** The expression for a mood when the Dot hasn't chosen its own; busy moods show a prop instead. */
internal fun defaultDotExpression(mood: DotMood, seconds: Float): String? = when (mood) {
    DotMood.RESPONDING -> "✨"
    DotMood.NEEDS -> "👀"
    DotMood.SLEEPING -> "💤"
    DotMood.CELEBRATING -> "🎉"
    DotMood.GREETING -> "🙌"
    else -> null
}

/** A short human label for a reaction emoji, shown under the Dot while it reacts. */
internal fun dotReactionLabel(emoji: String): String = when (emoji) {
    "💡" -> "Got an idea"
    "🔍" -> "Looking into it"
    "🎉" -> "Celebrating"
    "👀" -> "Watching closely"
    "🫡" -> "On it"
    "🧹" -> "Cleaning up"
    "🐛" -> "Bug hunting"
    "🧪" -> "Testing"
    "🍳" -> "Cooking something up"
    "🫠" -> "Oof"
    "🪄" -> "Making magic"
    "✨" -> "Polishing"
    "🔥" -> "On fire"
    "🙏" -> "Thanks"
    "😂" -> "Ha!"
    "🤔" -> "Thinking"
    "❤️" -> "Love it"
    "🙌" -> "Yay"
    "🤝" -> "Deal"
    "🚀" -> "Shipping"
    "✅" -> "Done"
    "👍" -> "Sounds good"
    "💤" -> "Napping"
    else -> ""
}

private fun expressionGlow(emoji: String): Color = when (emoji) {
    "💡", "✨", "🔥", "🎉", "🚀" -> Color(0xFFFFC85A)
    "❤️" -> Color(0xFFFF6F8E)
    "🧪", "🪄" -> Color(0xFFB98CFF)
    else -> Color(0xFFBFD8FF)
}

private const val TAU = 2f * PI.toFloat()

/** What the Dot is holding or has beside it, like the desktop companion's activity props. */
internal enum class DotProp { LAMP, LAPTOP, MAGNIFIER }

internal fun DotMood.prop(): DotProp? = when (this) {
    DotMood.THINKING -> DotProp.LAMP
    DotMood.WORKING -> DotProp.LAPTOP
    DotMood.SEARCHING -> DotProp.MAGNIFIER
    else -> null
}

/** A value that fades fully out before the next one fades in; the same value returning just fades back up. */
private class Sequenced<T>(initial: T?) {
    var shown by mutableStateOf(initial)
    val presence = androidx.compose.animation.core.Animatable(if (initial != null) 1f else 0f)
}

@Composable
private fun <T> rememberSequenced(target: T?, reducedMotion: Boolean, fadeOut: Int = 340, fadeIn: Int = 560): Sequenced<T> {
    val slot = remember { Sequenced(target) }
    LaunchedEffect(target, reducedMotion) {
        if (reducedMotion) { slot.shown = target; slot.presence.snapTo(if (target != null) 1f else 0f); return@LaunchedEffect }
        if (target == slot.shown) {
            slot.presence.animateTo(if (target != null) 1f else 0f, tween(if (target != null) fadeIn else fadeOut, easing = FastOutSlowInEasing))
            return@LaunchedEffect
        }
        if (slot.shown != null && slot.presence.value > 0f) {
            slot.presence.animateTo(0f, tween((fadeOut * slot.presence.value).toInt().coerceAtLeast(1), easing = FastOutSlowInEasing))
        }
        slot.shown = target
        if (target != null) {
            delay(70)
            slot.presence.animateTo(1f, tween(fadeIn, easing = androidx.compose.animation.core.LinearOutSlowInEasing))
        }
    }
    return slot
}

/** Brief mood flaps (a status poll flickering busy → idle → busy) never reach the figure; live-call moods pass at once. */
@Composable
private fun rememberSettledMood(mood: DotMood): DotMood {
    var settled by remember { mutableStateOf(mood) }
    LaunchedEffect(mood) {
        val live = setOf(DotMood.LISTENING, DotMood.SPEAKING)
        if (mood !in live && settled !in live) delay(360)
        settled = mood
    }
    return settled
}

/**
 * An animated dot. Idle breathes, sways, looks around and blinks; thinking leans toward a glowing
 * bulb; working types on a little laptop; searching scans with a magnifier; responding bounces.
 * Moods blend over 0.8 s and props fade out completely before the next one fades in, so nothing
 * pops. Reduced motion shows the still figure.
 */
@Composable
internal fun DotFigure(
    avatar: DotAvatar,
    mood: DotMood,
    modifier: Modifier = Modifier,
    userLevel: Float = 0f,
    agentLevel: Float = 0f,
    expression: String? = null,
    /** Reports the expression currently shown (or null), so callers can caption it. */
    onExpression: (String?) -> Unit = {},
    eyesClosed: Boolean = mood == DotMood.SLEEPING,
) {
    val reducedMotion = !ValueAnimator.areAnimatorsEnabled()
    val shownMood = rememberSettledMood(mood)
    // Eyes close slowly and open a little quicker, like waking up.
    val closed by animateFloatAsState(if (eyesClosed) 1f else 0f,
        tween(if (reducedMotion) 0 else if (eyesClosed) 700 else 380, easing = FastOutSlowInEasing), label = "eyes")
    val clock = remember { mutableFloatStateOf(0f) }
    // Every mood weight eases slowly in and out; the loops below are sums of weighted components.
    val soft = tween<Float>(800, easing = FastOutSlowInEasing)
    @Composable fun weight(on: Boolean, label: String) = animateFloatAsState(if (on) 1f else 0f, soft, label = label)
    val think by weight(shownMood == DotMood.THINKING, "think")
    val work by weight(shownMood == DotMood.WORKING, "work")
    val search by weight(shownMood == DotMood.SEARCHING, "search")
    val speakingMood = shownMood == DotMood.RESPONDING || shownMood == DotMood.SPEAKING
    val speakWeight by weight(speakingMood, "speak weight")
    val speakLevel by animateFloatAsState(
        when (shownMood) {
            DotMood.RESPONDING -> 1f
            DotMood.SPEAKING -> kotlin.math.sqrt(agentLevel.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
            else -> 0f
        },
        spring(dampingRatio = .9f, stiffness = 140f), label = "speak level")
    val listenWeight by weight(shownMood == DotMood.LISTENING, "listen weight")
    val listenLevel by animateFloatAsState(
        if (shownMood == DotMood.LISTENING) kotlin.math.sqrt(userSpeech(userLevel)) else 0f,
        spring(dampingRatio = .9f, stiffness = 140f), label = "listen level")
    val needs by weight(shownMood == DotMood.NEEDS, "needs")
    val frozen by weight(shownMood == DotMood.FROZEN, "frozen")
    val sleep by weight(shownMood == DotMood.SLEEPING, "sleep")
    val celebrate by weight(shownMood == DotMood.CELEBRATING, "celebrate")
    val greet by weight(shownMood == DotMood.GREETING, "greet")
    val calm by weight(shownMood == DotMood.IDLE || shownMood == DotMood.LISTENING, "calm")
    // Awake and not frozen: idle life (sway, glances, blinks) plays underneath every other motion.
    val awake by weight(shownMood != DotMood.SLEEPING && shownMood != DotMood.FROZEN, "awake")
    // One-shot confetti, replayed each time the mood becomes CELEBRATING.
    val burst = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(shownMood, reducedMotion) {
        if (shownMood != DotMood.CELEBRATING || reducedMotion) return@LaunchedEffect
        burst.snapTo(0f)
        burst.animateTo(1f, tween(1100, easing = androidx.compose.animation.core.LinearEasing))
    }
    val paused = LocalMotionPaused.current
    LaunchedEffect(reducedMotion, paused, shownMood) {
        if (reducedMotion || paused) return@LaunchedEffect
        var last = 0L
        fun advance(now: Long) {
            if (last != 0L) clock.floatValue = (clock.floatValue + ((now - last) / 1_000_000_000f).coerceAtMost(.08f)) % 1_000f
            last = now
        }
        val slow = shownMood == DotMood.SLEEPING || shownMood == DotMood.FROZEN
        while (true) {
            // Sleep and frozen barely move; ~25 fps looks the same and saves battery. Everything else
            // runs on the shared ~30 fps grid, which keeps the slow sways and props smooth on a small figure.
            awaitGridFrame(last, if (slow) 40_000_000L else MOTION_GRID_NANOS) { now -> advance(now) }
        }
    }
    val desat = maxOf(.8f * frozen, .4f * sleep)
    val saturation = remember(desat) { ColorMatrix().apply { setToSaturation(1f - desat) } }
    val prop = rememberSequenced(shownMood.prop(), reducedMotion)
    val lift = { t: Float -> lift(t, think, speakWeight * (.35f + .65f * speakLevel), needs, celebrate, greet, sleep) + work * typing(t) * .006f }

    Box(modifier) {
        // Glow and ground shadow.
        Canvas(Modifier.fillMaxSize()) {
            val t = clock.floatValue
            val w = size.minDimension
            val respond = speakWeight * (.35f + .65f * speakLevel)
            val glow = (1f - frozen) * (.16f - .08f * sleep + think * (.1f + .06f * sin(TAU * t / 2.6f)) + work * .08f + respond * .3f + needs * .22f + celebrate * .26f)
            if (glow > .01f) drawCircle(
                Brush.radialGradient(listOf(avatar.glow.copy(alpha = glow), Color.Transparent), center = center, radius = w * .78f),
                radius = w * .78f, center = center,
            )
            if (w > 30f) {
                val shadowW = w * .5f * (1f - lift(t) * 2.2f) * (1f + .04f * search * sin(TAU * t / 2.4f))
                drawOval(
                    Brush.radialGradient(listOf(Color.Black.copy(alpha = .5f), Color.Transparent), center = Offset(center.x, w * .97f), radius = shadowW / 2),
                    topLeft = Offset(center.x - shadowW / 2, w * .93f), size = Size(shadowW, w * .08f),
                )
            }
        }
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val t = clock.floatValue
                val respond = speakWeight * (.35f + .65f * speakLevel)
                val listen = listenWeight * listenLevel
                transformOrigin = TransformOrigin(.5f, .9f)
                val breathe = (1f - sleep) * (1f - .6f * frozen) * .022f * sin(TAU * t / 5.5f) + think * .016f * sin(TAU * t / 3.4f) +
                    sleep * .038f * sin(TAU * t / 6.4f)
                val squash = respond * .03f * kotlin.math.cos(TAU * t / 1.3f) + work * .012f * typing(t)
                // A soft squish every 5-8 s while calm, and an occasional glance to one side.
                val sq = calm * squish(t)
                val glance = awake * (1f - work) * (1f - search) * glance(t)
                scaleX = 1f + breathe + squash + .12f * listen + .02f * sq
                scaleY = 1f + breathe - squash + .12f * listen - .05f * sq - .015f * work
                rotationZ = awake * 2.2f * sin(TAU * t / 7.3f) + 4.5f * glance +
                    think * (-5f + 2f * sin(TAU * t / 4f)) + search * 4.5f * sin(TAU * t / 2.4f) +
                    sleep * 4f + greet * greetWave(t)
                translationX = (awake * .012f * sin(TAU * t / 9.1f) + .025f * glance + search * .03f * sin(TAU * t / 2.4f)) * size.width
                translationY = (-lift(t) + sleep * .03f) * size.height
                alpha = 1f - .3f * frozen
            },
        ) {
            val filter = if (desat > .01f) ColorFilter.colorMatrix(saturation) else null
            Image(painterResource(avatar.res), contentDescription = null, colorFilter = filter, modifier = Modifier.fillMaxSize())
            val sleepRes = avatar.sleepRes
            if (sleepRes != null) {
                // Relaxed lids for sleep, and the same lids in a quick blink every few seconds while awake.
                val lids by remember(sleepRes) {
                    androidx.compose.runtime.derivedStateOf { maxOf(closed, if (reducedMotion) 0f else awake * blink(clock.floatValue)) }
                }
                if (lids > .01f) Image(painterResource(sleepRes), contentDescription = null, colorFilter = filter,
                    alpha = lids, modifier = Modifier.fillMaxSize())
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            val p = prop.presence.value
            val shown = prop.shown
            if (shown != null && p > .005f) drawProp(shown, p, clock.floatValue, avatar.glow, size.minDimension > 60f)
            if (burst.value < .999f) drawConfetti(burst.value, avatar.glow)
        }
        // Only recomposes when the chosen expression changes, not every frame.
        val shown = if (shownMood == DotMood.FROZEN) null else expression ?: defaultDotExpression(shownMood, 0f)
        LaunchedEffect(shown) { onExpression(shown) }
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth >= 36.dp) DotExpression(rememberSequenced(shown, reducedMotion, fadeOut = 300, fadeIn = 520), clock, maxWidth)
        }
    }
}

/** 0..1 typing rhythm: quick alternating taps with a short pause every couple of seconds. */
private fun typing(t: Float): Float {
    val burst = (t % 2.2f) < 1.6f
    return if (burst) abs(sin(TAU * t * 2.4f)) else 0f
}

/** -1..1 glance: every ~9 s the Dot leans to look one way for about 1.6 s, easing in and out. */
private fun glance(t: Float): Float {
    val cycle = (t / 9.4f).toInt()
    val u = (t % 9.4f - 5.2f) / 1.6f
    if (u !in 0f..1f) return 0f
    val side = if ((sin(cycle * 7.13f) * 1000f).let { it - kotlin.math.floor(it) } < .5f) -1f else 1f
    return side * sin(PI.toFloat() * u).let { it * it }
}

/** 0..1 lids for a 200 ms blink at a jittered moment every 3.5-6 s. */
private fun blink(t: Float): Float {
    val period = 4.7f
    val cycle = (t / period).toInt()
    val at = 1f + ((sin(cycle * 3.7f + 1.3f) * 43758.547f).let { it - kotlin.math.floor(it) }) * 2.4f
    val u = ((t % period) - at) / .2f
    return if (u in 0f..1f) sin(PI.toFloat() * u) else 0f
}

private val WARM = Color(0xFFFFD27A)

/** Activity props drawn around the figure; [p] (0..1) is how present the prop is. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawProp(prop: DotProp, p: Float, t: Float, body: Color, detailed: Boolean) {
    val w = size.minDimension
    val rise = (1f - p) * w * .06f
    val pop = .82f + .18f * p
    when (prop) {
        DotProp.LAMP -> {
            // A warm bulb glowing beside the Dot's head; its light falls on the figure.
            val c = Offset(w * .1f, w * .02f + rise + w * .03f * sin(TAU * t / 2.6f))
            val pulse = .5f + .5f * sin(TAU * t / 2.6f)
            drawCircle(Brush.radialGradient(listOf(WARM.copy(alpha = p * .22f), Color.Transparent), center = Offset(w * .3f, w * .3f), radius = w * .55f),
                radius = w * .55f, center = Offset(w * .3f, w * .3f))
            rotate(8f * sin(TAU * t / 3.4f), pivot = c) {
                scale(pop, pivot = c) {
                    val r = w * .085f
                    drawCircle(Brush.radialGradient(listOf(WARM.copy(alpha = p * (.5f + .25f * pulse)), Color.Transparent), center = c, radius = r * 3.2f),
                        radius = r * 3.2f, center = c)
                    // Screw base below the glass.
                    val bw = r * 1.05f
                    drawRoundRect(
                        Brush.verticalGradient(listOf(Color(0xFFD5D7DD).copy(alpha = p), Color(0xFF7D818C).copy(alpha = p)), startY = c.y + r * .7f, endY = c.y + r * 1.55f),
                        topLeft = Offset(c.x - bw / 2, c.y + r * .72f), size = Size(bw, r * .8f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r * .18f),
                    )
                    if (detailed) for (k in 1..2) drawLine(Color(0xFF5E626C).copy(alpha = p * .7f), Offset(c.x - bw / 2, c.y + r * (.72f + .27f * k)),
                        Offset(c.x + bw / 2, c.y + r * (.72f + .27f * k)), strokeWidth = (w * .006f).coerceAtLeast(.6f))
                    drawCircle(
                        Brush.radialGradient(listOf(Color.White.copy(alpha = p), Color(0xFFFFF1C2).copy(alpha = p), Color(0xFFFFC65C).copy(alpha = p)),
                            center = Offset(c.x - r * .3f, c.y - r * .35f), radius = r * 1.4f),
                        radius = r, center = c,
                    )
                    if (detailed) {
                        val f = androidx.compose.ui.graphics.Path().apply {
                            moveTo(c.x - r * .38f, c.y + r * .55f); lineTo(c.x - r * .2f, c.y - r * .05f)
                            lineTo(c.x, c.y + r * .2f); lineTo(c.x + r * .2f, c.y - r * .05f); lineTo(c.x + r * .38f, c.y + r * .55f)
                        }
                        drawPath(f, Color(0xFFE38B2C).copy(alpha = p * (.55f + .3f * pulse)),
                            style = androidx.compose.ui.graphics.drawscope.Stroke((w * .008f).coerceAtLeast(.7f), cap = androidx.compose.ui.graphics.StrokeCap.Round))
                    }
                }
            }
        }
        DotProp.LAPTOP -> {
            // The Dot types behind a little laptop: we see the lid's back, its two felt hands tapping on top.
            val lidW = w * .6f
            val lidH = w * .34f
            val left = center.x - lidW / 2
            val top = w * .64f + rise
            val screen = .5f + .5f * typing(t)
            drawCircle(Brush.radialGradient(listOf(Color(0xFF9CC7FF).copy(alpha = p * (.16f + .08f * screen)), Color.Transparent),
                center = Offset(center.x, top), radius = w * .4f), radius = w * .4f, center = Offset(center.x, top))
            scale(pop, pivot = Offset(center.x, top + lidH)) {
                if (detailed) for (k in 0..1) {
                    val tap = typing(t + k * .21f)
                    val hand = Offset(center.x + (if (k == 0) -1f else 1f) * w * .13f, top - w * .012f - tap * w * .028f)
                    drawCircle(Brush.radialGradient(listOf(lerpColor(body, Color.White, .25f).copy(alpha = p), body.copy(alpha = p)),
                        center = Offset(hand.x - w * .015f, hand.y - w * .02f), radius = w * .07f), radius = w * .052f, center = hand)
                }
                drawRoundRect(
                    Brush.verticalGradient(listOf(Color(0xFFE3E6EC).copy(alpha = p), Color(0xFFA9AFBA).copy(alpha = p)), startY = top, endY = top + lidH),
                    topLeft = Offset(left, top), size = Size(lidW, lidH), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .035f),
                )
                drawRoundRect(Color.White.copy(alpha = p * .35f), topLeft = Offset(left + w * .01f, top + w * .006f), size = Size(lidW - w * .02f, w * .012f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .006f))
                drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = p * .95f), Color(0xFFCFE3FF).copy(alpha = 0f)),
                    center = Offset(center.x, top + lidH * .48f), radius = w * .05f), radius = w * .05f, center = Offset(center.x, top + lidH * .48f))
                drawRoundRect(
                    Brush.verticalGradient(listOf(Color(0xFF8D939E).copy(alpha = p), Color(0xFF5C616B).copy(alpha = p))),
                    topLeft = Offset(left - w * .035f, top + lidH - w * .004f), size = Size(lidW + w * .07f, w * .034f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .017f),
                )
            }
        }
        DotProp.MAGNIFIER -> {
            // A magnifier held at the side, scanning in a slow figure eight.
            val c = Offset(w * (.84f + .06f * sin(TAU * t / 2.4f)), w * (.56f + .025f * sin(TAU * t / 1.2f)) + rise)
            val r = w * .13f
            scale(pop, pivot = c) {
                val handleEnd = Offset(c.x + r * 1.55f, c.y + r * 1.55f)
                drawLine(Color(0xFF4A3B33).copy(alpha = p), Offset(c.x + r * .72f, c.y + r * .72f), handleEnd,
                    strokeWidth = r * .32f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                if (detailed) drawCircle(Brush.radialGradient(listOf(lerpColor(body, Color.White, .25f).copy(alpha = p), body.copy(alpha = p)),
                    center = Offset(handleEnd.x - r * .25f, handleEnd.y - r * .25f), radius = r * .55f), radius = r * .4f,
                    center = Offset(handleEnd.x - r * .3f, handleEnd.y - r * .3f))
                drawCircle(Color(0xFFBFDFFF).copy(alpha = p * .16f), radius = r, center = c)
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFFF2F4F7), Color(0xFF9AA1AC), Color(0xFFE8EBF0), Color(0xFF8C939E), Color(0xFFF2F4F7)).map { it.copy(alpha = p) }, center = c),
                    radius = r, center = c, style = androidx.compose.ui.graphics.drawscope.Stroke(r * .2f),
                )
                drawArc(Color.White.copy(alpha = p * .75f), 200f, 60f, false, topLeft = Offset(c.x - r * .62f, c.y - r * .62f), size = Size(r * 1.24f, r * 1.24f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(r * .12f, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
        }
    }
}

private fun lerpColor(a: Color, b: Color, f: Float) = androidx.compose.ui.graphics.lerp(a, b, f)

/**
 * An emoji floating at the figure's shoulder: it fades and rises in, bobs and glows softly, and fades
 * out completely before the next one appears. Only shown on figures big enough to read it (≥ 36 dp).
 */
@Composable
private fun DotExpression(slot: Sequenced<String>, clock: androidx.compose.runtime.MutableFloatState, width: androidx.compose.ui.unit.Dp) {
    val shown = slot.shown ?: return
    val side = width * .34f
    val glow = expressionGlow(shown)
    Box(
        Modifier.offset(x = width * .78f, y = -width * .02f).size(side).graphicsLayer {
            // The glow below reaches past this box. A layer faded with an offscreen buffer would
            // clip it to a square that pulses with the fade, so apply alpha to each draw instead.
            compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
            val t = clock.floatValue
            val p = slot.presence.value
            alpha = p
            scaleX = .7f + .3f * p; scaleY = .7f + .3f * p
            if (shown == "💤") {
                // Zzz: rises about a quarter of its size over 2.4 s, fading in and out, on loop.
                val u = (t % 2.4f) / 2.4f
                translationY = -size.height * .25f * u
                alpha = p * minOf(1f, u * 5f) * (1f - u)
            } else {
                translationY = -size.height * (.1f + .07f * sin(TAU * t / 2.6f)) + (1f - p) * size.height * .25f
                rotationZ = 6f * sin(TAU * t / 3.4f)
            }
        },
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        // Zzz reads on its own; a halo behind it only clouds the sleeping Dot.
        if (shown != "💤") Canvas(Modifier.fillMaxSize()) {
            val pulse = .5f + .5f * sin(TAU * clock.floatValue / 2.6f)
            drawCircle(
                Brush.radialGradient(listOf(glow.copy(alpha = .35f + .25f * pulse), Color.Transparent), center = center, radius = size.minDimension * .9f),
                radius = size.minDimension * .9f, center = center,
            )
        }
        androidx.wear.compose.material3.Text(shown, fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (side * .72f).toSp() })
    }
}

/**
 * The live-call Dot. While the call rings it naps with closed eyes beside a little ringing phone;
 * when the call connects the phone fades, it opens its eyes and gives a happy wiggle.
 */
@Composable
internal fun DotCallFigure(
    avatar: DotAvatar,
    mood: DotMood,
    connecting: Boolean,
    userLevel: Float,
    agentLevel: Float,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = !ValueAnimator.areAnimatorsEnabled()
    val ringing = connecting && mood != DotMood.FROZEN
    val phone by animateFloatAsState(if (ringing) 1f else 0f,
        tween(if (reducedMotion) 0 else if (ringing) 500 else 450, easing = FastOutSlowInEasing), label = "phone")
    var waking by remember { mutableStateOf(false) }
    val wasRinging = remember { booleanArrayOf(ringing) }
    LaunchedEffect(ringing) {
        if (wasRinging[0] && !ringing && !connecting) { waking = true; kotlinx.coroutines.delay(1600); waking = false }
        wasRinging[0] = ringing
    }
    val clock = remember { mutableFloatStateOf(0f) }
    val visible by remember { androidx.compose.runtime.derivedStateOf { phone > .001f } }
    val paused = LocalMotionPaused.current
    LaunchedEffect(visible, reducedMotion, paused) {
        if (!visible || reducedMotion || paused) return@LaunchedEffect
        var last = 0L
        while (true) withFrameNanos { now -> if (last != 0L) clock.floatValue = (clock.floatValue + (now - last) / 1_000_000_000f) % 1_000f; last = now }
    }
    val shownMood = when {
        ringing -> DotMood.SLEEPING
        waking -> DotMood.GREETING
        else -> mood
    }
    Box(modifier) {
        DotFigure(avatar, shownMood, Modifier.fillMaxSize(), userLevel = userLevel, agentLevel = agentLevel,
            expression = if (ringing) "💤" else null, eyesClosed = ringing)
        if (phone > .001f) androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val side = maxWidth * .3f
            Box(
                Modifier.offset(x = maxWidth * .74f, y = maxWidth * .74f).size(side).graphicsLayer {
                    // Rings in bursts: a quick rattle, then a pause, like a little desk phone.
                    val t = clock.floatValue
                    val inBurst = (t % 1.6f) < .7f
                    rotationZ = if (inBurst && !reducedMotion) 13f * sin(TAU * t * 9f) else 0f
                    translationY = if (inBurst && !reducedMotion) -size.height * .06f * abs(sin(TAU * t * 4.5f)) else 0f
                    alpha = phone
                    scaleX = .7f + .3f * phone; scaleY = .7f + .3f * phone
                },
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                androidx.wear.compose.material3.Text("☎️", fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (side * .8f).toSp() })
            }
        }
    }
}

/** Upward offset as a fraction of the figure's height; every component is a smooth sine, so nothing is abrupt. */
private fun lift(t: Float, think: Float, respond: Float, needs: Float, celebrate: Float = 0f, greet: Float = 0f, sleep: Float = 0f): Float {
    val float = .012f * (.5f + .5f * sin(TAU * t / 6f)) * (1f - sleep)
    val bob = respond * .045f * (.5f - .5f * kotlin.math.cos(TAU * t / 1.3f))
    val hopPhase = (t / 2.2f) % 1f
    val hop = needs * if (hopPhase < .36f) .06f * sin(PI.toFloat() * hopPhase / .36f).let { it * it } else 0f
    // Celebrating: two gentle hops in the first half of every 2 s, then rest.
    val cp = (t / 2f) % 1f
    val party = celebrate * if (cp < .5f) .06f * sin(PI.toFloat() * cp / .25f).let { it * it } else 0f
    // Greeting: two small hops while the wave plays, then a pause.
    val gp = (t / 2.4f) % 1f
    val wave = greet * if (gp < .7f) .03f * sin(PI.toFloat() * gp / .35f).let { it * it } else 0f
    return float + think * .015f + bob + hop + party + wave
}

/** Degrees of tilt for a wave: two soft left-right swings of ±6° per 2.4 s, then rest. */
private fun greetWave(t: Float): Float {
    val gp = (t / 2.4f) % 1f
    return if (gp < .7f) 6f * sin(TAU * 2f * gp / .7f) * sin(PI.toFloat() * gp / .7f) else 0f
}

/** 0..1 bump for a 220 ms ease-in-out squish, at a jittered moment every 5-8 s (6.5 s cycles). */
private fun squish(t: Float): Float {
    fun jitter(c: Int) = (sin(c * 12.9898f) * 43758.547f).let { it - kotlin.math.floor(it) }
    val cycle = (t / 6.5f).toInt()
    val u = ((t % 6.5f) - (2f + jitter(cycle) * 1.5f)) / .22f
    return if (u in 0f..1f) .5f - .5f * kotlin.math.cos(TAU * u) else 0f
}

private val CONFETTI_COLORS = listOf(Color.White, Color(0xFFFFC85A), Color(0xFFFF6F8E), Color(0xFF5AC8FA))

/** 14 pieces fly radially from the figure's top, pulled down by gravity, fading out as [p] reaches 1. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawConfetti(p: Float, glow: Color) {
    val w = size.minDimension
    val origin = Offset(center.x, w * .22f)
    val out = 1f - (1f - p) * (1f - p)
    for (i in 0 until 14) {
        val angle = -PI.toFloat() * (.1f + .8f * i / 13f) + .12f * ((i * 7) % 5 - 2)
        val speed = w * (.5f + .35f * (((i * 0.618f) % 1f)))
        val pos = Offset(
            origin.x + kotlin.math.cos(angle) * speed * out,
            origin.y + sin(angle) * speed * out + w * .55f * p * p,
        )
        val color = (if (i % 5 == 0) glow else CONFETTI_COLORS[i % CONFETTI_COLORS.size]).copy(alpha = (1f - p) * (1f - p * .3f))
        val piece = (w * .045f).coerceAtLeast(1.5f)
        if (i % 2 == 0) drawCircle(color, radius = piece * .6f, center = pos)
        else rotate(p * 300f + i * 40f, pivot = pos) {
            drawRoundRect(color, topLeft = Offset(pos.x - piece * .5f, pos.y - piece * .25f), size = Size(piece, piece * .5f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(piece * .2f))
        }
    }
}
