package io.github.sirbughunter.agenticwear.ui

import androidx.compose.material.icons.rounded.Download
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.QuestionMark
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.data.AppPreferences
import io.github.sirbughunter.agenticwear.live.LiveVoiceColour
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.SessionStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date

/** The three Chats filters. Past, Scheduled and Activity were retired: their chats stay in All, Activity is behind the Home bell. */
private val TaskViews = listOf("All", "Priority", "Pinned")

/** An explicit caller choice wins, then the filter the user last picked, then "All". Unknown or retired names are ignored. */
internal fun startingSessionView(requested: String?, saved: String?): String =
    listOfNotNull(requested, saved).firstOrNull { it in TaskViews } ?: "All"

/** Chats from the paired host; the separate account dot remains explicit. */
@Composable
internal fun SessionsScreen(
    state: WearUiState,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit,
    initialGroup: String? = null,
    activity: List<AgentAlert>? = null,
    onOpenActivity: ((AgentAlert) -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    onActivity: (() -> Unit)? = null,
    palette: OrbPalette = LiveVoiceColour.TEAL.orbPalette(),
) {
    val context = LocalContext.current
    val preferences = remember(context) { AppPreferences(context) }
    // The view the user last picked stays the default on every visit; "All" is only the first-run start.
    var group by rememberSaveable { mutableStateOf(startingSessionView(initialGroup, preferences.sessionsView)) }
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searchActive = query.isNotBlank()
    val alerts = remember(activity, group) { (activity ?: AppPreferences(context).alertHistory()).asReversed() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val localActivity by remember(preferences) { preferences.observeChatActivity() }
        .collectAsStateWithLifecycle(initialValue = remember(preferences) { preferences.chatActivity() })
    val lastOpened = localActivity.lastOpened
    val listVisible = state.screen == WearScreen.SESSIONS
    val clockTick by remember(listVisible) {
        if (listVisible) sessionListClock() else flowOf(System.currentTimeMillis())
    }.collectAsStateWithLifecycle(initialValue = System.currentTimeMillis())
    // A newly received activity timestamp must not be compared with a minute-old frame clock.
    val interactions = localActivity.interactions
    val now = remember(clockTick, state.sessions, localActivity, alerts) { maxOf(clockTick, System.currentTimeMillis()) }
    val ordered = remember(state.sessions, lastOpened, now, interactions) { newestSessions(state.sessions, lastOpened, now, interactions) }
    val priority = remember(ordered, group, searchActive, alerts, lastOpened, now, interactions) {
        if (!searchActive && group == "Priority") prioritySessions(ordered, alerts, lastOpened, now, interactions) else emptyList()
    }
    // A typed query searches every chat and overrides the selected view until it is cleared.
    val index = remember(ordered) { SessionSearchIndex(ordered) }
    val results = remember(index, query) { if (searchActive) index.search(query) else emptyList() }
    val filtered = remember(ordered, group, priority, searchActive) {
        when {
            searchActive -> emptyList()
            group == "Priority" -> priority.map { it.session }
            group == "Pinned" -> ordered.filter { it.pinned }
            else -> ordered
        }
    }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwLazyColumn(state = listState) {
            item(key = "title") {
                // Refresh, the title and Settings. The 32 dp circles keep 48 dp touch boxes that overlap the title by 8 dp.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
                    RefreshCircleButton(
                        refreshing = state.sessionsRefreshing, enabled = state.isPaired,
                        badge = if (state.sessionsRefreshError != null) Aw.ErrorText else null, onRefresh = onRefresh,
                    )
                    Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Text(if (searchActive) "Search" else "Chats", style = AwType.Title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (onSettings != null) AwCircleButton(Icons.Rounded.Settings, "Settings", onSettings, size = 32.dp)
                    else Spacer(Modifier.size(48.dp))
                }
            }
            if (state.sessionsRefreshError != null) item(key = "refresh-error") {
                Text(state.sessionsRefreshError, style = AwType.Caption, color = Aw.ErrorText, textAlign = TextAlign.Center,
                    modifier = Modifier.animateItem(fadeInSpec = tween(260), placementSpec = null, fadeOutSpec = tween(180)))
            }
            item(key = "search") {
                SessionSearchBar(
                    query = query, open = searchOpen,
                    onQueryChange = { query = it; searchOpen = true },
                    onOpen = { searchOpen = true },
                    onClose = { query = ""; searchOpen = false; scope.launch { listState.scrollToItem(0) } },
                )
            }
            if (!searchActive) item(key = "filters") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
                    TaskViews.forEach { name ->
                        FilterChip(name, group == name) {
                            if (group != name) {
                                group = name
                                preferences.sessionsView = name
                                scope.launch { listState.scrollToItem(0) }
                            }
                        }
                    }
                }
            }
            if (searchActive) {
                if (results.isEmpty()) item(key = "search-empty") {
                    BoundaryNote("No matching chats", "Try a word from the title, Mac, Cloud or a model name.")
                } else items(results, key = { "hit:${it.id}" }) {
                    SessionRow(it, state.selectedThreadId, onSelect, modifier = glideModifier(), lastOpened = lastOpened[it.id], now = now, openFailed = chatOpenFailedInList(state, it))
                }
                item(key = "search-count") {
                    Text(
                        buildString {
                            append("${results.size} of ${if (ordered.size == 1) "1 chat" else "${ordered.size} chats"}")
                            if (state.localInventoryComplete == false) append(" · Partial results; refresh to retry")
                            state.t3Problem?.let { append(" · T3 Code unavailable") }
                        },
                        style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            } else when (group) {
                else -> {
                    if (filtered.isEmpty()) {
                        item {
                            when (group) {
                                "Pinned" -> BoundaryNote("No pinned chats", "Open Codex on your Mac, then come back.")
                                "Priority" -> BoundaryNote("Nothing recent", "Your most recent chats appear here. Find every chat in All.")
                                else -> BoundaryNote("No chats yet", "Open Codex on your Mac, then come back.")
                            }
                        }
                    } else if (group == "Priority") {
                        items(priority, key = { it.session.id }) { SessionRow(it.session, state.selectedThreadId, onSelect, it.reason, glideModifier(), lastOpened[it.session.id], now, chatOpenFailedInList(state, it.session)) }
                    } else {
                        items(filtered, key = { it.id }) { SessionRow(it, state.selectedThreadId, onSelect,
                            reason = if (group == "All" && it.pinned) PriorityReason.PINNED else null, modifier = glideModifier(), lastOpened = lastOpened[it.id], now = now,
                            openFailed = chatOpenFailedInList(state, it)) }
                    }
                    if (group == "All" && state.t3Problem != null) item(key = "t3-problem") {
                        Text("T3 Code chats unavailable: ${state.t3Problem}", style = AwType.Micro, color = Aw.TextTertiary, textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 4.dp))
                    }
                    if (group == "All" && state.sessions.none { it.source == "dot" }) item(key = "dot") { Box(Modifier.padding(top = 6.dp)) { DotCard(palette) } }
                    item {
                        Text(
                            buildString {
                                append(if (filtered.size == 1) "1 chat" else "${filtered.size} chats")
                                if (state.localInventoryComplete == false) append(" · Partial results; refresh to retry")
                            },
                            style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
            item(key = "refresh") {
                val updated = state.sessionsUpdatedAtMillis.takeIf { it > 0 }?.let {
                    "Updated ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))}"
                } ?: "Not updated yet"
                Text(if (state.sessionsRefreshError != null) "Showing saved chats · $updated" else updated,
                    style = AwType.Micro, textAlign = TextAlign.Center)
            }
            if (onActivity != null || onSettings != null) item { Spacer(Modifier.height(4.dp)) }
            onActivity?.let { open -> item(key = "activity-link") { PlainLink("Activity", Icons.Rounded.NotificationsNone, open) } }
        }
    }
}

@Composable
private fun DotCard(palette: OrbPalette) {
    Text(
        "Your dot · Open your Dot in Chrome",
        style = AwType.Caption, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp).semantics { contentDescription = "Your dot. Open your Dot in Chrome on your Mac to show it here." },
    )
}

/**
 * The Chats refresh button. While a refresh runs, the arrow itself turns inside the unchanged circle; when it ends,
 * the arrow eases on to the next full turn instead of snapping back. Still in ambient mode and with reduced motion.
 */
@Composable
private fun RefreshCircleButton(refreshing: Boolean, enabled: Boolean, badge: androidx.compose.ui.graphics.Color?, onRefresh: () -> Unit) {
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val rotation = remember { androidx.compose.animation.core.Animatable(0f) }
    val still = LocalMotionPaused.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    LaunchedEffect(refreshing, still) {
        if (refreshing && !still) {
            while (true) rotation.animateTo(rotation.value + 360f,
                androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.LinearEasing))
        } else if (rotation.value % 360f != 0f) {
            val next = kotlin.math.ceil(rotation.value / 360f) * 360f
            if (still) rotation.snapTo(next)
            else rotation.animateTo(next, androidx.compose.animation.core.tween(420, easing = AwEase))
        }
    }
    Box(
        Modifier.size(48.dp)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled && !refreshing, role = Role.Button, onClick = onRefresh)
            .semantics { contentDescription = if (refreshing) "Refreshing chats" else "Refresh chats" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(32.dp).pressScale(interactions, 0.92f, CircleShape)
                .graphicsLayer { alpha = if (enabled) 1f else .45f }
                .clip(CircleShape).background(Aw.SurfaceRaised).border(1.dp, Aw.Line, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = Aw.Text,
                modifier = Modifier.size(14.4.dp).graphicsLayer { rotationZ = rotation.value })
        }
        if (badge != null) Box(
            Modifier.align(Alignment.Center).offset(x = 32.dp * 0.32f, y = -(32.dp * 0.32f)).size(9.dp)
                .clip(CircleShape).background(Aw.SurfaceRaised).padding(1.5.dp).clip(CircleShape).background(badge),
        )
    }
}

/** One Chats filter: the selected one is filled with the theme's primary colour. 48 dp tall touch area around a 30 dp pill. */
@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .clickable(interactionSource = interactions, indication = null, role = Role.Tab) {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn); onClick()
            }
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .height(30.dp)
                .pressScale(interactions, 0.95f, Aw.PillShape)
                .clip(Aw.PillShape)
                .background(if (selected) Aw.Primary else Aw.SurfaceHigh)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = if (selected) Aw.OnPrimary else Aw.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** Lets chat rows glide to a new place and fade in or out when the list reorders. */
