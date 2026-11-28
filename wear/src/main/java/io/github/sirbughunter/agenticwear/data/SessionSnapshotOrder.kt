package io.github.sirbughunter.agenticwear.data

/** Only authenticated envelope/bridge clocks participate, not the Watch clock. */
internal fun sessionSnapshotTime(generatedAt: Long, envelopeSentAt: Long): Long =
    generatedAt.takeIf { it > 0L && it <= envelopeSentAt + 5_000L } ?: envelopeSentAt

internal fun shouldApplySessionSnapshot(current: Long, incoming: Long): Boolean = incoming >= current
