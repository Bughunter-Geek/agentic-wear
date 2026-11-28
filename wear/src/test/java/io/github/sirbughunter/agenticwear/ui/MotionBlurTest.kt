package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionBlurTest {
    @Test fun aStillOrGentlyGlidingListStaysSharp() {
        assertEquals(0f, shutterBlurRadius(0f))
        // Reading glides, streamed text and calm scrolling (up to ~18 px a frame, about 1,000 px/s) are never smeared.
        assertEquals(0f, shutterBlurRadius(10f))
        assertEquals(0f, shutterBlurRadius(-18f))
    }

    @Test fun theSmearFollowsAQuarterFrameShutterInEitherDirection() {
        // 60 px in one frame: a 15 px smear, sigma 15/√12 ≈ 4.3 px, platform radius ≈ 6.6 px.
        assertEquals(6.64f, shutterBlurRadius(60f), 0.05f)
        assertEquals(shutterBlurRadius(60f), shutterBlurRadius(-60f))
        assertTrue(shutterBlurRadius(40f) in 1.5f..shutterBlurRadius(60f))
    }

    @Test fun aHardFlingIsCappedLightly() {
        assertEquals(8f, shutterBlurRadius(5_000f))
    }

    @Test fun eachRadiusStepReusesOneEffect() {
        val blur = ScrollBlur()
        assertEquals(null, blur.effect())
        blur.radius.floatValue = 3.1f
        val first = blur.effect()
        blur.radius.floatValue = 2.9f
        assertTrue(first != null && first === blur.effect())
    }
}
