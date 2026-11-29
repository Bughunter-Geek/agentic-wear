package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Check
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.sirbughunter.agenticwear.model.*

internal data class ActivityBatch(val steps: List<ActivityStep>, val working: Boolean, val current: Boolean) {
    val key: String get() = "${steps.first().turnId}:${steps.first().afterMessageId.orEmpty()}"
}
internal data class ActivityTimeline(
    val before: Map<String, List<ActivityBatch>>,
    val after: Map<String, List<ActivityBatch>>,
    val tail: List<ActivityBatch>,
) {
    val hasRunningSteps: Boolean get() = (before.values.flatten() + after.values.flatten() + tail)
        .any { batch -> batch.working && batch.steps.any { it.state == ActivityState.RUNNING } }
}

/** Keep each bounded action batch beside the message that preceded it. An
 * evicted message must not turn its old actions into a growing footer. */
internal fun activityTimeline(messages: List<ChatMessage>, steps: List<ActivityStep>, working: Boolean): ActivityTimeline {
    val positions = messages.withIndex().associate { it.value.id to it.index }
    val newestTurn = steps.lastOrNull()?.turnId
    val before = linkedMapOf<String, MutableList<ActivityBatch>>()
    val after = linkedMapOf<String, MutableList<ActivityBatch>>()
    val tail = mutableListOf<ActivityBatch>()
    for ((identity, rows) in steps.groupBy { it.turnId to it.afterMessageId }) {
        val (turn, anchor) = identity
        val index = anchor?.let(positions::get)?.takeIf { messages[it].turnId == turn }
        val turnWorking = working && turn == newestTurn
        if (index != null) {
            after.getOrPut(messages[index].id) { mutableListOf() }
                .add(ActivityBatch(rows, turnWorking, turnWorking && index == messages.lastIndex))
        } else if (anchor == null) {
            // Older cached payloads have no anchors. Keep their one summary in
            // the matching turn, preferably before its final response.
            val matching = messages.filter { it.turnId == turn }
            val running = turnWorking && rows.any { it.state == ActivityState.RUNNING }
            val final = matching.lastOrNull { it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER }
            val last = matching.lastOrNull()
            if (running && last != null && last.id == messages.lastOrNull()?.id)
                after.getOrPut(last.id) { mutableListOf() }.add(ActivityBatch(rows, true, true))
            else if (final != null)
                before.getOrPut(final.id) { mutableListOf() }.add(ActivityBatch(rows, false, false))
            else if (last != null)
                after.getOrPut(last.id) { mutableListOf() }.add(ActivityBatch(rows, false, false))
            else if (running) tail.add(ActivityBatch(rows, true, true))
        } else if (anchor !in positions && turnWorking && rows.any { it.state == ActivityState.RUNNING }) {
            // A new active batch may arrive before its streamed message. Only
            // live work qualifies; historical orphan groups stay off the tail.
            tail.add(ActivityBatch(rows, true, true))
        }
    }
    return ActivityTimeline(before, after, tail)
}

internal fun activityGroupSummary(steps: List<ActivityStep>): String {
    // A failed step counts as a finished one (a non-zero exit is routine, and the desktop doesn't flag it either);
    // only steps without a known end (running or stopped) keep the neutral "N actions".
    if (steps.any { it.state != ActivityState.COMPLETED && it.state != ActivityState.FAILED })
        return "${steps.size} ${if (steps.size == 1) "action" else "actions"}"
    val actions = steps.filter { it.icon != ActivityIcon.THINKING }
    if (actions.isEmpty()) return "${steps.size} ${if (steps.size == 1) "update" else "updates"}"
    return actions.groupingBy { step -> when (step.icon) {
        ActivityIcon.TERMINAL -> "command"
        ActivityIcon.SEARCH -> "search"
        ActivityIcon.WEB -> "web action"
        ActivityIcon.FILE -> when {
            step.title.startsWith("Edited ") -> "file edit"
            step.title.startsWith("Read ") -> "file read"
            else -> "file action"
        }
        else -> "tool action"
    } }.eachCount().map { (kind, count) -> when (kind) {
        "command" -> "Ran $count ${if (count == 1) "command" else "commands"}"
        "search" -> "$count ${if (count == 1) "search" else "searches"}"
        else -> "$count $kind${if (count == 1) "" else "s"}"
    } }.joinToString(" · ")
}

