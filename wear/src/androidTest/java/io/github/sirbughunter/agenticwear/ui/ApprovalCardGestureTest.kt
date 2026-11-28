package io.github.sirbughunter.agenticwear.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Presses, holds and drags on the real T3 approval card. A remembered grant ("This session", "Always") must need a deliberate
 * hold, and nothing short of that may send one. Time is the test clock's, so holds are exact.
 */
@OptIn(ExperimentalTestApi::class)
class ApprovalCardGestureTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val sent = mutableListOf<Pair<Boolean, String?>>()

    private val title = "Allow the t3-code MCP server to run tool \"t3_preview_close\"?"
    private fun appAccess(grants: List<String>) = ChatMessage("m", "turn", ChatRole.ASSISTANT, title, ChatPhase.UNKNOWN, ChatMessageKind.PERMISSION,
        approvalId = "t3-approval:abc", canControl = true, approvalGrants = grants, approvalTitle = title)
    private fun command() = ChatMessage("m", "turn", ChatRole.ASSISTANT, "Allow this command once?\nCommand:\nls", ChatPhase.UNKNOWN, ChatMessageKind.PERMISSION,
        approvalId = "t3-approval:abc", canControl = true)

    private fun show(message: ChatMessage, pending: Boolean = false) = ui.setContent {
        CompositionLocalProvider(LocalMotionPaused provides true) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Spacer(Modifier.height(32.dp))   // the card sits low in the chat: its buttons show, but an opened sheet runs past the screen
                PermissionCard(message, ApprovalMode.ALLOW_CONTROLS, pending, { _, approve, grant -> sent += approve to grant })
            }
        }
    }

    private val mainPill: SemanticsMatcher = hasContentDescription("Allow once") and hasClickAction()
    private fun row(label: String): SemanticsMatcher = hasContentDescription(label) and hasClickAction()

    private fun openSheet() { ui.onNodeWithContentDescription("More choices").performClick(); ui.mainClock.advanceTimeBy(800); ui.waitForIdle() }

    /** Finger down on [target], [heldMs] of test time passes, finger up. */
    private fun hold(target: SemanticsMatcher, heldMs: Long) {
        ui.mainClock.autoAdvance = false
        ui.onNode(target).performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(heldMs)
        ui.onNode(target).performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        ui.waitForIdle()
    }

    @Test fun aTapAllowsOnceAndSendsNoGrant() {
        show(appAccess(listOf("session", "always")))
        ui.onNode(mainPill).performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(listOf(true to null), sent)
    }

    @Test fun holdingAllowArmsThisSessionAndReleasingSendsIt() {
        show(appAccess(listOf("session", "always")))
        ui.mainClock.autoAdvance = false
        ui.onNode(mainPill).performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(HOLD_SESSION_MS + 150)
        ui.onNodeWithText("This session").assertExists()          // the label changes when armed
        assertTrue("nothing is sent until the finger lifts", sent.isEmpty())
        ui.onNode(mainPill).performTouchInput { up() }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        assertEquals(listOf(true to "session"), sent)
    }

    @Test fun aShortHoldIsJustATapAndNeverAGrant() {
        show(appAccess(listOf("session", "always")))
        hold(mainPill, HOLD_SESSION_MS - 200)
        assertEquals(listOf(true to null), sent)
    }

    @Test fun slidingAwayWhileHoldingCancelsEverything() {
        show(appAccess(listOf("session", "always")))
        ui.mainClock.autoAdvance = false
        ui.onNode(mainPill).performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(HOLD_SESSION_MS + 150)
        ui.onNode(mainPill).performTouchInput { moveTo(Offset(-600f, -600f)); up() }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        assertTrue("moving away must not send anything: $sent", sent.isEmpty())
    }

    @Test fun onlyAnOfferedGrantAppearsAndNoMoreChoicesWithoutOne() {
        show(appAccess(emptyList()))
        ui.onNodeWithContentDescription("More choices").assertDoesNotExist()
        ui.onNodeWithText("Allow once").performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(listOf(true to null), sent)
    }

    @Test fun theSheetListsEveryChoiceAndATapOnAHeldChoiceDoesNotSend() {
        show(appAccess(listOf("session", "always")))
        openSheet()
        // Opening the sheet must scroll it fully into view, with no help from the user.
        ui.onNode(row("Allow once")).assertIsDisplayed(); ui.onNode(row("This session")).assertIsDisplayed(); ui.onNode(row("Always")).assertIsDisplayed()
        ui.onNode(row("This session")).performTouchInput { click() }
        ui.onNode(row("Always")).performTouchInput { click() }
        ui.waitForIdle()
        assertTrue("tapping a hold-only choice must only hint: $sent", sent.isEmpty())
        ui.onAllNodesWithText("keep holding", substring = true).assertCountEquals(2)   // one hint on each hold-only row
    }

    @Test fun inTheSheetThisSessionAndAlwaysEachNeedTheirFullHold() {
        show(appAccess(listOf("session", "always")))
        openSheet()
        hold(row("Always"), HOLD_ALWAYS_MS - 150)                 // the permanent grant needs longer than the session one
        assertTrue("a session-length hold must not grant Always: $sent", sent.isEmpty())
        hold(row("Always"), HOLD_ALWAYS_MS + 150)
        assertEquals(listOf(true to "always"), sent)
    }

    @Test fun inTheSheetThisSessionSendsOnItsHold() {
        show(appAccess(listOf("session", "always")))
        openSheet()
        hold(row("This session"), HOLD_SESSION_MS + 150)
        assertEquals(listOf(true to "session"), sent)
    }

    @Test fun inTheSheetAllowOnceIsAPlainTap() {
        show(appAccess(listOf("session", "always")))
        ui.onNodeWithContentDescription("More choices").performClick()
        ui.onNode(row("Allow once")).performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(listOf(true to null), sent)
    }

    @Test fun declineNeverCarriesAGrant() {
        show(appAccess(listOf("session", "always")))
        ui.onNodeWithContentDescription("Decline").performClick()
        ui.waitForIdle()
        assertEquals(listOf(false to null), sent)
    }

    @Test fun aCommandOffersOnlyAllowOnceEvenWhenHeldLong() {
        show(command())
        ui.onNodeWithContentDescription("More choices").assertDoesNotExist()
        ui.onNodeWithText("This session").assertDoesNotExist()
        ui.mainClock.autoAdvance = false
        ui.onNodeWithText("Allow once").performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(HOLD_ALWAYS_MS + 500)
        ui.onNodeWithText("Allow once").performTouchInput { up() }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        assertEquals(listOf(true to null), sent)
    }

    @Test fun nothingIsSentWhileAnotherDecisionIsPending() {
        show(appAccess(listOf("session", "always")), pending = true)
        ui.onNode(mainPill).performTouchInput { click() }
        ui.waitForIdle()
        assertTrue("controls must be inert while pending: $sent", sent.isEmpty())
    }

    @Test fun assistiveTechnologyCanAllowOnceWithoutAGesture() {
        show(appAccess(listOf("session", "always")))
        ui.onNode(mainPill).performSemanticsAction(SemanticsActions.OnClick)
        ui.waitForIdle()
        assertEquals(listOf(true to null), sent)
    }
}
