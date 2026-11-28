package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.SessionStatus
import org.junit.After
import org.junit.Rule
import org.junit.Test

class SessionsViewPersistenceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @After fun forgetTheChoice() { AppPreferences(ui.activity).sessionsView = null }

    // Opening a chat and coming back builds a fresh Chats screen; the view the user picked must survive that.
    @Test fun priorityStaysTheViewWhenTheChatsListIsOpenedAgain() {
        val prefs = AppPreferences(ui.activity)
        prefs.sessionsView = null
        val now = System.currentTimeMillis()
        val state = WearUiState(isPaired = true, screen = WearScreen.SESSIONS,
            sessions = listOf(AgentSession("a", "Recent chat", now - 60_000, SessionStatus.IDLE, false, false)))
        var visit by mutableIntStateOf(0)
        ui.setContent { key(visit) { SessionsScreen(state = state, onBack = {}, onSelect = {}, onRefresh = {}) } }
        ui.onNodeWithText("Priority").performClick()
        ui.onNode(androidx.compose.ui.test.hasText("Priority") and androidx.compose.ui.test.isSelected()).assertIsDisplayed()
        ui.runOnIdle { visit++ }
        ui.onNode(androidx.compose.ui.test.hasText("Priority") and androidx.compose.ui.test.isSelected()).assertIsDisplayed()
    }

    // A chat paused on a permission card is waiting for the user, so its row must not say "Thinking".
    @Test fun aChatWaitingForApprovalShowsApprovalNotThinking() {
        val now = System.currentTimeMillis()
        val state = WearUiState(isPaired = true, screen = WearScreen.SESSIONS, sessions = listOf(
            AgentSession("waiting", "Needs a decision", now - 60_000, SessionStatus.ACTIVE, false, false, attention = "approval"),
            AgentSession("busy", "Working away", now - 120_000, SessionStatus.ACTIVE, false, false)))
        ui.setContent { SessionsScreen(state = state, onBack = {}, onSelect = {}, onRefresh = {}) }
        val list = ui.onNode(hasScrollAction())
        list.performScrollToKey("waiting")
        ui.onNodeWithText("Approval", substring = true, useUnmergedTree = true).assertExists()
        ui.onNodeWithContentDescription("Needs a decision, Approval", substring = true).assertExists()
        ui.onNodeWithContentDescription("Needs a decision, Thinking", substring = true).assertDoesNotExist()
        list.performScrollToKey("busy")
        ui.onNodeWithText("Thinking", substring = true, useUnmergedTree = true).assertExists()
        ui.onNodeWithContentDescription("Working away, Thinking", substring = true).assertExists()
    }

    @Test fun searchAcrossViewsReflectsAnIncomingInventoryWhileTheQueryStaysOpen() {
        val now = System.currentTimeMillis()
        val first = AgentSession("one", "Launch notes", now, SessionStatus.IDLE, false, false)
        val second = first.copy(id = "two", title = "Other chat")
        var state by mutableStateOf(WearUiState(isPaired = true, screen = WearScreen.SESSIONS, sessions = listOf(first, second)))
        ui.setContent { SessionsScreen(state, onBack = {}, onSelect = {}, onRefresh = {}, initialGroup = "Pinned") }
        ui.onNodeWithText("Search chats").performClick()
        val field = ui.onNode(hasSetTextAction())
        field.performTextInput("launch")
        field.performImeAction()
        val list = ui.onNode(hasScrollAction())
        list.performScrollToKey("hit:one")
        ui.onNodeWithText("Launch notes").assertExists()
        ui.runOnIdle { state = state.copy(sessions = listOf(first.copy(title = "Archived"), second.copy(title = "Launch today"))) }
        list.performScrollToKey("hit:two")
        ui.onNodeWithText("Launch today").assertExists()
        ui.onNodeWithText("Launch notes").assertDoesNotExist()
    }
}
