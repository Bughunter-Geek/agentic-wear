package io.github.sirbughunter.agenticwear.ui

import android.animation.ValueAnimator
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState

internal class ChangelogBrowseState(
    val scroll: LazyListState,
    openSection: String? = null,
    expandedRelease: String? = null,
    selectedRelease: String? = null,
) {
    var openSection by mutableStateOf(openSection)
    var expandedRelease by mutableStateOf(expandedRelease)
    var selectedRelease by mutableStateOf(selectedRelease)
}

@Composable
internal fun rememberChangelogBrowseState(): ChangelogBrowseState {
    val scroll = rememberLazyListState()
    return rememberSaveable(saver = listSaver<ChangelogBrowseState, String>(
        save = { listOf(it.openSection.orEmpty(), it.expandedRelease.orEmpty(), it.selectedRelease.orEmpty()) },
        restore = { ChangelogBrowseState(scroll, it[0].ifEmpty { null }, it[1].ifEmpty { null }, it[2].ifEmpty { null }) },
    )) { ChangelogBrowseState(scroll) }
}

@Composable
internal fun ChangelogScreen(
    versionLabel: String,
    isPaired: Boolean,
    browse: ChangelogBrowseState,
    isSwipeBackground: Boolean,
    onOpenRelease: (ChangelogRelease) -> Unit,
    onOpenFeedback: () -> Unit,
    update: UpdateUiState = UpdateUiState(),
    onUpdateStatus: () -> Unit = {},
) {
    val pending = remember(update.release) { pendingReleases(update, BuildConfig.VERSION_CODE) }
    val status = updateStatusLine(update)
    val sections = remember(isPaired) { watchChangelogSections(isPaired) }
    val installed = remember(sections) {
        sections.firstNotNullOfOrNull { section ->
            section.releases.firstOrNull {
                it.matchesInstalled(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
            }
        }
    }
    // The swipe preview shows the same position without writing into the live list's scroll state.
    val scroll = if (isSwipeBackground) remember {
        LazyListState(browse.scroll.firstVisibleItemIndex, browse.scroll.firstVisibleItemScrollOffset)
    } else browse.scroll

    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwLazyColumn(state = scroll, topPadding = 28.dp, bottomPadding = 44.dp, spacing = 7.dp) {
            item(key = "header") {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        Modifier.size(34.dp).clip(CircleShape).background(Aw.AccentSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Aw.AccentText, modifier = Modifier.size(18.dp))
                    }
                    AwScreenTitle("What's new ✨")
                    Box(
                        Modifier
                            .clip(Aw.PillShape)
                            .background(Aw.SurfaceRaised)
                            .border(1.dp, Aw.Line, Aw.PillShape)
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text(
                            "$versionLabel · build ${BuildConfig.VERSION_CODE}",
                            style = AwType.Micro.copy(color = Aw.AccentText, fontWeight = FontWeight.SemiBold),
                        )
                    }
                    Text(
                        "🎉 New  ·  🔥 Cool  ·  ✨ Polish",
                        style = AwType.Micro,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (status != null) {
                item(key = "update-status") { UpdateStatusRow(update.stage, status, onUpdateStatus) }
                if (pending.isNotEmpty()) {
                    item(key = "pending-heading") { AwSectionLabel("Coming with the update") }
                    pending.forEach { releaseRow(it, browse, onOpenRelease) }
                }
            }
            if (installed != null) {
                item(key = "installed-heading") { AwSectionLabel("This build") }
                releaseRow(installed, browse, onOpenRelease)
            }
            item(key = "history-heading") { AwSectionLabel("Release history") }
            sections.forEach { section ->
                val expanded = browse.openSection == section.title
                if (section.releases.singleOrNull() == installed && installed != null) return@forEach

                item(key = "section:${section.title}") {
                    ChangelogDisclosure(
                        label = section.title,
                        expanded = expanded,
                        onClick = {
                            browse.openSection = if (expanded) null else section.title
                            browse.expandedRelease = null
                        },
                    )
                }
                if (expanded) {
                    section.releases.filterNot { it == installed }.forEach { release ->
                        releaseRow(release, browse, onOpenRelease)
                    }
                }
            }
            item(key = "footer") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clip(Aw.CardShape)
                        .background(Aw.Surface)
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Enjoying the updates? 🤩",
                        style = AwType.Row,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "Ideas and bug reports help make every build even better.",
                        style = AwType.Caption,
                        textAlign = TextAlign.Center,
                    )
                    AwPillButton(
                        label = "Leave feedback",
                        onClick = onOpenFeedback,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateStatusRow(stage: UpdateStage, status: String, onClick: () -> Unit) {
    val waiting = stage in setOf(UpdateStage.AVAILABLE, UpdateStage.DOWNLOADING, UpdateStage.READY)
    AwRowCard(onClick = onClick, minHeight = 48.dp) {
        Text(if (stage == UpdateStage.CURRENT) "✅" else if (waiting) "⬆️" else "🔄", fontSize = 14.sp)
        AwRowText(status, if (waiting) "Not installed yet · tap to update" else "Build ${BuildConfig.VERSION_CODE} installed",
            Modifier.weight(1f))
    }
}

/** On the Updates page: what the offered build changes, opened on request. */
@Composable
internal fun UpdateNotesCard(releases: List<ChangelogRelease>) {
    var open by rememberSaveable(releases.first().buildCode) { mutableStateOf(false) }
    ChangelogDisclosure("What’s new in build ${releases.first().buildCode}", open) { open = !open }
    if (open) releases.forEach { release ->
        if (releases.size > 1) AwSectionLabel(release.label)
        release.items.forEach { ChangelogItemCard(it) }
    }
}

@Composable
private fun ChangelogDisclosure(
    label: String,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(Aw.CardShape)
            .background(Aw.SurfaceRaised)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, style = AwType.Row, modifier = Modifier.weight(1f))
        Icon(
            if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = Aw.TextTertiary,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun LazyListScope.releaseRow(
    release: ChangelogRelease,
    browse: ChangelogBrowseState,
    onOpenRelease: (ChangelogRelease) -> Unit,
) {
    item(key = "release:${release.label}") {
        val expanded = browse.expandedRelease == release.label
        ChangelogReleaseRow(
            release = release,
            expanded = expanded,
            onToggleHighlights = { browse.expandedRelease = if (expanded) null else release.label },
            onOpen = { onOpenRelease(release) },
        )
    }
}

@Composable
private fun ChangelogReleaseRow(
    release: ChangelogRelease,
    expanded: Boolean,
    onToggleHighlights: () -> Unit,
    onOpen: () -> Unit,
) {
    val highlights = remember(release) { release.headlineItems }
    val motion = !LocalMotionPaused.current && ValueAnimator.areAnimatorsEnabled()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Aw.CardShape)
            .background(Aw.Surface)
            .clickable(role = Role.Button, onClickLabel = "Open full release notes", onClick = onOpen)
            .then(if (motion) Modifier.animateContentSize(tween(220, easing = AwEase)) else Modifier)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(release.label, style = AwType.Row)
                if (!expanded) {
                    val more = if (highlights.size > 1) " · +${highlights.size - 1} more" else ""
                    Text(highlights.first().title + more, style = AwType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            AwCircleButton(
                icon = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (expanded) "Hide highlights for ${release.label}" else "Show highlights for ${release.label}",
                onClick = onToggleHighlights,
                modifier = Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
                size = 30.dp,
                bordered = false,
            )
        }
        if (expanded) {
            Column(
                Modifier.padding(end = 8.dp, bottom = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                highlights.forEach { feature ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(feature.kind.emoji, fontSize = 11.sp)
                        Text(feature.title, style = AwType.Caption, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChangelogReleaseScreen(
    releaseLabel: String?,
    isPaired: Boolean,
    onBack: () -> Unit,
    update: UpdateUiState = UpdateUiState(),
) {
    val release = remember(releaseLabel, isPaired, update.release) {
        pendingReleases(update, BuildConfig.VERSION_CODE).firstOrNull { it.label == releaseLabel }
            ?: watchChangelogSections(isPaired).firstNotNullOfOrNull { section ->
                section.releases.firstOrNull { it.label == releaseLabel }
            }
    }
    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwLazyColumn(topPadding = 30.dp, bottomPadding = 44.dp, spacing = 7.dp) {
            item(key = "version") { AwScreenTitle(release?.label ?: "Release notes unavailable") }
            if (release != null) {
                items(release.items, key = { it.title }) { ChangelogItemCard(it) }
            }
            item(key = "back") { AwPillButton("Back to releases", onBack) }
        }
    }
}

@Composable
private fun ChangelogItemCard(item: ChangelogItem) {
    val badgeBg = when (item.kind) {
        ChangelogKind.BIG -> Aw.AccentSoft
        ChangelogKind.COOL -> Aw.Working.copy(alpha = 0.16f)
        ChangelogKind.POLISH -> Aw.Ready.copy(alpha = 0.16f)
    }
    val cardBorder = if (item.kind == ChangelogKind.BIG) {
        Modifier.border(1.dp, Aw.AccentSoft, Aw.CardShape)
    } else Modifier
    Row(
        Modifier
            .fillMaxWidth()
            .clip(Aw.CardShape)
            .background(Aw.Surface)
            .then(cardBorder)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            Modifier.size(26.dp).clip(CircleShape).background(badgeBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(item.kind.emoji, fontSize = 13.sp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.title, style = AwType.Row)
            Text(item.detail, style = AwType.Caption)
        }
    }
}
