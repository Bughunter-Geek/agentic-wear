package io.github.sirbughunter.agenticwear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WristPoseDetectorTest {
    /** Feeds [z] every 200 ms for [millis] and returns the time of the first change, or -1. */
    private fun feed(detector: WristPoseDetector, z: Float, from: Long, millis: Long): Long {
        var t = from
        while (t < from + millis) {
            if (detector.onSample(z, t)) return t
            t += 200L
        }
        return -1L
    }

    @Test fun startsRaisedAndStaysRaisedWhileTheFaceIsUpOrTiltedTowardTheEyes() {
        val detector = WristPoseDetector()
        assertTrue(detector.raised)
        assertEquals(-1L, feed(detector, 9.0f, 0L, 5_000L))
        assertEquals(-1L, feed(detector, 5.0f, 5_000L, 5_000L))
        assertTrue(detector.raised)
    }

    @Test fun aSustainedLowReadingLowersItButAShortDipDoesNot() {
        val dip = WristPoseDetector()
        feed(dip, 9.0f, 0L, 1_000L)
        assertEquals(-1L, feed(dip, 0.5f, 1_000L, 600L))
        feed(dip, 9.0f, 1_600L, 2_000L)
        assertTrue(dip.raised)

        val held = WristPoseDetector()
        feed(held, 9.0f, 0L, 1_000L)
        val changedAt = feed(held, 0.5f, 1_000L, 3_000L)
        assertTrue(changedAt >= 2_000L)
        assertFalse(held.raised)
    }

    @Test fun aFaceDownWatchCountsAsLowered() {
        val detector = WristPoseDetector()
        assertTrue(feed(detector, -9.0f, 0L, 3_000L) > 0L)
        assertFalse(detector.raised)
    }

    @Test fun raisingAgainNeedsAClearlyTiltedFaceButOnlyABriefMoment() {
        val detector = WristPoseDetector()
        feed(detector, 0.0f, 0L, 3_000L)
        assertFalse(detector.raised)
        assertEquals(-1L, feed(detector, 3.0f, 3_000L, 2_000L))
        assertFalse(detector.raised)
        assertTrue(feed(detector, 6.0f, 5_000L, 2_000L) > 0L)
        assertTrue(detector.raised)
    }

    @Test fun resetReturnsToRaisedForTouchOrRestartedMonitoring() {
        val detector = WristPoseDetector()
        feed(detector, 0.0f, 0L, 3_000L)
        assertFalse(detector.raised)
        detector.reset()
        assertTrue(detector.raised)
        assertEquals(-1L, feed(detector, 6.0f, 3_000L, 1_000L))
    }
}
