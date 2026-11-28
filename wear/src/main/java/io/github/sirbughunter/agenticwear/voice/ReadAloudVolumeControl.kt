package io.github.sirbughunter.agenticwear.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import io.github.sirbughunter.agenticwear.R
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private fun interpolateVolumeCurve(volumeSetting: Float, quiet: Float, normal: Float, loud: Float, max: Float): Float {
    val safe = if (volumeSetting.isFinite()) volumeSetting.coerceIn(0.5f, 2f) else 1f
    return when {
        safe <= 0.5f -> quiet
        safe <= 1.0f -> quiet + ((safe - 0.5f) / 0.5f) * (normal - quiet)
        safe <= 1.6f -> normal + ((safe - 1.0f) / 0.6f) * (loud - normal)
        else -> loud + ((safe - 1.6f) / 0.4f) * (max - loud)
    }
}

/** Maps the read-aloud volume preference (0.5..2.0) to a deterministic Android media stream step. */
internal fun targetReadAloudStreamVolume(maxVolume: Int, volumeSetting: Float, maxFraction: Float = 1f): Int {
    if (maxVolume <= 0) return 0
    val safe = if (volumeSetting.isFinite()) volumeSetting.coerceIn(0.5f, 2f) else 1f
    val ratio = interpolateVolumeCurve(safe, quiet = 0.45f, normal = 0.65f, loud = 0.80f, max = maxFraction)
    val target = (maxVolume * ratio).roundToInt().coerceIn(1, maxVolume)
    if (safe >= 1.80f && maxVolume > 1) {
        val loudTarget = (maxVolume * 0.80f).roundToInt().coerceIn(1, maxVolume)
        return maxOf(target, (loudTarget + 1).coerceAtMost(maxVolume))
    }
    return target
}

/** Bundled 24 kHz Paradee voice sample resource matching each volume tier. */
internal fun readAloudSampleResId(volumeSetting: Float): Int {
    val safe = if (volumeSetting.isFinite()) volumeSetting.coerceIn(0.5f, 2f) else 1f
    return when {
        safe < 0.75f -> R.raw.read_aloud_sample_quiet
        safe < 1.30f -> R.raw.read_aloud_sample_normal
        safe < 1.80f -> R.raw.read_aloud_sample_loud
        else -> R.raw.read_aloud_sample_max
    }
}

/** Scales the Dot calling tone's MediaPlayer volume to match the user's volume level and live call gain. */
internal fun callingTonePlayerVolume(readAloudVolume: Float, livePlaybackGain: Float = 1f): Float {
    val tierGain = interpolateVolumeCurve(readAloudVolume, quiet = 0.28f, normal = 0.58f, loud = 0.84f, max = 1.00f)
    val liveGain = if (livePlaybackGain.isFinite()) livePlaybackGain.coerceIn(0f, 1f) else 1f
    return (tierGain * liveGain).coerceIn(0f, 1f)
}

internal const val READ_ALOUD_LIMITER_VOLUME = 2.0f

/** Speech level relative to the existing limited peak. Interpolate in dB between
 * listening levels; below one percent approach true silence continuously. */
private fun speechLevelDb(percent: Float): Float = when {
    percent <= 0f -> Float.NEGATIVE_INFINITY
    percent < 1f -> -68f + 20f * log10(percent)
    percent < 50f -> -68f + 32f * (percent - 1f) / 49f
    percent < 100f -> -36f + 16f * (percent - 50f) / 50f
    percent < 150f -> -20f + 11f * (percent - 100f) / 50f
    else -> -9f + 9f * (percent - 150f) / 50f
}

/** The UI combines the app setting and media index. Convert that combined value
 * to an output level, then subtract the attenuation Android is already applying. */
internal fun readAloudTrackGain(
    volumeSetting: Float, media: MediaVolumeLevel? = null, routeDb: FloatArray? = null,
): Float {
    val setting = if (volumeSetting.isFinite()) volumeSetting.coerceIn(0f, 2f) else 1f
    val fraction = setting / 2f
    val hardware = media?.let { it.current.toFloat() / it.maximum } ?: 1f
    val targetDb = speechLevelDb(200f * fraction * hardware)
    if (targetDb == Float.NEGATIVE_INFINITY) return 0f
    if (media == null || routeDb == null) return 10f.pow(targetDb / 20f)
    val currentDb = routeDb[media.current]
    if (!currentDb.isFinite()) return 0f
    // Never request more than this route would deliver at the equivalent fractional
    // media step. This preserves quiet routes and smooths crossings between indices.
    val index = fraction * media.current
    val lower = index.toInt()
    val upper = (lower + 1).coerceAtMost(media.maximum)
    val remainder = index - lower
    val nativeDb = when {
        remainder == 0f -> routeDb[lower]
        !routeDb[lower].isFinite() -> routeDb[upper] + 20f * log10(remainder)
        else -> routeDb[lower] + remainder * (routeDb[upper] - routeDb[lower])
    }
    val relativeDb = minOf(targetDb + routeDb.last(), nativeDb) - currentDb
    return 10f.pow(relativeDb.coerceAtMost(0f) / 20f)
}

