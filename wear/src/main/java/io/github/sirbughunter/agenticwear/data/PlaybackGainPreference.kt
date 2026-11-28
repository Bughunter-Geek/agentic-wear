package io.github.sirbughunter.agenticwear.data

/** User playback choice only; microphone, audio focus and system output are independent. */
internal class PlaybackGainPreference(
    private val read: () -> Float?,
    private val write: (Float) -> Unit,
) {
    var value: Float
        get() {
            val stored = read() ?: return 1f // Existing default only for an unset preference.
            return if (stored.isFinite()) stored.coerceIn(0f, 1f) else 0f
        }
        set(gain) {
            // A malformed control event must not turn a quiet call back up to full volume.
            if (gain.isFinite()) write(gain.coerceIn(0f, 1f))
        }
}
