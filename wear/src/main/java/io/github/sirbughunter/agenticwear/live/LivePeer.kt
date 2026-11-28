package io.github.sirbughunter.agenticwear.live

import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

interface LivePeer {
    suspend fun offer(): String
    suspend fun answer(sdp: String)
    fun mute(muted: Boolean)
    fun suspendAudio(suspended: Boolean) = Unit
    fun duckAudio(ducked: Boolean) = Unit
    /** App-selected remote playback gain, relative to the system output level. Never amplifies. */
    fun playbackGain(gain: Float) = Unit
    fun levels(callback: (Float, Float) -> Unit)
    fun close()
}

/** Finite playback gain in 0..1. A non-finite value falls back to unity, never to amplification. */
internal fun clampPlaybackGain(gain: Float): Float = if (gain.isFinite()) gain.coerceIn(0f, 1f) else 1f

/** Absolute position on the drawn track; stale service values never enter drag arithmetic. */
internal fun playbackGainAtPosition(x: Float, trackWidth: Float): Float =
    clampPlaybackGain(x / trackWidth.coerceAtLeast(1f))

/** Moves the gain by whole tenths (the minus/plus controls and crown), staying within 0..1. */
internal fun stepPlaybackGain(gain: Float, steps: Int): Float =
    ((clampPlaybackGain(gain) * 10f).roundToInt() + steps).coerceIn(0, 10) / 10f

/** Remote track volume: suspension silences playback; otherwise the user's gain is scaled by maxVolume and duck level. */
internal fun remotePlaybackVolume(suspended: Boolean, ducked: Boolean, gain: Float, maxVolume: Double = 1.0): Double = when {
    suspended -> 0.0
    else -> clampPlaybackGain(gain) * maxVolume.coerceIn(0.0, 4.0) * (if (ducked) 0.2 else 1.0)
}

/**
 * What a closed event channel means. A remote end closes the channel in order while the
 * media path is still connected, which is how an agent hangs up: that is a normal end of call.
 * Without an established call, or with the transport already lost, it stays a failure.
 */
internal fun channelCloseStatus(peerState: String, channelOpened: Boolean): String =
    if (channelOpened && peerState == "connected") "ended" else "failed"

/** The server's explicit close event; only an established call can end normally. */
internal fun sessionClosedStatus(reason: String?, established: Boolean): String {
    val value = reason.orEmpty().lowercase(java.util.Locale.ROOT)
    return if (established && listOf("error", "fail", "timeout").none { it in value }) "ended" else "failed"
}

/** ICE gathering completed with no candidate at all; a fresh peer has been seen to succeed. */
class NoVoiceCandidateException : IllegalStateException(
    "No voice network candidate was found. Check the watch connection and retry this task.")

/**
 * Creates the offer, retrying with a fresh peer only when gathering found no candidate.
 * Any other failure or cancellation closes the peer and propagates unchanged.
 */
internal suspend fun offerWithFreshPeers(
    create: () -> LivePeer,
    offer: suspend (LivePeer) -> String,
    retrying: suspend (attempt: Int) -> Unit = {},
    attempts: Int = 3,
    wait: suspend (Long) -> Unit = { delay(it) },
): Pair<LivePeer, String> {
    var attempt = 1
    while (true) {
        val peer = create()
        try {
            return peer to offer(peer)
        } catch (error: NoVoiceCandidateException) {
            runCatching { peer.close() }
            if (attempt >= attempts) throw error
            retrying(attempt)
            wait(150L * attempt)
            attempt++
        } catch (error: Throwable) {
            runCatching { peer.close() }
            throw error
        }
    }
}

/** Mute can be chosen while capability negotiation is still creating the peer. */
internal suspend fun LivePeer.offerWithMuteState(muted: Boolean): String {
    mute(muted)
    return offer()
}

/** A local offer failure must not wait behind a stalled capability HTTP request. */
internal suspend fun <T> awaitLiveStartupInputs(
    offer: Deferred<Result<String>>,
    capability: suspend () -> T,
): Pair<T, String> = try {
    coroutineScope {
        val readyOffer = async { offer.await().getOrThrow() }
        val readyCapability = async { capability() }
        readyCapability.await() to readyOffer.await()
    }
} finally { if (!offer.isCompleted) offer.cancel() }