private fun androidx.compose.foundation.lazy.LazyItemScope.glideModifier(): Modifier =
    Modifier.animateItem(fadeInSpec = tween(220), placementSpec = spring(stiffness = Spring.StiffnessMediumLow), fadeOutSpec = tween(160))

@Composable
private fun SessionRow(session: AgentSession, selectedId: String?, onSelect: (String) -> Unit, reason: PriorityReason? = null, modifier: Modifier = Modifier, lastOpened: Long? = null, now: Long = System.currentTimeMillis(), openFailed: Boolean = false) {
    val ageClock by remember(lastOpened, session.updatedAtMillis) {
        sessionRecencyClock(lastOpened, session.updatedAtMillis)
    }.collectAsStateWithLifecycle(initialValue = now)
    val recency = sessionRecencyLabel(session, lastOpened, maxOf(now, ageClock))
    val shortRecency = listOfNotNull(lastOpened?.takeIf { it in 1..now }, session.updatedAtMillis.takeIf { it in 1..now }).maxOrNull()
        ?.let { shortAgo(it, now) }
    val desktopSecret = session.needsDesktopSecret()
    val question = session.needsAnswer()
    // Any request waiting for the user (a permission, a question, a desktop secret) shows the amber approval light.
    val approval = session.needsApproval() || desktopSecret || question
    // Its last open failed and the bridge still cannot reach it: red, as in the chat itself.
    val failed = openFailed && !approval
    val meta = buildString {
        append(if (failed) "Couldn't open" else sessionActivityLabel(session))
        // "Approval", "Answer needed" and "Needs secret" already say the chat needs the user; "Needs you" would only repeat it.
        if (reason != null && reason != PriorityReason.WORKING && !(approval && reason == PriorityReason.NEEDS_YOU)) append(" · ").append(reason.label)
        if (session.ownedByWear) append(" · Watch")
        if (session.source == "t3") session.t3?.modelLabel?.let { append(" · ").append(it) }
    }
    // The chat grows out of this row when it opens.
    val origins = LocalChipBounds.current
    val bounds = remember { arrayOfNulls<androidx.compose.ui.geometry.Rect>(1) }
    AwRowCard(
        onClick = {
            bounds[0]?.let { origins?.row = session.id to it }
            onSelect(session.id)
        },
        selected = session.id == selectedId,
        modifier = modifier.onGloballyPositioned { bounds[0] = it.boundsInRoot() }.semantics(mergeDescendants = true) { contentDescription = "${session.title}, $meta, ${sessionAvailabilityLabel(session)}, $recency${sourceLabel(session.source)?.let { ", $it chat" }.orEmpty()}" },
    ) {
        StatusIndicator(if (approval) StatusKind.Approval else if (failed) StatusKind.Error else session.indicatorKind())
        val maskText = LocalPrivacyMask.current
        Column(Modifier.weight(1f)) {
            if (maskText) MaskedTextBlock(session.title, singleLine = true, lineHeight = 11.dp, modifier = Modifier.padding(vertical = 2.dp))
            else Text(session.title, style = AwType.Row, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (session.source == "dot") {
                    val context = LocalContext.current
                    val avatar = remember { DotAvatar.fromLabel(AppPreferences(context).dotAvatar) }
                    DotFigure(avatar, if (session.status == SessionStatus.ACTIVE) DotMood.THINKING else DotMood.IDLE, Modifier.size(13.dp))
                } else if (approval) Icon(if (desktopSecret) Icons.Rounded.Key else if (question) Icons.Rounded.QuestionMark else Icons.Rounded.GppMaybe,
                    contentDescription = null, tint = Aw.Attention, modifier = Modifier.size(12.dp))
                else Icon(sessionSourceIcon(session.source), contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(11.dp))
                Text(meta, color = if (approval) Aw.Attention else if (failed) Aw.ErrorText else session.status.textColor, fontSize = 10.5.sp, lineHeight = 13.sp,
                    fontWeight = if (approval || failed) FontWeight.SemiBold else null, modifier = Modifier.weight(1f, fill = false))
                // The time joins the end of the meta line, so a row is two lines instead of three.
                shortRecency?.let { Text("· $it", color = Aw.TextTertiary, fontSize = 10.5.sp, lineHeight = 13.sp, maxLines = 1) }
            }
        }
    }
}

