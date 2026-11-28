package io.github.sirbughunter.agenticwear.live

import java.security.MessageDigest

internal enum class VoiceTraceStage {
    BEGIN, MEDIA_STARTED, CAPABILITY_SEND, CAPABILITY_POSTED, CAPABILITY_RECEIVED, OFFER_BEGIN,
    ICE_GATHERING, ICE_CANDIDATE, CANDIDATE_ERROR, OFFER_READY, OFFER_NO_CANDIDATE,
    START_SEND, START_POSTED, ANSWER_RECEIVED, ANSWER_APPLIED, ANSWER_FAILED,
    ICE_STATE, PEER_STATE, CHANNEL_STATE, POLL_FAILED, STARTUP_FAILED, STARTUP_TIMEOUT, END,
    NETWORK_REQUEST, NETWORK_READY, OFFER_RETRY, ANSWER_DUPLICATE,
    PEER_CREATED, DEFAULT_ROUTE_OFFER,
    TONE_START, TONE_STOP, TONE_FAILED, TONE_VOLUME,
    AUDIO_FOCUS, VOICE_INPUT_DIAG, VOICE_OUTPUT_DIAG, VOICE_DIAG_ENABLED,
}

/** Two coarse RTP activity buckets only; zero may also mean stats unavailable. */
internal fun voiceDiagnosticBuckets(input: Float, output: Float): Int {
    fun bucket(value: Float): Int = if (!value.isFinite() || value <= 0f) 0 else (value.coerceAtMost(1f) * 8f).toInt().coerceAtLeast(1)
    return bucket(input) * 16 + bucket(output)
}

/** Call-local observation only. Existing UI speech state is not proof of audible playback. */
internal data class VoiceAudioDiagnostic(val stage: VoiceTraceStage, val state: String? = null, val count: Int = 0)

internal class VoiceAudioDiagnostics {
    private var enabled = false
    private var inputs = 0
    private var outputs = 0
    private var outputActive = false
    fun configure(companion: Boolean, nativeCloud: Boolean): VoiceAudioDiagnostic? {
        if (enabled || (!companion && !nativeCloud)) return null
        enabled = true
        return VoiceAudioDiagnostic(VoiceTraceStage.VOICE_DIAG_ENABLED, count = (if (companion) 1 else 0) + (if (nativeCloud) 2 else 0))
    }
    fun wouldObserve(status: String): Boolean {
        if (!enabled) return false
        if (status == "listening") return inputs < 12
        val next = when (status) { "speaking" -> true; "ready" -> false; else -> return false }
        return next != outputActive && outputs < 12
    }
    fun observe(status: String, speaking: Boolean, input: Float, output: Float): VoiceAudioDiagnostic? {
        if (!enabled) return null
        val buckets = voiceDiagnosticBuckets(input, output)
        if (status == "listening" && inputs < 12) {
            inputs++
            return VoiceAudioDiagnostic(VoiceTraceStage.VOICE_INPUT_DIAG, if (speaking) "OVERLAP" else "OTHER", buckets)
        }
        val next = when (status) { "speaking" -> true; "ready" -> false; else -> return null }
        if (next == outputActive) return null
        outputActive = next
        if (outputs >= 12) return null
        outputs++
        return VoiceAudioDiagnostic(VoiceTraceStage.VOICE_OUTPUT_DIAG, if (next) "STARTED" else "STOPPED", buckets)
    }
}

/** Metadata only: no message, SDP, URL, address, caption or audio input is accepted. */
internal class VoiceTraceWindow(private val now: () -> Long, callId: String, threadId: String) {
    private val started = now()
    private val call = fingerprint(callId)
    private val thread = fingerprint(threadId)
    private val recorded = ArrayList<Map<String, Any>>()
    /** The bounded, metadata-only events of this call, for the bridge trace. */
    @Synchronized fun events(): List<Map<String, Any>> = recorded.toList()
    @Synchronized fun event(stage: VoiceTraceStage, state: String? = null, count: Int? = null, durationMs: Long? = null, atEpochMs: Long? = null): Map<String, Any>? {
        val elapsed = now() - started
        if (elapsed !in 0..7_200_000) return null
        // Retain the latest lifecycle evidence through the existing two-hour call limit.
        // A long call or repeated failures must not crowd out its final cause.
        if (recorded.size == 80) recorded.removeAt(0)
        return buildMap {
            put("stage", stage.name); put("elapsedMs", elapsed); put("callHash", call); put("threadHash", thread)
            state?.takeIf { it in STATES }?.let { put("state", it) }
            count?.let { put("count", it.coerceIn(0, 65_536)) }
            durationMs?.takeIf { it in 0..7_200_000 }?.let { put("durationMs", it) }
            atEpochMs?.takeIf { it in 0..9_007_199_254_740_991L }?.let { put("atEpochMs", it) }
        }.also(recorded::add)
    }
    companion object {
        private val STATES = setOf("NEW", "GATHERING", "COMPLETE", "CHECKING", "CONNECTED", "COMPLETED",
            "CONNECTING", "DISCONNECTED", "FAILED", "CLOSED", "OPEN", "CLOSING", "SESSION_CLOSED_CLIENT", "SESSION_CLOSED_OTHER", "TIMEOUT", "IO", "LINKAGE", "OTHER",
            "USER", "MEDIA_FAILED", "MEDIA_DISCONNECTED", "HEARTBEAT_LOST", "SIGNALING_LOST", "REMOTE_CLOSED", "LIMIT",
            "OVERLAP", "STARTED", "STOPPED", "GAIN", "TRANSIENT_LOSS", "DUCK", "PERMANENT_LOSS", "UNKNOWN", "AUDIO_FOCUS_LOSS", "AUDIO_FOCUS_TIMEOUT", "SIGNALING_ERROR", "TASK_REMOVED") +
            listOf("WIFI", "CELLULAR", "BLUETOOTH", "ETHERNET", "OTHER_NET", "NONE")
                .flatMap { listOf(it, "${it}_TIMEOUT", "${it}_UNREQUESTED") }
        private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    }
}
