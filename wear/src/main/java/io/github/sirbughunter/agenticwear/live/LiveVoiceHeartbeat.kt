package io.github.sirbughunter.agenticwear.live

import io.github.sirbughunter.agenticwear.data.RelayException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long the control link (relay and bridge) may stay unreachable before the Watch ends the call itself.
 * The bridge keeps an ordinary call for 45 s after the last heartbeat, so the Watch gives up after 30 s. For a Dot call
 * whose media is still connected the bridge keeps the call for up to 90 s (its continuity grace), so the Watch keeps
 * retrying for 75 s: a short outage of the link to the Mac no longer ends a call whose audio never stopped.
 * The budget is read again on every check, so it falls back to 30 s as soon as the media drops.
 */
internal const val CONTROL_LOSS_BUDGET_MS = 30_000L
internal const val DOT_CONTINUITY_BUDGET_MS = 75_000L
internal fun liveControlLossBudgetMs(dotCall: Boolean, mediaReady: Boolean): Long =
    if (dotCall && mediaReady) DOT_CONTINUITY_BUDGET_MS else CONTROL_LOSS_BUDGET_MS

/** Brief transport failures must not end otherwise healthy media on the first miss.
 * Keep the existing 10s cadence and retry until [budgetMs] has passed without a success (see [liveControlLossBudgetMs]).
 * This owns signaling retries only; it never creates media or changes a network.
 */
internal suspend fun maintainLiveHeartbeat(
    now: () -> Long,
    wait: suspend (Long) -> Unit,
    stillCurrent: () -> Boolean,
    send: suspend () -> Unit,
    lost: suspend () -> Unit,
    budgetMs: () -> Long = { CONTROL_LOSS_BUDGET_MS },
) {
    var lastSuccess = now()
    var interval = 10_000L
    while (stillCurrent()) {
        wait(interval)
        if (!stillCurrent()) return
        if (now() - lastSuccess >= budgetMs()) { lost(); return }
        try {
            send()
            lastSuccess = now()
            interval = 10_000L
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val transient = error is IOException || error is RelayException &&
                (error.status in setOf(408, 429) || error.status in 500..599)
            if (!transient || now() - lastSuccess >= budgetMs()) { lost(); return }
            interval = 2_000L
        }
    }
}

/** The first successful connection settles startup, even during a later reconnect. */
internal fun liveStartupBudgetMs(nativeDot: Boolean): Long = if (nativeDot) 45_000L else 30_000L
internal suspend fun awaitLiveMediaStart(firstConnection: Deferred<Unit>, timeoutMs: Long = 30_000L): Boolean =
    withTimeoutOrNull(timeoutMs) { firstConnection.await(); true } ?: false
