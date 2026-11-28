package io.github.sirbughunter.agenticwear.ui

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The foreground indicator has its own deadline; late inventory replies remain useful. */
internal suspend fun <T> withRefreshIndicator(stop: () -> Unit, load: suspend () -> T): T = coroutineScope {
    val deadline = launch { delay(20_000); stop() }
    try { load() } finally { deadline.cancel(); stop() }
}
