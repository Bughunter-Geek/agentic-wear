package io.github.sirbughunter.agenticwear.ui

/** A completed newer refresh or connected call retires older refresh callbacks. */
internal class RelayRefreshRecovery {
    private var generation = 0L

    @Synchronized fun begin(): Long = ++generation

    @Synchronized fun complete(attempt: Long, apply: () -> Unit) {
        if (attempt == generation) apply()
    }

    @Synchronized fun connected(apply: () -> Unit) {
        ++generation
        apply()
    }
}

/** Only retire the generic connectivity notice, never a draft/submission error. */
internal fun isRelayRequestFailure(message: String?): Boolean = message == "Relay request failed"
