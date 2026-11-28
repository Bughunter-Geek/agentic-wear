package io.github.sirbughunter.agenticwear.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudAacTrimTest {
    @Test
    fun `trims encoder delay and trailing padding across split decode buffers`() {
        val writer = PcmTrimWriter(skipBytes = 6, expectedBytes = 8)
        writer.write(byteArrayOf(10, 11, 12), 0, 3)
        writer.write(byteArrayOf(13, 14, 15, 1, 2, 3), 0, 6)
        writer.write(byteArrayOf(99, 4, 5, 6, 7, 8, 20, 21), 1, 7)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), writer.finish(paddingBytes = 2))
    }

    @Test
    fun `supports zero delay and zero padding without extra copy`() {
        val writer = PcmTrimWriter(skipBytes = 0, expectedBytes = 4)
        writer.write(byteArrayOf(9, 8, 7, 6), 0, 4)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), writer.finish(paddingBytes = 0))
    }

    @Test
    fun `rejects sample count mismatch or overflow`() {
        val shortWriter = PcmTrimWriter(skipBytes = 4, expectedBytes = 4)
        shortWriter.write(byteArrayOf(0, 0, 0, 0, 1, 2), 0, 6)
        assertTrue(runCatching { shortWriter.finish(paddingBytes = 0) }.isFailure)

        val overflowWriter = PcmTrimWriter(skipBytes = 0, expectedBytes = 4)
        assertTrue(runCatching { overflowWriter.write(ByteArray(4 + 16385), 0, 4 + 16385) }.isFailure)
    }
}
