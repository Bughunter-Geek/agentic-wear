package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.BuildConfig
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class RelayEndpointPreferencesTest {
    private val old = "https://agentic-wear-relay.cleanuxlabs.workers.dev"
    private val target get() = RelayEndpointPolicy(BuildConfig.RELAY_MIGRATION_FROM, BuildConfig.RELAY_MIGRATION_TO).existing(old)

    @Test fun existingDefaultMigratesWithoutChangingDraftOutboxOrTesterSelection() {
        val storage = Preferences(mapOf("relay_url" to old, "draft" to "unsent", "outbox" to "ciphertext", "private_tests_enabled" to false))
        val before = storage.values.toMap()
        assertEquals(target, AppPreferences(storage.prefs).relayUrl)
        assertEquals(before + ("relay_url" to target), storage.values)
        assertEquals(if (target == old) 0 else 1, storage.commits)
    }

    @Test fun newInstallationUsesConfiguredDefaultWithoutPersistingMigration() {
        val storage = Preferences(emptyMap())
        assertEquals(BuildConfig.DEFAULT_RELAY_URL, AppPreferences(storage.prefs).relayUrl)
        assertEquals(0, storage.commits)
        assertTrue(storage.values.isEmpty())
    }

    @Test fun customOriginIsPreservedAcrossPreferenceInstances() {
        val storage = Preferences(mapOf("relay_url" to "https://custom.example"))
        repeat(2) { assertEquals("https://custom.example", AppPreferences(storage.prefs).relayUrl) }
        assertEquals(0, storage.commits)
    }

    @Test fun failedCommitIsRetriedAcrossPreferenceInstancesAndExplicitChangeWins() {
        if (target == old) return // Public build intentionally has no migration.
        val storage = Preferences(mapOf("relay_url" to old))
        storage.commitSucceeds = false
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { AppPreferences(storage.prefs).relayUrl }
        }
        storage.commitSucceeds = true
        assertEquals(target, AppPreferences(storage.prefs).relayUrl)
        assertEquals(3, storage.commits)
        AppPreferences(storage.prefs).relayUrl = "https://custom.example"
        assertEquals("https://custom.example", AppPreferences(storage.prefs).relayUrl)
    }

    /** Models Android's in-memory mutation even when disk commit fails. */
    private class Preferences(initial: Map<String, Any>) {
        val values = initial.toMutableMap()
        var commits = 0
        var commitSucceeds = true
        val prefs: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0]] ?: args[1]
                "contains" -> values.containsKey(args[0])
                "edit" -> editor()
                else -> error("Unexpected preference call ${method.name}")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, Any>()
            return Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString" -> { changes[args[0] as String] = args[1]; proxy }
                    "commit" -> { values.putAll(changes); commits++; commitSucceeds }
                    "apply" -> { values.putAll(changes); null }
                    else -> error("Unexpected editor call ${method.name}")
                }
            } as SharedPreferences.Editor
        }
    }
}
