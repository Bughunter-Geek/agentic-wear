package io.github.sirbughunter.agenticwear.voice

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Eight seconds of route recovery must leave time for retry, synthesis and first PCM. */
internal suspend fun <T> awaitReadAloudStartup(waiting: () -> Unit, fetch: suspend () -> T): T =
    withTimeout(15_000L) {
        coroutineScope {
            val notice = launch { delay(3_000L); waiting() }
            try { fetch() } finally { notice.cancel() }
        }
    }
