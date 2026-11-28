package io.github.sirbughunter.agenticwear.ui

import kotlinx.coroutines.Job

/** A completed read may request streaming on an IO thread after the activity has stopped. */
internal class VisibleChatPolling(
    private val selectedChat: () -> String?,
    private val launchPoller: (String, Boolean) -> Job,
) {
    private var visible = false
    private var requested: String? = null
    private var job: Job? = null

    @Synchronized fun foreground() {
        if (visible) return
        visible = true
        refresh()
    }

    @Synchronized fun background() {
        visible = false
        job?.cancel()
        job = null
    }

    @Synchronized fun request(threadId: String, immediate: Boolean) {
        if (threadId != selectedChat()) return
        if (!immediate && requested == threadId && job?.isActive == true) return
        requested = threadId
        if (visible) {
            job?.cancel()
            job = launchPoller(threadId, immediate)
        }
    }

    @Synchronized fun refresh() {
        requested?.let { request(it, immediate = true) }
    }

    @Synchronized fun stop() {
        requested = null
        job?.cancel()
        job = null
    }
}
