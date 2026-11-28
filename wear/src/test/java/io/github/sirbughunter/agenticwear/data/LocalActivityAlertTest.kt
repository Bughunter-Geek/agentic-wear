package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.live.liveVoiceFailureAlert
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AlertKind
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class LocalActivityAlertTest {
    private fun failure(id: String, at: Long = 1L): AgentAlert = requireNotNull(
        liveVoiceFailureAlert(id, "chat", "Bark", "Peer connection failed", "MEDIA_FAILED", at),
    )

    @Test fun `background voice error survives a fresh preferences reader with a durable write`() {
        val storage = FakePrefs()
        assertTrue(AppPreferences(storage.prefs).recordLocalActivityAlert(failure("call-1")))
        assertEquals(1, storage.commits)
        assertEquals(0, storage.applies)
        assertEquals(listOf(failure("call-1")), AppPreferences(storage.prefs).alertHistory())
    }

    @Test fun `end and teardown cannot append a second row or replace the first failure`() {
        val storage = FakePrefs()
        val first = failure("call-1", 10)
        val later = first.copy(detail = "Service stopped", occurredAtMillis = 11)
        val prefs = AppPreferences(storage.prefs)
        assertTrue(prefs.recordLocalActivityAlert(first))
        assertTrue(prefs.recordLocalActivityAlert(later))
        assertEquals(listOf(first), prefs.alertHistory())
        assertEquals(1, storage.commits)
    }

    @Test fun `later incoming alert cannot overwrite a locally recorded failure`() {
        val storage = FakePrefs()
        val prefs = AppPreferences(storage.prefs)
        val failure = failure("call-1")
        val remote = AgentAlert("remote-error", AlertKind.ERROR, "other-chat", "Other task failed", "Relay error", 2)
        assertTrue(prefs.recordLocalActivityAlert(failure))
        AppPreferences(storage.prefs).latestAlert = remote
        assertEquals(listOf(failure, remote), AppPreferences(storage.prefs).alertHistory())
    }

    @Test fun `local error and existing remote events share bounded Activity history`() {
        val storage = FakePrefs()
        val prefs = AppPreferences(storage.prefs)
        val remote = AgentAlert("remote-complete", AlertKind.COMPLETE, "chat", "Done", "Finished", 1)
        prefs.latestAlert = remote
        for (i in 1..21) assertTrue(prefs.recordLocalActivityAlert(failure("call-$i", i.toLong())))
        val reopened = AppPreferences(storage.prefs).alertHistory()
        assertEquals(20, reopened.size)
        assertEquals("live-voice-error:call-2", reopened.first().eventId)
        assertEquals("live-voice-error:call-21", reopened.last().eventId)
        assertEquals(21, storage.commits)
    }

    @Test fun `a failed disk commit is reported to the service`() {
        val storage = FakePrefs().apply { allowCommit = false }
        assertFalse(AppPreferences(storage.prefs).recordLocalActivityAlert(failure("call-1")))
    }

    private class FakePrefs {
        private val data = mutableMapOf<String, String>()
        var commits = 0
        var applies = 0
        var allowCommit = true
        val prefs: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> data[args[0] as String] ?: args[1]
                "edit" -> editor()
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, String?>()
            return Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString" -> { changes[args[0] as String] = args[1] as String?; proxy }
                    "remove" -> { changes[args[0] as String] = null; proxy }
                    "commit", "apply" -> {
                        changes.forEach { (key, value) -> if (value == null) data.remove(key) else data[key] = value }
                        if (method.name == "commit") { commits++; allowCommit }
                        else { applies++; null }
                    }
                    else -> error("Unexpected editor method ${method.name}")
                }
            } as SharedPreferences.Editor
        }
    }
}
