package io.github.sirbughunter.agenticwear

/** After a touch, or new text in the open chat, the screen stays on this long. */
internal const val CHAT_READING_WINDOW_MS = 60_000L

/** While the agent works, the open chat stays awake at most this long after your last touch. */
internal const val CHAT_WAITING_LIMIT_MS = 10L * 60_000L

/**
 * When the open chat (or your draft) keeps the screen on: while you read and while you wait for the agent. Every touch
 * restarts the reading minute, and so does new text in the chat; while the agent works the screen stays on until it
 * is done, but never longer than [CHAT_WAITING_LIMIT_MS] after your last touch. A lowered wrist releases it at once
 * (handled by the caller), and every other screen keeps the system timeout.
 */
internal class ChatReadingWindow {
    private var activeChatId: String? = null
    private var deadlineMillis = 0L
    private var lastTouchMillis = 0L

    fun update(chatId: String?, foreground: Boolean, nowMillis: Long) {
        val nextChatId = chatId.takeIf { foreground }
        if (nextChatId == activeChatId) return
        activeChatId = nextChatId
        lastTouchMillis = nowMillis
        deadlineMillis = if (nextChatId != null) nowMillis + CHAT_READING_WINDOW_MS else 0L
    }

    fun onInteraction(nowMillis: Long) {
        if (activeChatId == null) return
        lastTouchMillis = nowMillis
        deadlineMillis = nowMillis + CHAT_READING_WINDOW_MS
    }

    /** New text arrived in the open chat: there is something new to read. Bounded by the waiting limit. */
    fun onNewContent(nowMillis: Long) {
        if (activeChatId == null) return
        deadlineMillis = maxOf(deadlineMillis, minOf(nowMillis + CHAT_READING_WINDOW_MS, lastTouchMillis + CHAT_WAITING_LIMIT_MS))
    }

    /** [working]: the agent of the open chat is still at work, so you are waiting for it. */
    fun remainingMillis(nowMillis: Long, working: Boolean = false): Long {
        if (activeChatId == null) return 0L
        val reading = deadlineMillis - nowMillis
        val waiting = if (working) lastTouchMillis + CHAT_WAITING_LIMIT_MS - nowMillis else 0L
        return maxOf(reading, waiting, 0L)
    }
}
