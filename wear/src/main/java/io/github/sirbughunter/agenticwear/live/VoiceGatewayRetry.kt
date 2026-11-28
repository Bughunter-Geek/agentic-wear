package io.github.sirbughunter.agenticwear.live

import io.github.sirbughunter.agenticwear.data.RelayException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Transport recovery only for an explicit call's startup signaling. */
internal fun isVoiceStartupControl(kind: String): Boolean =
    kind == "live.capability" || kind == "live.start" || kind == "live.activate"

private val voiceGatewayBackoffsMs = longArrayOf(350L, 800L, 1_500L, 2_300L)
private const val VOICE_GATEWAY_DEADLINE_MS = 12_000L
private const val CAPABILITY_POST_STALL_MS = 4_000L

/**
 * The caller encrypts once and passes the same envelope to every attempt.
 * The bridge deduplicates the envelope messageId: an ambiguous HTTP response
 * cannot start another upstream call. Cancellation on hangup stops all retries.
 * HTTP 503 carrying a relay daily-limit signal is terminal, not transient.
 */
internal suspend fun <T> sendVoiceStartupGatewayRetry(
    kind: String,
    envelope: T,
    send: suspend (T) -> Unit,
    recover: suspend () -> Unit = {},
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    if (!isVoiceStartupControl(kind)) {
        send(envelope)
        return
    }
    withTimeout(VOICE_GATEWAY_DEADLINE_MS) {
        var retryIndex = 0
        var stallRecovered = false
        while (true) {
            try {
                // Capability is read-only. If its first POST stalls, cancel that
                // connection and try the same encrypted envelope after scoped
                // network recovery. Never hedge or repeat a call start here.
                if (kind == "live.capability" && !stallRecovered) {
                    val posted = withTimeoutOrNull(CAPABILITY_POST_STALL_MS) { send(envelope); true }
                    if (posted == null) {
                        stallRecovered = true
                        recover()
                        continue
                    }
                } else send(envelope)
                return@withTimeout
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RelayException) {
                val retryable = error.status in setOf(502, 503, 504) &&
                    !error.message.orEmpty().contains("relay_daily_limit", ignoreCase = true)
                val pause = if (retryable) voiceGatewayBackoffsMs.getOrNull(retryIndex) else null
                if (pause == null) throw error
                retryIndex++
                wait(pause)
            }
        }
    }
}

/** A matching capability reply or established current-call media beats a lost HTTP acknowledgement. */
internal suspend fun awaitVoiceStartupDelivery(acknowledgement: Deferred<*>?, send: suspend () -> Unit) {
    if (acknowledgement == null) { send(); return }
    if (acknowledgement.isCompleted) { acknowledgement.await(); return }
    supervisorScope {
        val post = async {
            try { send(); Result.success(Unit) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Result.failure<Unit>(error) }
        }
        try {
            // Prefer the exact authenticated reply if both finish together.
            select<Unit> {
                acknowledgement.onAwait { }
                post.onAwait { result -> result.getOrThrow() }
            }
        } finally { post.cancelAndJoin() }
    }
}
