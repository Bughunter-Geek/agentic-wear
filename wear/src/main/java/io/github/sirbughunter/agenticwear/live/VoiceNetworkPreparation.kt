package io.github.sirbughunter.agenticwear.live

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select

/** The radio request runs while the Bluetooth Dot catalog is checked. */
internal suspend fun <T : Any> awaitVoiceNetworkPreparation(
    available: Deferred<T>,
    timeoutMs: Long,
    bluetoothDefaultRoute: Deferred<Boolean>?,
    now: () -> Long,
): T? {
    currentCoroutineContext().ensureActive()
    val requestedAt = now()
    // A slow/lost capability reply must not hold a direct network that is ready.
    // Catalog permission is required only to fall back to Bluetooth.
    if (available.isCompleted) return available.await()
    if (bluetoothDefaultRoute == null) return withTimeoutOrNull(timeoutMs) { available.await() }
    val readiness = withTimeoutOrNull(timeoutMs) {
        select<Pair<T?, Boolean>> {
            available.onAwait { it to false }
            bluetoothDefaultRoute.onAwait { null to it }
        }
    } ?: return null
    currentCoroutineContext().ensureActive()
    readiness.first?.let { return it }
    val nativeBluetooth = readiness.second
    if (available.isCompleted) return available.await()
    val deadline = if (nativeBluetooth) minOf(timeoutMs, 1_000) else timeoutMs
    val elapsed = (now() - requestedAt).coerceAtLeast(0)
    return withTimeoutOrNull((deadline - elapsed).coerceAtLeast(0)) { available.await() }
}
