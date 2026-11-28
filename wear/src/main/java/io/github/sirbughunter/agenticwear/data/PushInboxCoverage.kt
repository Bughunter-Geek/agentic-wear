package io.github.sirbughunter.agenticwear.data

import java.util.UUID

/** An empty authenticated GET covers pushes already received when it started. Always keep a durable trailing fetch. */
internal class PushInboxCoverage(val epoch: String = UUID.randomUUID().toString()) {
    private var issued = 0L
    private var enqueued = 0L
    private var started = 0L
    private var emptyThrough = 0L
    private var emptyPairing: Pairing? = null

    @Synchronized fun issue(): Long = ++issued
    @Synchronized fun committed(ticket: Long) { enqueued = maxOf(enqueued, ticket) }
    @Synchronized fun beforeFetch(): Long {
        // A later nonempty, failed or malformed read must never inherit an older empty result.
        emptyPairing = null
        return issued
    }
    @Synchronized fun empty(pairing: Pairing, through: Long) {
        emptyPairing = pairing
        emptyThrough = through
    }

    @Synchronized fun canSkipOnStart(workerEpoch: String?, ticket: Long, pairing: Pairing?): Boolean {
        if (workerEpoch != epoch || ticket <= 0) return false
        started = maxOf(started, ticket)
        return enqueued > started && ticket <= emptyThrough && pairing != null && pairing == emptyPairing
    }
}