internal enum class SessionSourceGlyph { MAC, CLOUD, DOT, T3 }

internal fun sessionSourceGlyph(source: String?): SessionSourceGlyph = when (source) {
    "cloud" -> SessionSourceGlyph.CLOUD
    "dot" -> SessionSourceGlyph.DOT
    "t3" -> SessionSourceGlyph.T3
    else -> SessionSourceGlyph.MAC
}

private fun sessionSourceIcon(source: String?) = when (sessionSourceGlyph(source)) {
    SessionSourceGlyph.CLOUD -> Icons.Rounded.Cloud
    SessionSourceGlyph.DOT -> Icons.Rounded.AutoAwesome
    SessionSourceGlyph.T3 -> Icons.Rounded.Terminal
    SessionSourceGlyph.MAC -> Icons.Rounded.Laptop
}

/** Compact relative time for list rows: now, 5m, 3h, 2d. */
internal fun shortAgo(millis: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = (now - millis).coerceAtLeast(0) / 60_000
    return when {
        minutes < 1 -> "now"
        minutes < 60 -> "${minutes}m"
        minutes < 24 * 60 -> "${minutes / 60}h"
        else -> "${minutes / (24 * 60)}d"
    }
}

@Composable
private fun BoundaryNote(title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = AwType.Row, textAlign = TextAlign.Center)
        Spacer(Modifier.height(3.dp))
        Text(body, style = AwType.Caption, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PlainLink(label: String, icon: ImageVector, onClick: () -> Unit) {
    AwRowCard(onClick = onClick, container = Color.Transparent, minHeight = 46.dp) {
        Spacer(Modifier.weight(1f))
        Icon(icon, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp))
        Text(label, color = Aw.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
    }
}

private data class AlertLook(val label: String, val color: Color, val surface: Color, val icon: ImageVector)

private fun AgentAlert?.look(readOnly: Boolean, decisionNeeded: Boolean): AlertLook = when (this?.kind) {
    AlertKind.COMPLETE -> AlertLook("Done", Aw.ReadyText, Aw.Ready.copy(alpha = .14f), Icons.Rounded.Check)
    AlertKind.PERMISSION -> AlertLook(if (decisionNeeded && !readOnly) "Decision needed" else "Permission requested", Aw.Attention, Aw.Attention.copy(alpha = .14f), Icons.Rounded.Security)
    AlertKind.ERROR -> AlertLook("Stopped", Aw.ErrorText, Aw.Error.copy(alpha = .14f), Icons.Rounded.ErrorOutline)
    AlertKind.QUESTION -> AlertLook("Question", Aw.Working, Aw.Working.copy(alpha = .14f), Icons.Rounded.QuestionMark)
    null -> AlertLook("Nothing yet", Aw.TextSecondary, Aw.SurfaceRaised, Icons.Rounded.NotificationsNone)
}

private fun AgentAlert.time(): String = alertTimeLabel(occurredAtMillis)

/** Today: now, 5m, 3h. Yesterday: "Yesterday 6:24 PM". Older: short date and time. */
internal fun alertTimeLabel(millis: Long, now: Long = System.currentTimeMillis()): String {
    val day = java.util.Calendar.getInstance().apply { timeInMillis = now; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))
    return when {
        millis >= day -> shortAgo(millis, now)
        millis >= day - 24 * 3_600_000L -> "Yesterday $time"
        else -> DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))
    }
}

