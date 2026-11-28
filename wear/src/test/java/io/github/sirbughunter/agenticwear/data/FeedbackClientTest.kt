package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FeedbackClientTest {
    @Test
    fun validatesHttpsEndpointNoteAndAttachmentBounds() {
        assertTrue(validateFeedbackSubmission("", "Bug", null, null)!!.contains("isn't configured"))
        assertEquals(
            "Feedback endpoint must use HTTPS.",
            validateFeedbackSubmission("http://insecure.example.com", "Bug", null, null),
        )
        assertEquals(
            "Add a note or capture before posting.",
            validateFeedbackSubmission("https://feedback.example.com", "   ", null, null),
        )
        assertEquals(
            "Attached capture is too large (max 4 MB).",
            validateFeedbackSubmission("https://feedback.example.com", "Bug", MAX_FEEDBACK_ATTACHMENT_BYTES + 1, "image/png"),
        )
        assertEquals(
            "Unsupported capture format.",
            validateFeedbackSubmission("https://feedback.example.com", "Bug", 1024, "application/pdf"),
        )
        assertNull(validateFeedbackSubmission("https://feedback.example.com", "Button clipped", 1024, "image/png"))
        assertNull(validateFeedbackSubmission("https://feedback.example.com", "", 2048, "video/mp4"))
    }

    @Test
    fun buildsStrictAllowlistedMetadataJson() {
        val meta = WatchFeedbackMetadata(
            appVersion = "2.0 Alpha 1",
            buildCode = 335,
            releaseChannel = "Alpha",
            watchModel = "Google Pixel Watch 3",
            wearOsVersion = "16",
            sdkInt = 36,
            theme = "Graphite",
            amoled = true,
            textSize = "Default",
            screen = "Chat",
            privacyMasked = true,
        )
        val payload = buildFeedbackPayloadJson("  Button overlaps status dot  ", meta)
        assertEquals(1, payload.getInt("version"))
        assertEquals("watch", payload.getString("source"))
        assertEquals("Button overlaps status dot", payload.getString("note"))
        val m = payload.getJSONObject("metadata")
        assertEquals("Google Pixel Watch 3", m.getString("watchModel"))
        assertEquals(true, m.getBoolean("privacyMasked"))
        assertEquals(11, m.length())
    }

    @Test
    fun parsesSuccessAndErrorResponses() {
        val ok = parseFeedbackResponse(201, """{"ok":true,"issueNumber":42,"issueUrl":"https://github.com/Bughunter-Geek/agentic-wear/issues/42"}""")
        assertEquals(42, ok.issueNumber)
        assertEquals("https://github.com/Bughunter-Geek/agentic-wear/issues/42", ok.issueUrl)

        var err429: String? = null
        try {
            parseFeedbackResponse(429, """{"error":"Slow down"}""")
        } catch (e: IOException) {
            err429 = e.message
        }
        assertEquals("Slow down", err429)
    }
}
