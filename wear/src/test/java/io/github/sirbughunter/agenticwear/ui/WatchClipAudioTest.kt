package io.github.sirbughunter.agenticwear.ui

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class WatchClipAudioTest {
    @Test fun rotatingPrerollMatchesLinearPcmAcrossWrapGrowthAndCaptureTransitions() {
        val random = java.util.Random(331)
        val rate = 31
        val stream = PlayheadStream(rate, 1f) { 0L }
        var reference = ShortArray(0)
        var base = 0L
        repeat(1200) { i ->
            val keep = if (i % 67 < 30) 4 else 50
            val count = if (i % 91 == 0) 280 else random.nextInt(87)
            val added = ShortArray(count) { random.nextInt().toShort() }
            val padded = byteArrayOf(33, 44) + pcmBytes(added) + byteArrayOf(55)
            val drop = (reference.size + count - keep * rate).coerceIn(0, reference.size)
            if (count > 0) {
                reference = reference.copyOfRange(drop, reference.size) + added
                base += drop
            }
            stream.append(padded, 2, count * 2, keep)
            assertArrayEquals(reference, stream.copyFrames())
            assertEquals(base, stream.base)
            assertEquals(reference.size, stream.size)
        }
    }
    private val second = 1_000_000_000L
    private var open: ClipAudioCapture? = null

    @After
    fun tearDown() {
        open?.let(WatchAppAudio::cancelCapture)
    }

    private fun begin(at: Long): ClipAudioCapture = WatchAppAudio.beginCapture(at).also { open = it }

    private fun tone(count: Int, rate: Int = CLIP_AUDIO_RATE, hz: Double = 440.0, amplitude: Int = 8000) =
        ShortArray(count) { (amplitude * sin(2 * PI * hz * it / rate)).roundToInt().toShort() }

    private fun pcmBytes(samples: ShortArray, channels: Int = 1): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { s -> repeat(channels) { buffer.putShort(s) } }
        return buffer.array()
    }

    private fun wav(samples: ShortArray, rate: Int, channels: Int = 1): ByteArray {
        val data = pcmBytes(samples, channels)
        return ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.size); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(channels.toShort()); putInt(rate)
            putInt(rate * 2 * channels); putShort((2 * channels).toShort()); putShort(16)
            put("data".toByteArray()); putInt(data.size); put(data)
        }.array()
    }

    private fun peak(samples: ShortArray, from: Int, to: Int) = (from until to).maxOf { abs(samples[it].toInt()) }

    @Test
    fun bundledWavFormatsParseToMonoAndResampleToTheClipRate() {
        val (mono, rate) = checkNotNull(parseWavPcm16(wav(tone(1600, 16_000), 16_000)))
        assertEquals(16_000, rate)
        assertEquals(1600, mono.size)
        val resampled = resampleLinear(mono, 16_000, CLIP_AUDIO_RATE)
        assertTrue(abs(resampled.size - 2400) <= 2)
        val (stereo, _) = checkNotNull(parseWavPcm16(wav(tone(441, 44_100), 44_100, channels = 2)))
        assertEquals(441, stereo.size)
        assertNull(parseWavPcm16(ByteArray(10)))
    }

    @Test
    fun streamResamplerHalvesFortyEightKilohertzAcrossChunkEdgesWithoutGaps() {
        val source = tone(4800, 48_000)
        val resampler = StreamResampler(48_000, CLIP_AUDIO_RATE)
        val out = ArrayList<Short>()
        source.toList().chunked(480).forEach { chunk -> out += resampler.push(chunk.toShortArray(), chunk.size).toList() }
        assertTrue(abs(out.size - 2400) <= 2)
        // A continuous tone stays continuous: no sample-to-sample jump larger than the tone itself makes.
        val maxStep = (1 until out.size).maxOf { abs(out[it] - out[it - 1]) }
        assertTrue("step $maxStep", maxStep < 1200)
    }

    @Test
    fun playheadRunsFollowPlaybackPausesAndSpeedChanges() {
        val rate = CLIP_AUDIO_RATE
        val nanos = longArrayOf(0, 100, 200, 300, 400, 500, 600, 700).map { it * 1_000_000L }.toLongArray()
        // Plays 0.0–0.3 s, pauses 0.3–0.5 s, then plays at double speed.
        val heads = longArrayOf(0, 2400, 4800, 7200, 7200, 7200, 12_000, 16_800)
        val speeds = floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, 2f, 2f)
        val runs = playheadRuns(nanos, heads, speeds, nanos.size, rate)
        assertEquals(2, runs.size)
        assertEquals(PlayRun(0L, 0L, 7200L, 1f), runs[0])
        assertEquals(7200L, runs[1].fromFrame)
        assertEquals(16_800L, runs[1].toFrame)
        assertEquals(2f, runs[1].speed)
        assertEquals(500_000_000L, runs[1].startNanos)
    }

    @Test
    fun speechStretchKeepsPitchAndChangesOnlyTheLength() {
        val source = tone(CLIP_AUDIO_RATE, hz = 200.0)
        assertArrayEquals(source, stretchSpeech(source, 1f))
        val fast = stretchSpeech(source, 2f)
        assertEquals(CLIP_AUDIO_RATE / 2, fast.size)
        val slow = stretchSpeech(source, 0.75f)
        assertEquals((CLIP_AUDIO_RATE / 0.75f).roundToInt(), slow.size)
        // Same pitch: about 200 rising zero crossings per second of output, not 400 or 150.
        fun crossingsPerSecond(s: ShortArray, from: Int, to: Int) =
            (from + 1 until to).count { s[it - 1] < 0 && s[it] >= 0 } * CLIP_AUDIO_RATE.toDouble() / (to - from)
        assertEquals(200.0, crossingsPerSecond(fast, 1200, fast.size - 1200), 12.0)
        assertEquals(200.0, crossingsPerSecond(slow, 1200, slow.size - 1200), 12.0)
        assertTrue(peak(fast, 1200, fast.size - 1200) > 6000)
    }

    @Test
    fun silentRecordingGetsNoSoundTrack() {
        val capture = begin(0L)
        assertNull(WatchAppAudio.finishCapture(capture, 2 * second, 0L, 2_000_000L))
    }

    @Test
    fun oneShotLandsWhereItPlayedRelativeToTheFirstVideoFrame() {
        val capture = begin(0L)
        WatchAppAudio.oneShot(1f, nowNanos = second) { tone(2400) }
        val sound = checkNotNull(WatchAppAudio.finishCapture(capture, 3 * second, second / 2, 2_000_000L))
        assertEquals(2 * CLIP_AUDIO_RATE, sound.size)
        // Played 1.0 s after start, so 0.5 s into a video that began at 0.5 s.
        assertTrue(peak(sound, 0, 11_900) < 33)
        assertTrue(peak(sound, 12_000, 14_400) > 6000)
        assertTrue(peak(sound, 14_500, sound.size) < 33)
    }

    @Test
    fun liveCallChunksJoinWithoutGapsAndScaleToTheClipRate() {
        val capture = begin(0L)
        val source = tone(48_000, 48_000)
        for (chunk in 0 until 100) {
            val piece = source.copyOfRange(chunk * 480, chunk * 480 + 480)
            WatchAppAudio.livePlayback(pcmBytes(piece, 2), 48_000, 2, nowNanos = (chunk + 1) * 10_000_000L)
        }
        val sound = checkNotNull(WatchAppAudio.finishCapture(capture, second, 0L, 1_000_000L))
        // Every 10 ms window after the first chunk carries the tone: no dropouts at chunk edges.
        for (window in 1 until 99) assertTrue("window $window", peak(sound, window * 240, window * 240 + 240) > 5000)
    }

    @Test
    fun readAloudAlreadyQueuedBeforeTheRecordingStillPlaysIntoIt() {
        val key = Any()
        var head = 0L
        WatchAppAudio.openPlayhead(key, CLIP_AUDIO_RATE, 1f, { head }, nowNanos = 0L)
        WatchAppAudio.playheadWritten(key, pcmBytes(tone(2 * CLIP_AUDIO_RATE)))
        val capture = begin(0L)
        for (step in 1..10) {
            head = step * 2400L
            WatchAppAudio.pollPlayheads(nowNanos = step * 100_000_000L)
        }
        WatchAppAudio.closePlayhead(key, nowNanos = second)
        val sound = checkNotNull(WatchAppAudio.finishCapture(capture, 2 * second, 0L, 2_000_000L))
        assertTrue(peak(sound, 240, CLIP_AUDIO_RATE - 240) > 6000)
        assertTrue(peak(sound, CLIP_AUDIO_RATE + 240, sound.size) < 33)
    }

    @Test
    fun callingToneStartedBeforeTheRecordingLoopsUntilItStops() {
        val key = Any()
        WatchAppAudio.loopStart(key, 0.5f, nowNanos = 0L) { tone(CLIP_AUDIO_RATE / 4) }
        val capture = begin(second)
        WatchAppAudio.loopStop(key, nowNanos = 2 * second)
        val sound = checkNotNull(WatchAppAudio.finishCapture(capture, 3 * second, second, 2_000_000L))
        assertTrue(peak(sound, 0, CLIP_AUDIO_RATE - 24) in 3000..4100)
        assertTrue(peak(sound, CLIP_AUDIO_RATE + 24, sound.size) < 33)
        assertNotNull(sound)
    }

    @Test
    fun nothingIsMixedOutsideARecording() {
        WatchAppAudio.oneShot(1f, nowNanos = 0L) { error("must not decode without a recording") }
        WatchAppAudio.livePlayback(ByteArray(960), 48_000, 1, nowNanos = 0L)
        val capture = begin(second)
        assertNull(WatchAppAudio.finishCapture(capture, 2 * second, second, 1_000_000L))
    }
}
