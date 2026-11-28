package io.github.sirbughunter.agenticwear.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ActivityState
import io.github.sirbughunter.agenticwear.model.ActivityStep
import io.github.sirbughunter.agenticwear.model.ChatMessage

internal data class ChatActivityTarget(
    val initialSteps: List<ActivityStep> = emptyList(),
    val wholeTurn: Boolean = false,
    val turnId: String? = initialSteps.firstOrNull()?.turnId,
)

internal class ChatActivityNavigation {
    var target by mutableStateOf<ChatActivityTarget?>(null)
        private set

    fun open(steps: List<ActivityStep>, wholeTurn: Boolean = false, turnId: String? = steps.firstOrNull()?.turnId) {
        target = ChatActivityTarget(steps, wholeTurn, turnId)
    }

    fun close() { target = null }
}

/** The time can carry a second short label only while it is unobstructed and legible. */
@Composable
internal fun chatClockAvailable(callActive: Boolean): Boolean =
    !callActive && LocalDensity.current.fontScale <= 1.1f && LocalConfiguration.current.screenWidthDp >= 170

internal fun currentChatActivityTurn(messages: List<ChatMessage>, steps: List<ActivityStep>): String? =
    steps.lastOrNull { it.state == ActivityState.RUNNING }?.turnId ?: messages.lastOrNull()?.turnId

internal fun currentChatActivitySteps(messages: List<ChatMessage>, steps: List<ActivityStep>): List<ActivityStep> =
    currentChatActivityTurn(messages, steps)?.let { turn -> steps.filter { it.turnId == turn } }.orEmpty()

internal fun activityDetailsSteps(target: ChatActivityTarget, messages: List<ChatMessage>, steps: List<ActivityStep>): List<ActivityStep> {
    val turn = target.turnId ?: currentChatActivityTurn(messages, steps) ?: return target.initialSteps
    val first = target.initialSteps.firstOrNull()
    val ids = target.initialSteps.map { it.id }.toSet()
    val current = steps.filter { it.turnId == turn && (target.wholeTurn || it.id in ids || it.afterMessageId == first?.afterMessageId) }
    // Keep previously displayed steps if the bounded history window moves; current updates win by ID.
    return (target.initialSteps + current).associateBy { it.id }.values.toList()
}

@Composable
internal fun ChatActivityDetails(
    navigation: ChatActivityNavigation,
    messages: List<ChatMessage>,
    steps: List<ActivityStep>,
    working: Boolean,
) {
    val selection = navigation.target
    val lastSelection = remember { arrayOfNulls<ChatActivityTarget>(1) }
    if (selection != null) lastSelection[0] = selection
    val motion = !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
    AnimatedVisibility(
        visible = selection != null,
        enter = if (motion) fadeIn(tween(180)) + slideInHorizontally(tween(340, easing = AwEase)) { it } else EnterTransition.None,
        exit = if (motion) fadeOut(tween(210)) + slideOutHorizontally(tween(300, easing = AwEase)) { it } else ExitTransition.None,
    ) {
        BackHandler(onBack = navigation::close)
        ReserveOverlayCrown()
        val target = lastSelection[0] ?: return@AnimatedVisibility
        val observed = remember(target) { arrayOf(target) }
        val currentTurn = currentChatActivityTurn(messages, steps)
        val pinned = observed[0].let { if (it.turnId == null) it.copy(turnId = currentTurn) else it }
        val selectedSteps = remember(pinned, messages, steps) { activityDetailsSteps(pinned, messages, steps) }
        SideEffect { observed[0] = pinned.copy(initialSteps = selectedSteps) }
        val runs = remember(selectedSteps) { consecutiveActivityRuns(selectedSteps) }
        val live = working && (pinned.turnId == null || pinned.turnId == currentTurn)
        Box(Modifier.fillMaxSize().background(Aw.Bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})) {
            AwLazyColumn(topPadding = 32.dp, bottomPadding = awEdgeButtonHeight() + 12.dp, spacing = 8.dp) {
                item(key = "activity-title") {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        AwScreenTitle("Activity")
                        Spacer(Modifier.height(3.dp))
                        val count = selectedSteps.size
                        Text(if (count == 0 && live) "Working" else "$count ${if (count == 1) "step" else "steps"}" +
                            if (live) " · Working" else "", style = AwType.Caption, textAlign = TextAlign.Center)
                    }
                }
                if (selectedSteps.isEmpty()) item(key = "empty-activity") {
                    Text(if (live) "Waiting for activity…" else "No steps recorded.", style = AwType.Caption, textAlign = TextAlign.Center)
                }
                items(runs, key = { it.first.id }) { run ->
                    ActivityStepRunRow(run, working = live, listed = true, animateRunning = false)
                }
            }
            AwEdgeButton("Chat", onClick = navigation::close, fadeExtra = 6.dp)
        }
    }
}
