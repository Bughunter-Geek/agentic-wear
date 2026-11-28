package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.CloudModelInfo
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.T3ChatInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionSearchTest {
    private fun chat(id: String, title: String, source: String? = null, model: String? = null) = AgentSession(
        id = id, title = title, updatedAtMillis = 1L, status = SessionStatus.IDLE,
        ownedByWear = false, canAcceptDirectInput = true, source = source,
        cloud = model?.let { CloudModelInfo(model = it, models = listOf(it), effortIndex = null, effortLabel = null, efforts = emptyList()) },
    )

    private val chats = listOf(
        chat("a", "Fix the Gradle cache"),
        chat("b", "Plan the launch", source = "cloud", model = "GPT-6.1 Terra"),
        chat("c", "Voice latency notes", source = "dot"),
        chat("d", "Nightly cleanup", source = "automation"),
        chat("e", "Review the diff", source = "t3").copy(t3 = T3ChatInfo("claudeAgent", "Claude", "claude-opus-5-5", "Claude Opus 5.5", "Life Organizer")),
    )

    private val index = SessionSearchIndex(chats)
    private fun ids(query: String) = index.search(query).map { it.id }

    @Test fun updatedInventoryReplacesSearchableTextAndPreservesItsNewOrder() {
        val changed = SessionSearchIndex(listOf(chats[2].copy(title = "Launch voice"), chats[0].copy(title = "Launch checklist")))
        assertEquals(listOf("b"), ids("launch"))
        assertEquals(listOf("c", "a"), changed.search("LAUNCH").map { it.id })
        assertEquals(emptyList<String>(), changed.search("gradle").map { it.id })
    }

    @Test
    fun `blank query keeps every chat in recency order`() {
        assertEquals(listOf("a", "b", "c", "d", "e"), ids(""))
        assertEquals(listOf("a", "b", "c", "d", "e"), ids("   "))
    }

    @Test
    fun `title matches ignore case`() {
        assertEquals(listOf("a"), ids("gradle"))
        assertEquals(listOf("a"), ids("GRADLE CACHE"))
    }

    @Test
    fun `every word must match in any order`() {
        assertEquals(listOf("a"), ids("cache fix"))
        assertEquals(emptyList<String>(), ids("cache launch"))
    }

    @Test
    fun `source and model labels are searchable`() {
        assertEquals(listOf("a", "d"), ids("mac"))
        assertEquals(listOf("b"), ids("cloud"))
        assertEquals(listOf("c"), ids("dot"))
        assertEquals(listOf("b"), ids("terra"))
        assertEquals(listOf("d"), ids("scheduled"))
        assertEquals(listOf("e"), ids("t3"))
        assertEquals(listOf("e"), ids("t3 code review"))
        assertEquals(listOf("e"), ids("claude opus"))
        assertEquals(listOf("e"), ids("life organizer"))
        assertEquals(listOf("e"), ids("claude-opus-5-5"))
    }

    @Test
    fun `no match returns an empty list`() {
        assertEquals(emptyList<String>(), ids("zzz"))
    }

    @Test
    fun `query input is single line and bounded`() {
        assertEquals("a b c", sanitizeSearchQuery("a\nb\rc"))
        assertEquals(MAX_SEARCH_QUERY, sanitizeSearchQuery("x".repeat(500)).length)
    }
}
