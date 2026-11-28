package io.github.sirbughunter.agenticwear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.AgentSession

/** A query longer than this is never useful on a watch keyboard. */
internal const val MAX_SEARCH_QUERY = 60

internal fun sanitizeSearchQuery(value: String): String =
    value.replace('\n', ' ').replace('\r', ' ').take(MAX_SEARCH_QUERY)

/** Everything a chat can be found by: its title, where it lives and the model (T3 chats: provider, model, project). */
internal fun sessionSearchText(session: AgentSession): String = buildString {
    append(session.title)
    append(' ')
    append(
        when (session.source) {
            "cloud" -> "Cloud ChatGPT"
            "dot" -> "Dot"
            "t3" -> "T3 Code"
            "automation" -> "Automation Scheduled Mac Codex"
            else -> "Mac Codex"
        },
    )
    session.cloud?.model?.takeIf { it.isNotBlank() }?.let { append(' ').append(it) }
    session.t3?.let { info ->
        append(' ').append(info.provider).append(' ').append(info.modelLabel).append(' ').append(info.model)
        info.project?.let { append(' ').append(it) }
    }
}

/**
 * Case-insensitive match where every word of the query must appear somewhere in the chat's search text,
 * in any order. A blank query matches everything; the input order (recency) is preserved.
 */
internal class SessionSearchIndex(private val sessions: List<AgentSession>) {
    private val texts by lazy(LazyThreadSafetyMode.NONE) { sessions.map { sessionSearchText(it).lowercase() } }

    fun search(query: String): List<AgentSession> {
        val words = query.lowercase().split(' ', '\t', '\n').filter { it.isNotEmpty() }
        if (words.isEmpty()) return sessions
        val indexed = texts
        return sessions.filterIndexed { index, _ -> words.all { it in indexed[index] } }
    }
}

/**
 * "Search chats" row that opens into a single-line field. The field only grabs focus when the user opens it,
 * so a restored query never pops the keyboard up by itself.
 */
@Composable
internal fun SessionSearchBar(
    query: String,
    open: Boolean,
    onQueryChange: (String) -> Unit,
    onOpen: () -> Unit,
    onClose: () -> Unit,
) {
    if (!open && query.isEmpty()) {
        AwRowCard(
            onClick = onOpen, minHeight = 40.dp, container = Aw.Surface,
            modifier = Modifier.semantics { contentDescription = "Search chats" },
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(16.dp))
            Text("Search chats", style = AwType.Caption, color = Aw.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var wantFocus by remember { mutableStateOf(query.isEmpty()) }
    LaunchedEffect(wantFocus) {
        if (wantFocus) {
            focus.requestFocus()
            wantFocus = false
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(Aw.PillShape)
            .background(Aw.Surface)
            .border(1.dp, Aw.SurfaceHigh, Aw.PillShape)
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(16.dp))
        BasicTextField(
            value = query,
            onValueChange = { onQueryChange(sanitizeSearchQuery(it)) },
            singleLine = true,
            textStyle = TextStyle(color = Aw.Text, fontSize = 13.sp),
            cursorBrush = SolidColor(Aw.Text),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); focusManager.clearFocus() }),
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp)
                .focusRequester(focus)
                .maskCaptureContent()
                .semantics { contentDescription = "Search chats" },
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text("Search chats", color = Aw.TextTertiary, fontSize = 13.sp, maxLines = 1)
                    inner()
                }
            },
        )
        AwCircleButton(
            Icons.Rounded.Close, "Clear search",
            onClick = { keyboard?.hide(); focusManager.clearFocus(); onClose() },
            size = 32.dp, container = Aw.SurfaceHigh, bordered = false,
            modifier = Modifier.offset(x = 6.dp),
        )
    }
}
