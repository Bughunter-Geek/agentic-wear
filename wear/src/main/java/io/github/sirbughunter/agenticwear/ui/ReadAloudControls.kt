package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.voice.MediaVolumeLevel
import kotlin.math.roundToInt

internal const val MAX_READ_ALOUD_PERCENT = 200
internal const val READ_ALOUD_ROTARY_STEP_PX = 12f

internal fun readAloudPercent(voice: Float, media: MediaVolumeLevel?): Int {
    val fraction = media?.let { it.current.toFloat() / it.maximum } ?: 1f
    return (100 * voice * fraction).roundToInt().coerceIn(0, MAX_READ_ALOUD_PERCENT)
}

/** Keep sub-step motion between events. At a stop, discard outward motion so reversal is immediate. */
internal fun readAloudCrownRemainder(
    previous: Float, delta: Float, adjust: (Int) -> Unit, atStop: (Boolean) -> Boolean,
): Float {
    if (!delta.isFinite()) return previous
    val total = previous + delta
    val steps = (total / READ_ALOUD_ROTARY_STEP_PX).toInt()
    if (steps != 0) adjust(steps)
    return if (atStop(total > 0f)) 0f else total % READ_ALOUD_ROTARY_STEP_PX
}

/** Use the current hardware level while the track has headroom. When it runs out,
 * request the smallest sufficient media step and fit the track gain to the actual result. */
internal fun adjustReadAloudLevel(
    volume: Float, media: MediaVolumeLevel?, steps: Int,
    setVoice: (Float) -> Unit, stepMedia: (Int) -> MediaVolumeLevel?,
) {
    val start = readAloudPercent(volume, media)
    val target = (start.toLong() + steps).coerceIn(0L, MAX_READ_ALOUD_PERCENT.toLong()).toInt()
    if (target == start) return
    var level = media
    if (media != null) {
        val minimum = (target.toLong() * media.maximum + MAX_READ_ALOUD_PERCENT - 1) / MAX_READ_ALOUD_PERCENT
        val requested = if (target == 0) 0 else maxOf(minimum.toInt(), media.current)
        if (requested != media.current) level = stepMedia(requested - media.current) ?: return
        if (target > 0 && level.current == 0) return
    }
    val gain = when {
        target == 0 -> 0f
        level == null -> target / 100f
        else -> target / 100f * level.maximum / level.current
    }
    setVoice(gain.coerceIn(0f, 2f))
}

internal const val MIN_READ_ALOUD_SPEED = 0.5f
internal const val MAX_READ_ALOUD_SPEED = 3.0f
internal val READ_ALOUD_SPEED_STOPS = listOf(0.5f, 1.0f, 1.5f, 2.0f, 3.0f)

internal fun normalizeReadAloudSpeed(value: Float): Float {
    if (!value.isFinite()) return 1f
    val clamped = value.coerceIn(MIN_READ_ALOUD_SPEED, MAX_READ_ALOUD_SPEED)
    return ((clamped * 10f).roundToInt() / 10f).coerceIn(MIN_READ_ALOUD_SPEED, MAX_READ_ALOUD_SPEED)
}

internal fun formatReadAloudSpeedCompact(speed: Float): String {
    val clean = normalizeReadAloudSpeed(speed)
    val tenths = (clean * 10f).roundToInt()
    return if (tenths % 10 == 0) "${tenths / 10}×" else "${tenths / 10}.${tenths % 10}×"
}

internal fun formatReadAloudSpeedMeter(speed: Float): String {
    val clean = normalizeReadAloudSpeed(speed)
    val tenths = (clean * 10f).roundToInt()
    return "${tenths / 10}.${tenths % 10}×"
}

internal fun readAloudPaceLabel(speed: Float): String {
    val clean = normalizeReadAloudSpeed(speed)
    return when {
        clean <= 0.75f -> "Slow"
        clean < 1.2f -> "Normal"
        clean < 1.7f -> "Brisk"
        clean < 2.45f -> "Fast"
        else -> "Ultra"
    }
}

/** How a tempo change should feel: nothing, a light level tick, or a strong click on a main stop. */
internal enum class TempoHaptic { NONE, TICK, STOP }

