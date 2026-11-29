package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureStackTest {
    private fun to(thread: String?) = WatchCaptureDestination(thread, "Chat", false)

    @Test fun severalCapturesGoOnlyThroughAMacThatOffersItToChatsThatReadFiles() {
        assertEquals(4, captureAttachmentLimit(to("t3:abc"), "t3", 4))
        assertEquals(4, captureAttachmentLimit(to("codex-thread"), "codex", 4))
        // Mac only: saved together, nothing to refuse them.
        assertEquals(4, captureAttachmentLimit(to(null), null, 4))
        assertEquals(1, captureAttachmentLimit(to("t3:abc"), "t3", 1))
        assertEquals(1, captureAttachmentLimit(to("dot:11111111111111111111111111111111"), "dot", 4))
        assertEquals(1, captureAttachmentLimit(to("browser-chat"), "cloud", 4))
        assertEquals(1, captureAttachmentLimit(feedbackCaptureDestination(), null, 4))
        assertEquals(15, captureAttachmentLimit(to("t3:abc"), "t3", 15))
        assertEquals(15, captureAttachmentLimit(to("t3:abc"), "t3", 99))
    }
}
