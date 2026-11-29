package io.github.sirbughunter.agenticwear.ui

import androidx.compose.material.icons.rounded.ChevronRight
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.ModelOption
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.CloudModelInfo
import io.github.sirbughunter.agenticwear.model.ModelPicker
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import kotlinx.coroutines.delay

/** Full-screen Wear dialog: scales in, owns Back, and blocks the screen beneath. */
@Composable
internal fun AwDialog(visible: Boolean, onDismiss: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) + scaleIn(tween(300, easing = AwEase), initialScale = 1.05f),
        exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 1.03f),
    ) {
        BackHandler(onBack = onDismiss)
        // Gone (after its exit), the dialog hands the crown back to the list beneath (see CrownFocus).
        ReserveOverlayCrown()
        Box(
            Modifier
                .fillMaxSize()
                .background(Aw.Bg)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {}),
            content = content,
        )
    }
}

@Composable
internal fun TranscriptScreen(
    state: WearUiState,
    onBack: () -> Unit,
    onTextChanged: (String) -> Unit,
    onSend: (FollowUpAction) -> Unit,
    onSendSaved: (SavedDraftSendConfirmation) -> Unit,
    onRevise: () -> Unit,
    onOriginal: () -> Unit,
    onUndo: () -> Unit,
    onRetry: () -> Unit,
    onModel: (String?) -> Unit,
    onEffort: (String?) -> Unit,
    onFastMode: (Boolean?) -> Unit = {},
    onCloudModel: (String?, String) -> Unit = { _, _ -> },
    onCloudEffort: (String?, Int) -> Unit = { _, _ -> },
    onUseBrowserSettings: () -> Unit = {},
    onT3Choice: (io.github.sirbughunter.agenticwear.model.T3Choice?) -> Unit = {},
    onT3PermissionMode: (String) -> Unit = {},
    onApprovalMode: (ApprovalMode) -> Unit,
    onRefreshSessions: () -> Unit,
    onStartNewSession: () -> Unit,
    scrollState: androidx.compose.foundation.ScrollState = rememberScrollState(),
) {
    val transcript = state.transcript
    LaunchedEffect(transcript?.requestId) {
        if (transcript != null) {
            withFrameNanos { }
            io.github.sirbughunter.agenticwear.voice.VoiceLatency.preview()
        }
    }
    var showOriginal by rememberSaveable(transcript?.requestId) { mutableStateOf(false) }
    var moreOpen by rememberSaveable(transcript?.requestId) { mutableStateOf(false) }
    val morePress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    var dialog by rememberSaveable(state.showSendModeOverlay) { mutableStateOf(if (state.showSendModeOverlay) "send" else "") }
    var savedConfirmation by remember { mutableStateOf<SavedDraftSendConfirmation?>(null) }
    val textFocus = remember { FocusRequester() }
    val scrollFocus = remember { FocusRequester() }
    var restoreScrollFocus by remember { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(restoreScrollFocus, windowFocused) {
        if (restoreScrollFocus && windowFocused) {
            // The dialog has its own window. Wait until the editor is visible
            // and focused again before returning crown input to its scroll area.
            withFrameNanos { }
            if (runCatching { scrollFocus.requestFocus() }.isSuccess) restoreScrollFocus = false
        }
    }
    // Crown input reaches only the node that holds focus. Each overlay (model, approvals, send, keep-draft, error) has its own
    // scroll column that takes it, and nothing handed it back when the overlay closed, so the crown went dead after changing
    // a model or permission. Whenever the last overlay closes, hand it back. It never runs on first entry, so typing is not interrupted.
    val overlayOpen = dialog.isNotEmpty() || state.draftLeaveConfirmation != null
    var overlayWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(overlayOpen, windowFocused) {
        if (overlayOpen) overlayWasOpen = true
        else if (overlayWasOpen && windowFocused) {
            // Wait out the overlay's 160 ms exit animation, then retry until its scroll column is attached.
            repeat(8) {
                delay(120)
                if (runCatching { scrollFocus.requestFocus() }.isSuccess) { overlayWasOpen = false; return@LaunchedEffect }
            }
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(state.replyingFromChat && state.openKeyboardOnEntry) {
        if (state.replyingFromChat && state.openKeyboardOnEntry) {
            delay(250)
            runCatching { textFocus.requestFocus() }
            keyboard?.show()
        }
    }
    val actionsEnabled = !state.pending && !state.cloudSelectionRefreshing && !state.recording && !state.transcribing
    val targetId = threadIdForDraftSubmission(state)
    val localSelection = localSelectionFor(state, targetId)
    // What the chips show: the choice for this message, else what Codex has saved for the chat. Display only; sending uses localSelection.
    val display = localDisplayFor(state, targetId)
    val cloudInfo = state.cloudInfoFor(targetId)
    val questionReply = pendingQuestionForDraft(state)
    val modelSelection = draftModelSelection(state)
    val picker = modelSelection.picker
    val showModelChoice = picker != ModelPicker.NONE
    val cloudChoice = modelSelection.cloudChoice
    val cloudModelNow = cloudChoice?.model ?: cloudChoice?.capability?.scope?.model ?: cloudInfo?.model
    val nativeCloudPicker = cloudInfo?.capabilities?.ref?.revision?.startsWith("native-recovery:") == true ||
        cloudChoice?.capability?.revision?.startsWith("native-recovery:") == true
    val cloudEffortLabel = cloudChoice?.effort?.label ?: cloudInfo?.effortLabel ?: if (nativeCloudPicker) "Choose" else null
    val desktopQueueBlocked = state.chat?.takeIf { it.threadId == targetId }?.browserQueue.orEmpty().any {
        it.state == io.github.sirbughunter.agenticwear.model.BrowserQueueState.BLOCKED ||
            it.state == io.github.sirbughunter.agenticwear.model.BrowserQueueState.UNCERTAIN
    }
    val needsRecoveryEffort = nativeCloudPicker && (desktopQueueBlocked || cloudChoice != null) && cloudChoice?.effort == null
    val pickerNow by androidx.compose.runtime.produceState(System.currentTimeMillis(), cloudInfo?.capabilities) {
        value = System.currentTimeMillis()
        val expiries = listOfNotNull(cloudInfo?.capabilities?.modelsObservedAt, cloudInfo?.capabilities?.effortsObservedAt)
            .filter { it > 0 }.map { it + 60_000 }.distinct().sorted()
        for (expiry in expiries) {
            if (expiry > value) { delay(expiry - value); value = System.currentTimeMillis() }
        }
    }
    val selectionProblem = if (cloudChoice != null && picker != ModelPicker.CLOUD)
        "The requested picker belongs to another target. Your draft and settings are kept."
    else io.github.sirbughunter.agenticwear.model.cloudSelectionReviewProblem(cloudInfo, cloudChoice, targetId, maxOf(pickerNow, System.currentTimeMillis()))
    val nativeSelectionProblem = picker == ModelPicker.MAC && localSelectionProblem(state.models, localSelection)
    // T3 Code: a new chat or existing T3 chat can pick its model from T3's catalog.
    val t3Chat = state.sessions.firstOrNull { it.id == targetId && it.source == "t3" }?.t3
    val t3DraftChoice = t3ChoiceForDraft(state)
    val newT3Chat = picker == ModelPicker.T3 && targetId == null
    val canStartInT3 = targetId == null && state.t3Catalog != null && transcript != null && questionReply == null && !draftTargetsDot(state)
    val modelLabel = when (picker) {
        ModelPicker.CLOUD -> cloudModelNow ?: "Model"
        ModelPicker.T3 -> t3DraftChoice?.label ?: t3Chat?.modelLabel ?: "T3 model"
        else -> state.models.firstOrNull { it.model == display.model }?.displayName ?: display.model ?: "Auto"
    }
    val effortLabel = when (picker) {
        ModelPicker.CLOUD -> cloudEffortLabel ?: ""
        ModelPicker.T3 -> (t3DraftChoice?.effort ?: t3Chat?.effort)?.let { ReasoningEffortPolicy.label(it) } ?: ""
        else -> display.effort?.let(ReasoningEffortPolicy::label) ?: "Auto"
    }
    val t3Detail = if (picker != ModelPicker.T3) null else t3DraftChoice?.provider ?: t3Chat?.provider ?: "T3 Code"
    val engineLabel = when (state.transcriptionEngine) {
        TranscriptionEngine.BRIDGE_PHONON -> "Phonon"
        TranscriptionEngine.BRIDGE_BARK_CLEAN -> "Bark Clean"
        TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO -> "Fluid Speech Pro"
        TranscriptionEngine.DEVICE_SPEECH -> "Watch dictation"
    }
    val canSend = actionsEnabled && !transcript?.text.isNullOrBlank() && transcript.editChoices.isEmpty() && selectionProblem == null && !nativeSelectionProblem && !needsRecoveryEffort

    fun requestSend(action: FollowUpAction) {
        val draft = state.transcript
        if (!draftNeedsDeliveryConfirmation(state)) onSend(action)
        else {
            keyboard?.hide()
            savedConfirmation = SavedDraftSendConfirmation(requireNotNull(draft), targetId, state.cloudChoice, action,
                unconfirmedDraftAttempt(state)?.requestId, requestedFastMode(state))
            dialog = "saved-send"
        }
    }

    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        AwScrollColumn(modifier = Modifier.testTag("draft-review-scroll"), scrollState = scrollState,
            focusRequester = scrollFocus, spacing = 0.dp, bottomPadding = 76.dp) {
            // Where the draft goes. When it can go somewhere else (a new chat, or a new T3 Code chat), the line is a chip
            // that opens those choices; they replace the separate "Start new" and "Start in T3 Code" buttons.
            val canStartNew = state.transcript != null && !state.submitDraftAsNewSession && !draftTargetsDot(state)
            val canPickT3 = canStartInT3 && !newT3Chat
            DestinationChip(
                prefix = if (state.replyingFromChat) "Text reply · " else "To ",
                label = transcriptDestinationLabel(state),
                enabled = actionsEnabled && (canStartNew || canPickT3),
                onClick = { dialog = "destination" },
            )
            Spacer(Modifier.height(7.dp))
            if (draftNeedsDeliveryConfirmation(state)) {
                Text("Delivery unconfirmed. Check the chat before sending this message again.",
                    style = AwType.Caption, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
            }
            if (state.parkedLocalDrafts.isNotEmpty()) {
                Text("Your other draft is saved on this Watch.", style = AwType.Micro,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
            }
            questionReply?.question?.takeIf { it.isNotBlank() }?.let { question ->
                QuestionContext(question)
                Spacer(Modifier.height(6.dp))
            }
            // Composer: the editable draft with an inline voice-edit action.
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Aw.Surface)
                    .border(1.dp, Aw.SurfaceHigh, RoundedCornerShape(18.dp))
                    .padding(start = 11.dp, end = 9.dp, top = 9.dp, bottom = 8.dp),
            ) {
                Column {
                    if (LocalPrivacyMask.current) {
                        MaskedTextBlock(transcript?.text.orEmpty(), maxLines = 4, lineHeight = 11.dp, modifier = Modifier.padding(vertical = 8.dp))
                    } else BasicTextField(
                        value = transcript?.text.orEmpty(),
                        onValueChange = onTextChanged,
                        textStyle = TextStyle(color = Aw.Text, fontSize = 14.sp, lineHeight = 19.sp),
                        cursorBrush = SolidColor(Aw.Text),
                        // A polished list shows "•" where the draft (and the sent message) has "- ".
                        visualTransformation = DraftBulletTransformation,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp, max = 96.dp)
                            .focusRequester(textFocus)
                            .semantics { contentDescription = if (state.replyingFromChat) "Your reply" else "Your message" },
                        decorationBox = { inner ->
                            if (transcript?.text.isNullOrEmpty()) {
                                Text(if (state.replyingFromChat) "Type your reply" else "Your message", color = Aw.TextTertiary, fontSize = 14.sp)
                            }
                            inner()
                        },
                    )
                    if (!state.replyingFromChat) {
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            // Undo sits with the draft it changes.
                            if (transcript?.undoText != null) ComposerChip(
                                label = "Undo", icon = Icons.AutoMirrored.Rounded.Undo, enabled = actionsEnabled, onClick = onUndo)
                            ComposerChip(
                                label = if (state.transcriptionEngine.usesBridge) "Edit by voice" else "Redo",
                                icon = Icons.Rounded.Mic,
                                enabled = actionsEnabled,
                                onClick = onRevise,
                            )
                        }
                    }
                }
            }
            if (!state.replyingFromChat) {
                Spacer(Modifier.height(6.dp))
                Text(
                    buildString {
                        append(engineLabel)
                        state.transcriptionElapsedMillis?.let { append(" · ").append(formatTranscriptionElapsed(it)) }
                    },
                    style = AwType.Micro,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().semantics {
                        state.transcriptionElapsedMillis?.let { contentDescription = "Transcribed with $engineLabel in ${formatTranscriptionElapsed(it)}" }
                    },
                )
                if (transcript?.revised == true) {
                    Text("Smart revision applied", color = Aw.ReadyText, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            transcript?.editNotice?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = AwType.Caption, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            // Ambiguous voice edits: choose a match or keep the draft.
            transcript?.editChoices?.forEachIndexed { index, choice ->
                Spacer(Modifier.height(8.dp))
                ChoiceCard("Match ${index + 1}", choice, enabled = actionsEnabled) { onTextChanged(choice) }
            }
            if (!transcript?.editChoices.isNullOrEmpty()) {
                Spacer(Modifier.height(6.dp))
                AwPillButton("Keep draft", { onTextChanged(transcript.text) }, enabled = actionsEnabled, modifier = Modifier.fillMaxWidth())
            }

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (showModelChoice) SettingChip(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Rounded.AutoAwesome,
                    label = modelLabel,
                    detail = listOfNotNull(effortLabel.takeIf { it.isNotBlank() }, requestedFastMode(state)?.let { if (it) "Fast" else "Default" }, t3Detail).joinToString(" · "),
                    description = if (picker == ModelPicker.T3) "$modelLabel on T3 Code. Change" else "$modelLabel model, $effortLabel effort. Change",
                    onClick = { dialog = "model" },
                )
                SettingChip(
                    icon = if (state.approvalMode == ApprovalMode.ALLOW_CONTROLS) Icons.Rounded.TouchApp else Icons.Rounded.NotificationsNone,
                    label = null,
                    detail = null,
                    description = "${state.approvalMode.label} approvals. Change",
                    onClick = { dialog = "approval" },
                )
            }
            if (needsRecoveryEffort) {
                Spacer(Modifier.height(7.dp))
                Text(
                    if (desktopQueueBlocked) "Choose this chat's reasoning level to send while the desktop queue needs attention."
                    else "Choose a reasoning level for this model before sending.",
                    style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
            if (state.sessions.firstOrNull { it.id == targetId }?.status == SessionStatus.ACTIVE && !state.replyingFromChat) {
                Spacer(Modifier.height(7.dp))
                Text("Working · hold Send to steer or queue", style = AwType.Micro, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth())
            }

            // Less-used tools sit under More: original recording, retry, cloud picker details and discard.
            if (transcript != null) {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp)
                        .pressScale(morePress, 0.97f, Aw.PillShape)
                        .clickable(interactionSource = morePress, indication = null, role = Role.Button, onClickLabel = if (moreOpen) "Hide more" else "Show more") { moreOpen = !moreOpen }
                        .padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text("More", style = AwType.Micro.copy(fontWeight = FontWeight.SemiBold, fontSize = 10.5.sp))
                    Icon(if (moreOpen) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.ChevronRight, contentDescription = null,
                        tint = Aw.TextTertiary, modifier = Modifier.size(13.dp))
                }
                if (moreOpen) Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    transcript?.rawText?.takeIf { !state.replyingFromChat }?.let { original ->
                        ToolRow(if (showOriginal) "Hide original" else "View original", null, Icons.Rounded.ViewList, actionsEnabled) { showOriginal = !showOriginal }
                        if (showOriginal) {
                            ChoiceCard("Original recording", original, enabled = actionsEnabled, actionLabel = "Restore original") {
                                onOriginal(); showOriginal = false
                            }
                        }
                    }
                    if (state.transcriptionEngine.usesBridge && !state.replyingFromChat && state.canRetryTranscript) {
                        ToolRow("Retry transcription", "Same audio · current Mac backend", Icons.Rounded.Refresh, actionsEnabled, onRetry)
                    }
                    if (picker == ModelPicker.CLOUD || cloudChoice != null) {
                        Text("Requested: ${cloudChoice?.let { listOfNotNull(it.model, it.effort?.label).joinToString(" · ").ifBlank { "Unverified effort" } } ?: "Keep browser settings"}", style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        Text("Browser selected: ${listOfNotNull(cloudInfo?.model, cloudInfo?.effortLabel).joinToString(" · ").ifBlank { "Not reported" }}", style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        Text("Backend settings: not reported", style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    }
                    AwConfirmRow(
                        if (state.replyingFromChat) "Cancel reply" else "Discard draft",
                        if (state.replyingFromChat) "Tap again to cancel" else "Tap again to discard",
                        enabled = !state.pending, onConfirm = onBack,
                    )
                }
            }

            selectionProblem?.let { problem ->
                InlineError(problem, initiallyOpen = true, onDialogClosed = { restoreScrollFocus = true })
                AwPillButton("Refresh picker", onRefreshSessions, enabled = actionsEnabled, modifier = Modifier.fillMaxWidth())
            }
            if (nativeSelectionProblem) InlineError("The requested model or effort is not advertised for this target. Choose an available setting; your draft is kept.", initiallyOpen = true, onDialogClosed = { restoreScrollFocus = true })
            state.error?.let { error ->
                Spacer(Modifier.height(10.dp))
                InlineError(error, initiallyOpen = state.showErrorDetails, onDialogClosed = { restoreScrollFocus = true })
                if (ErrorRecoveryAction.REFRESH_SESSIONS in recoveryActionsForError(error)) {
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AwPillButton("Refresh", onRefreshSessions, enabled = !state.pending, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(if (draftTargetsDot(state)) "Refresh confirms the selected chat."
                        else "Refresh confirms the selected chat. Or tap the To line to keep this draft for a new chat.",
                        style = AwType.Micro, textAlign = TextAlign.Center)
                }
            }
        }

        AwEdgeButton(
            label = if (state.pending) "Sending…" else "Send",
            icon = if (state.pending) null else Icons.Rounded.ArrowUpward,
            enabled = canSend,
            onClick = { requestSend(FollowUpAction.DEFAULT) },
            onLongClick = { dialog = "send" },
            onLongClickLabel = "Choose Steer or Queue",
        )

        AwDialog(visible = dialog == "model", onDismiss = { dialog = "" }) {
            if (picker == ModelPicker.CLOUD) {
                CloudModelDialog(cloudInfo, cloudChoice,
                    onModel = { onCloudModel(targetId, it) }, onEffort = { onCloudEffort(targetId, it) },
                    fastMode = requestedFastMode(state), onFastMode = onFastMode,
                    onRefresh = onRefreshSessions,
                    onUseBrowserSettings = { onUseBrowserSettings(); dialog = "" }, onDone = { dialog = "" })
            } else if (picker == ModelPicker.T3) {
                T3ModelDialog(targetId, transcriptDestinationLabel(state), state.t3Catalog, t3DraftChoice, t3Chat, newT3Chat, onT3Choice, onPermissionMode = onT3PermissionMode, onDone = { dialog = "" })
            } else ModelEffortDialog(state, onModel, onEffort, onFastMode, onDone = { dialog = "" })
        }
        AwDialog(visible = dialog == "destination", onDismiss = { dialog = "" }) {
            AwScrollColumn(topPadding = 30.dp, bottomPadding = 40.dp) {
                AwScreenTitle("Send to")
                AwOption(transcriptDestinationLabel(state), "Current", true, onClick = { dialog = "" })
                if (state.transcript != null && !state.submitDraftAsNewSession && !draftTargetsDot(state))
                    AwOption("New chat", "Created only when you send", false, onClick = { dialog = ""; onStartNewSession() })
                if (canStartInT3 && !newT3Chat)
                    AwOption("New in T3 Code", "Pick its model next", false, onClick = { dialog = "t3" })
            }
        }
        AwDialog(visible = dialog == "t3", onDismiss = { dialog = "" }) {
            T3ModelDialog(null, "New T3 chat", state.t3Catalog, state.t3NewChat, null, true, onT3Choice, onPermissionMode = onT3PermissionMode, onDone = { dialog = "" })
        }
        AwDialog(visible = dialog == "approval", onDismiss = { dialog = "" }) {
            AwScrollColumn {
                AwScreenTitle("Approvals")
                Text("How the next approval reaches your wrist", style = AwType.Caption, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                ApprovalMode.entries.forEach { mode ->
                    AwOption(mode.label, mode.description, state.approvalMode == mode, onClick = { onApprovalMode(mode); dialog = "" })
                }
            }
        }
        FollowUpSendDialog(dialog == "send", canSend, { dialog = "" }) { action ->
            dialog = ""
            requestSend(action)
        }
        AwDialog(visible = dialog == "saved-send", onDismiss = { dialog = ""; savedConfirmation = null }) {
            AwScrollColumn(topPadding = 36.dp, bottomPadding = 76.dp) {
                AwScreenTitle("Send saved draft?")
                Text("Delivery was not confirmed. This creates another copy if it was already sent.",
                    color = Aw.ErrorText, style = AwType.Caption, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                AwPillButton("Cancel", onClick = { dialog = ""; savedConfirmation = null }, modifier = Modifier.fillMaxWidth())
            }
            AwEdgeButton("Send anyway", icon = Icons.Rounded.ArrowUpward, enabled = savedConfirmation != null && canSend,
                onClick = { val confirmation = savedConfirmation; dialog = ""; savedConfirmation = null; confirmation?.let(onSendSaved) })
        }
    }
}

/** The "To …" line; a chip with a chevron when the draft can be sent somewhere else. */
@Composable
private fun DestinationChip(prefix: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .heightIn(min = if (enabled) 40.dp else 0.dp)
                .then(if (enabled) Modifier.clickable(interactionSource = press, indication = null, role = Role.Button, onClickLabel = "Change where this goes", onClick = onClick) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.then(if (enabled) Modifier.pressScale(press, 0.95f, Aw.PillShape).clip(Aw.PillShape).background(Aw.Surface).border(1.dp, Aw.Line, Aw.PillShape)
                    .padding(start = 11.dp, end = 7.dp, top = 5.dp, bottom = 5.dp) else Modifier.padding(horizontal = 8.dp)),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (LocalPrivacyMask.current) MaskedTextBlock(label, singleLine = true, lineHeight = 9.dp, modifier = Modifier.weight(1f, fill = false))
                else Text(prefix + label, style = AwType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (enabled) Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = Aw.TextTertiary, modifier = Modifier.size(14.dp))
            }
        }
    }
}

internal val ApprovalMode.label: String
    get() = when (this) {
        ApprovalMode.ALERT_ONLY -> "Alert only"
        ApprovalMode.ALLOW_CONTROLS -> "Allow controls"
    }

internal val ApprovalMode.description: String
    get() = when (this) {
        ApprovalMode.ALERT_ONLY -> "Notify here; decide in Codex"
        ApprovalMode.ALLOW_CONTROLS -> "Approve command requests here"
    }

@Composable
internal fun ComposerChip(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interactions = remember { MutableInteractionSource() }
    // 48 dp touch target around the 30 dp visual chip.
    Box(
        modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 30.dp)
                .pressScale(interactions, shape = Aw.PillShape)
                .clip(Aw.PillShape)
                .background(Aw.SurfaceHigh)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(14.dp))
            Text(label, color = if (enabled) Aw.Text else Aw.TextTertiary, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun SettingChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String?,
    detail: String?,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactions = remember { MutableInteractionSource() }
    // 48 dp touch target around the 40 dp visual chip.
    Box(
        modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
    Row(
        Modifier
            .heightIn(min = 40.dp)
            .then(if (label == null) Modifier.width(40.dp) else Modifier.fillMaxWidth())
            .pressScale(interactions, shape = Aw.PillShape)
            .clip(Aw.PillShape)
            .background(Aw.Surface)
            .border(1.dp, Aw.Line, Aw.PillShape)
            .padding(horizontal = if (label == null) 0.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (label == null) Arrangement.Center else Arrangement.Start,
    ) {
        if (label == null) Icon(icon, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp))
        if (label != null) {
            // Two lines so the model name keeps the room and the effort never squeezes it.
            Column(Modifier.weight(1f, fill = false)) {
                Text(label, color = Aw.Text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) Text(detail, color = Aw.TextTertiary, fontSize = 10.5.sp, lineHeight = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    }
}

@Composable
private fun ToolRow(title: String, subtitle: String?, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, onClick: () -> Unit) {
    AwRowCard(onClick = onClick, enabled = enabled, minHeight = 46.dp, modifier = Modifier.graphicsLayer { alpha = if (enabled) 1f else .5f }) {
        Icon(icon, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(16.dp))
        AwRowText(title, subtitle, Modifier.weight(1f), titleLines = 1)
    }
}

@Composable
internal fun ChoiceCard(label: String, text: String, enabled: Boolean, actionLabel: String = "Use", onUse: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Aw.Surface)
            .border(1.dp, Aw.Line, RoundedCornerShape(18.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, style = AwType.Micro.copy(fontWeight = FontWeight.SemiBold))
        if (LocalPrivacyMask.current) MaskedTextBlock(text, maxLines = 4, lineHeight = 10.dp)
        else Text(text, style = AwType.Body.copy(fontSize = 13.sp))
        AwPillButton(if (actionLabel == "Use") "Use ${label.lowercase()}" else actionLabel, onUse, enabled = enabled, height = 36.dp, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun FollowUpSendDialog(visible: Boolean, canSend: Boolean, onDismiss: () -> Unit, onChoice: (FollowUpAction) -> Unit) {
    AwDialog(visible = visible, onDismiss = onDismiss) {
        // Steer is the deliberate choice; Queue is the safe default on the edge.
        AwScrollColumn(topPadding = 36.dp, bottomPadding = 76.dp) {
            AwScreenTitle("Send")
            Text("Choose how to send this message", style = AwType.Caption, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            SendChoice("Steer now", "Apply it to the active turn", Icons.AutoMirrored.Rounded.ArrowForward, canSend) { onChoice(FollowUpAction.STEER) }
        }
        AwEdgeButton("Queue next", icon = Icons.Rounded.ViewList, enabled = canSend, onClick = { onChoice(FollowUpAction.QUEUE) })
    }
}

@Composable
private fun SendChoice(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, onClick: () -> Unit) {
    AwRowCard(onClick = onClick, enabled = enabled, container = Aw.SurfaceRaised) {
        Icon(icon, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(17.dp))
        AwRowText(title, subtitle, Modifier.weight(1f))
    }
}

/**
 * Model list for T3 Code, grouped by provider. A new T3 chat chooses one here; an existing T3 chat only shows the model it
 * runs on, because T3 Code does not let the Watch change a running chat's model.
 */
@Composable
internal fun BoxScope.T3ModelDialog(
    targetId: String?, targetTitle: String,
    catalog: io.github.sirbughunter.agenticwear.model.T3Catalog?,
    current: io.github.sirbughunter.agenticwear.model.T3Choice?,
    chat: io.github.sirbughunter.agenticwear.model.T3ChatInfo?,
    newChat: Boolean,
    onChoose: (io.github.sirbughunter.agenticwear.model.T3Choice?) -> Unit,
    onPermissionMode: (String) -> Unit = {},
    onDone: () -> Unit,
) {
    val providers = catalog?.providers.orEmpty()
    val activeInstance = current?.instanceId ?: chat?.instanceId ?: providers.firstOrNull()?.instanceId
    val activeModel = current?.model ?: chat?.model ?: providers.firstOrNull()?.models?.firstOrNull()?.model
    val currentProvider = providers.firstOrNull { it.instanceId == activeInstance }
    val currentModelOption = currentProvider?.models?.firstOrNull { it.model == activeModel }
        ?: currentProvider?.models?.firstOrNull { model ->
            model.reasoningEfforts.any { activeModel == "${model.model}-$it" }
        }

    val isAntigravity = currentProvider?.driver == "antigravity" || activeInstance == "antigravity"
    val activeEffort = current?.effort ?: chat?.effort ?: if (isAntigravity && activeModel != null) {
        when {
            activeModel.endsWith("-low", ignoreCase = true) -> "low"
            activeModel.endsWith("-high", ignoreCase = true) -> "high"
            else -> "medium"
        }
    } else {
        ReasoningEffortPolicy.DEFAULT
    }

    val efforts = currentModelOption?.reasoningEfforts?.takeIf { it.isNotEmpty() }
        ?: if (isAntigravity) emptyList() else listOf("low", "medium", "high", "xhigh", "max")

    fun selectEffort(newEffort: String) {
        val provider = currentProvider ?: providers.firstOrNull()
        if (provider != null) {
            val targetModel = currentModelOption?.model ?: activeModel ?: provider.models.firstOrNull()?.model ?: ""
            val targetLabel = currentModelOption?.label ?: provider.models.firstOrNull()?.label ?: targetModel
            if (current?.runtimeMode == null && current?.serviceTier == null && !newChat && chat?.instanceId == provider.instanceId && chat.model == targetModel && (chat.effort == newEffort || (chat.effort == null && newEffort == ReasoningEffortPolicy.DEFAULT))) {
                onChoose(null)
            } else {
                onChoose(io.github.sirbughunter.agenticwear.model.T3Choice(
                    instanceId = provider.instanceId,
                    provider = provider.label,
                    model = targetModel,
                    label = targetLabel,
                    effort = newEffort,
                    prepare = newChat,
                    runtimeMode = current?.runtimeMode?.takeIf { current.instanceId == provider.instanceId },
                    serviceTier = current?.serviceTier,
                ))
            }
        }
    }

    fun selectModel(provider: io.github.sirbughunter.agenticwear.model.T3Provider, model: io.github.sirbughunter.agenticwear.model.T3Model) {
        val modelEfforts = model.reasoningEfforts.takeIf { it.isNotEmpty() }
            ?: if (provider.driver == "antigravity" || provider.instanceId == "antigravity") emptyList() else listOf("low", "medium", "high", "xhigh", "max")
        val targetEffort = activeEffort.takeIf { it in modelEfforts }
            ?: ReasoningEffortPolicy.DEFAULT.takeIf { it in modelEfforts }
            ?: modelEfforts.firstOrNull()
        val targetRuntimeMode = (current?.runtimeMode?.takeIf { current.instanceId == provider.instanceId }
            ?: chat?.runtimeMode?.takeIf { !newChat && provider.instanceId != chat.instanceId })
            ?.takeIf { it in provider.runtimeModes }
        if (current?.runtimeMode == null && current?.serviceTier == null && !newChat && chat?.instanceId == provider.instanceId && chat.model == model.model && (chat.effort == targetEffort || (chat.effort == null && targetEffort == ReasoningEffortPolicy.DEFAULT))) {
            onChoose(null)
        } else {
            onChoose(io.github.sirbughunter.agenticwear.model.T3Choice(
                instanceId = provider.instanceId,
                provider = provider.label,
                model = model.model,
                label = model.label,
                effort = targetEffort,
                prepare = newChat,
                runtimeMode = targetRuntimeMode,
                serviceTier = current?.serviceTier?.takeIf { current.model == model.model && current.instanceId == provider.instanceId },
            ))
        }
    }

    var confirmFullAccess by remember(targetId, targetTitle, currentProvider?.instanceId, chat?.runtimeMode, current?.runtimeMode, activeModel, activeEffort) { mutableStateOf(false) }

    AwScrollColumn(bottomPadding = 76.dp) {
        AwScreenTitle("T3 Code")
        if (currentProvider?.driver == "codex" && currentModelOption?.codexSpeed == true) {
            val appliedTier = chat?.takeIf { it.instanceId == currentProvider.instanceId && it.model == currentModelOption.model }?.serviceTier
            val tier = current?.serviceTier ?: appliedTier
            AwSectionLabel("Speed · next turn")
            for ((value, label) in listOf("default" to "Default", "priority" to "Fast")) {
                AwOption(label, if (value == "priority") "Higher usage may apply" else null,
                    (tier ?: "default") == value, onClick = {
                        val choice = current ?: io.github.sirbughunter.agenticwear.model.T3Choice(currentProvider.instanceId, currentProvider.label,
                            currentModelOption.model, currentModelOption.label, effort = chat?.effort, prepare = newChat)
                        onChoose(choice.copy(serviceTier = value))
                    })
            }
        }
        if (currentProvider?.runtimeModes?.isNotEmpty() == true) {
            AwSectionLabel("${currentProvider.label} permissions")
            Text(if (newChat) "Applies before the first message." else "Syncs with desktop now. A running turn keeps its starting permissions.", style = AwType.Micro)
            val activeRuntimeMode = (if (!newChat && currentProvider.instanceId == chat?.instanceId) chat.runtimeMode
                else current?.runtimeMode ?: chat?.runtimeMode?.takeIf { !newChat })
                ?.takeIf { it in currentProvider.runtimeModes }
            permissionOptions(currentProvider.driver, currentProvider.runtimeModes).forEach { option ->
                val mode = option.mode
                val escalating = mode == "full-access" && activeRuntimeMode != mode
                AwOption(if (escalating && confirmFullAccess) "Confirm Full access" else option.label,
                    if (escalating && confirmFullAccess) "$targetTitle · Future actions can run without asking." else option.detail,
                    activeRuntimeMode == mode, onClick = {
                    if (escalating && !confirmFullAccess) {
                        confirmFullAccess = true
                        return@AwOption
                    }
                    confirmFullAccess = false
                    if (!newChat && currentProvider.instanceId == chat?.instanceId) {
                        onPermissionMode(mode)
                        return@AwOption
                    }
                    val model = currentModelOption ?: return@AwOption
                    val targetEffort = activeEffort.takeIf { it in efforts }
                        ?: ReasoningEffortPolicy.DEFAULT.takeIf { it in efforts }
                        ?: efforts.firstOrNull()
                    onChoose(io.github.sirbughunter.agenticwear.model.T3Choice(
                        currentProvider.instanceId, currentProvider.label, model.model, model.label,
                        effort = targetEffort,
                        threadId = if (newChat) null else current?.threadId,
                        projectId = current?.projectId, projectTitle = current?.projectTitle,
                        prepare = newChat, runtimeMode = mode, serviceTier = current?.serviceTier))
                })
            }
        }
        if (!newChat && providers.isEmpty()) {
            Text(chat?.let { "${it.provider} · ${it.modelLabel}" } ?: "Model not reported", style = AwType.Row, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        } else {
            if (efforts.isNotEmpty()) {
                AwSectionLabel("Reasoning effort")
                // Segmented effort control; wraps to two rows when a model offers many levels.
                efforts.chunked(4).forEach { row ->
                    Box(Modifier.fillMaxWidth()) {
                        Box(
                            Modifier
                                .matchParentSize()
                                .padding(vertical = 3.dp)
                                .clip(Aw.PillShape)
                                .background(Aw.Surface)
                                .border(1.dp, Aw.Line, Aw.PillShape),
                        )
                        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            row.forEach { effort ->
                                val on = effort == activeEffort
                                val label = ReasoningEffortPolicy.label(effort)
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .clip(Aw.PillShape)
                                        .clickable(role = Role.RadioButton) { selectEffort(effort) }
                                        .semantics { this.selected = on; contentDescription = "$label effort"; stateDescription = if (on) "Selected" else "Not selected" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 36.dp)
                                            .clip(Aw.PillShape)
                                            .background(if (on) Aw.Primary else androidx.compose.ui.graphics.Color.Transparent),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(shortEffort(label), color = if (on) Aw.OnPrimary else Aw.TextSecondary, fontSize = 11.sp,
                                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            providers.forEach { provider ->
                AwSectionLabel(provider.label)
                provider.models.forEach { model ->
                    AwOption(model.label, null, activeInstance == provider.instanceId && activeModel == model.model, onClick = {
                        selectModel(provider, model)
                    })
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (newChat) {
                    buildString {
                        append("Starts a new chat")
                        catalog?.projectTitle?.let { append(" in ").append(it) }
                        append(". Effort is applied when you send.")
                    }
                } else {
                    "Switches this T3 chat when you send."
                },
                style = AwType.Micro, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
            if (current != null) {
                Spacer(Modifier.height(8.dp))
                AwPillButton(if (newChat) "Use Codex instead" else "Keep current model", { onChoose(null); onDone() }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    AwEdgeButton("Done", onClick = onDone)
}

@Composable
private fun BoxScope.ModelEffortDialog(
    state: WearUiState,
    onModel: (String?) -> Unit,
    onEffort: (String?) -> Unit,
    onFastMode: (Boolean?) -> Unit,
    onDone: () -> Unit,
) {
    val target = threadIdForDraftSubmission(state)
    // An existing chat shows and edits ONLY what was chosen for it ("Auto" keeps its own); a new chat edits the Watch defaults.
    val perChat = target != null
    val selection = localSelectionFor(state, target)
    val selected = state.models.firstOrNull { it.model == selection.model }
    // What Codex has saved for this chat, for display only; "Auto" keeps it.
    val saved = if (perChat) state.chat?.takeIf { it.threadId == target }?.savedSettings else null
    val autoEffortLabel = saved?.effort?.let { "Auto · ${ReasoningEffortPolicy.label(it)}" } ?: "Auto"
    // "Auto" (keep the chat's own) sits alone on the first row of an existing chat's effort control.
    val effortRows: List<List<String?>> = (if (perChat) listOf(listOf<String?>(null)) else emptyList()) +
        ReasoningEffortPolicy.options(selected).chunked(4)
    val currentEffort: String? = selection.effort?.let(ReasoningEffortPolicy::normalize)
    val options = listOf<ModelOption?>(null) + state.models
    AwScrollColumn(bottomPadding = 76.dp) {
        AwScreenTitle("Model")
        val speedModel = effectiveLocalSpeedModel(state)
        SpeedControl(requestedFastMode(state), state.fastModeSupported, state.fastModeEligible &&
            state.models.any { it.model == speedModel && it.fastTier == "priority" }, onFastMode)
        AwSectionLabel("Reasoning effort")
        // Segmented effort control; wraps to two rows when a model offers many levels.
        effortRows.forEach { row ->
            // 48 dp touch targets; the 42 dp pill and 36 dp segments are drawn inside them.
            Box(Modifier.fillMaxWidth()) {
                Box(
                    Modifier
                        .matchParentSize()
                        .padding(vertical = 3.dp)
                        .clip(Aw.PillShape)
                        .background(Aw.Surface)
                        .border(1.dp, Aw.Line, Aw.PillShape),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    row.forEach { effort ->
                        val on = effort == currentEffort
                        val label = effort?.let(ReasoningEffortPolicy::label) ?: autoEffortLabel
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(Aw.PillShape)
                                .clickable(role = Role.RadioButton) { onEffort(effort) }
                                .semantics { this.selected = on; contentDescription = "$label effort"; stateDescription = if (on) "Selected" else "Not selected" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 36.dp)
                                    .clip(Aw.PillShape)
                                    .background(if (on) Aw.Primary else androidx.compose.ui.graphics.Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(shortEffort(label), color = if (on) Aw.OnPrimary else Aw.TextSecondary, fontSize = 11.sp,
                                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
        AwSectionLabel(if (perChat) "Model · this chat" else "Model · new chats")
        options.forEach { option ->
            val isSelected = option?.model == selection.model || (option == null && selection.model == null)
            AwOption(
                title = option?.displayName ?: "Auto",
                subtitle = option?.let { "Default effort · ${ReasoningEffortPolicy.label(it.defaultReasoningEffort)}" }
                    ?: saved?.model?.let { id -> "Keeps ${state.models.firstOrNull { it.model == id }?.displayName ?: id}" } ?: "Current Codex model",
                selected = isSelected,
                onClick = { onModel(option?.model) },
            )
        }
    }
    AwEdgeButton("Done", onClick = onDone)
}

@Composable
private fun BoxScope.CloudModelDialog(
    info: CloudModelInfo?,
    request: io.github.sirbughunter.agenticwear.model.CloudSelectionRequest?,
    onModel: (String) -> Unit,
    onEffort: (Int) -> Unit,
    onUseBrowserSettings: () -> Unit,
    fastMode: Boolean?,
    onFastMode: (Boolean?) -> Unit,
    onRefresh: () -> Unit,
    onDone: () -> Unit,
) {
    AwScrollColumn(bottomPadding = 76.dp) {
        AwScreenTitle("Model")
        AwPillButton("Use browser settings", onUseBrowserSettings, modifier = Modifier.fillMaxWidth())
        AwPillButton("Refresh picker", onRefresh, modifier = Modifier.fillMaxWidth())
        request?.effort?.let { Text("Requested effort: ${it.label}", style = AwType.Micro, textAlign = TextAlign.Center) }
        val cap = info?.capabilities
        val nativePicker = cap?.ref?.revision?.startsWith("native-recovery:") == true
        AwSectionLabel(if (nativePicker) "Available reasoning choices" else "Observed reasoning choices")
        val requestedModel = request?.model ?: cap?.ref?.scope?.model
        val chosenModel = requestedModel?.let { cap?.resolveModelName(it) ?: it }
        SpeedControl(fastMode, nativePicker && cap?.fastModels != null && request?.effort != null, chosenModel in cap?.fastModels.orEmpty() && request?.effort != null, onFastMode)
        if (nativePicker && request?.effort == null) Text("Choose reasoning to set speed.", style = AwType.Micro)
        val effortsForModel = chosenModel?.let { cap?.effortsFor(it) }
        if (effortsForModel.isNullOrEmpty()) Text("Reasoning choices have not been observed for this model. Refresh after viewing its browser picker.", style = AwType.Micro, textAlign = TextAlign.Center)
        effortsForModel?.forEach { effort ->
            AwOption(effort.label, null, request?.effort == effort,
                onClick = { onEffort(effort.index) })
        }
        if (cap != null && !cap.effortsComplete) Text("Only observed choices are shown; this list is incomplete.", style = AwType.Micro, textAlign = TextAlign.Center)
        AwSectionLabel("Model · next turn")
        val models = cap?.models ?: info?.models.orEmpty()
        if (models.isEmpty()) Text("No model choices reported. Keep browser settings or refresh.", style = AwType.Micro, textAlign = TextAlign.Center)
        models.forEach { name ->
            AwOption(title = name, subtitle = null, selected = name == (chosenModel ?: info?.model), onClick = { onModel(name) })
        }
    }
    AwEdgeButton("Done", onClick = onDone)
}

@Composable
private fun EffortStepButton(glyph: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(Aw.PillShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, color = if (enabled) Aw.Text else Aw.TextTertiary, fontSize = 20.sp, fontWeight = FontWeight.Medium)
    }
}

/** Moves one level, clamped to 0 until [count]. */
internal fun stepEffortIndex(current: Int, delta: Int, count: Int): Int =
    if (count <= 0) 0 else (current + delta).coerceIn(0, count - 1)

internal fun effortPositionLabel(index: Int, count: Int): String = "${index + 1} of $count"

private fun shortEffort(label: String): String = when (label) {
    "Medium" -> "Med"
    "Extra High" -> "XHigh"
    else -> label
}

@Composable
internal fun InlineError(message: String, initiallyOpen: Boolean, onDialogClosed: () -> Unit = {}) {
    var open by rememberSaveable(message, initiallyOpen) { mutableStateOf(initiallyOpen) }
    val presentation = errorDetailPresentation(message)
    // Settles in once per message (fade and lift), on a quiet surface rather than a hard red box.
    Row(
        Modifier
            .revealOnce("error:$message")
            .fillMaxWidth()
            .errorSurface(RoundedCornerShape(18.dp))
            .clickable(role = Role.Button) { open = true }
            .padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
            .semantics { contentDescription = presentation.contentDescription },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        ErrorGlyph()
        Text(presentation.fullText, color = Aw.ErrorSoft, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text("Details", color = Aw.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
    if (open) ErrorDetailDialog("Error details", presentation.fullText, onDismiss = { open = false; onDialogClosed() })
}

@Composable
private fun SpeedControl(requested: Boolean?, supported: Boolean, fastAvailable: Boolean, onChange: (Boolean?) -> Unit) {
    AwSectionLabel("Speed · next turn")
    AwOption("Current setting", "Leave Codex speed unchanged", requested == null, onClick = { onChange(null) })
    if (supported) AwOption("Default", null, requested == false, onClick = { onChange(false) })
    if (supported && fastAvailable) AwOption("Fast", "Higher usage may apply", requested == true, onClick = { onChange(true) })
    else Text(if (requested == true) "Fast requested but unavailable. Refresh or choose Current setting." else "Fast is not available for this selection.", style = AwType.Micro, textAlign = TextAlign.Center)
}

/** Shows a list line's leading "- " as "• " (same length, so cursor offsets map one to one). */
internal object DraftBulletTransformation : androidx.compose.ui.text.input.VisualTransformation {
    override fun filter(text: androidx.compose.ui.text.AnnotatedString): androidx.compose.ui.text.input.TransformedText =
        androidx.compose.ui.text.input.TransformedText(
            androidx.compose.ui.text.AnnotatedString(draftBullets(text.text), text.spanStyles, text.paragraphStyles),
            androidx.compose.ui.text.input.OffsetMapping.Identity,
        )
}

internal fun draftBullets(text: String): String = text.replace(Regex("(?m)^- "), "• ")
