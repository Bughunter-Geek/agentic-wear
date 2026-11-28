package io.github.sirbughunter.agenticwear.data

import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.BridgePayload
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatParagraph
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.mergeChatSnapshot
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConditionalChatRefreshTest {
    private val revA = "a".repeat(64)
    private val revB = "b".repeat(64)

    @Test
    fun `watch chat encoding omits background fields when revisions are absent and emits them when present`() {
        val plain = JSONObject(
            PayloadCodec.encode(
                BridgePayload.WatchChat(
                    requestId = "req-1",
                    threadId = "thread-1",
                    background = true,
                    knownChatRevision = null,
                    knownSessionsRevision = null,
                ),
            ),
        )
        assertFalse(plain.has("background"))
        assertFalse(plain.has("knownChatRevision"))
        assertFalse(plain.has("knownSessionsRevision"))

        val picker = JSONObject(
            PayloadCodec.encode(
                BridgePayload.WatchChat(
                    requestId = "req-2",
                    threadId = "thread-1",
                    refreshPicker = true,
                    background = true,
                    knownChatRevision = revA,
                    knownSessionsRevision = revB,
                ),
            ),
        )
        assertTrue(picker.getBoolean("refreshPicker"))
        assertFalse(picker.has("background"))
        assertFalse(picker.has("knownChatRevision"))

        val conditional = JSONObject(
            PayloadCodec.encode(
                BridgePayload.WatchChat(
                    requestId = "req-3",
                    threadId = "thread-1",
                    background = true,
                    knownChatRevision = revA,
                    knownSessionsRevision = revB,
                ),
            ),
        )
        assertTrue(conditional.getBoolean("background"))
        assertEquals(revA, conditional.getString("knownChatRevision"))
        assertEquals(revB, conditional.getString("knownSessionsRevision"))
    }

    @Test
    fun `chat snapshot revision persists for ready snapshots and clears on partial loading or hybrid merges`() {
        val raw = JSONObject()
            .put("version", 1)
            .put("kind", "chat.snapshot")
            .put("threadId", "thread-1")
            .put("title", "Test chat")
            .put("status", "idle")
            .put("revision", revA)
            .put("generatedAt", 2000L)
            .put("paragraphs", org.json.JSONArray())
            .put(
                "messages",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("id", "m1")
                        .put("turnId", "t1")
                        .put("role", "assistant")
                        .put("kind", "message")
                        .put("text", "Hello")
                        .put("phase", "final_answer")
                        .put("truncated", false),
                ),
            )
        val decoded = PayloadCodec.decodeChatSnapshot(raw)
        assertNotNull(decoded)
        assertEquals(revA, decoded!!.revision)

        val roundTripped = PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(decoded))
        assertEquals(revA, roundTripped?.revision)

        val partialSnapshot = decoded.copy(
            generatedAtMillis = 2500L,
            partial = true,
            revision = revB,
            messages = listOf(ChatMessage(id = "m2", turnId = "t2", role = ChatRole.ASSISTANT, text = "Preview", phase = ChatPhase.FINAL_ANSWER, truncated = true)),
        )
        val mergedPartial = mergeChatSnapshot(decoded, partialSnapshot)
        assertNull(mergedPartial.revision)

        val loadingSnapshot = decoded.copy(generatedAtMillis = 3000L, historyLoading = true, revision = revB)
        assertNull(mergeChatSnapshot(decoded, loadingSnapshot).revision)

        val olderFullHydratingPreview = mergeChatSnapshot(
            partialSnapshot.copy(generatedAtMillis = 5000L, partial = true, messages = listOf(ChatMessage(id = "m1", turnId = "t1", role = ChatRole.ASSISTANT, text = "He...", phase = ChatPhase.FINAL_ANSWER, truncated = true))),
            decoded.copy(generatedAtMillis = 4000L, partial = false, revision = revA),
        )
        assertNull(olderFullHydratingPreview.revision)
    }

    @Test
    fun `preferences skip redundant edits for identical sessions snapshot and sessions revision`() {
        var editCount = 0
        val prefs = AppPreferences(
            countingSharedPreferences(
                onEdit = { editCount++ },
            ),
        )
        val sessions = listOf(AgentSession(id = "s1", title = "One", updatedAtMillis = 100L, status = SessionStatus.IDLE, ownedByWear = false, canAcceptDirectInput = true))
        val snapshot = ChatSnapshot(
            threadId = "t1",
            title = "Chat",
            status = SessionStatus.IDLE,
            paragraphs = listOf(ChatParagraph("p1", "Hi", ChatPhase.FINAL_ANSWER)),
            generatedAtMillis = 1000L,
            revision = revA,
        )

        prefs.sessions = sessions
        prefs.sessionsRevision = revB
        prefs.saveChatSnapshot(snapshot, prepareForForeground = false)
        val editsAfterFirst = editCount
        assertEquals(3, editsAfterFirst)

        prefs.sessions = sessions
        prefs.sessionsRevision = revB
        prefs.saveChatSnapshot(snapshot, prepareForForeground = false)
        assertEquals(editsAfterFirst, editCount)
    }

    @Test
    fun `chat read coordinator receiveUnchanged completes only matching ready revision`() = runTest {
        val prefs = AppPreferences(countingSharedPreferences())
        val coordinator = ChatReadCoordinator()
        val ready = ChatSnapshot(
            threadId = "thread-1",
            title = "Ready",
            status = SessionStatus.IDLE,
            paragraphs = emptyList(),
            generatedAtMillis = 1000L,
            messages = listOf(ChatMessage(id = "m1", turnId = "t1", role = ChatRole.ASSISTANT, text = "Done", phase = ChatPhase.FINAL_ANSWER)),
            partial = false,
            historyLoading = false,
            revision = revA,
        )
        prefs.selectedThreadId = "thread-1"
        prefs.chatSnapshot = ready

        prefs.pendingChatRequestId = "req-1"
        assertFalse(coordinator.receiveUnchanged(prefs, "req-1", "thread-1", revB))
        assertEquals("req-1", prefs.pendingChatRequestId)

        assertFalse(coordinator.receiveUnchanged(prefs, "req-1", "thread-2", revA))
        assertEquals("req-1", prefs.pendingChatRequestId)

        assertTrue(coordinator.receiveUnchanged(prefs, "req-1", "thread-1", revA))
        assertNull(prefs.pendingChatRequestId)
        assertEquals("req-1", prefs.lastReadyChatRequestId)

        // Non-ready snapshot cannot acknowledge chat.unchanged
        prefs.chatSnapshot = ready.copy(partial = true)
        prefs.pendingChatRequestId = "req-2"
        assertFalse(coordinator.receiveUnchanged(prefs, "req-2", "thread-1", revA))
    }

    private fun countingSharedPreferences(onEdit: () -> Unit = {}): SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> values[args[0] as String] = args[1]
                "remove" -> values.remove(args[0] as String)
                "clear" -> values.clear()
                "apply", "commit" -> if (method.returnType == Boolean::class.javaPrimitiveType) return@newProxyInstance true else return@newProxyInstance Unit
            }
            if (method.returnType.isInstance(proxy)) proxy else null
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0] as String] as? String ?: args[1] as? String
                "contains" -> values.containsKey(args[0] as String)
                "edit" -> {
                    onEdit()
                    editor
                }
                else -> null
            }
        } as SharedPreferences
    }
}
