package io.github.sirbughunter.agenticwear.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import org.junit.Rule
import org.junit.Test

/** Evidence, not assertions: logs PNGs of the real card in its main states (tag ApprovalShot). */
@OptIn(ExperimentalTestApi::class)
class ApprovalCardShotsTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun card(title: String, source: String?, grants: List<String>) = ChatMessage("m", "turn", ChatRole.ASSISTANT,
        if (source == null) title else "$title\n\n$source", ChatPhase.UNKNOWN, ChatMessageKind.PERMISSION, approvalId = "t3-approval:abc", canControl = true,
        approvalGrants = grants, approvalTitle = title, approvalSource = source)

    private fun show(message: ChatMessage) = ui.setContent {
        CompositionLocalProvider(LocalMotionPaused provides true) {
            Column(Modifier.fillMaxSize().background(Aw.Bg).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 16.dp)) {
                Spacer(Modifier.height(32.dp))
                PermissionCard(message, ApprovalMode.ALLOW_CONTROLS, false, { _, _, _ -> })
            }
        }
    }

    /** Gradle removes the test app when it finishes, so each PNG leaves through logcat in numbered base64 chunks. */
    private fun shot(name: String) {
        val bytes = java.io.ByteArrayOutputStream().also { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val text = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        val parts = text.chunked(2_800)
        parts.forEachIndexed { index, part -> android.util.Log.i("ApprovalShot", "$name ${index + 1}/${parts.size} $part") }
    }

    private val pill: SemanticsMatcher = hasContentDescription("Allow once") and hasClickAction()

    @Test fun idleArmedAndSheet() {
        show(card("Allow Computer Use to use \"Google Chrome\"?", "com.google.Chrome · cua_repl", listOf("session", "always")))
        ui.waitForIdle()
        shot("1-idle")
        ui.mainClock.autoAdvance = false
        ui.onNode(pill).performTouchInput { down(center) }
        ui.mainClock.advanceTimeBy(HOLD_SESSION_MS + 150)
        shot("2-armed")
        ui.onNode(pill).performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        ui.waitForIdle()
    }

    @Test fun sheetOpen() {
        show(card("Allow the t3-code MCP server to run tool \"t3_preview_close\"?", null, listOf("session", "always")))
        ui.onNodeWithContentDescription("More choices").performClick()
        ui.mainClock.advanceTimeBy(1_000)
        ui.waitForIdle()
        shot("3-sheet")
    }
}
