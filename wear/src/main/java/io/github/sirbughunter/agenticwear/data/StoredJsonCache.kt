package io.github.sirbughunter.agenticwear.data

import java.util.concurrent.atomic.AtomicReference

/** Shares one decoded preference revision across readers, always checking the actual persisted JSON. */
internal class StoredJsonCache<T>(private val decode: (String) -> T) {
    private data class Entry<T>(val serialized: String, val value: T)
    private val latest = AtomicReference<Entry<T>?>()

    fun read(serialized: String): T {
        val previous = latest.get()
        if (previous != null && previous.serialized == serialized) return previous.value
        val value = decode(serialized)
        // A slower miss must not evict a revision another caller installed while it decoded.
        latest.compareAndSet(previous, Entry(serialized, value))
        return value
    }

    fun clear() { latest.set(null) }
}