internal data class ActivityDisplayBlock(val steps: List<ActivityStep>, val detail: Boolean = false, val live: Boolean = false)

/**
 * While the turn runs, a batch shows only as a live chip while one of its steps is running (between steps, Thinking
 * alone says what happens); once the turn is done, its steps appear in the turn's folded chip. A batch of a turn that
 * ended without a final reply stays one summary chip (or a single row). Nothing is invented.
 */
internal fun activityDisplayBlocks(steps: List<ActivityStep>, working: Boolean, current: Boolean): List<ActivityDisplayBlock> {
    if (steps.isEmpty()) return emptyList()
    if (working) return if (steps.any { it.state == ActivityState.RUNNING }) listOf(ActivityDisplayBlock(steps, live = true)) else emptyList()
    return listOf(ActivityDisplayBlock(steps))
}

/** The live chip's headline: the running step if there is one, otherwise the latest step. */
internal fun liveActivityStep(steps: List<ActivityStep>, working: Boolean): ActivityStep? =
    steps.lastOrNull { working && it.state == ActivityState.RUNNING } ?: steps.lastOrNull()

/** An opened chip lists the [limit] most recent steps in order; returns them and how many older steps are left out. */
internal fun boundedActivitySteps(steps: List<ActivityStep>, limit: Int = 8): Pair<List<ActivityStep>, Int> =
    if (steps.size <= limit) steps to 0 else steps.takeLast(limit) to (steps.size - limit)

@Composable
internal fun ActivityHistoryGroup(
    steps: List<ActivityStep>,
    working: Boolean,
    current: Boolean = false,
    onOpen: (List<ActivityStep>) -> Unit,
) {
    if (steps.isEmpty()) return
    val blocks = activityDisplayBlocks(steps, working, current)
    val lastBlocks = remember { arrayOf(blocks) }
    if (blocks.isNotEmpty()) lastBlocks[0] = blocks
    StepsReveal(blocks.isNotEmpty(), animateInitial = working) {
        Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            lastBlocks[0].forEach { block ->
                key(block.steps.first().id, block.detail) {
                    ActivityHistoryBlock(block, working, onOpen)
                }
            }
        }
    }
}

@Composable
private fun ActivityHistoryBlock(block: ActivityDisplayBlock, working: Boolean, onOpen: (List<ActivityStep>) -> Unit) {
    val steps = block.steps
    val chip = block.live || (!block.detail && steps.size > 1)
    if (chip) {
        val live = if (block.live) liveActivityStep(steps, working) else null
        val running = live != null && working && live.state == ActivityState.RUNNING
        // A no-break space keeps "15 steps" together when the label wraps.
        val label = if (live != null) live.title + if (steps.size > 1) " · ${steps.size}\u00A0steps" else "" else activityGroupSummary(steps)
        StepsChip(
            icon = live?.icon ?: steps.firstOrNull { it.icon != ActivityIcon.THINKING }?.icon ?: steps.first().icon,
            label = label, shimmer = running, expanded = false, opensDetails = true,
            description = if (live != null) "Steps, ${if (running) "now" else "latest"}: ${live.title}" else "Steps: $label",
        ) { onOpen(steps) }
    } else StepRows(steps, working, listed = false)
}

/**
 * Opens and closes content under a Steps chip: a short slide from the chip's edge with a fade, never a jump.
 * [instantExit] leaves at once instead, for content that something else is taking the place of.
 */