/**
 * Caps the requested read-aloud tier at the media level the user chose,
 * updates live if the tier changes mid-playback, and restores the user's prior media volume
 * afterwards unless the user manually adjusted hardware volume during playback.
 */
internal class ReadAloudStreamVolume(
    private val readMax: () -> Int,
    private val readCurrent: () -> Int,
    private val writeCurrent: (Int) -> Unit,
    private val isFixed: () -> Boolean = { false },
) {
    private var manager: AudioManager? = null
    private var curveDevice: Int? = null
    private var curveDb: FloatArray? = null
    private val speechAttributes = lazy {
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }

    constructor(audio: AudioManager) : this(
        readMax = { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) },
        readCurrent = { audio.getStreamVolume(AudioManager.STREAM_MUSIC) },
        writeCurrent = { target -> audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) },
        isFixed = { audio.isVolumeFixed },
    ) { manager = audio }

    constructor(context: Context) : this(context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager)

    @Synchronized
    fun playbackGain(setting: Float, routedDevice: AudioDeviceInfo? = null): Float {
        val level = mediaLevel() ?: return readAloudTrackGain(setting)
        val audio = manager ?: return readAloudTrackGain(setting, level)
        val curve = runCatching {
            val device = routedDevice ?: if (Build.VERSION.SDK_INT >= 33)
                audio.getAudioDevicesForAttributes(speechAttributes.value).firstOrNull() else null
            if (device == null || !device.isSink || device.type == AudioDeviceInfo.TYPE_UNKNOWN) return@runCatching null
            if (curveDevice != device.type || curveDb?.size != level.maximum + 1) {
                // AudioDeviceInfo.type also covers inputs; the sink check above narrows it to an output.
                @android.annotation.SuppressLint("WrongConstant")
                val values = FloatArray(level.maximum + 1) { index ->
                    audio.getStreamVolumeDb(AudioManager.STREAM_MUSIC, index, device.type)
                }
                if (!values.last().isFinite() || values.any { it.isNaN() || it == Float.POSITIVE_INFINITY } ||
                    (1..level.maximum).any { values[it] < values[it - 1] }) return@runCatching null
                curveDb = values
                curveDevice = device.type
            }
            curveDb
        }.getOrNull()
        return readAloudTrackGain(setting, level, curve)
    }

    private var savedVolume: Int? = null
    private var appliedVolume: Int? = null

    var usesFineGain = false
        private set

    /** Explicit fine adjustments own the current media step; automatic playback must
     * neither lower that step again nor restore a stale step after the user adjusts it. */
    @Synchronized
    fun useFineGain() {
        usesFineGain = true
        savedVolume = null
        appliedVolume = null
    }

    @Synchronized
    fun begin(volumeSetting: Float, maxFraction: Float = 1f) {
        runCatching {
            if (usesFineGain || isFixed()) return
            val max = readMax()
            if (max <= 0) return
            val current = readCurrent()
            val prior = savedVolume
            if (prior != null && appliedVolume != null && current != appliedVolume) return
            if (prior == null) savedVolume = current
            val target = targetReadAloudStreamVolume(max, volumeSetting, maxFraction).coerceAtMost(prior ?: current)
            appliedVolume = target
            if (current != target) writeCurrent(target)
        }
    }

    /** Actual media level on the active Android output, or null for a fixed-volume route. */
    fun mediaLevel(): MediaVolumeLevel? = runCatching {
        val maximum = readMax()
        if (maximum <= 0 || isFixed()) null else MediaVolumeLevel(readCurrent(), maximum)
    }.getOrNull()

    /** A tap explicitly changes Android's media level, including the level to keep after speech. */
    @Synchronized
    fun stepMediaVolume(delta: Int): MediaVolumeLevel? {
        val before = mediaLevel() ?: return null
        val requested = (before.current.toLong() + delta).coerceIn(0L, before.maximum.toLong()).toInt()
        if (requested == before.current) return before
        runCatching { writeCurrent(requested) }
        val after = mediaLevel() ?: return null
        if (savedVolume != null && after.current != before.current) {
            savedVolume = after.current
            appliedVolume = after.current
        }
        return after
    }

    @Synchronized
    fun updateIfActive(volumeSetting: Float) {
        if (savedVolume == null) return
        begin(volumeSetting)
    }

    @Synchronized
    fun restore() {
        val saved = savedVolume
        val applied = appliedVolume
        savedVolume = null
        appliedVolume = null
        if (saved == null || applied == null) return
        runCatching {
            if (!isFixed() && readCurrent() == applied && saved != applied) {
                writeCurrent(saved)
            }
        }
    }
}

internal data class MediaVolumeLevel(val current: Int, val maximum: Int)
