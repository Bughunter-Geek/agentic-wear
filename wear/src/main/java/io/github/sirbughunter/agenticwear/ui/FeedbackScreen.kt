package io.github.sirbughunter.agenticwear.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import io.github.sirbughunter.agenticwear.data.FeedbackSubmissionResult
import io.github.sirbughunter.agenticwear.data.MAX_FEEDBACK_NOTE_CHARS
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import io.github.sirbughunter.agenticwear.voice.CaptureNotePhase
import io.github.sirbughunter.agenticwear.voice.VoiceSessionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun FeedbackScreen(
    state: WearUiState,
    noteText: String,
    onNoteChanged: (String) -> Unit,
    attachment: CapturedWatchMedia?,
    attachmentScreenLabel: String?,
    onStartCapture: () -> Unit,
    onRemoveAttachment: () -> Unit,
    onPrivacyMaskChanged: (Boolean) -> Unit,
    onPrepareVoiceNote: () -> Unit,
    onSaveToMac: suspend (CapturedWatchMedia, String, String) -> Result<Unit>,
    onSubmit: suspend (note: String, screenLabel: String, privacyMasked: Boolean, media: CapturedWatchMedia?) -> Result<FeedbackSubmissionResult>,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val privacyMask = state.watchCapturePrivacyMask

    var posting by remember { mutableStateOf(false) }
    var savingToMac by remember { mutableStateOf(false) }
    var savedOnMac by remember(attachment?.captureId) { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var submitted by remember { mutableStateOf<FeedbackSubmissionResult?>(null) }
    var voiceError by remember { mutableStateOf<String?>(null) }
    var awaitingVoiceNote by remember { mutableStateOf(false) }
    var confirmNewVoiceNote by remember { mutableStateOf(false) }
    var voiceEditing by remember { mutableStateOf(false) }
    var voiceNotice by remember { mutableStateOf<String?>(null) }
    var editChoices by remember { mutableStateOf<List<String>>(emptyList()) }
    var transcribingElapsedMs by remember { mutableStateOf<Long?>(null) }
    var viewingCapture by remember { mutableStateOf(false) }
    val noteFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val captureNote by VoiceSessionService.captureNoteState.collectAsStateWithLifecycle()

    LaunchedEffect(awaitingVoiceNote, captureNote.phase, captureNote.startedAtElapsedRealtime) {
        if (awaitingVoiceNote && captureNote.phase == CaptureNotePhase.TRANSCRIBING) {
            val start = captureNote.startedAtElapsedRealtime ?: SystemClock.elapsedRealtime()
            while (true) {
                transcribingElapsedMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                delay(100L)
            }
        } else {
            transcribingElapsedMs = null
        }
    }

    LaunchedEffect(awaitingVoiceNote, captureNote.phase, captureNote.requestId) {
        if (!awaitingVoiceNote) return@LaunchedEffect
        when (captureNote.phase) {
            CaptureNotePhase.READY -> {
                awaitingVoiceNote = false
                val spoken = captureNote.text?.trim()?.takeIf(String::isNotBlank)
                var changed = true
                voiceNotice = null
                when {
                    // The edit fits more than one place: the author picks the version to keep.
                    captureNote.edited && captureNote.choices.isNotEmpty() -> editChoices = captureNote.choices
                    // A spoken edit comes back as the whole edited note; an unchanged note comes with the reason.
                    captureNote.edited -> if (spoken == null || spoken == noteText.trim()) {
                        changed = false
                        voiceNotice = captureNote.notice ?: "No change made. Try saying what to change."
                    } else {
                        onNoteChanged(spoken.take(MAX_FEEDBACK_NOTE_CHARS))
                    }
                    spoken != null -> {
                        val combined = if (noteText.isBlank()) spoken else "${noteText.trimEnd()}\n$spoken"
                        onNoteChanged(combined.take(MAX_FEEDBACK_NOTE_CHARS))
                    }
                }
                voiceError = null
                VoiceSessionService.clearCaptureNote()
                haptics.performHapticFeedback(if (changed) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
            }
            CaptureNotePhase.ERROR -> {
                awaitingVoiceNote = false
                voiceError = captureNote.error ?: if (voiceEditing) "Could not edit the note by voice" else "Could not transcribe voice note"
                VoiceSessionService.clearCaptureNote()
                haptics.performHapticFeedback(HapticFeedbackType.Reject)
            }
            else -> Unit
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (awaitingVoiceNote) {
                VoiceSessionService.cancelCaptureNote(context)
                VoiceSessionService.clearCaptureNote()
            }
        }
    }

    fun startVoiceNoteNow(edit: Boolean) {
        if (posting || awaitingVoiceNote || (edit && noteText.isBlank())) return
        onPrepareVoiceNote()
        voiceError = null
        voiceNotice = null
        submitError = null
        voiceEditing = edit
        awaitingVoiceNote = true
        runCatching {
            VoiceSessionService.beginCaptureNote(context, editBase = if (edit) noteText else null)
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }.onFailure { error ->
            awaitingVoiceNote = false
            voiceError = error.message ?: "Microphone unavailable"
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
        }
    }

    var permissionForEdit by remember { mutableStateOf(false) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoiceNoteNow(permissionForEdit) else voiceError = "Allow microphone access to dictate feedback"
    }

    fun launchVoiceNote(edit: Boolean) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        permissionForEdit = edit
        if (granted) startVoiceNoteNow(edit) else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    val dictating = awaitingVoiceNote && (captureNote.phase == CaptureNotePhase.RECORDING || captureNote.phase == CaptureNotePhase.TRANSCRIBING)
    val effectiveMasked = attachment?.privacyMasked ?: privacyMask
    val canUseVoice = !posting && !savingToMac && !awaitingVoiceNote
    val canPost = canUseVoice && (noteText.isNotBlank() || attachment != null)

    Box(Modifier.fillMaxSize().background(Aw.Bg)) {
        when {
            confirmNewVoiceNote -> NewVoiceNoteConfirmation(
                existingNoteNotice = if (noteText.isBlank()) null else "The new recording will be added to your draft.",
                onRecord = {
                    confirmNewVoiceNote = false
                    launchVoiceNote(edit = false)
                },
                onDismiss = { confirmNewVoiceNote = false },
            )
            dictating -> {
                DictationScreen(
                    recording = captureNote.phase == CaptureNotePhase.RECORDING,
                    transcribing = captureNote.phase == CaptureNotePhase.TRANSCRIBING,
                    level = captureNote.meterLevel,
                    transcriptionElapsedMillis = transcribingElapsedMs,
                    lead = if (voiceEditing) "Edit note by voice" else "Feedback voice note",
                    target = "",
                    engine = TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO,
                    onFinish = { VoiceSessionService.finishCaptureNote(context) },
                    onCancel = {
                        awaitingVoiceNote = false
                        VoiceSessionService.cancelCaptureNote(context)
                    },
                )
            }
            editChoices.isNotEmpty() -> {
                BackHandler { editChoices = emptyList() }
                AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp, spacing = 8.dp) {
                    AwScreenTitle("Which one?")
                    Text("That edit fits more than one place. Choose the version to keep.", style = AwType.Caption, textAlign = TextAlign.Center)
                    editChoices.forEachIndexed { index, choice ->
                        Box(Modifier.maskCaptureContent()) {
                            ChoiceCard("Match ${index + 1}", choice, enabled = true) {
                                onNoteChanged(choice.take(MAX_FEEDBACK_NOTE_CHARS))
                                editChoices = emptyList()
                            }
                        }
                    }
                    AwPillButton("Keep note", { editChoices = emptyList() }, modifier = Modifier.fillMaxWidth())
                }
            }
            submitted != null -> {
                AwScrollColumn(bottomPadding = 76.dp) {
                    Box(
                        Modifier.size(38.dp).clip(CircleShape).background(Aw.Ready.copy(alpha = .16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = Aw.ReadyText, modifier = Modifier.size(20.dp))
                    }
                    AwScreenTitle("Feedback posted")
                    Text(
                        buildString {
                            append("Posted publicly on GitHub")
                            submitted?.issueNumber?.let { append(" (#").append(it).append(')') }
                            append('.')
                        },
                        style = AwType.Caption.copy(color = Aw.ReadyText),
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "Thank you for helping improve Agentic Wear 2.0 Alpha 1.",
                        style = AwType.Micro,
                        textAlign = TextAlign.Center,
                    )
                }
                AwEdgeButton("Done", onClick = onDone)
            }
            else -> {
                AwScrollColumn(bottomPadding = 76.dp, spacing = 6.dp) {
                    AwScreenTitle("Leave feedback")
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Aw.Surface)
                            .border(1.dp, Aw.Line, RoundedCornerShape(14.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(14.dp))
                        Text(
                            "Posts publicly on GitHub (Bughunter-Geek/agentic-wear).",
                            style = AwType.Micro.copy(color = Aw.TextSecondary, lineHeight = 13.sp),
                        )
                    }

                    // Text + voice note card
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Aw.Surface)
                            .border(1.dp, Aw.SurfaceHigh, RoundedCornerShape(18.dp))
                            .padding(start = 11.dp, end = 9.dp, top = 9.dp, bottom = 8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            BasicTextField(
                                value = noteText,
                                onValueChange = { value ->
                                    submitError = null
                                    voiceNotice = null
                                    onNoteChanged(value.take(MAX_FEEDBACK_NOTE_CHARS))
                                },
                                textStyle = TextStyle(color = Aw.Text, fontSize = 13.5.sp, lineHeight = 18.sp),
                                cursorBrush = SolidColor(Aw.Text),
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp, max = 96.dp)
                                    .focusRequester(noteFocus)
                                    .maskCaptureContent()
                                    .semantics { contentDescription = "Feedback message" },
                                decorationBox = { inner ->
                                    if (noteText.isEmpty()) {
                                        Text("Describe a bug or idea…", color = Aw.TextTertiary, fontSize = 13.5.sp)
                                    }
                                    inner()
                                },
                            )
                            if (noteText.isNotBlank()) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    NoteChip(Icons.Rounded.Keyboard, label = if (state.isPaired) null else "Edit note",
                                        description = "Edit note with keyboard", enabled = canUseVoice) {
                                        noteFocus.requestFocus()
                                        keyboard?.show()
                                    }
                                    if (state.isPaired) {
                                        ComposerChip(
                                            label = "Edit by voice",
                                            icon = Icons.Rounded.Mic,
                                            enabled = canUseVoice,
                                            onClick = {
                                                keyboard?.hide()
                                                launchVoiceNote(edit = true)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (state.isPaired) {
                        NoteChip(Icons.Rounded.Mic, label = "New voice note", enabled = canUseVoice) {
                            keyboard?.hide()
                            confirmNewVoiceNote = true
                        }
                    }

                    voiceNotice?.let { notice ->
                        Text(notice, style = AwType.Micro.copy(color = Aw.TextSecondary), textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp))
                    }

                    AwToggleRow(
                        title = "Hide private text",
                        subtitle = if (privacyMask) "Masks chat text & mutes clip audio" else "Text visible in captures",
                        checked = privacyMask,
                        onToggle = { enabled ->
                            onPrivacyMaskChanged(enabled)
                            submitError = null
                        },
                    )

                    if (!privacyMask) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Aw.AttentionSurface)
                                .border(1.dp, Aw.Attention.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Aw.Attention, modifier = Modifier.padding(top = 1.dp).size(14.dp))
                            Text(
                                "Text hiding is off. Feedback posts publicly on GitHub — use a throwaway chat if possible.",
                                style = AwType.Micro.copy(color = Aw.Attention, lineHeight = 13.5.sp),
                            )
                        }
                    }

                    if (attachment == null) {
                        AwRowCard(onClick = { if (!posting) onStartCapture() }, enabled = !posting, minHeight = 48.dp) {
                            Icon(Icons.Rounded.PhotoCamera, contentDescription = null, tint = Aw.Working, modifier = Modifier.size(16.dp))
                            AwRowText("Capture screen or clip", "Tap shot · hold for up to 60s clip", Modifier.weight(1f))
                        }
                    } else {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(Aw.CardShape)
                                .background(Aw.SurfaceRaised)
                                .border(1.dp, Aw.Line, Aw.CardShape)
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val video = attachment.kind == WatchCaptureKind.VIDEO
                                Row(
                                    Modifier
                                        .weight(1f)
                                        .clickable(enabled = !posting && !savingToMac, role = Role.Button) { viewingCapture = true }
                                        .semantics { contentDescription = if (video) "Play attached clip" else "View attached screenshot" },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                Box(
                                    Modifier.size(36.dp).clip(CircleShape).background(Aw.Surface).border(1.dp, Aw.LineStrong, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    attachment.preview?.let { bmp ->
                                        Image(bmp, null, Modifier.fillMaxSize().maskCaptureContent(), contentScale = ContentScale.Crop)
                                    }
                                    if (video) {
                                        Box(Modifier.size(18.dp).clip(CircleShape).background(Color.Black.copy(alpha = .55f)), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                        }
                                    }
                                }
                                Column(Modifier.weight(1f)) {
                                    val label = if (attachment.kind == WatchCaptureKind.VIDEO) {
                                        "Clip · ${formatCaptureDuration(attachment.durationMs)} · ${formatCaptureSize(attachment.byteLength)}"
                                    } else {
                                        "Screenshot · ${formatCaptureSize(attachment.byteLength)}"
                                    }
                                    Text(label, style = AwType.Caption.copy(color = Aw.Text, fontWeight = FontWeight.SemiBold))
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Icon(
                                            if (attachment.privacyMasked) Icons.Rounded.Lock else Icons.Rounded.WarningAmber,
                                            contentDescription = null,
                                            tint = if (attachment.privacyMasked) Aw.ReadyText else Aw.Attention,
                                            modifier = Modifier.size(11.dp),
                                        )
                                        Text(
                                            if (attachment.privacyMasked) "Private text masked" else "Real text visible (public)",
                                            style = AwType.Micro.copy(color = if (attachment.privacyMasked) Aw.ReadyText else Aw.Attention),
                                        )
                                    }
                                    Text(if (video) "Tap to play" else "Tap to view", style = AwType.Micro.copy(color = Aw.TextTertiary))
                                }
                                }
                                Box(
                                    Modifier.size(30.dp).clip(CircleShape).clickable(enabled = !posting && !savingToMac, role = Role.Button) { onRemoveAttachment() }
                                        .semantics { contentDescription = "Remove attachment" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Aw.TextSecondary, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }

                    if (attachment != null && state.isPaired) {
                        AwPillButton(if (savedOnMac) "Saved on your Mac" else if (savingToMac) "Saving…" else "Save on Mac",
                            onClick = {
                                if (!savingToMac && !savedOnMac) {
                                    savingToMac = true
                                    submitError = null
                                    scope.launch {
                                        try {
                                            onSaveToMac(attachment, attachmentScreenLabel ?: "Settings", noteText)
                                                .onSuccess { savedOnMac = true }
                                                .onFailure { submitError = it.message ?: "Could not confirm the save. Check your Mac." }
                                        } finally { savingToMac = false }
                                    }
                                }
                            }, enabled = canUseVoice && !savedOnMac, modifier = Modifier.fillMaxWidth())
                    }

                    Text(
                        "Public posts include the app version, Watch model, theme and text size.",
                        style = AwType.Micro,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )

                    val shownError = submitError ?: voiceError
                    if (shownError != null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Aw.ErrorSurface)
                                .border(1.dp, Aw.Error.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = Aw.ErrorText, modifier = Modifier.size(13.dp))
                                Text(
                                    when {
                                        submitError != null -> "Could not post"
                                        voiceEditing -> "Could not edit by voice"
                                        else -> "Voice note failed"
                                    },
                                    style = AwType.Micro.copy(color = Aw.ErrorText, fontWeight = FontWeight.SemiBold),
                                )
                            }
                            Text(shownError, modifier = Modifier.maskCaptureContent(), style = AwType.Micro.copy(color = Aw.ErrorSoft, lineHeight = 14.sp))
                        }
                    }
                }

                AwEdgeButton(
                    label = if (posting) "Posting…" else "Post publicly",
                    icon = if (posting) null else Icons.Rounded.ArrowUpward,
                    enabled = canPost,
                    onClick = {
                        if (!canPost) return@AwEdgeButton
                        posting = true
                        submitError = null
                        voiceError = null
                        haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                        scope.launch {
                            val res = onSubmit(
                                noteText,
                                attachmentScreenLabel ?: "Settings",
                                effectiveMasked,
                                attachment,
                            )
                            posting = false
                            res.onSuccess { result ->
                                submitted = result
                                onRemoveAttachment()
                                onNoteChanged("")
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            }.onFailure { err ->
                                submitError = err.message ?: "Could not post feedback"
                                haptics.performHapticFeedback(HapticFeedbackType.Reject)
                            }
                        }
                    },
                )
            }
        }
        if (viewingCapture && attachment != null) {
            FeedbackCaptureViewer(attachment) { viewingCapture = false }
        }
    }
}

@Composable
internal fun NewVoiceNoteConfirmation(existingNoteNotice: String?, onRecord: () -> Unit, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    AwScrollColumn(topPadding = 30.dp, bottomPadding = 36.dp) {
        AwScreenTitle("Record a new voice note?")
        existingNoteNotice?.let {
            Text(it, style = AwType.Caption, textAlign = TextAlign.Center)
        }
        Text(
            "Your paired Mac transcribes the recording using your Fluid Speech Pro settings.",
            style = AwType.Caption,
            textAlign = TextAlign.Center,
        )
        AwOption("Record note", null, false, onClick = onRecord)
        AwOption("Cancel", null, false, onClick = onDismiss)
    }
}

@Composable
private fun NoteChip(icon: ImageVector, label: String?, enabled: Boolean, description: String? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .heightIn(min = 32.dp)
            .clip(Aw.PillShape)
            .background(Aw.SurfaceHigh)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(horizontal = if (label == null) 9.dp else 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = Aw.Text, modifier = Modifier.size(14.dp))
        if (label != null) Text(label, color = Aw.Text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
    }
}
