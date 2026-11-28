package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestChatJumpTest {
    @Test
    fun trailingAnchorSpacerAloneCountsAsZeroHiddenRows() {
        val distance = chatEndDistance(
            totalItemsCount = 81,
            lastVisibleIndex = 79,
            lastVisibleOffset = 250,
            lastVisibleSize = 200,
            viewportEndOffset = 400,
            afterContentPadding = 0,
            visiblePositiveSizesSum = 600f,
            visiblePositiveCount = 3,
            hasTrailingAnchor = true,
        )
        assertEquals(0, distance.hiddenRows)
        assertEquals(50f, distance.pixels, 0.01f)
        assertFalse(distance.isFar(400f))
    }

    @Test
    fun farHistoryDetectsUnlaidOutRows() {
        val distance = chatEndDistance(
            totalItemsCount = 81,
            lastVisibleIndex = 9,
            lastVisibleOffset = 320,
            lastVisibleSize = 100,
            viewportEndOffset = 400,
            afterContentPadding = 0,
            visiblePositiveSizesSum = 500f,
            visiblePositiveCount = 5,
            hasTrailingAnchor = true,
        )
        assertEquals(70, distance.hiddenRows)
        assertTrue(distance.isFar(400f))
    }

    @Test
    fun hiddenCountWithoutTrailingAnchorCountsEveryTrailingRow() {
        val distance = chatEndDistance(
            totalItemsCount = 10,
            lastVisibleIndex = 8,
            lastVisibleOffset = 350,
            lastVisibleSize = 100,
            viewportEndOffset = 400,
            afterContentPadding = 0,
            visiblePositiveSizesSum = 400f,
            visiblePositiveCount = 4,
            hasTrailingAnchor = false,
        )
        assertEquals(1, distance.hiddenRows)
        assertEquals(150f, distance.pixels, 0.01f)
    }

    @Test
    fun departEaseAcceleratesSmoothlyFromRest() {
        val t0 = AwJumpDepartEase.transform(0f)
        val t25 = AwJumpDepartEase.transform(0.25f)
        val t50 = AwJumpDepartEase.transform(0.50f)
        val t75 = AwJumpDepartEase.transform(0.75f)
        val t100 = AwJumpDepartEase.transform(1f)
        assertEquals(0f, t0, 0.0001f)
        assertEquals(1f, t100, 0.0001f)
        assertTrue(t0 < t25 && t25 < t50 && t50 < t75 && t75 < t100)
        assertTrue(t50 < 0.5f)
    }

    @Test
    fun watchImageCacheKeySeparatesThreadImageAndResolution() {
        val thumbA = watchImageCacheKey("thread-1", "img-1", thumbnail = true)
        val fullA = watchImageCacheKey("thread-1", "img-1", thumbnail = false)
        val thumbB = watchImageCacheKey("thread-1", "img-2", thumbnail = true)
        val thumbOtherThread = watchImageCacheKey("thread-2", "img-1", thumbnail = true)
        assertEquals(thumbA, watchImageCacheKey("thread-1", "img-1", thumbnail = true))
        assertNotEquals(thumbA, fullA)
        assertNotEquals(thumbA, thumbB)
        assertNotEquals(thumbA, thumbOtherThread)
    }
}
