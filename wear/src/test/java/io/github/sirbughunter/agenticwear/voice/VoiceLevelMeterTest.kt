package io.github.sirbughunter.agenticwear.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VoiceLevelMeterTest {
    /** Max amplitude for a level in dBFS. */
    private fun amp(db: Float) = (32_767f * Math.pow(10.0, db / 20.0).toFloat()).toInt()
    private fun opened() = VoiceLevelMeter().apply { repeat(4) { next(0) } }

    @Test fun theMicrophoneOpenClickNeverShowsAsFullBars() {
        val meter = VoiceLevelMeter()
        repeat(4) { assertEquals(0f, meter.next(32_767), 0f) }
    }

    @Test fun quietSpeechWithoutGainStillMovesTheBarsWhileTheRoomStaysFlat() {
        val meter = opened()
        // A quiet room around -60 dBFS, then speech around -32 dBFS: below the old linear gate (amplitude 1,000 ≈ -30 dBFS).
        repeat(20) { assertTrue("room noise must stay near flat", meter.next(amp(-60f)) < 0.05f) }
        val speech = (1..4).map { meter.next(amp(-32f)) }.last()
        assertTrue("speech below the old gate must show: $speech", speech > 0.5f)
        assertEquals(0f, voiceActivityLevel(amp(-32f)), 0f)
    }

    @Test fun barsStayUpThroughALongSentence() {
        val meter = opened()
        repeat(20) { meter.next(amp(-60f)) }
        // 12 s of continuous speech, with a short dip between words every half second.
        var last = 0f
        repeat(150) { i -> last = meter.next(amp(if (i % 6 == 5) -44f else -32f)) }
        last = meter.next(amp(-32f))
        assertTrue("bars must not shrink away during long speech: $last", last > 0.5f)
    }

    @Test fun anEmptyReadingIsNotSilence() {
        val meter = opened()
        repeat(40) { meter.next(amp(-55f)) }
        meter.next(0)
        // The floor stays at the room level, so the room does not turn into phantom bars.
        repeat(10) { assertTrue(meter.next(amp(-55f)) < 0.05f) }
    }

    @Test fun barsFallSmoothlyAndQuieterSpeechIsLower() {
        val meter = opened()
        repeat(10) { meter.next(amp(-60f)) }
        val loud = (1..4).map { meter.next(amp(-20f)) }.last()
        val falling = listOf(meter.next(amp(-60f)), meter.next(amp(-60f)), meter.next(amp(-60f)))
        assertTrue(falling[0] in 0.2f..loud && falling[1] < falling[0] && falling[2] < falling[1])
        // Within one recording, quieter speech after loud speech shows lower bars, but still shows.
        val quiet = (1..4).map { meter.next(amp(-30f)) }.last()
        assertTrue("loud $loud, quiet $quiet", loud > quiet && quiet > 0.2f)
    }

    @Test fun steadyNoiseIsLearnedAsTheFloorAtOnce() {
        val meter = opened()
        repeat(50) { meter.next(amp(-45f)) }
        assertTrue(meter.next(amp(-45f)) < 0.05f)
    }

    @Test fun aQuietVoiceAndANormalVoiceFillTheBarsAlike() {
        fun speak(noise: Float, speech: Float): Float {
            val meter = opened()
            repeat(10) { meter.next(amp(noise)) }
            var last = 0f
            repeat(40) { i -> last = meter.next(amp(if (i % 8 == 7) noise else speech)) }
            return (1..3).map { meter.next(amp(speech)) }.last()
        }
        val normal = speak(-50f, -28f)
        val quiet = speak(-56f, -41f)
        assertTrue("normal $normal, quiet $quiet", normal > 0.7f && quiet > 0.7f && abs(normal - quiet) < 0.15f)
    }

    @Test fun aLoudFirstWordDoesNotHideLaterSpeech() {
        val meter = opened()
        repeat(6) { meter.next(amp(-50f)) }
        repeat(3) { meter.next(amp(-14f)) }
        // Five seconds of normal speech (syllables, a short gap every few) bring the bars back up.
        val levels = (0 until 62).map { i -> meter.next(amp(if (i % 4 == 3) -50f else if (i % 2 == 0) -30f else -36f)) }
        val loudest = levels.takeLast(25).max()
        assertTrue("normal speech after a loud word: $loudest", loudest > 0.6f)
    }

    /** The watch microphone's DC offset while it settles: thousands of units, fading over seconds. */
    private fun settling(i: Int) = (2_400 * (1f - i / 55f)).coerceAtLeast(0f).toInt()

    @Test fun aSettlingMicrophoneOffsetStaysFlat() {
        val meter = opened()
        repeat(8) { meter.next(2_400 + 40) }
        var worst = 0f
        repeat(50) { i -> worst = maxOf(worst, meter.next(settling(i) + 40 + (i % 3) * 10)) }
        assertTrue("the fading offset must not show as bars: $worst", worst < 0.1f)
    }

    @Test fun speechOnTopOfASettlingOffsetShowsAtOnce() {
        val meter = opened()
        repeat(8) { meter.next(2_400 + 40) }
        var speaking = 0f
        // Syllables (a swing of ~400 units) on the fading offset, with short gaps between them.
        repeat(50) { i -> val v = meter.next(settling(i) + if (i % 5 < 3) 400 else 40); if (i in 10..49) speaking += v }
        assertTrue("speech must move the bars while the offset fades: ${speaking / 40}", speaking / 40 > 0.4f)
    }
}
