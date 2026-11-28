package io.github.sirbughunter.agenticwear.voice

import kotlin.math.pow
import kotlin.math.sqrt

private const val RECORDER_NOISE_GATE = 1_000f
private const val RECORDER_MAX_AMPLITUDE = 32_767f

internal fun voiceActivityLevel(amplitude: Int): Float {
    val normalized = ((amplitude.coerceAtLeast(0) - RECORDER_NOISE_GATE) /
        (RECORDER_MAX_AMPLITUDE - RECORDER_NOISE_GATE)).coerceIn(0f, 1f)
    return sqrt(normalized)
}

internal fun rmsVoiceActivityLevel(rmsDb: Float): Float {
    val normalized = ((rmsDb - 0.5f) / 9.5f).coerceIn(0f, 1f)
    return sqrt(normalized)
}

/**
 * Display-only microphone meter for the dictation bars (the silence detectors keep [voiceActivityLevel]).
 * MediaRecorder reports the largest sample of each interval. On the watch that number is dominated for the first
 * seconds by the microphone's DC offset while it settles (a slow fade of thousands of units), and speech is only the
 * small swing on top of it. So the meter measures that swing:
 * - the quietest reading of the last ~0.5 s is the baseline (offset plus room) and is subtracted, so a slowly changing
 *   offset and steady room noise read as zero, while every syllable shows at once;
 * - the swing is scaled to your recent speech: the loudest recent swing sets the top and relaxes about 3 dB a second,
 *   and the bars show the top 16 dB of it, so quiet and loud voices both fill the bars and pauses fall to zero;
 * - the first readings after the microphone opens are ignored; the level rises quickly and falls smoothly.
 * One instance per recording; [next] is called at the polling interval with MediaRecorder's max amplitude.
 */
internal class VoiceLevelMeter {
    private var readings = 0
    private val recent = IntArray(BASELINE_READINGS)
    private var held = 0
    private var head = 0
    private var speechRefDb = REF_START_DB
    private var shown = 0f

    fun next(amplitude: Int): Float {
        readings += 1
        if (readings <= SKIPPED_READINGS) { shown = 0f; return 0f }
        // 0 means no new audio since the last reading, not silence: it never moves the baseline.
        if (amplitude <= 0) { shown *= 1f - RELEASE; return shown }
        val value = amplitude.coerceAtMost(RECORDER_MAX_AMPLITUDE.toInt())
        recent[head] = value
        head = (head + 1) % BASELINE_READINGS
        if (held < BASELINE_READINGS) held += 1
        var baseline = recent[0]
        for (i in 1 until held) if (recent[i] < baseline) baseline = recent[i]
        val swingDb = 20f * kotlin.math.log10(1f + (value - baseline))
        speechRefDb = maxOf(swingDb, speechRefDb - REF_DECAY_DB, REF_MIN_DB)
        val target = ((swingDb - (speechRefDb - RANGE_DB)) / RANGE_DB).coerceIn(0f, 1f).pow(CURVE)
        shown += (target - shown) * (if (target > shown) ATTACK else RELEASE)
        return shown.coerceIn(0f, 1f)
    }

    private companion object {
        /** About a third of a second at the 80 ms polling interval: the microphone open click. */
        const val SKIPPED_READINGS = 4
        /** About half a second: long enough to span a gap between words, short enough to follow a settling offset. */
        const val BASELINE_READINGS = 6
        /** The bars show this many dB below your recent loudest speech. */
        const val RANGE_DB = 16f
        /** Swing levels in dB of sample units (20·log10(1 + swing)); the start value assumes no speech yet. */
        const val REF_START_DB = 46f
        const val REF_MIN_DB = 44f
        /** Per 80 ms reading: about 3 dB a second, so normal speech fills the bars again soon after a shout. */
        const val REF_DECAY_DB = 0.25f
        const val CURVE = 0.8f
        const val ATTACK = 0.7f
        const val RELEASE = 0.3f
    }
}
