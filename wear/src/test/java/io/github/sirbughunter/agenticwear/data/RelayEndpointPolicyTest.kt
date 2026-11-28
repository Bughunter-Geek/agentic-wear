package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.*
import org.junit.Test

class RelayEndpointPolicyTest {
    private val old = "https://agentic-wear-relay.cleanuxlabs.workers.dev"
    private val new = "https://private-relay.example.test"
    private val policy get() = RelayEndpointPolicy(old, new)

    @Test fun exactLegacyOriginMigratesAndIsIdempotent() {
        assertEquals(new, policy.existing(old))
        assertEquals(new, policy.existing(new))
    }

    @Test fun arbitraryOriginsAndNonExactLegacyUrlsStayUnchanged() {
        listOf("https://custom.example", "$old/", "$old/path", "$old:443", "$old?x=1",
            "$old#fragment", "https://user@agentic-wear-relay.cleanuxlabs.workers.dev",
            "http://agentic-wear-relay.cleanuxlabs.workers.dev", old.uppercase(),
            "$old.evil.example", " $old").forEach { assertEquals(it, policy.existing(it)) }
    }

    @Test fun switchlessPublicMappingIsDisabled() {
        listOf(RelayEndpointPolicy("", ""), RelayEndpointPolicy(old, ""),
            RelayEndpointPolicy("", new)).forEach { assertEquals(old, it.existing(old)) }
    }

    @Test fun migrationChangesOnlyUrlAndCommitsOnce() {
        val state = mutableMapOf("relay_url" to old, "pair_id" to "pair-123",
            "watch_credential" to "unchanged-encrypted-bytes", "bridge_public_key" to "pubkey",
            "protocol_version" to "3", "draft" to "preserved", "outbox" to "ciphertext")
        val before = state.toMap()
        val migration = RelayEndpointMigration(policy)
        var commits = 0
        repeat(2) {
            assertEquals(new, migration.read(state.getValue("relay_url")) {
                commits++; state["relay_url"] = it; true
            })
        }
        assertEquals(1, commits)
        assertEquals(before + ("relay_url" to new), state)
    }

    @Test fun customOriginDoesNotWriteAnything() {
        assertEquals("https://custom.example", RelayEndpointMigration(policy).read("https://custom.example") {
            fail("custom endpoint must not write"); false
        })
    }

    @Test fun failedCommitNeverReturnsOldOrNewAndRetriesEvenIfMemoryAlreadyChanged() {
        val migration = RelayEndpointMigration(policy)
        var memory = old
        repeat(2) {
            assertThrows(IllegalStateException::class.java) {
                migration.read(memory) { memory = it; false }
            }
        }
        var commits = 0
        assertEquals(new, migration.read(memory) { commits++; true })
        assertEquals(1, commits)
    }

    @Test fun thrownCommitAlsoRetriesBeforeReturning() {
        val migration = RelayEndpointMigration(policy)
        assertThrows(IllegalStateException::class.java) {
            migration.read(old) { throw IllegalStateException("disk unavailable") }
        }
        var commits = 0
        assertEquals(new, migration.read(new) { commits++; true })
        assertEquals(1, commits)
    }

    @Test fun replacementOrClearDiscardsPendingMigration() {
        val migration = RelayEndpointMigration(policy)
        assertThrows(IllegalStateException::class.java) { migration.read(old) { false } }
        migration.reset()
        assertEquals("https://custom.example", migration.read("https://custom.example") {
            fail("replacement must not inherit old migration"); false
        })
    }

    @Test fun processRestartAfterCommitReadsPersistedEndpointWithoutWriting() {
        var disk = old
        RelayEndpointMigration(policy).read(disk) { disk = it; true }
        assertEquals(new, RelayEndpointMigration(policy).read(disk) {
            fail("already persisted"); false
        })
    }

    @Test fun processRestartAfterFailedCommitRetriesLegacyDiskValue() {
        assertThrows(IllegalStateException::class.java) { RelayEndpointMigration(policy).read(old) { false } }
        var committed = false
        assertEquals(new, RelayEndpointMigration(policy).read(old) { committed = true; true })
        assertTrue(committed)
    }
}
