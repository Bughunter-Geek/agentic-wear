package io.github.sirbughunter.agenticwear.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS

/** A row wakes only when its displayed age changes; collection restarts immediately on resume. */
internal fun sessionRecencyClock(opened: Long?, activity: Long, clock: () -> Long = System::currentTimeMillis) = flow {
    while (true) {
        val now = clock()
        emit(now)
        val wait = nextSessionRecencyChange(opened, activity, now) ?: break
        delay(wait)
    }
}

internal fun nextSessionRecencyChange(opened: Long?, activity: Long, now: Long): Long? {
    val timestamp = opened?.takeIf { it in 1..now } ?: activity.takeIf { it in 1..now }
    val ageDelay = timestamp?.let {
        val age = now - it
        val unit = when {
            age < HOUR_MS -> MINUTE_MS
            age < DAY_MS -> HOUR_MS
            else -> DAY_MS
        }
        unit - age % unit
    }
    // Future timestamps remain unknown until valid. A wall-clock correction is also
    // picked up when the lifecycle resumes or the containing list receives a frame.
    val futureDelay = listOfNotNull(opened, activity).filter { it > now }
        .minOfOrNull { it - now }
    return listOfNotNull(ageDelay, futureDelay).minOrNull()
}

/** Re-evaluates the rolling Priority/Past windows while the list is visible. */
internal fun sessionListClock(clock: () -> Long = System::currentTimeMillis) = flow {
    while (true) {
        emit(clock())
        delay(MINUTE_MS)
    }
}
