package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyMaskTest {
    @Test
    fun privacyMaskDefaultsOnForPublicAndOffForPrivate() {
        assertTrue(defaultWatchCapturePrivacyMask(isPublicTrack = true))
        assertFalse(defaultWatchCapturePrivacyMask(isPublicTrack = false))
    }

    @Test
    fun sampleGrowsAtTheStreamPaceWithoutUsingTheOriginalWords() {
        val first = captureSampleText("private")
        assertTrue(captureSampleText("private1234").startsWith(first))
        assertEquals(first, captureSampleText("SECRET!"))
        assertEquals(first + "\n" + first, captureSampleText("private\nSECRET!"))
        assertEquals(2000, captureSampleText("x".repeat(2000)).length)
    }
}