/** A main stop that is reached or passed clicks, so a fast swipe over one is still felt; other 0.1x levels tick. */
internal fun readAloudTempoHaptic(previous: Float, next: Float): TempoHaptic = when {
    kotlin.math.abs(next - previous) < 0.05f -> TempoHaptic.NONE
    READ_ALOUD_SPEED_STOPS.any { (previous < it && next >= it) || (previous > it && next <= it) } -> TempoHaptic.STOP
    else -> TempoHaptic.TICK
}

/** Piecewise-even rail position across [READ_ALOUD_SPEED_STOPS] so slower speeds have generous drag room. */
internal fun readAloudSpeedToFraction(speed: Float): Float {
    val clean = normalizeReadAloudSpeed(speed)
    val n = READ_ALOUD_SPEED_STOPS.size - 1
    if (clean <= READ_ALOUD_SPEED_STOPS[0]) return 0f
    if (clean >= READ_ALOUD_SPEED_STOPS[n]) return 1f
    for (i in 0 until n) {
        val a = READ_ALOUD_SPEED_STOPS[i]
        val b = READ_ALOUD_SPEED_STOPS[i + 1]
        if (clean in a..b) {
            return ((i + (clean - a) / (b - a)) / n).coerceIn(0f, 1f)
        }
    }
    return 0.5f
}

internal data class ReadAloudMeterPoint(val speed: Float, val snappedStop: Float?, val visualFraction: Float)

/** Sub-pixel rail position for live drags: follows the finger 1:1 inside [0.5x, 3.0x] with magnetic stop lock. */
internal fun readAloudDragVisualFraction(
    rawFraction: Float,
    point: ReadAloudMeterPoint,
    magnetRadius: Float = 0.045f,
): Float {
    val clamped = if (rawFraction.isFinite()) rawFraction.coerceIn(0f, 1f) else 0.5f
    if (point.snappedStop != null && kotlin.math.abs(clamped - point.visualFraction) <= magnetRadius) {
        return point.visualFraction
    }
    return clamped
}

/** Maps a 0..1 vertical drag fraction to 0.5..3.0 with gentle magnetic detents around each stop. */
internal fun readAloudFractionToMeter(fraction: Float, magnetRadius: Float = 0.045f): ReadAloudMeterPoint {
    val f = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0.5f
    val n = READ_ALOUD_SPEED_STOPS.size - 1
    var nearestStop = READ_ALOUD_SPEED_STOPS[0]
    var nearestIdx = 0
    var nearestDist = Float.MAX_VALUE
    for (i in 0..n) {
        val d = kotlin.math.abs(f - i.toFloat() / n)
        if (d < nearestDist) {
            nearestDist = d
            nearestStop = READ_ALOUD_SPEED_STOPS[i]
            nearestIdx = i
        }
    }
    if (nearestDist <= magnetRadius) {
        return ReadAloudMeterPoint(nearestStop, nearestStop, nearestIdx.toFloat() / n)
    }
    val seg = f * n
    val idx = seg.toInt().coerceIn(0, n - 1)
    val localT = seg - idx
    val raw = READ_ALOUD_SPEED_STOPS[idx] + localT * (READ_ALOUD_SPEED_STOPS[idx + 1] - READ_ALOUD_SPEED_STOPS[idx])
    val rounded = normalizeReadAloudSpeed(raw)
    val snapped = READ_ALOUD_SPEED_STOPS.firstOrNull { kotlin.math.abs(it - rounded) < 0.01f }
    return ReadAloudMeterPoint(rounded, snapped, readAloudSpeedToFraction(rounded))
}

internal data class ReadAloudControls(
    val speed: Float = 1f,
    val setSpeed: (Float) -> Unit = {},
    val volume: Float = 1f,
    val setVolume: (Float) -> Unit = {},
    val stopPreview: () -> Unit = {},
    val showVolumeButtons: Boolean = false,
    val mediaVolume: (() -> io.github.sirbughunter.agenticwear.voice.ReadAloudStreamVolume)? = null,
)
