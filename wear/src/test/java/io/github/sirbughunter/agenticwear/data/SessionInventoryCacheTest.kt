package io.github.sirbughunter.agenticwear.data

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class SessionInventoryCacheTest {
    private val old = """[{"id":"first","title":"Original"}]"""
    private val renamed = """[{"id":"first","title":"Renamed"}]"""

    @Test fun unrelatedReadsReuseTheDecodedRevisionAndUpdatesAreVisibleImmediately() {
        val cache = StoredJsonCache(PayloadCodec::sessionsFromJson)
        val first = cache.read(old)
        assertEquals("Original", first.single().title)
        assertSame(first, cache.read(String(old.toCharArray())))
        val changed = cache.read(renamed)
        assertEquals("Renamed", changed.single().title)
        assertSame(changed, cache.read(renamed))
        assertTrue(cache.read("invalid").isEmpty())
        assertEquals(first, cache.read(old))
        assertTrue(cache.read("[]").isEmpty())
    }

    @Test fun concurrentReadersAlwaysSeeTheirOwnPersistedRevision() {
        val cache = StoredJsonCache(PayloadCodec::sessionsFromJson)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val revisions = List(48) { if (it % 2 == 0) old else renamed }
            val pending = pool.invokeAll(revisions.map { raw -> Callable { cache.read(raw) } })
            pending.zip(revisions).forEach { (result, raw) ->
                assertEquals(PayloadCodec.sessionsFromJson(raw), result.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