@Composable
private fun ActivityRow(alert: AgentAlert, onClick: () -> Unit) {
    val look = alert.look(readOnly = true, decisionNeeded = false)
    AwRowCard(onClick = onClick, modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = "${look.label}, ${alert.time()}: ${alert.title}" }) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(look.surface), contentAlignment = Alignment.Center) {
            Icon(look.icon, contentDescription = null, tint = look.color, modifier = Modifier.size(14.dp))
        }
        val maskText = LocalPrivacyMask.current
        Column(Modifier.weight(1f)) {
            Text("${look.label} · ${alert.time()}", color = look.color, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            if (maskText) MaskedTextBlock(alert.title, singleLine = true, lineHeight = 10.dp, modifier = Modifier.padding(vertical = 2.dp))
            else Text(alert.title, style = AwType.Row, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A found app update, first in Activity: tap to download it, then to install it. */
@Composable
private fun UpdateActivityRow(label: String, update: UpdateUiState, onClick: () -> Unit) {
    val version = update.release?.versionName?.takeIf { it.isNotBlank() }
    AwRowCard(
        onClick = onClick,
        enabled = update.stage == UpdateStage.AVAILABLE || update.stage == UpdateStage.READY,
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = listOfNotNull("App update", label, version).joinToString(", ") },
    ) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(Aw.Ready.copy(alpha = .14f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Download, contentDescription = null, tint = Aw.ReadyText, modifier = Modifier.size(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(listOfNotNull("App update", version).joinToString(" · "), color = Aw.ReadyText, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(label, style = AwType.Row, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Activity: a found app update, then the last events this watch received, newest first. */
@Composable
internal fun ActivityScreen(update: UpdateUiState, onUpdate: () -> Unit, onOpen: (AgentAlert) -> Unit) {
    val context = LocalContext.current
    val alerts = remember { AppPreferences(context).alertHistory().asReversed() }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwLazyColumn {
            item { AwScreenTitle("Activity") }
            val updateStep = updateStepLabel(update)
            if (updateStep != null) item(key = "app-update") { UpdateActivityRow(updateStep, update, onUpdate) }
            if (alerts.isEmpty() && updateStep == null) item { BoundaryNote("No activity yet", "Task completions, errors and permission requests appear here.") }
            items(alerts, key = { it.eventId }) { alert -> ActivityRow(alert) { onOpen(alert) } }
            if (alerts.isNotEmpty()) item { Text("The last 20 events this watch received", style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp)) }
        }
    }
}

@Composable
internal fun AlertScreen(
    alert: AgentAlert?,
    readOnly: Boolean = false,
    approvalMode: ApprovalMode,
    pending: Boolean,
    onBack: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val canDecide = canRespondToAlert(alert, approvalMode, readOnly)
    val look = alert.look(readOnly, decisionNeeded = alert?.canControl == true && !alert.approvalId.isNullOrBlank())
    val permission = remember(alert?.eventId, alert?.detail) {
        alert?.takeIf { it.kind == AlertKind.PERMISSION }?.detail?.takeIf { it.isNotBlank() }?.let(::parsePermissionText)
    }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        val hasChat = alert != null && alert.threadId.isNotBlank()
        AwScrollColumn(topPadding = 30.dp, bottomPadding = if (canDecide) 82.dp else if (hasChat) 76.dp else 36.dp, spacing = 6.dp) {
            if (readOnly) Text("Past event · read only", style = AwType.Micro)
            if (canDecide) {
                // Deciding: an inline header leaves the request itself above the pinned decision buttons.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(look.icon, contentDescription = null, tint = look.color, modifier = Modifier.size(14.dp))
                    Text("${look.label} · ${alert!!.time()}", color = look.color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Box(Modifier.revealOnce("alert-icon:${alert?.eventId}").size(34.dp).clip(CircleShape).background(look.surface), contentAlignment = Alignment.Center) {
                    Icon(look.icon, contentDescription = null, tint = look.color, modifier = Modifier.size(18.dp))
                }
                Text(
                    buildString { append(look.label); alert?.let { append(" · ").append(it.time()) } },
                    color = look.color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                )
            }
            val maskText = LocalPrivacyMask.current
            if (maskText && alert != null) {
                MaskedTextBlock(alert.title, maxLines = if (canDecide) 1 else 2, singleLine = canDecide, lineHeight = 11.dp, centered = true)
            } else {
                Text(alert?.title ?: "Nothing to show", style = AwType.Title.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    textAlign = TextAlign.Center, maxLines = if (canDecide) 1 else 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.revealOnce("alert-title:${alert?.eventId}", order = 1))
            }
            if (permission != null) {
                Spacer(Modifier.height(2.dp))
                PermissionDetail(
                    permission,
                    Modifier
                        .revealOnce("alert-detail:${alert?.eventId}", order = 2)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Aw.Surface)
                        .border(1.dp, if (canDecide) Aw.Attention.copy(alpha = .3f) else Aw.Line, RoundedCornerShape(18.dp))
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                )
            } else if (maskText && alert != null) {
                MaskedTextBlock(alert.detail, maxLines = 4, lineHeight = 9.dp, centered = true)
            } else {
                Text(alert?.detail ?: "Agent alerts will appear here.", style = AwType.Caption.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    textAlign = TextAlign.Center, modifier = Modifier.revealOnce("alert-detail:${alert?.eventId}", order = 2))
            }
            if (canDecide) {
                Text("Decide below · this turn only", style = AwType.Micro, textAlign = TextAlign.Center)
                if (hasChat) {
                    AwRowCard(onClick = { onOpenChat(alert!!.threadId) }, enabled = !pending, container = Color.Transparent, minHeight = 44.dp) {
                        Spacer(Modifier.weight(1f)); Text("Open chat", style = AwType.Label.copy(color = Aw.Text)); Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        if (canDecide) {
            DecisionBar(enabled = !pending, onDecline = onDecline, onAllow = onApprove)
        } else if (hasChat) {
            AwEdgeButton("Open chat", onClick = { onOpenChat(alert!!.threadId) }, enabled = !pending)
        }
    }
}
