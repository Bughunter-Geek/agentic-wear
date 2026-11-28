package io.github.sirbughunter.agenticwear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.ui.AgenticWearTheme
import io.github.sirbughunter.agenticwear.ui.Aw
import io.github.sirbughunter.agenticwear.ui.AwPillButton
import io.github.sirbughunter.agenticwear.ui.AwScrollColumn
import io.github.sirbughunter.agenticwear.ui.PermissionCard

/**
 * Debug-only: the real T3 approval card on its own, to try by hand. Nothing is sent anywhere; the line at the top says what
 * the bridge would be told. Open with: adb shell am start -n <package>/io.github.sirbughunter.agenticwear.ApprovalQaActivity
 */
class ApprovalQaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AgenticWearTheme {
                var round by mutableIntStateOf(0)
                var said by remember { mutableStateOf("Tap, hold, or tap ⌃ on a card.\nNothing is sent from this screen.") }
                fun card(id: String, title: String, source: String?, grants: List<String>, text: String = if (source == null) title else "$title\n\n$source") =
                    ChatMessage("$id-$round", "qa-turn", ChatRole.ASSISTANT, text, ChatPhase.UNKNOWN, ChatMessageKind.PERMISSION,
                        approvalId = "t3-approval:$id", canControl = true, approvalGrants = grants,
                        approvalTitle = if (id == "command") null else title, approvalSource = source)
                val cards = listOf(
                    card("tool", "Allow the t3-code MCP server to run tool \"t3_preview_close\"?", null, listOf("session", "always")),
                    card("chrome", "Allow Computer Use to use \"Google Chrome\"?", "com.google.Chrome · cua_repl", listOf("session", "always")),
                    card("command", "", null, listOf("session"), text = "Allow this command once?\nCommand:\n/bin/zsh -lc \"rg -n 'permission' bridge/src | head -20\""),
                )
                // After a tap the bridge makes the card non-controllable (it will not take a second decision), so this does too.
                var decided by remember { mutableStateOf(setOf<String>()) }
                var gone by remember { mutableStateOf(setOf<String>()) }
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                AwScrollColumn(Modifier.background(Aw.Bg), topPadding = 36.dp, bottomPadding = 48.dp, spacing = 10.dp) {
                    Text(said, color = Aw.TextSecondary, fontSize = 11.sp, lineHeight = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    cards.filter { it.id !in gone }.forEach { message ->
                        PermissionCard(if (message.id in decided) message.copy(canControl = false) else message, ApprovalMode.ALLOW_CONTROLS, false, { m, approve, grant ->
                            decided = decided + m.id
                            // Once T3 processes the answer the request leaves its pending list and the card goes away.
                            scope.launch { kotlinx.coroutines.delay(1_500); gone = gone + m.id }
                            said = "Bridge would be told:  " + (if (!approve) "decline" else when (grant) {
                                null -> "accept (once)"; "session" -> "acceptForSession"; else -> "acceptAlways" }) + "\nfor ${m.approvalId}"
                        })
                    }
                    AwPillButton("Reset cards", { round += 1; decided = emptySet(); gone = emptySet(); said = "Reset." }, modifier = Modifier.fillMaxWidth(), touchHeight = 48.dp)
                }
            }
        }
    }
}
