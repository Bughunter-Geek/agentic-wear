package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShimmerSweepTest {
    @Test
    fun `shimmerSweepPosition skips both 0_8s rest intervals across the 3_2s cycle`() {
        assertNull(shimmerSweepPosition(0.0f))
        assertNull(shimmerSweepPosition(0.79f))
        val mid = shimmerSweepPosition(1.6f)
        requireNotNull(mid)
        assertEquals(0.5f, mid, 0.001f)
        assertNull(shimmerSweepPosition(2.41f))
        assertNull(shimmerSweepPosition(3.19f))
        assertNull(shimmerSweepPosition(-0.2f))
    }

    @Test
    fun `shimmerSweepPosition yields expected active frames in the open sweep window at 30 Hz and 60 Hz`() {
        for (hz in listOf(30, 60)) {
            val totalFrames = (3.2f * hz).toInt()
            val activeFrames = (0 until totalFrames).count { frame ->
                shimmerSweepPosition(frame.toFloat() / hz.toFloat()) != null
            }
            assertEquals(if (hz == 30) 47 else 95, activeFrames)
        }
    }
}
