package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackDraftTest {
    @Test
    fun leavingAsksOnlyWhenSomethingWouldBeLost() {
        assertFalse(hasUnsentFeedback("", hasAttachment = false))
        assertFalse(hasUnsentFeedback("   \n", hasAttachment = false))
        assertTrue(hasUnsentFeedback("The chat list froze", hasAttachment = false))
        assertTrue(hasUnsentFeedback("", hasAttachment = true))
    }

    @Test
    fun captureRecordSurvivesARestartExactly() {
        val record = FeedbackDraftCaptureRecord(WatchCaptureKind.VIDEO, "capture-1b2c3d4e-0000-4000-8000-000000000001.mp4",
            "video/mp4", 812_345, 384, 384, 12_400, privacyMasked = true, screenLabel = "Chat")
        assertEquals(record, FeedbackDraftCaptureRecord.fromJson(record.toJson()))
        val noScreen = record.copy(kind = WatchCaptureKind.IMAGE, fileName = "capture-a.png", mimeType = "image/png", screenLabel = null)
        assertEquals(noScreen, FeedbackDraftCaptureRecord.fromJson(noScreen.toJson()))
    }

    @Test
    fun damagedOrForeignRecordsAreDroppedNotHalfRestored() {
        assertNull(FeedbackDraftCaptureRecord.fromJson(null))
        assertNull(FeedbackDraftCaptureRecord.fromJson("not json"))
        val valid = FeedbackDraftCaptureRecord(WatchCaptureKind.IMAGE, "capture-a.png", "image/png", 10, 1, 1, 0, false, null).toJson()
        assertNull(FeedbackDraftCaptureRecord.fromJson(valid.replace("capture-a.png", "../../shared_prefs/x.png")))
        assertNull(FeedbackDraftCaptureRecord.fromJson(valid.replace("\"IMAGE\"", "\"AUDIO\"")))
        assertNull(FeedbackDraftCaptureRecord.fromJson(valid.replace("\"bytes\":10", "\"bytes\":\"ten\"")))
    }
}
