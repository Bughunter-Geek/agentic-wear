package io.github.sirbughunter.agenticwear.live

internal enum class LiveAudioFocusSignal { GAIN, TRANSIENT_LOSS, DUCK, PERMANENT_LOSS, UNKNOWN }
internal enum class LiveAudioFocusAction { NONE, DUCK, SUSPEND, RESUME, END }
internal const val AUDIO_FOCUS_PAUSE_LIMIT_MS = 60_000L

/** Temporary interruptions preserve the peer and the user's independent mute choice. */
internal class LiveAudioFocusPolicy {
    @Volatile var suspended = false
        private set
    @Volatile var ducked = false
        private set
    private var suspendedAt: Long? = null
    private var closed = false

    @Synchronized fun change(signal: LiveAudioFocusSignal, now: Long = 0L): LiveAudioFocusAction {
        if (closed) return LiveAudioFocusAction.NONE
        return when (signal) {
            LiveAudioFocusSignal.TRANSIENT_LOSS -> {
                if (suspended) LiveAudioFocusAction.NONE else {
                    suspended = true
                    ducked = false
                    suspendedAt = now
                    LiveAudioFocusAction.SUSPEND
                }
            }
            LiveAudioFocusSignal.DUCK -> {
                if (suspended || ducked) LiveAudioFocusAction.NONE else {
                    ducked = true
                    LiveAudioFocusAction.DUCK
                }
            }
            LiveAudioFocusSignal.GAIN -> {
                if (!suspended && !ducked) LiveAudioFocusAction.NONE else {
                    suspended = false
                    ducked = false
                    suspendedAt = null
                    LiveAudioFocusAction.RESUME
                }
            }
            LiveAudioFocusSignal.PERMANENT_LOSS -> {
                closed = true
                LiveAudioFocusAction.END
            }
            LiveAudioFocusSignal.UNKNOWN -> LiveAudioFocusAction.NONE
        }
    }

    fun effectiveMute(userMuted: Boolean) = suspended || userMuted
    @Synchronized fun suspensionExpired(now: Long): Boolean = !closed && suspended &&
        suspendedAt?.let { now - it >= AUDIO_FOCUS_PAUSE_LIMIT_MS } == true
    @Synchronized fun close() { closed = true }
}
