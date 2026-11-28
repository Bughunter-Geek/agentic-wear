package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.unit.Dp
import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.QuestionMark
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.MAX_QUESTION_OPTIONS
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------------------------
// Permission text: the bridge sends exact, bounded text. It is shown verbatim, only laid out as
// a title, code wells, path rows and notes so a command or tool call reads at a glance.
// ---------------------------------------------------------------------------------------------

internal enum class PermissionBlockKind { Text, Code, Path, Note }

internal data class PermissionBlock(val kind: PermissionBlockKind, val text: String, val label: String? = null)

internal data class PermissionPresentation(val badge: String?, val title: String?, val blocks: List<PermissionBlock>)

private val PERMISSION_BLOCK_LABEL = Regex("^(Command|Directory|Parameters):$")
private val PERMISSION_INLINE_LABEL = Regex("^(Reason|Scope|Application): (.+)$")
private val PERMISSION_BADGES = setOf("Computer Use", "Elevated risk")

internal fun parsePermissionText(text: String): PermissionPresentation {
    val blocks = mutableListOf<PermissionBlock>()
    var badge: String? = null
    var title: String? = null
    val plain = mutableListOf<String>()
    var blockLabel: String? = null
    val blockLines = mutableListOf<String>()

    fun flushPlain() {
        val paragraph = plain.joinToString("\n").trim()
        plain.clear()
        if (paragraph.isEmpty()) return
        when {
            badge == null && title == null && blocks.isEmpty() && paragraph in PERMISSION_BADGES -> badge = paragraph
            title == null && blocks.isEmpty() && '\n' !in paragraph && paragraph.endsWith("?") -> title = paragraph
            else -> blocks += PermissionBlock(PermissionBlockKind.Text, paragraph)
        }
    }
    fun flushBlock() {
        val label = blockLabel ?: return
        val body = blockLines.joinToString("\n").trim('\n')
        blockLabel = null
        blockLines.clear()
        if (body.isBlank()) return
        blocks += PermissionBlock(if (label == "Directory") PermissionBlockKind.Path else PermissionBlockKind.Code, body, label)
    }

    text.trim().lines().forEach { raw ->
        val line = raw.trimEnd()
        val blockStart = PERMISSION_BLOCK_LABEL.matchEntire(line)
        val inline = PERMISSION_INLINE_LABEL.matchEntire(line)
        when {
            blockStart != null -> { flushPlain(); flushBlock(); blockLabel = blockStart.groupValues[1] }
            inline != null -> {
                flushPlain(); flushBlock()
                val (label, value) = inline.destructured
                blocks += when (label) {
                    "Scope" -> PermissionBlock(PermissionBlockKind.Note, line)
                    "Application" -> PermissionBlock(PermissionBlockKind.Path, value, label)
                    else -> PermissionBlock(PermissionBlockKind.Text, value, label)
                }
            }
            // Code keeps its blank lines; only another label ends it.
            blockLabel != null -> blockLines += raw
            line.isBlank() -> flushPlain()
            else -> plain += line
        }
    }
    flushPlain(); flushBlock()
    return PermissionPresentation(badge, title, blocks)
}

// ---------------------------------------------------------------------------------------------
// Shared pieces
// ---------------------------------------------------------------------------------------------

/** Fades and lifts an element in once per [id]; later recompositions and scrolling never replay it. */
@Composable
internal fun Modifier.revealOnce(id: String, order: Int = 0): Modifier {
    val paused = LocalMotionPaused.current
    var revealed by rememberSaveable(id) { mutableStateOf(paused || !ValueAnimator.areAnimatorsEnabled()) }
    val progress = remember(id) { Animatable(if (revealed) 1f else 0f) }
    LaunchedEffect(id) {
        if (!revealed) {
            delay(order * 55L)
            progress.animateTo(1f, tween(340, easing = AwEase))
            revealed = true
        }
    }
    return graphicsLayer {
        val p = progress.value
        alpha = p
        translationY = (1f - p) * 10.dp.toPx()
    }
}

/** Rises in from below with a slight overshoot, once per [id]: a sent message, an approval card. */
@Composable
internal fun Modifier.riseOnce(id: String, distance: Dp = 24.dp, fromScale: Float = .96f): Modifier {
    val paused = LocalMotionPaused.current
    var risen by rememberSaveable(id) { mutableStateOf(paused || !ValueAnimator.areAnimatorsEnabled()) }
    val progress = remember(id) { Animatable(if (risen) 1f else 0f) }
    LaunchedEffect(id) {
        if (!risen) {
            progress.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 1f, stiffness = 380f))
            risen = true
        }
    }
    return graphicsLayer {
        val p = progress.value
        alpha = p.coerceIn(0f, 1f)
        translationY = (1f - p) * distance.toPx()
        val scale = fromScale + (1f - fromScale) * p
        scaleX = scale; scaleY = scale
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
    }
}

