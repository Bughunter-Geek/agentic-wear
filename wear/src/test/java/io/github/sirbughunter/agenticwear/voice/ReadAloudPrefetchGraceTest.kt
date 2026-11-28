package io.github.sirbughunter.agenticwear.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudPrefetchGraceTest {
    @Test
    fun `2x startup covers both recorded slow continuations after fast first packets`() {
        for ((firstFetchMs, nextFetchMs) in listOf(1581L to 2840L, 1643L to 2716L)) {
            val graceMs = readAloudPrefetchGraceMs(192_000L, 2f, firstFetchMs, moreAudio = true, opening = true)
            assertEquals(1250L, graceMs)
            assertTrue(nextFetchMs > 2000L)
            assertTrue(nextFetchMs < 2000L + graceMs)
        }
    }

    @Test
    fun `2x opening audio covers the next fetch in the recorded build 364 underrun`() {
        val firstPacketAtMs = 3308L
        val secondPacketAtMs = firstPacketAtMs + 2803L
        val graceMs = readAloudPrefetchGraceMs(192_000L, 2f, firstPacketAtMs, moreAudio = true, opening = true)
        assertEquals(1500L, graceMs)
        assertTrue(firstPacketAtMs + 2000L < secondPacketAtMs)
        assertTrue(firstPacketAtMs + graceMs + 2000L > secondPacketAtMs)
    }

    @Test
    fun `2x recovery plays the recorded second packet as soon as it arrives`() {
        val secondPacketBytes = 384_000L
        val thirdPacketFetchMs = 2137L
        assertEquals(0L, readAloudPrefetchGraceMs(secondPacketBytes, 2f, 2803L, moreAudio = true, opening = false))
        assertTrue(secondPacketBytes / (48L * 2) > thirdPacketFetchMs)
    }

    @Test
    fun `full opening packet starts immediately at normal speed or on a fast link`() {
        assertEquals(0L, readAloudPrefetchGraceMs(192_000L, 1f, 7000L, moreAudio = true, opening = true))
        assertEquals(0L, readAloudPrefetchGraceMs(384_000L, 2f, 1700L, moreAudio = true, opening = true))
    }

    @Test
    fun `grace is capped and otherwise waits only for the shortfall`() {
        assertEquals(650L, readAloudPrefetchGraceMs(192_000L, 2f, 2400L, moreAudio = true, opening = false))
        assertEquals(1500L, readAloudPrefetchGraceMs(192_000L, 2f, 30_000L, moreAudio = true, opening = true))
    }

    @Test
    fun `push ahead skips grace immediately when next chunk is already downloaded`() {
        assertEquals(0L, readAloudPrefetchGraceMs(96_000L, 2f, 900L, moreAudio = true, opening = true, pushAhead = true, nextChunkBuffered = true))
    }

    @Test
    fun `push ahead starts immediately at 1x and 2x when fast opening packet covers head start`() {
        assertEquals(0L, readAloudPrefetchGraceMs(168_000L, 2f, 900L, moreAudio = true, opening = true, pushAhead = true, nextChunkBuffered = false))
        assertEquals(0L, readAloudPrefetchGraceMs(96_000L, 1f, 900L, moreAudio = true, opening = true, pushAhead = true, nextChunkBuffered = false))
    }

    @Test
    fun `push ahead bounds remaining shortfall on slow 2x startup`() {
        assertEquals(500L, readAloudPrefetchGraceMs(96_000L, 2f, 1_200L, moreAudio = true, opening = true, pushAhead = true, nextChunkBuffered = false))
        assertEquals(750L, readAloudPrefetchGraceMs(72_000L, 2f, 5_000L, moreAudio = true, opening = true, pushAhead = true, nextChunkBuffered = false))
    }

    @Test
    fun `short complete audio bypasses read ahead`() {
        assertEquals(0L, readAloudPrefetchGraceMs(24_000L, 2f, 7000L, moreAudio = false, opening = true))
    }
}
