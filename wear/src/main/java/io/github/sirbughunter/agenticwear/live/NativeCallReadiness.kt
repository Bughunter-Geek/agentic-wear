package io.github.sirbughunter.agenticwear.live

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** A retry checks capability only; it never creates, prepares, or restarts a native call. */
internal suspend fun <T> awaitNativeCallReadiness(
    initial: T,
    recentNativeCall: Boolean,
    isNativeDot: (T) -> Boolean,
    isReady: (T) -> Boolean,
    refresh: suspend () -> T,
    waiting: () -> Unit,
    timeoutMs: Long = if (recentNativeCall) 12_000 else 8_000,
): T {
    // Failed startup never sets the successful-call cooldown. It still needs a
    // fresh bounded check while the native client restores its idle controls.
    if (!isNativeDot(initial) || isReady(initial)) return initial
    var latest = initial
    waiting()
    withTimeoutOrNull(timeoutMs) {
        while (isNativeDot(latest) && !isReady(latest)) {
            delay(1500)
            latest = refresh()
        }
    }
    return latest
}

internal fun nativeDotUnavailableMessage(reason: String): String = when (reason) {
    "previous-call-closing" -> "Your Dot is still closing the previous call. No new call was started."
    "browser-peer-present" -> "Chrome has not released a voice connection. Bring your Dot tab to the foreground and try again once any call has ended."
    "selection-mismatch" -> "The selected Dot page could not be verified. Open it in Chrome and try again."
    "receiver-disconnected", "controller-retired", "hook-unavailable" -> "The Chrome voice receiver is disconnected. Reconnect Agentic Wear Cloud Receiver and try again."
    "page-unobserved", "stale-observation" -> "The selected Dot’s page has not reported its voice state. Open the selected page in Chrome and try again."
    "start-control-unavailable" -> "The selected Dot’s call control is not ready in Chrome. No call was started."
    else -> "The selected Dot has not confirmed it is ready for a call. No call was started."
}

internal fun recentlyEndedNativeCall(endedAtMs: Long?, nowMs: Long): Boolean =
    endedAtMs != null && endedAtMs >= 0 && nowMs >= endedAtMs && nowMs - endedAtMs < 120_000
