package io.github.sirbughunter.agenticwear.voice

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class ReadAloudAacAndroidTest {
    private fun fixture(name: String) = InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }
    @Test fun independentPacketsPreserveExactLengthAndPulseAlignment() {
        val encoded = fixture("read-aloud-alignment.m4a")
        repeat(2) {
            val pcm = decodeReadAloudAac(encoded, 192000)
            assertEquals(192000, pcm.size)
            fun energy(start: Double, end: Double): Double {
                var sum = 0.0
                val first = (start * 24000).toInt(); val last = (end * 24000).toInt()
                for (i in first until last) {
                    val value = ((pcm[2*i+1].toInt() shl 8) or (pcm[2*i].toInt() and 255)).toShort().toDouble()
                    sum += value * value
                }
                return sum / (last - first)
            }
            // An untrimmed 2112-frame encoder delay shifts both pulses outside these windows.
            assertTrue(energy(.265, .295) > 1_000_000)
            assertTrue(energy(3.515, 3.545) > 1_000_000)
            assertTrue(energy(.05, .15) < 1000)
            assertTrue(energy(3.7, 3.9) < 1000)
        }
    }
    @Test fun speechLengthAndMalformedDeclaredLengthAreChecked() {
        val encoded = fixture("read-aloud-speech.m4a")
        assertEquals(54930, decodeReadAloudAac(encoded, 54930).size)
        try { decodeReadAloudAac(encoded, 54928); fail("Wrong PCM length accepted") } catch (_: IllegalArgumentException) {}
        try { decodeReadAloudAac(byteArrayOf(1, 2, 3), 100); fail("Malformed AAC accepted") } catch (_: Exception) {}
    }
}
