package io.github.sirbughunter.agenticwear.model

import org.junit.Assert.*
import org.junit.Test

class QuotedMessageTest {
    private val stored = "[Assistant quote](t3-citation://v1/0372f655/9e3d640e/message%3Aprovider%3Amsg_011%253Athinking%253A1" +
        "?text=Watch+282+is+now+published%2C+which+should+clear+the+stuck+bubble+during+busy+chats.&start=0&end=82" +
        "&prefix=&suffix=+Six+Fluid+Speech+Pro+dictations&comment=It%27s+fixed+now%21)"

    @Test fun t3QuoteLinkBecomesQuoteAndComment() {
        assertEquals(listOf(UserMessagePart.Quote("Watch 282 is now published, which should clear the stuck bubble during busy chats.", "", "It's fixed now!",
            "message:provider:msg_011%3Athinking%3A1")), userMessageParts(stored))
        assertEquals("Quoting: Watch 282 is now published, which should clear the stuck bubble during busy chats.. It's fixed now!",
            userMessageSpokenText(stored))
    }

    @Test fun quoteFindsItsReplyAndItsWords() {
        // Same rule as the bridge's safeT3ItemId: ids with other characters become "t3:" + 32 hex of SHA-256.
        assertEquals("message:provider:abc", t3ItemIdOf("message:provider:abc"))
        val hashed = t3ItemIdOf("message:provider:msg_011%3Atext%3A0")
        assertTrue(hashed.startsWith("t3:") && hashed.length == 35)
        assertEquals(6..18, quoteRangeIn("Done. Build  282\nis out.", "Build 282 is"))
        assertNull(quoteRangeIn("Nothing here.", "Build 282"))
    }

    @Test fun textAroundQuotesAndPlainMessagesStayInOrder() {
        val parts = userMessageParts("Two things. $stored And one more.")
        assertEquals(3, parts.size)
        assertEquals(UserMessagePart.Text("Two things."), parts[0])
        assertTrue(parts[1] is UserMessagePart.Quote)
        assertEquals(UserMessagePart.Text("And one more."), parts[2])
        assertEquals(listOf(UserMessagePart.Text("Just a [normal link](https://example.com).")), userMessageParts("Just a [normal link](https://example.com)."))
    }
}