@Composable
internal fun StepsReveal(visible: Boolean, animateInitial: Boolean = false, instantExit: Boolean = false, content: @Composable () -> Unit) {
    val motion = !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
    val visibility = remember { androidx.compose.animation.core.MutableTransitionState(visible && !animateInitial) }
    if (!motion) {
        if (visible) Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { content() }
        return
    }
    visibility.targetState = visible
    // Leave a fully collapsed row cheap to measure while retaining its key and history position.
    if (!visible && !visibility.currentState && visibility.isIdle) return
    androidx.compose.animation.AnimatedVisibility(
        visibleState = visibility,
        enter = androidx.compose.animation.expandVertically(tween(240, easing = AwEase), expandFrom = Alignment.Top) +
            androidx.compose.animation.fadeIn(tween(180, delayMillis = 60)),
        exit = if (instantExit) androidx.compose.animation.ExitTransition.None
            else androidx.compose.animation.shrinkVertically(tween(200, easing = AwEase), shrinkTowards = Alignment.Top) +
                androidx.compose.animation.fadeOut(tween(120)),
    ) { Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { content() } }
}

/** The compact Steps chip; [onToggle] opens or closes its step list in place. */
@Composable
internal fun StepsChip(icon: ActivityIcon, label: String, shimmer: Boolean, expanded: Boolean, description: String,
    opensDetails: Boolean = false, onToggle: () -> Unit) {
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val motion = !LocalMotionPaused.current && android.animation.ValueAnimator.areAnimatorsEnabled()
    val privacy = LocalPrivacyMask.current
    val turn by androidx.compose.animation.core.animateFloatAsState(
        if (expanded && !opensDetails) 90f else 0f, tween(if (motion) 220 else 0, easing = AwEase), label = "steps chevron")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 26.dp)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button,
                onClickLabel = if (opensDetails) "Open activity details" else if (expanded) "Collapse steps" else "Expand steps",
                onClick = onToggle)
            .semantics(mergeDescendants = true) {
                contentDescription = if (privacy) "Activity details" else description
                if (!opensDetails) stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
            .pressScale(interactions, 0.98f, Aw.PillShape)
            .padding(horizontal = 2.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (opensDetails) Box(Modifier.size(4.dp).background(if (shimmer) Aw.Working else Aw.TextTertiary, CircleShape))
        else ActivityStepIcon(icon, Modifier.size(12.dp))
        if (LocalPrivacyMask.current) MaskedTextBlock(label, singleLine = true, lineHeight = 9.dp, modifier = Modifier.weight(1f, fill = false))
        else Text(label, Modifier.weight(1f, fill = false),
            style = AwType.Caption.copy(color = if (shimmer) Aw.Working else Aw.TextSecondary),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(13.dp).graphicsLayer { rotationZ = turn }, tint = Aw.TextSecondary)
    }
}

/** Consecutive repetitions share one visible row while the individual steps remain in history. */
internal data class ActivityStepRun(val first: ActivityStep, val count: Int = 1)

internal fun consecutiveActivityRuns(steps: List<ActivityStep>): List<ActivityStepRun> {
    val runs = mutableListOf<ActivityStepRun>()
    for (step in steps) {
        val last = runs.lastOrNull()
        if (last != null && last.first.turnId == step.turnId && last.first.icon == step.icon &&
            last.first.title == step.title && last.first.state == step.state) {
            runs[runs.lastIndex] = last.copy(count = last.count + 1)
        } else runs.add(ActivityStepRun(step))
    }
    return runs
}

/** Step rows; inside an opened chip they are bounded and show how each step ended. */
@Composable
internal fun StepRows(steps: List<ActivityStep>, working: Boolean, listed: Boolean, animateRunning: Boolean = true) {
    val (shown, hidden) = if (listed) boundedActivitySteps(steps) else steps to 0
    if (hidden > 0) Text(if (hidden == 1) "1 earlier step" else "$hidden earlier steps", style = AwType.Micro,
        modifier = Modifier.padding(start = 8.dp))
    val runs = remember(shown) { consecutiveActivityRuns(shown) }
    runs.forEach { run -> ActivityStepRunRow(run, working, listed, animateRunning) }
}

