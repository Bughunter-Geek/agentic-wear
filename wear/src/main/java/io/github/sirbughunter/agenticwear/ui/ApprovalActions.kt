package io.github.sirbughunter.agenticwear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A tap runs [onTap]. Holding for [choice]'s time arms it (a buzz, and [onArmed] flips the label); lifting then runs
 * [onHold]. Moving away, or the card being scrolled, cancels everything, so a remembered grant never fires by accident.
 */
@Composable
private fun Modifier.tapOrHold(
    enabled: Boolean,
    choice: ApprovalChoice?,
    progress: Animatable<Float, AnimationVector1D>,
    onArmed: (Boolean) -> Unit,
    onHold: () -> Unit,
    onTap: () -> Unit,
): Modifier {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    return pointerInput(enabled, choice) {
        if (!enabled) return@pointerInput
        detectTapGestures(onPress = {
            var armed = false
            val timer = if (choice != null && choice.holdMs > 0L) scope.launch {
                progress.snapTo(0f)
                progress.animateTo(1f, tween(choice.holdMs.toInt(), easing = LinearEasing))
                armed = true
                onArmed(true)
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            } else null
            val released = tryAwaitRelease()
            timer?.cancel()
            onArmed(false)
            scope.launch { progress.snapTo(0f) }
            if (released) { if (armed) onHold() else onTap() }
        })
    }
}

/** "Allow once" and a ⌃ for the rest. Tap allows once; holding arms "This session" (when offered); ⌃ opens every choice. */
@Composable
internal fun SplitAllowPill(
    enabled: Boolean,
    sessionOffered: Boolean,
    onOnce: () -> Unit,
    onSession: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress = remember { Animatable(0f) }
    var armed by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    Row(
        modifier.height(44.dp).graphicsLayer { alpha = if (enabled) 1f else .45f }.clip(Aw.PillShape).background(Aw.Primary),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .tapOrHold(enabled, if (sessionOffered) ApprovalChoice.SESSION else null, progress, { armed = it }, onSession, onOnce)
                .semantics {
                    role = Role.Button
                    contentDescription = ApprovalChoice.ONCE.label
                    onClick(label = ApprovalChoice.ONCE.label) { if (enabled) onOnce(); true }
                    if (sessionOffered) customActions = listOf(CustomAccessibilityAction("Allow for this session") { if (enabled) onSession(); true })
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.matchParentSize().graphicsLayer { scaleX = progress.value; transformOrigin = TransformOrigin(0f, .5f) }.background(Aw.Attention.copy(alpha = .55f)))
            Text(if (armed) ApprovalChoice.SESSION.label else ApprovalChoice.ONCE.label, color = Aw.OnPrimary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        Box(Modifier.width(1.dp).height(22.dp).background(Aw.OnPrimary.copy(alpha = .18f)))
        Box(
            Modifier.width(38.dp).fillMaxHeight().clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onClickLabel = "More choices", onClick = onMore),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "More choices", tint = Aw.OnPrimary, modifier = Modifier.size(18.dp)) }
    }
}

/** Every choice T3 offered for this request: allow once by tap, the remembered grants by holding. */
@Composable
internal fun ApprovalSheet(grants: List<String>, enabled: Boolean, forCommand: Boolean, onChoose: (String?) -> Unit, onBack: () -> Unit) {
    val backPress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            Modifier.fillMaxWidth().pressScale(backPress, 0.97f, Aw.PillShape)
                .clickable(interactionSource = backPress, indication = null, role = Role.Button, onClickLabel = "Back", onClick = onBack).padding(vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(14.dp))
            Text("Allow…", color = Aw.TextTertiary, fontSize = 11.sp)
        }
        approvalChoices(grants).forEach { choice -> ChoiceRow(choice, enabled, if (forCommand && choice == ApprovalChoice.SESSION) "no more asking" else null) { onChoose(choice.grant) } }
    }
}

@Composable
private fun ChoiceRow(choice: ApprovalChoice, enabled: Boolean, holdHint: String?, onChoose: () -> Unit) {
    val progress = remember { Animatable(0f) }
    var armed by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf(false) }
    LaunchedEffect(hint) { if (hint) { delay(1_200); hint = false } }
    val holdOnly = choice.holdMs > 0L
    val permanent = choice == ApprovalChoice.ALWAYS
    val content = when { !holdOnly -> Aw.OnPrimary; permanent -> Aw.Attention; else -> Aw.Text }
    Box(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .graphicsLayer { alpha = if (enabled) 1f else .45f }
            .clip(Aw.PillShape)
            .background(if (holdOnly) Aw.SurfaceHigh else Aw.Primary)
            .then(if (permanent) Modifier.border(1.dp, Aw.Attention.copy(alpha = .55f), Aw.PillShape) else Modifier)
            .tapOrHold(enabled, if (holdOnly) choice else null, progress, { armed = it }, onChoose, if (holdOnly) ({ hint = true }) else onChoose)
            .semantics {
                role = Role.Button
                contentDescription = choice.label
                // Assistive technology activates deliberately, so it needs no hold.
                onClick(label = choice.label) { if (enabled) onChoose(); true }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.matchParentSize().graphicsLayer { scaleX = progress.value; transformOrigin = TransformOrigin(0f, .5f) }.background(Aw.Attention.copy(alpha = if (permanent) .3f else .22f)))
        // The label is measured first and never squeezed; the hint takes what is left, right-aligned, with a gap of at least 8 dp.
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text(choice.label, color = content, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                // A broader grant (a command's session covers every later command) says so under its label, so nothing is squeezed.
                if (holdHint != null) Text(holdHint, color = Aw.Attention, fontSize = 9.5.sp, lineHeight = 11.sp, maxLines = 1, softWrap = false)
            }
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    armed -> "release"
                    hint -> "keep holding"
                    !holdOnly -> "this request"
                    permanent -> "hold \u00b7 permanent"
                    else -> "hold"
                },
                color = if (!holdOnly) Aw.OnPrimary.copy(alpha = .6f) else Aw.TextTertiary, fontSize = 10.sp, lineHeight = 11.sp, maxLines = 2,   // wraps ("hold ·" / "permanent") rather than being cut
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f),
            )
        }
    }
}

/** The question in the bridge's own words, with quoted tool and app names in bold, then a quiet source line if it adds anything. */
@Composable
internal fun ApprovalQuestion(layout: ApprovalLayout) {
    if (LocalPrivacyMask.current) {
        MaskedTextBlock(layout.title, maxLines = 3, lineHeight = 10.dp)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val emphasis = remember(layout.title) { quotedSpans(layout.title) }
        Text(
            buildAnnotatedString {
                append(layout.title)
                emphasis.forEach { addStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Aw.Text), it.first, it.last + 1) }
            },
            style = AwType.Title.copy(fontSize = 13.5.sp, lineHeight = 17.5.sp),
        )
        layout.source?.let { Text(it, color = Aw.TextTertiary, fontSize = 11.sp, lineHeight = 14.5.sp) }
    }
}
