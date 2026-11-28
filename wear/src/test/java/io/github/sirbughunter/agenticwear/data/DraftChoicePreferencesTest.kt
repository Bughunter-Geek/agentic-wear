package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.model.Transcript
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

/**
 * The choice for one message lives in its draft. Parked drafts, the foreground draft and the review baseline all go through
 * the same draft codec, so what survives here survives parking and a process restart too.
 */
class DraftChoicePreferencesTest {
    @Test fun `a choice made for a draft survives a fresh preferences reader with the draft`() {
        val storage = FakePrefs()
        val draft = Transcript("req-1", "Hello", "chat-1", chosenModel = "gpt-6.1-sol", chosenEffort = "xhigh")
        AppPreferences(storage.prefs).transcript = draft
        assertEquals(draft, AppPreferences(storage.prefs).transcript)
    }

    @Test fun `a draft without a choice reads back without one and replacing the draft drops the old choice`() {
        val storage = FakePrefs()
        AppPreferences(storage.prefs).transcript = Transcript("req-1", "Hello", "chat-1", chosenEffort = "high")
        AppPreferences(storage.prefs).transcript = Transcript("req-2", "Next message", "chat-1")
        val read = AppPreferences(storage.prefs).transcript!!
        assertNull(read.chosenModel)
        assertNull(read.chosenEffort)
    }

    @Test fun `an unsafe stored choice is dropped when the draft is read, never sent`() {
        val storage = FakePrefs()
        AppPreferences(storage.prefs).transcript = Transcript("req-1", "Hello", "chat-1", chosenModel = "bad model!!", chosenEffort = "bad effort!")
        val read = AppPreferences(storage.prefs).transcript!!
        assertNull(read.chosenModel)
        assertNull(read.chosenEffort)
        assertEquals("Hello", read.text)
    }

    @Test fun `the Watch defaults for new chats are separate from a draft's choice`() {
        val prefs = AppPreferences(FakePrefs().prefs)
        prefs.selectedModel = "gpt-6.1-terra"
        prefs.reasoningEffort = "medium"
        prefs.transcript = Transcript("req-1", "Hello", "chat-1", chosenEffort = "high")
        assertEquals("gpt-6.1-terra", prefs.selectedModel)
        assertEquals("medium", prefs.reasoningEffort)
        prefs.transcript = null
        assertEquals("gpt-6.1-terra", prefs.selectedModel)
        assertEquals("medium", prefs.reasoningEffort)
    }

    private class FakePrefs {
        private val data = mutableMapOf<String, String>()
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
                SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString" -> { changes[args[0] as String] = args[1] as String?; proxy }
                    "remove" -> { changes[args[0] as String] = null; proxy }
                    "commit", "apply" -> {
                        changes.forEach { (key, value) -> if (value == null) data.remove(key) else data[key] = value }
                        if (method.name == "commit") true else null
                    }
                    else -> error("Unexpected editor method ${method.name}")
                }
            } as SharedPreferences.Editor
        }
    }
}