/** Tinted icon disc, status label and an optional trailing scope chip. */
@Composable
private fun PromptHeader(icon: ImageVector, label: String, tint: Color, modifier: Modifier = Modifier, chip: String? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(tint.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(7.dp))
        Text(label, color = tint, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (chip != null) {
            Text(
                chip, color = Aw.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                modifier = Modifier.clip(Aw.PillShape).background(Aw.SurfaceHigh).padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
    }
}

/** The request body: title, monospace code wells, path rows, notes. Every character of the source text stays visible. */
@Composable
internal fun PermissionDetail(presentation: PermissionPresentation, modifier: Modifier = Modifier, compact: Boolean = false) {
    // Compact (a resolved card): the title plus the command, or the first line of text when there is neither.
    val blocks = if (!compact) presentation.blocks else presentation.blocks.filter { it.kind == PermissionBlockKind.Code }.take(1)
        .ifEmpty { if (presentation.title == null) presentation.blocks.take(1) else emptyList() }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        presentation.badge?.takeIf { !compact }?.let { badge ->
            val elevated = badge == "Elevated risk"
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (elevated) Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Aw.ErrorText, modifier = Modifier.size(12.dp))
                Text(badge, color = if (elevated) Aw.ErrorText else Aw.TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        val maskText = LocalPrivacyMask.current
        presentation.title?.let {
            if (maskText) MaskedTextBlock(it, maxLines = 2, lineHeight = 11.dp)
            else Text(it, style = AwType.Title.copy(fontSize = 13.5.sp, lineHeight = 17.5.sp), maxLines = if (compact) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis)
        }
        blocks.forEach { block ->
            when (block.kind) {
                PermissionBlockKind.Code -> CodeWell(block, maxLines = if (compact) 2 else null)
                PermissionBlockKind.Path -> PathRow(block)
                PermissionBlockKind.Note -> if (maskText) MaskedTextBlock(block.text, maxLines = 2, lineHeight = 8.dp) else Text(block.text, style = AwType.Micro.copy(lineHeight = 13.5.sp), maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                PermissionBlockKind.Text -> if (maskText) MaskedTextBlock(block.text, maxLines = 3, lineHeight = 9.dp) else Text(
                    buildAnnotatedString {
                        block.label?.let { withStyle(SpanStyle(color = Aw.TextTertiary, fontWeight = FontWeight.SemiBold)) { append("$it: ") } }
                        append(block.text)
                    },
                    color = Aw.TextSecondary, fontSize = 12.sp, lineHeight = 16.sp,
                    maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private const val CODE_PREVIEW_LINES = 8

@Composable
private fun CodeWell(block: PermissionBlock, maxLines: Int?) {
    val lineCount = remember(block.text) { block.text.count { it == '\n' } + 1 }
    val collapsible = maxLines == null && lineCount > CODE_PREVIEW_LINES
    var expanded by rememberSaveable(block.text) { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Aw.Bg)
            .border(1.dp, Aw.Line, shape)
            .then(if (collapsible) Modifier.clickable(role = Role.Button, onClickLabel = if (expanded) "Show less" else "Show all") { expanded = !expanded } else Modifier)
            .animateContentSize(tween(260, easing = AwEase))
            .padding(horizontal = 9.dp, vertical = 7.dp),
    ) {
        block.label?.let { Text(it, color = Aw.TextTertiary, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = .4.sp) }
        if (LocalPrivacyMask.current) {
            MaskedTextBlock(block.text, maxLines = maxLines ?: 4, lineHeight = 9.dp, modifier = Modifier.padding(top = 3.dp))
        } else {
            // Display-only break opportunities after path/flag punctuation; semantics keep the original text.
            val displayText = remember(block.text) { block.text.replace(Regex("([/:=,.])(?=\\S)"), "$1\u200B") }
            Text(
                displayText,
                modifier = Modifier.semantics { contentDescription = block.text },
                color = Aw.Text,
                style = TextStyle(fontSize = 11.sp, lineHeight = 14.5.sp, fontFamily = FontFamily.Monospace, lineBreak = LineBreak.Simple),
                maxLines = maxLines ?: if (collapsible && !expanded) CODE_PREVIEW_LINES else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (collapsible) {
            Text(if (expanded) "Show less" else "Show all $lineCount lines", color = Aw.Working, fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun PathRow(block: PermissionBlock) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "${block.label ?: "Location"}: ${block.text}" },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(if (block.label == "Application") Icons.Rounded.Apps else Icons.Rounded.Folder, contentDescription = null,
            tint = Aw.TextTertiary, modifier = Modifier.padding(top = 1.dp).size(12.dp))
        if (LocalPrivacyMask.current) MaskedTextBlock(block.text, singleLine = true, lineHeight = 9.dp, modifier = Modifier.weight(1f))
        else Text(block.text, color = Aw.TextSecondary, fontSize = 11.sp, lineHeight = 14.5.sp,
            fontFamily = if (block.label == "Directory") FontFamily.Monospace else null)
    }
}

// ---------------------------------------------------------------------------------------------
// Permission card in a chat
// ---------------------------------------------------------------------------------------------

internal const val PERMISSION_CONFIRM_WINDOW_MS = 8_000L

private enum class PermissionPhase { Decide, Sending, Resolved, Elsewhere }

@Composable
internal fun PermissionCard(
    message: ChatMessage,
    approvalMode: ApprovalMode,
    pending: Boolean,
    onPermissionResponse: (ChatMessage, Boolean, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t3Command = message.approvalId?.startsWith("t3-approval:") == true
    val canRespond = message.canControl && !message.resolved && approvalMode == ApprovalMode.ALLOW_CONTROLS
    val showControls = canRespond || (message.lastOfferedControls == true && approvalMode == ApprovalMode.ALLOW_CONTROLS)
    val enabled = canRespond && !pending
    // The decision made on this watch, so the card can say Allowed / Declined instead of Resolved.
    var choice by rememberSaveable(message.id) { mutableStateOf<Boolean?>(null) }
    // Which remembered grant ("session" or "always") an allow carried, so the card can say what was saved.
    var grantChoice by rememberSaveable(message.id) { mutableStateOf<String?>(null) }
    var sheetOpen by rememberSaveable(message.id) { mutableStateOf(false) }
    // The sheet grows below the question. While it settles open, keep asking the list to scroll so every choice is on screen;
    // each request scrolls as far as the list can at that moment, and the last one lands after the animation has finished.
    val sheetRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(sheetOpen) { if (sheetOpen) repeat(5) { delay(110); sheetRequester.bringIntoView() } }
    var notConfirmed by rememberSaveable(message.id) { mutableStateOf(false) }
    // Keep "Sending…" until the message resolves; a decision still unconfirmed 8 s after nothing is in flight returns the buttons.
    LaunchedEffect(choice, pending, message.resolved, message.lastOfferedControls) {
        if (choice != null && !pending && !message.resolved && message.lastOfferedControls == null) { delay(PERMISSION_CONFIRM_WINDOW_MS); choice = null; grantChoice = null; notConfirmed = true }
    }
    val phase = when {
        message.resolved -> PermissionPhase.Resolved
        choice != null -> PermissionPhase.Sending
        showControls -> PermissionPhase.Decide
        else -> PermissionPhase.Elsewhere
    }
    val conversationScope = message.approvalScope == "conversation"
    val presentation = remember(message.text) { parsePermissionText(message.text) }
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val stateLabel = when (phase) {
        PermissionPhase.Resolved -> when (choice) { true -> choiceForGrant(grantChoice).remembered; false -> "Declined"; null -> "Resolved" }
        PermissionPhase.Sending -> if (choice == true) "Allowing…" else "Declining…"
        PermissionPhase.Decide -> "Approval needed"
        PermissionPhase.Elsewhere -> "Open on computer"
    }
    val accent = when {
        phase == PermissionPhase.Resolved && choice == false -> Aw.TextSecondary
        phase == PermissionPhase.Resolved -> Aw.ReadyText
        else -> Aw.Attention
    }
    val border by animateColorAsState(
        when (phase) {
            PermissionPhase.Decide, PermissionPhase.Sending -> Aw.Attention.copy(alpha = .42f)
            PermissionPhase.Elsewhere -> Aw.Attention.copy(alpha = .22f)
            PermissionPhase.Resolved -> Aw.Line
        },
        tween(420, easing = AwEase), label = "permission border",
    )
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (phase == PermissionPhase.Resolved) Brush.verticalGradient(listOf(Aw.Surface, Aw.Surface))
                else Brush.verticalGradient(0f to Aw.AttentionSurface, .55f to Aw.Surface),
            )
            .border(1.dp, border, shape)
            .then(if (phase == PermissionPhase.Resolved) Modifier.clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded } else Modifier)
            .animateContentSize(tween(300, easing = AwEase))
            .semantics {
                stateDescription = stateLabel
                contentDescription = permissionRequestContentDescription(stateLabel, message.text)
                liveRegion = LiveRegionMode.Polite
            }
            .padding(start = 11.dp, end = 11.dp, top = 9.dp, bottom = 10.dp),
    ) {
        PromptHeader(
            icon = when {
                phase == PermissionPhase.Resolved && choice == false -> Icons.Rounded.Close
                phase == PermissionPhase.Resolved -> Icons.Rounded.Check
                phase == PermissionPhase.Elsewhere -> Icons.Rounded.Laptop
                else -> Icons.Rounded.Security
            },
            label = stateLabel,
            tint = accent,
            chip = if (phase == PermissionPhase.Resolved || phase == PermissionPhase.Elsewhere) null else if (conversationScope) "This chat" else when (grantChoice) { "session" -> "Session"; "always" -> "Always"; else -> "Once" },
        )
        Spacer(Modifier.height(8.dp))
        if (t3Command) {
            // Exact text, never parsed. Pieces from the bridge are used only when they reproduce that text exactly; otherwise it is shown whole.
            val layout = remember(message.text, message.approvalTitle, message.approvalSource) { approvalLayout(message) }
            if (layout != null) ApprovalQuestion(layout)
            else Text(message.text, color = Aw.TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        } else PermissionDetail(presentation, compact = phase == PermissionPhase.Resolved && !expanded)
        AnimatedContent(
            targetState = phase,
            transitionSpec = {
                (fadeIn(tween(220, delayMillis = 80)) togetherWith fadeOut(tween(120)))
                    .using(SizeTransform(clip = false) { _, _ -> tween(300, easing = AwEase) })
            },
            contentAlignment = Alignment.Center,
            label = "permission actions",
        ) { target ->
            when (target) {
                PermissionPhase.Decide -> Column(Modifier.fillMaxWidth().padding(top = 7.dp).bringIntoViewRequester(sheetRequester), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    // One place makes a decision: [grant] is "session" or "always" only for an allow the bridge offered it on.
                    val decide = decide@{ approve: Boolean, grant: String? ->
                        if (!enabled || choice != null || phase != PermissionPhase.Decide) return@decide
                        haptics.performHapticFeedback(if (approve) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
                        choice = approve; grantChoice = grant; notConfirmed = false; sheetOpen = false
                        onPermissionResponse(message, approve, grant)
                    }
                    val allow = { decide(true, null) }
                    val decline = { decide(false, null) }
                    // Only a T3 card carries grants, and only the ones T3 itself listed.
                    val grants = if (t3Command) message.approvalGrants else emptyList()
                    val allowLabel = if (conversationScope) "Allow for this chat" else if (t3Command) "Allow once" else "Allow"
                    if (notConfirmed && !sheetOpen) Text(if (t3Command) "Unconfirmed. Check T3 Code; do not retry." else "Not confirmed, try again", color = Aw.Attention, style = AwType.Micro, modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), textAlign = TextAlign.Center)
                    val narrow = LocalConfiguration.current.screenWidthDp < 210
                    if (grants.isNotEmpty() && sheetOpen) {
                        ApprovalSheet(grants, enabled = enabled, forCommand = message.approvalTitle == null, onChoose = { grant -> decide(true, grant) }, onBack = { sheetOpen = false })
                    } else if (grants.isNotEmpty()) {
                        // Allow once with a ⌃: hold it for "This session", or open every choice T3 offered.
                        if (narrow) {
                            SplitAllowPill(enabled, "session" in grants, allow, { decide(true, "session") }, { sheetOpen = true }, Modifier.fillMaxWidth())
                            AwPillButton("Decline", decline, enabled = enabled, icon = Icons.Rounded.Close, modifier = Modifier.fillMaxWidth(), touchHeight = 48.dp)
                        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            // A text "Decline" does not fit beside the split pill on a 454 px screen (it read "Declin"), so this uses the
                            // same round ✕ as the full-screen alert, which leaves "Allow once" and "This session" their room.
                            AwCircleButton(Icons.Rounded.Close, "Decline", decline, size = 44.dp, container = Aw.SurfaceHigh, enabled = enabled)
                            SplitAllowPill(enabled, "session" in grants, allow, { decide(true, "session") }, { sheetOpen = true }, Modifier.weight(1f))
                        }
                    } else if (conversationScope || narrow) {
                        // Side-by-side pills truncate "Decline" on small screens; stack them there instead.
                        AwPillButton(allowLabel, allow, primary = true, enabled = enabled, icon = Icons.Rounded.Check, modifier = Modifier.fillMaxWidth(), touchHeight = 48.dp)
                        AwPillButton("Decline", decline, enabled = enabled, icon = Icons.Rounded.Close, modifier = Modifier.fillMaxWidth(), touchHeight = 48.dp)
                    } else if (t3Command) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        // "Allow once" wrapped and clipped to "Allow" in a half-width pill, so a T3 card gives it the width beside a round ✕.
                        AwCircleButton(Icons.Rounded.Close, "Decline", decline, size = 44.dp, container = Aw.SurfaceHigh, enabled = enabled)
                        AwPillButton(allowLabel, allow, primary = true, enabled = enabled, modifier = Modifier.weight(1f), touchHeight = 48.dp)
                    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AwPillButton("Decline", decline, enabled = enabled, modifier = Modifier.weight(1f), touchHeight = 48.dp)
                        AwPillButton(allowLabel, allow, primary = true, enabled = enabled, modifier = Modifier.weight(1f), touchHeight = 48.dp)
                    }
                }
                PermissionPhase.Sending -> Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShimmerText(if (choice == true) "Sending approval" else "Sending decline", fontSize = 11.5.sp)
                }
                PermissionPhase.Elsewhere -> Row(
                    Modifier.fillMaxWidth().padding(top = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(Icons.Rounded.Laptop, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.padding(top = 1.dp).size(12.dp))
                    Text(
                        if (t3Command) "Check this exact request in T3 Code. A decision attempt is not delivery or execution confirmation." else if (message.canControl) "Alert only · decide in Codex, or allow watch controls in Settings" else "Open this chat in Codex on your Mac to review this permission",
                        style = AwType.Micro.copy(lineHeight = 13.5.sp),
                    )
                }
                PermissionPhase.Resolved -> Spacer(Modifier.fillMaxWidth())
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Agent question
// ---------------------------------------------------------------------------------------------

/** The agent's question with numbered answers and a free-text Answer row. Collapses away once answered. */
@Composable
internal fun QuestionPrompt(
    message: ChatMessage,
    visible: Boolean,
    enabled: Boolean,
    asker: String,
    onAnswer: (ChatMessage, String) -> Unit,
    onReply: (ChatMessage) -> Unit,
) {
    val question = message.questions.firstOrNull() ?: return
    // No expand on enter: the chat snaps to its end in one measure pass, so this must arrive at full height.
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(160)) + shrinkVertically(tween(280, easing = AwEase), shrinkTowards = Alignment.Top),
        label = "question",
    ) {
        var chosen by remember(message.id, message.questionItemId) { mutableStateOf<String?>(null) }
        LaunchedEffect(chosen) { if (chosen != null) { delay(1_500); chosen = null } }
        val shape = RoundedCornerShape(20.dp)
        val options = question.options.take(MAX_QUESTION_OPTIONS)
        Column(
            Modifier
                .padding(top = 10.dp)
                .revealOnce("question:${message.id}")
                .fillMaxWidth()
                .clip(shape)
                .background(Brush.verticalGradient(0f to questionSurface(), .6f to Aw.Surface))
                .border(1.dp, Aw.Working.copy(alpha = .26f), shape)
                .padding(start = 8.dp, end = 8.dp, top = 9.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            PromptHeader(Icons.Rounded.QuestionMark, question.header ?: "$asker asks", Aw.Working, modifier = Modifier.padding(horizontal = 3.dp))
            if (LocalPrivacyMask.current) MaskedTextBlock(question.title, maxLines = 3, lineHeight = 10.dp, modifier = Modifier.padding(horizontal = 3.dp, vertical = 3.dp))
            else MarkdownMessageText(question.title, color = Aw.Text, accent = Aw.Text, codeBackground = Aw.SurfaceRaised,
                fontSize = 13.5.sp, lineHeight = 18.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 3.dp))
            options.forEachIndexed { index, option ->
                QuestionOption(
                    number = index + 1,
                    label = option,
                    detail = question.details.getOrNull(index)?.takeIf { it.isNotBlank() },
                    selected = chosen == option,
                    enabled = enabled && chosen == null,
                    modifier = Modifier.revealOnce("question:${message.id}:$index", order = index + 1),
                ) { chosen = option; onAnswer(message, option) }
            }
            // Some T3 questions accept only their listed answers.
            if (question.ownWords || options.isEmpty()) AnswerInOwnWords(
                primary = options.isEmpty(),
                enabled = enabled && chosen == null,
                modifier = Modifier.revealOnce("question:${message.id}:reply", order = options.size + 1),
            ) { onReply(message) }
        }
    }
}

/** Question card tint: the working blue over the theme surface, so it follows every theme. */
private fun questionSurface(): Color =
    Aw.Working.copy(alpha = if (AwTheme.isLight) 0.10f else 0.14f).compositeOver(Aw.Surface)

/** The question being answered, quoted above an answer draft. */
@Composable
internal fun QuestionContext(question: String, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(questionSurface())
            .height(IntrinsicSize.Min)
            .semantics(mergeDescendants = true) { contentDescription = "Answering: $question" },
    ) {
        Box(Modifier.fillMaxHeight().width(3.dp).background(Aw.Working.copy(alpha = .7f)))
        Column(Modifier.padding(horizontal = 9.dp, vertical = 6.dp)) {
            Text("Answering", color = Aw.Working, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            if (LocalPrivacyMask.current) MaskedTextBlock(question, maxLines = 2, lineHeight = 9.dp)
            else Text(question, color = Aw.TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun QuestionOption(number: Int, label: String, detail: String?, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    val container by animateColorAsState(if (selected) Aw.Primary else Aw.SurfaceRaised, tween(180), label = "option fill")
    val content by animateColorAsState(if (selected) Aw.OnPrimary else Aw.Text, tween(180), label = "option text")
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .pressScale(interactions, .97f, RoundedCornerShape(14.dp))
            .graphicsLayer { alpha = if (enabled || selected) 1f else .5f }
            .clip(RoundedCornerShape(14.dp))
            .background(container)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm); onClick()
            }
            .semantics { contentDescription = "Answer $number: $label" + (detail?.let { ". $it" } ?: "") }
            .padding(start = 7.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(if (selected) Aw.OnPrimary.copy(alpha = .1f) else Aw.SurfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = content, modifier = Modifier.size(13.dp))
            else Text("$number", color = Aw.TextSecondary, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.weight(1f)) {
            if (LocalPrivacyMask.current) {
                MaskedTextBlock(label, maxLines = 2, lineHeight = 9.dp, color = content)
            } else {
                Text(label, color = content, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, maxLines = 4,
                    overflow = TextOverflow.Ellipsis)
                // What the option does, as T3 explains it under each choice.
                if (detail != null) Text(detail, color = content.copy(alpha = .62f), fontSize = 10.5.sp, lineHeight = 13.sp, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 1.dp))
            }
        }
    }
}

@Composable
private fun AnswerInOwnWords(primary: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (primary) 42.dp else 40.dp)
            .pressScale(interactions, .97f, shape)
            .graphicsLayer { alpha = if (enabled) 1f else .5f }
            .clip(shape)
            .background(if (primary) Aw.Primary else Color.Transparent)
            .then(if (primary) Modifier else Modifier.border(1.dp, Aw.Line, shape))
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate); onClick()
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        val tint = if (primary) Aw.OnPrimary else Aw.TextSecondary
        Icon(Icons.Rounded.Mic, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        Text(if (primary) "Answer" else "Answer in your words", color = tint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, textAlign = TextAlign.Center)
    }
}

// ---------------------------------------------------------------------------------------------
// Full-screen decision bar (Alert screen): the Wear OS dialog pattern, always within reach.
// ---------------------------------------------------------------------------------------------

@Composable
internal fun BoxScope.DecisionBar(enabled: Boolean, onDecline: () -> Unit, onAllow: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(84.dp)
            .background(Brush.verticalGradient(0f to Color.Transparent, .42f to Aw.Bg.copy(alpha = .94f), 1f to Aw.Bg)),
    )
    Row(
        Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AwCircleButton(Icons.Rounded.Close, "Decline", onClick = { haptics.performHapticFeedback(HapticFeedbackType.Reject); onDecline() },
            size = 50.dp, container = Aw.SurfaceHigh, enabled = enabled)
        AwCircleButton(Icons.Rounded.Check, "Allow", onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onAllow() },
            size = 50.dp, container = Aw.Primary, content = Aw.OnPrimary, enabled = enabled, bordered = false)
    }
}
