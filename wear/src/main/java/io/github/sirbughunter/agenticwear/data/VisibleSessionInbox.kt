package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Session snapshots are quiet. Collect them while the list is visible, without
 * opening any chat or requesting the full host inventory on every tick. */
internal suspend fun pollVisibleSessionInbox(fetch: suspend () -> Unit) {
    var interval = 5_000L
    while (currentCoroutineContext().isActive) {
        delay(interval)
        try {
            fetch()
            interval = 5_000L
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            interval = (interval * 2).coerceAtMost(30_000L)
        }
    }
}
