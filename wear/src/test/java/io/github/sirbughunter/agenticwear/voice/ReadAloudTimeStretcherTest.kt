package io.github.sirbughunter.agenticwear.voice

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudTimeStretcherTest {
    private fun sinePcm(seconds: Double, freqHz: Double = 220.0, rate: Int = 24000): ByteArray {
        val count = (seconds * rate).toInt()
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = (12000.0 * sin(2.0 * PI * freqHz * i / rate)).toInt().coerceIn(-32767, 32767)
            out[2 * i] = (v and 0xff).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun decodeSamples(bytes: List<ByteArray>): ShortArray {
        val total = bytes.sumOf { it.size / 2 }
        val out = ShortArray(total)
        var dst = 0
        for (chunk in bytes) {
            for (i in 0 until chunk.size / 2) {
                out[dst++] = ((chunk[2 * i + 1].toInt() shl 8) or (chunk[2 * i].toInt() and 0xff)).toShort()
            }
        }
        return out
    }

    private fun dominantZeroCrossingHz(samples: ShortArray, from: Int, to: Int, rate: Int = 24000): Double {
        var crossings = 0
        for (i in (from + 1) until minOf(to, samples.size)) {
            val prev = samples[i - 1].toInt()
            val cur = samples[i].toInt()
            if ((prev < 0 && cur >= 0) || (prev >= 0 && cur < 0)) crossings++
        }
        val durationSec = (minOf(to, samples.size) - from).toDouble() / rate
        return (crossings / 2.0) / durationSec
    }

    @Test fun durationScalesAndPitchStaysNaturalFromHalfToThreeTimes() {
        val input = sinePcm(seconds = 1.0, freqHz = 220.0)
        val inputFrames = input.size / 2
        for (speed in listOf(0.5f, 1.0f, 1.5f, 2.0f, 3.0f)) {
            val stretcher = ReadAloudTimeStretcher(24000)
            val pieces = ArrayList<ByteArray>()
            var pos = 0
            while (pos < input.size) {
                val len = minOf(4096, input.size - pos)
                val c = stretcher.process(input, pos, len, speed)
                if (c.length > 0) pieces += c.bytes.copyOf(c.length)
                pos += len
            }
            val tail = stretcher.flush(speed)
            if (tail.length > 0) pieces += tail.bytes.copyOf(tail.length)

            val output = decodeSamples(pieces)
            val expectedFrames = inputFrames / speed
            assertEquals("length for speed=$speed", expectedFrames.toDouble(), output.size.toDouble(), expectedFrames * 0.08)

            // Interior pitch must remain ~220 Hz even at 0.5x and 3.0x (never chipmunk or slowed pitch).
            val hz = dominantZeroCrossingHz(output, from = output.size / 6, to = (output.size * 5) / 6)
            assertEquals("pitch for speed=$speed", 220.0, hz, 18.0)
        }
    }

    @Test fun liveSpeedChangeAndFrameMapTrackSentencePositionAccurately() {
        val stretcher = ReadAloudTimeStretcher(24000)
        val map = ReadAloudFrameMap(24000)
        val s0 = sinePcm(seconds = 0.6)
        val s1 = sinePcm(seconds = 0.6)
        var outCursor = 0L
        var srcCursor = 0L

        map.markSentenceStart(0, 0L)
        val c0 = stretcher.process(s0, 0, s0.size, speed = 1.0f)
        map.recordStep(outCursor, outCursor + c0.length / 2L, c0.srcStartFrame, c0.srcEndFrame)
        outCursor += c0.length / 2L
        srcCursor += s0.size / 2L

        map.markSentenceStart(1, srcCursor)
        val c1 = stretcher.process(s1, 0, s1.size, speed = 3.0f)
        map.recordStep(outCursor, outCursor + c1.length / 2L, c1.srcStartFrame, c1.srcEndFrame)
        outCursor += c1.length / 2L

        val tail = stretcher.flush(speed = 3.0f)
        if (tail.length > 0) {
            map.recordStep(outCursor, outCursor + tail.length / 2L, tail.srcStartFrame, tail.srcEndFrame)
            outCursor += tail.length / 2L
        }

        val (earlySentence, earlyMs) = map.positionAt(1200L, 0)
        assertEquals(0, earlySentence)
        assertTrue(earlyMs in 30L..120L)

        val (lateSentence, lateMs) = map.positionAt(outCursor - 240L, 0)
        assertEquals(1, lateSentence)
        assertTrue("expected >350ms into sentence 1, got $lateMs", lateMs > 350L)
    }
}
