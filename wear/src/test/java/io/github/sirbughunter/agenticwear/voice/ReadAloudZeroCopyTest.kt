package io.github.sirbughunter.agenticwear.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ReadAloudZeroCopyTest {
    @Test
    fun `slice limiter matches allocating limiter across chunk boundaries including tail`() {
        val pcm = ByteArray(4096 + 4096 + 1732)
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until shorts.capacity()) {
            val sample = (kotlin.math.sin(i * 0.17) * 28000.0).toInt().coerceIn(-32767, 32767).toShort()
            shorts.put(i, sample)
        }

        val allocLimiter = ReadAloudLimiter()
        val sliceLimiter = ReadAloudLimiter()
        val expected = ByteArray(pcm.size)
        val actual = ByteArray(pcm.size)
        val scratch = ByteArray(4096)

        var offset = 0
        while (offset < pcm.size) {
            val len = minOf(4096, pcm.size - offset)
            val expSlice = allocLimiter.process(pcm.copyOfRange(offset, offset + len), 1.35f)
            System.arraycopy(expSlice, 0, expected, offset, expSlice.size)

            val outLen = sliceLimiter.process(pcm, offset, len, scratch, 1.35f)
            assertEquals(len, outLen)
            System.arraycopy(scratch, 0, actual, offset, outLen)
            offset += len
        }

        assertArrayEquals(expected, actual)
    }

    @Test
    fun `writeProcessedPcmSlices reuses single scratch buffer and preserves tail and retries`() = runTest {
        val pcm = ByteArray(2500) { (it and 0xff).toByte() }
        val scratch = ByteArray(1023) // Intentionally odd: forces 1022-byte even slice
        val limiter = ReadAloudLimiter()
        val seenSliceSizes = ArrayList<Int>()
        var wroteTotal = 0
        var zeroWrites = 0

        writeProcessedPcmSlices(
            pcm = pcm,
            scratch = scratch,
            process = { input, offset, length, out ->
                assertSame(scratch, out)
                seenSliceSizes.add(length)
                limiter.process(input, offset, length, out, 1.0f)
            },
            write = { bytes, _, remaining ->
                assertSame(scratch, bytes)
                if (zeroWrites++ % 2 == 0) 0 else minOf(300, remaining)
            },
            idle = {},
            written = { n -> wroteTotal += n },
        )

        assertEquals(listOf(1022, 1022, 456), seenSliceSizes)
        assertEquals(2500, wroteTotal)
    }
}
