package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.ui.newestSessions
import io.github.sirbughunter.agenticwear.ui.sessionRecencyLabel
import java.lang.reflect.Proxy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatActivityObservationTest {
    @Test fun openingReordersAnUnchangedListImmediatelyWithoutNetworkOrClockTick() = runTest {
        val memory = MemoryPreferences()
        val preferences = AppPreferences(memory.value)
        val received = mutableListOf<ChatActivitySnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            preferences.observeChatActivity().collect { received.add(it) }
        }
        val now = System.currentTimeMillis()
        val sessions = listOf(
            AgentSession("recent", "Recent", now - 1_000, SessionStatus.IDLE, false, true),
            AgentSession("opened", "Opened", now - 100_000, SessionStatus.IDLE, false, true),
        )
        assertEquals("recent", newestSessions(sessions, received.last().lastOpened, now).first().id)
        preferences.markChatOpened("opened", now)
        runCurrent()
        val observed = received.last()
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(now, observed.lastOpened["opened"])
        assertEquals("opened", newestSessions(sessions, observed.lastOpened, now, observed.interactions).first().id)
        assertEquals("Opened on Watch just now", sessionRecencyLabel(sessions[1], observed.lastOpened["opened"], now))
    }

    @Test fun repeatedOpenInSameMinuteRefreshesTimestampButNotVisitCount() = runTest {
        val preferences = AppPreferences(MemoryPreferences().value)
        val received = mutableListOf<ChatActivitySnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            preferences.observeChatActivity().collect { received.add(it) }
        }
        val start = System.currentTimeMillis() / 60_000 * 60_000 - 60_000
        preferences.markChatOpened("chat", start + 1)
        runCurrent()
        preferences.markChatOpened("chat", start + 5_000)
        runCurrent()
        assertEquals(start + 5_000, received.last().lastOpened["chat"])
        assertEquals(1, received.last().interactions.size)
    }

    @Test fun anotherWriterIsObservedAndUnrelatedSettingsDoNotEmit() = runTest {
        val memory = MemoryPreferences()
        val reader = AppPreferences(memory.value)
        val writer = AppPreferences(memory.value)
        val received = mutableListOf<ChatActivitySnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reader.observeChatActivity().collect { received.add(it) }
        }
        writer.recordChatInteraction(ChatInteraction("voice:call", "chat", System.currentTimeMillis()))
        runCurrent()
        assertEquals("voice:call", received.last().interactions.single().eventId)
        val count = received.size
        memory.value.edit().putString("irrelevant_setting", "value").apply()
        runCurrent()
        assertEquals(count, received.size)
    }

    @Test fun stoppingUnsubscribesAndResumingReadsMissedActivityImmediately() = runTest {
        val memory = MemoryPreferences()
        val preferences = AppPreferences(memory.value)
        val received = mutableListOf<ChatActivitySnapshot>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            preferences.observeChatActivity().collect { received.add(it) }
        }
        assertEquals(1, memory.listeners.size)
        job.cancel()
        runCurrent()
        assertTrue(memory.listeners.isEmpty())
        preferences.markChatOpened("while-asleep")
        assertTrue(received.last().lastOpened.isEmpty())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            preferences.observeChatActivity().collect { received.add(it) }
        }
        assertTrue(received.last().lastOpened.containsKey("while-asleep"))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun writeDuringListenerRegistrationIsIncluded() = runTest {
        val memory = MemoryPreferences()
        val preferences = AppPreferences(memory.value)
        memory.onRegister = { preferences.markChatOpened("during-subscribe") }
        val received = mutableListOf<ChatActivitySnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            preferences.observeChatActivity().collect { received.add(it) }
        }
        assertTrue(received.last().lastOpened.containsKey("during-subscribe"))
    }
}

/** The Android preferences contract used here: apply updates memory before notifying listeners. */
private class MemoryPreferences {
    private val strings = mutableMapOf<String, String?>()
    val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
    var onRegister: (() -> Unit)? = null
    val value: SharedPreferences = proxy(SharedPreferences::class.java) { method, args ->
        when (method) {
            "getString" -> if (strings.containsKey(args[0])) strings[args[0]] else args[1]
            "edit" -> editor()
            "registerOnSharedPreferenceChangeListener" -> {
                listeners.add(args[0] as SharedPreferences.OnSharedPreferenceChangeListener)
                onRegister?.invoke()
                null
            }
            "unregisterOnSharedPreferenceChangeListener" -> {
                listeners.remove(args[0] as SharedPreferences.OnSharedPreferenceChangeListener)
                null
            }
            else -> error("Unexpected preferences operation: $method")
        }
    }

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, String?>()
        lateinit var result: SharedPreferences.Editor
        result = proxy(SharedPreferences.Editor::class.java) { method, args ->
            when (method) {
                "putString" -> { changes[args[0] as String] = args[1] as String?; result }
                "apply", "commit" -> {
                    strings.putAll(changes)
                    changes.keys.forEach { key -> listeners.toList().forEach { it.onSharedPreferenceChanged(value, key) } }
                    if (method == "commit") true else null
                }
                else -> error("Unexpected editor operation: $method")
            }
        }
        return result
    }

    private fun <T : Any> proxy(type: Class<T>, invoke: (String, Array<out Any?>) -> Any?): T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            invoke(method.name, args ?: emptyArray())
        }))
}
