package io.github.sirbughunter.agenticwear.data

import kotlinx.coroutines.delay

/** Wait through the durable 15-second receipt cooldown; never dispatch a prompt. */
internal suspend fun awaitSavedDeliveryCheckWindow(
    hasReceipt: () -> Boolean,
    claimCheck: () -> Boolean,
): Boolean {
    // Background rounds are bounded to 16 seconds. Keep the visible wait bounded
    // too, and cancellable, including when a clock adjustment delays a claim.
    repeat(40) {
        if (hasReceipt()) return false
        if (claimCheck()) return true
        delay(500L)
    }
    if (hasReceipt()) return false
    check(claimCheck()) {
        "Delivery checking is still busy. Your original message is preserved; no copy was sent."
    }
    return true
}