@Composable
internal fun ActivityStepRunRow(run: ActivityStepRun, working: Boolean, listed: Boolean, animateRunning: Boolean = true) {
    val step = run.first
    val running = working && step.state == ActivityState.RUNNING
    val title = if (!running && step.state == ActivityState.RUNNING) "${step.title} · status unavailable" else step.title
    val label = if (run.count > 1) "$title ×${run.count}" else title
    Row(Modifier.fillMaxWidth().padding(start = if (listed) 8.dp else 0.dp).semantics { stateDescription = label },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        // Inside an opened chip each step shows how it ended; a running or single step keeps its kind icon.
        if (listed && !running) StepOutcome(step.state, Modifier.size(15.dp))
        else ActivityStepIcon(step.icon, Modifier.size(18.dp))
        if (LocalPrivacyMask.current) MaskedTextBlock(label, maxLines = 2, lineHeight = 9.dp, modifier = Modifier.weight(1f))
        else if (running && animateRunning) ShimmerText(label, Modifier.weight(1f), fontSize = 12.5.sp, fontWeight = FontWeight.Normal, maxLines = 2)
        else Text(label, Modifier.weight(1f), style = AwType.Caption.copy(color = Aw.TextSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Done (or failed) is a green check; stopped, or no final status, a quiet dash. */
@Composable
private fun StepOutcome(state: ActivityState, modifier: Modifier) {
    when (state) {
        // A failed step looks finished, like on the desktop; real problems come through the agent's messages.
        ActivityState.COMPLETED, ActivityState.FAILED -> Icon(Icons.Rounded.Check, contentDescription = "Done", tint = Aw.Ready, modifier = modifier)
        else -> Icon(Icons.Rounded.Remove, contentDescription = "No result", tint = Aw.TextTertiary, modifier = modifier)
    }
}

/**
 * A finished turn folds its progress (assistant commentary and tool steps) into one Steps chip above its final reply.
 * Presentation only: the messages stay in the list (as empty rows while folded) so positions, quotes and speech are
 * unchanged. Questions, approvals, attachments, user turns and the final reply are never folded.
 */
internal data class TurnFold(
    val turnId: String,
    /** The chip sits after this message (the turn's user message) or, when null, before [beforeId]. */
    val afterId: String?,
    val beforeId: String,
    val hiddenIds: Set<String>,
    val steps: List<ActivityStep>,
) {
    val updates: Int get() = hiddenIds.size
    val summary: String get() = listOfNotNull(
        steps.takeIf { it.isNotEmpty() }?.let(::activityGroupSummary),
        updates.takeIf { it > 0 }?.let { if (it == 1) "1 update" else "$it updates" },
    ).joinToString(" · ")
}

internal fun ChatMessage.foldable(): Boolean = role == ChatRole.ASSISTANT && kind == ChatMessageKind.MESSAGE &&
    phase == ChatPhase.COMMENTARY && !needsAnswer && questions.isEmpty() && images.isEmpty()

internal fun finishedTurnFolds(messages: List<ChatMessage>, timeline: ActivityTimeline, liveTurns: Set<String> = emptySet()): Map<String, TurnFold> {
    val stepsByTurn = (timeline.before.values.flatten() + timeline.after.values.flatten())
        .groupBy { it.steps.first().turnId }.mapValues { (_, batches) -> batches.flatMap { it.steps } }
    return messages.groupBy { it.turnId }.mapNotNull { (turn, rows) ->
        if (turn in liveTurns) return@mapNotNull null
        rows.firstOrNull { it.role == ChatRole.ASSISTANT && it.kind == ChatMessageKind.MESSAGE && it.phase == ChatPhase.FINAL_ANSWER }
            ?: return@mapNotNull null
        val hidden = rows.filter { it.foldable() }.map { it.id }.toSet()
        val steps = stepsByTurn[turn].orEmpty()
        if (hidden.isEmpty() && steps.isEmpty()) return@mapNotNull null
        val first = rows.first()
        val afterId = first.id.takeIf { first.role == ChatRole.USER }
        val beforeId = rows.firstOrNull { it.role != ChatRole.USER }?.id ?: first.id
        turn to TurnFold(turn, afterId, beforeId, hidden, steps)
    }.toMap()
}
