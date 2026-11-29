package io.github.sirbughunter.agenticwear.model

enum class SessionStatus { ACTIVE, IDLE, NOT_LOADED, ERROR }

// Two bounded native lists:20 pages of50 recent tasks and20 pages of50 pins.
const val MAX_LOCAL_SESSION_SNAPSHOT = 2_000

data class AgentSession(
    val id: String,
    val title: String,
    val updatedAtMillis: Long,
    val status: SessionStatus,
    val ownedByWear: Boolean,
    val canAcceptDirectInput: Boolean,
    val watchReady: Boolean = false,
    val pinned: Boolean = false,
    val source: String? = null,
    /** "question" | "approval" when the chat is waiting for the user; null otherwise. */
    val attention: String? = null,
    /** Browser-route cloud chats only: selectable models and reasoning levels reported by the bridge. */
    val cloud: CloudModelInfo? = null,
    /** Dot chats only: whether the native voice channel is ready; null when the bridge doesn't say. */
    val voiceReady: Boolean? = null,
    val compacting: Boolean = false,
    /** T3 Code chats only: the provider and model the chat runs on. */
    val t3: T3ChatInfo? = null,
    /** Browser chats only: the bridge could not open it, and its page has not reported since. */
    val openFailed: Boolean = false,
)

/** The provider and model a T3 Code chat runs on; changing it happens in T3 Code, not on the Watch. */
data class T3ChatInfo(
    val instanceId: String,
    val provider: String,
    val model: String,
    val modelLabel: String,
    val project: String? = null,
    val effort: String? = null,
    val runtimeMode: String? = null,
    val serviceTier: String? = null,
)

data class T3Model(val model: String, val label: String, val reasoningEfforts: List<String> = emptyList(), val codexSpeed: Boolean = false)

data class T3Provider(val instanceId: String, val label: String, val models: List<T3Model>, val runtimeModes: List<String> = emptyList(),
    /** The provider's driver (codex, claudeAgent, antigravity), which decides the permission names and labels it offers. */
    val driver: String? = null)

/** A T3 Code project a new chat can start in. */
data class T3Project(val id: String, val title: String)

/**
 * Models a new T3 Code chat can start on, as reported by the bridge from T3's own model list, plus the projects it
 * can start in ([projects] is empty when an older bridge reports only its default project's [projectTitle]).
 */
data class T3Catalog(val providers: List<T3Provider>, val projectTitle: String?, val projects: List<T3Project> = emptyList(),
    /** The bridge accepts a model choice with a screen capture. */
    val captureSelection: Boolean = false)

/**
 * The model chosen for a new T3 chat, or for switching an existing T3 chat when [threadId] is set.
 * [projectId]/[projectTitle] pick the project of a new chat (null: the bridge's default project). [prepare] asks the
 * bridge to put [effort] in place before the real first message, which only matters when the user chose an effort.
 */
data class T3Choice(
    val instanceId: String,
    val provider: String,
    val model: String,
    val label: String,
    val effort: String? = null,
    val threadId: String? = null,
    val projectId: String? = null,
    val projectTitle: String? = null,
    val prepare: Boolean = false,
    val runtimeMode: String? = null,
    val serviceTier: String? = null,
)

data class CloudModelInfo(
    val model: String?,
    val models: List<String>,
    val effortIndex: Int?,
    val effortLabel: String?,
    /** Reasoning labels by slider index; empty when the bridge did not report them. */
    val efforts: List<String>,
    val capabilities: CloudCapabilities? = null,
)

enum class ModelPicker { MAC, CLOUD, T3, NONE }

/** Mac chats keep the Codex picker, cloud chats get one only when the bridge reported options, Dot never. */
fun modelPickerFor(source: String?, cloud: CloudModelInfo?): ModelPicker = when (source) {
    "dot" -> ModelPicker.NONE
    "cloud" -> ModelPicker.CLOUD
    "t3" -> ModelPicker.T3
    else -> ModelPicker.MAC
}


/**
 * A model advertised by the private Codex bridge.
 *
 * The bridge owns the catalog so the watch never has to ship a stale list of
 * model IDs. `model` is the value sent back to App Server for a turn; `id` is
 * retained for diagnostics and future catalog updates.
 */
data class ModelOption(
    val id: String,
    val displayName: String,
    val model: String,
    val defaultReasoningEffort: String,
    val supportedReasoningEfforts: List<String>,
    val fastTier: String? = null,
    val isDefault: Boolean = false,
)

object ReasoningEffortPolicy {
    const val DEFAULT = "medium"

    val FALLBACK_OPTIONS: List<String> = listOf("low", "medium", "high", "xhigh")

    fun normalize(value: String?): String {
        val candidate = value?.trim()?.lowercase().orEmpty()
        return candidate.takeIf(::isSafeValue) ?: DEFAULT
    }

    fun options(model: ModelOption?): List<String> {
        val advertised = model?.supportedReasoningEfforts
            ?.map(::normalize)
            ?.distinct()
            ?.take(MAX_OPTIONS)
            .orEmpty()
        return if (advertised.isEmpty()) FALLBACK_OPTIONS else advertised
    }

    fun defaultFor(model: ModelOption?): String {
        val options = options(model)
        val advertised = model?.defaultReasoningEffort?.let(::normalize)
        return advertised?.takeIf(options::contains)
            ?: DEFAULT.takeIf(options::contains)
            ?: options.first()
    }

    fun label(value: String): String = when (normalize(value)) {
        "low" -> "Low"
        "medium" -> "Medium"
        "high" -> "High"
        "xhigh" -> "Extra High"
        "max" -> "Max"
        "ultra" -> "Ultra"
        else -> normalize(value)
            .replace('-', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter(String::isNotBlank)
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
    }

    fun isSafeValue(value: String): Boolean = value.length in 1..32 &&
        value.all { it.isLetterOrDigit() || it in "-_.:" }

    private const val MAX_OPTIONS = 8
}

enum class AlertKind { COMPLETE, PERMISSION, ERROR, QUESTION }

data class AgentAlert(
    val eventId: String,
    val kind: AlertKind,
    val threadId: String,
    val title: String,
    val detail: String,
    val occurredAtMillis: Long,
    val approvalId: String? = null,
    val canControl: Boolean = false,
    /** QUESTION alerts only: answer choices (at most [MAX_QUESTION_OPTIONS]), the agent message item id and question index. */
    val options: List<String> = emptyList(),
    val questionItemId: String? = null,
    val questionIndex: Int = 0,
)

const val MAX_QUESTION_OPTIONS = 4

enum class TranscriptionEngine { BRIDGE_PHONON, DEVICE_SPEECH, BRIDGE_BARK_CLEAN, BRIDGE_FLUID_SPEECH_PRO;
    val usesBridge: Boolean get() = this != DEVICE_SPEECH
    val bridgeBackend: String? get() = when (this) {
        BRIDGE_PHONON -> "phonon"
        BRIDGE_BARK_CLEAN -> "bark"
        BRIDGE_FLUID_SPEECH_PRO -> "fluidvoice"
        DEVICE_SPEECH -> null
    }
}

enum class ApprovalMode { ALERT_ONLY, ALLOW_CONTROLS }

enum class FollowUpAction(val wireValue: String) {
    DEFAULT("default"),
    QUEUE("queue"),
    STEER("steer"),
}

const val MAX_TRANSCRIPT_CHARS = 12_000

data class Transcript(
    val requestId: String,
    val text: String,
    val threadId: String?,
    val revised: Boolean = false,
    val rawText: String? = null,
    val undoText: String? = null,
    val editNotice: String? = null,
    val editChoices: List<String> = emptyList(),
    /** Original saved-browser record; its delivery remains uncertain during review. */
    val savedBrowserDraftId: String? = null,
    /**
     * Model/effort chosen for THIS message to an existing local Codex chat; null keeps the chat's own. The draft owns the
     * choice, so it is parked with the draft, kept when a send fails and cleared with the draft once the send is accepted.
     */
    val chosenModel: String? = null,
    val chosenEffort: String? = null,
)

data class ParkedLocalDraft(val transcript: Transcript, val submitAsNewSession: Boolean, val selectedThreadId: String? = transcript.threadId) {
    /** Another saved copy of the same message: same text, for the same chat, from the same source. Saving keeps one. */
    fun isSameMessageAs(other: ParkedLocalDraft): Boolean =
        transcript.requestId != other.transcript.requestId && transcript.text.trim() == other.transcript.text.trim() &&
            transcript.threadId == other.transcript.threadId && selectedThreadId == other.selectedThreadId &&
            submitAsNewSession == other.submitAsNewSession && transcript.savedBrowserDraftId == other.transcript.savedBrowserDraftId
}

enum class ChatPhase { COMMENTARY, FINAL_ANSWER, UNKNOWN }

enum class ChatRole { USER, ASSISTANT }

enum class ChatMessageKind { MESSAGE, PERMISSION }

enum class FeedbackRating { LIKED, DISLIKED }

data class ChatParagraph(
    val id: String,
    val text: String,
    val phase: ChatPhase,
)

data class ChatQuestion(
    val title: String,
    val options: List<String> = emptyList(),
    /** What each option means, in the same order; blank where the label says it all (T3 questions). */
    val details: List<String> = emptyList(),
    /** The asker's short label for the question, such as "Codex update" (T3 questions). */
    val header: String? = null,
    /** False when only the listed options are accepted, so the card offers no answer in your own words. */
    val ownWords: Boolean = true,
)

data class ChatImage(val id: String, val label: String, val prototype: Boolean = false, val video: Boolean = false)

data class ChatMessage(
    val id: String,
    val turnId: String,
    val role: ChatRole,
    val text: String,
    val phase: ChatPhase,
    val kind: ChatMessageKind = ChatMessageKind.MESSAGE,
    val approvalId: String? = null,
    val approvalScope: String? = null,
    val canControl: Boolean = false,
    val resolved: Boolean = false,
    val watchRequestId: String? = null,
    /** User messages only: "steer" (sent into a running turn) or "queued" (waiting for the current turn). */
    val delivery: String? = null,
    /** Assistant messages only: questions the agent asked (bridge build 85+). */
    val questions: List<ChatQuestion> = emptyList(),
    val questionItemId: String? = null,
    val answered: Boolean = false,
    /** Transport preview only: the remaining text must come from full history. */
    val truncated: Boolean = false,
    /** Codex started this message as the answer: it may be read aloud while it is still being written. */
    val liveAnswer: Boolean = false,
    /** T3: the message is fully written, even mid-turn (T3 labels no answer until the turn ends). */
    val settled: Boolean = false,
    /** T3 cards only: choices beyond "allow once" that T3 itself listed for this request ("session", "always"). */
    val approvalGrants: List<String> = emptyList(),
    /** T3 app-access cards: the question and an optional source line, the same text as [text] in pieces. */
    val approvalTitle: String? = null,
    val approvalSource: String? = null,
    val images: List<ChatImage> = emptyList(),
    /** Cached approval only. Remembers its layout while live controls are unavailable. */
    val lastOfferedControls: Boolean? = null,
    /** A question kept visible while its live answer options refresh. Set only by the Watch. */
    val questionRefreshing: Boolean = false,
) {
    /** Unanswered assistant message that still waits for the user's answer. */
    val needsAnswer: Boolean get() = showsPendingQuestion && !questionRefreshing

    val showsPendingQuestion: Boolean
        get() = role == ChatRole.ASSISTANT && kind == ChatMessageKind.MESSAGE &&
            questions.isNotEmpty() && !questionItemId.isNullOrBlank() && !answered
}

object ChatDisplayPolicy {
    fun startsCollapsed(message: ChatMessage, collapseUpdates: Boolean): Boolean =
        collapseUpdates && !message.showsPendingQuestion &&
            message.kind == ChatMessageKind.MESSAGE &&
            message.role == ChatRole.ASSISTANT &&
            message.phase == ChatPhase.COMMENTARY
}

/** Native browser composer observations; these are never delivery receipts or chat history. */
enum class BrowserQueueState { QUEUED, SENDING, BLOCKED, UNCERTAIN }

data class BrowserQueueItem(
    val id: String,
    val text: String,
    val state: BrowserQueueState,
    val watchRequestId: String? = null,
) {
    val statusLabel: String get() = when (state) {
        BrowserQueueState.QUEUED -> "Queued on desktop"
        BrowserQueueState.SENDING -> "Sending"
        BrowserQueueState.BLOCKED -> "Needs attention"
        BrowserQueueState.UNCERTAIN -> "Delivery unconfirmed"
    }
}

/** Saved by the desktop host before one exact native Delete click. Never a send receipt. */
data class SavedBrowserDraft(
    val id: String,
    val watchRequestId: String,
    val text: String,
    val retired: Boolean,
    val savedAtMillis: Long,
)

enum class ActivityIcon { THINKING, SEARCH, WEB, FILE, TERMINAL, TOOL }
data class ActivityHeadline(val icon: ActivityIcon, val title: String)
enum class ActivityState { RUNNING, COMPLETED, FAILED, STOPPED }
data class ActivityStep(val id: String, val turnId: String, val icon: ActivityIcon, val title: String, val state: ActivityState,
    val afterMessageId: String? = null)

data class ChatSnapshot(
    val threadId: String,
    val title: String,
    val status: SessionStatus,
    val paragraphs: List<ChatParagraph>,
    val generatedAtMillis: Long,
    val requestId: String? = null,
    val messages: List<ChatMessage> = paragraphs.map { paragraph ->
        ChatMessage(
            id = paragraph.id,
            turnId = paragraph.id,
            role = ChatRole.ASSISTANT,
            text = paragraph.text,
            phase = paragraph.phase,
        )
    },
    /** True until full history for this generation arrives, including after cache restoration. */
    val partial: Boolean = false,
    /** History is not ready; an empty payload must not erase the cached conversation. */
    val historyLoading: Boolean = false,
    val cloud: CloudModelInfo? = null,
    /** Routing only: not proof that permission is currently pending. */
    val approvalRoute: String? = null,
    /** Latest per-chat browser composer observation; kept separate from canonical messages. */
    val browserQueue: List<BrowserQueueItem>? = null,
    val savedBrowserDrafts: List<SavedBrowserDraft>? = null,
    /** Null means this transport omitted agent status; empty explicitly clears it. */
    val agents: List<AgentActivity>? = null,
    /** Bounded major step carried through the chat cache; never a reasoning body or command output. */
    val activityHeadline: ActivityHeadline? = null,
    val activitySteps: List<ActivityStep>? = null,
    /** The running turn's latest few steps, sent with a preview that could not carry the full list; merged by id. */
    val activityTail: List<ActivityStep>? = null,
    val compacting: Boolean = false,
    /** What Codex has saved for this local chat. For DISPLAY only: it is never sent back as an override. Null = unknown. */
    val savedSettings: SavedChatSettings? = null,
    val revision: String? = null,
) {
    val hasReadyHistory: Boolean
        get() = !historyLoading && !partial && messages.none { it.truncated }
}

data class ChatUnchanged(
    val requestId: String,
    val threadId: String,
    val revision: String,
    val generatedAtMillis: Long,
)

const val MAX_MERGED_CHAT_MESSAGES = 120

/** Updates known steps and appends new ones from a preview's tail, keeping order and the newest 48. */
fun mergeActivityTail(current: List<ActivityStep>?, tail: List<ActivityStep>?): List<ActivityStep>? {
    if (tail.isNullOrEmpty()) return current
    val steps = current.orEmpty().toMutableList()
    for (step in tail) {
        val index = steps.indexOfFirst { it.id == step.id && it.turnId == step.turnId }
        if (index >= 0) steps[index] = step else steps.add(step)
    }
    return steps.takeLast(48)
}

/** Keep transport completeness separate from status/control freshness. */
/** The model id and reasoning effort Codex has saved for a local chat. A null field is unknown. */
data class SavedChatSettings(val model: String?, val effort: String?)

fun mergeChatSnapshot(current: ChatSnapshot?, incoming: ChatSnapshot): ChatSnapshot {
    val merged = mergeChatSnapshotContent(current, incoming).copy(activityTail = null)
    if (current == null || current.threadId != incoming.threadId)
        return merged.copy(activitySteps = incoming.activitySteps ?: mergeActivityTail(null, incoming.activityTail))
    if (incoming.generatedAtMillis < current.generatedAtMillis) return merged
    val rows = retainQuestionRows(current, incoming, retainApprovalRows(current, incoming, merged.messages))
    return merged.copy(messages = rows, agents = mergeAgentActivities(current.agents, incoming.agents),
        // A preview without the full list may still carry the running turn's newest steps: merge them in by id.
        activitySteps = incoming.activitySteps ?: mergeActivityTail(current.activitySteps, incoming.activityTail),
        // Omitted means unknown, never cleared: a push that cannot carry it keeps the last known value.
        savedSettings = incoming.savedSettings ?: current.savedSettings)
}

/** A short push can omit all T3 questions. Keep their positions without retaining answer authority. */
private fun retainQuestionRows(current: ChatSnapshot, incoming: ChatSnapshot, rows: List<ChatMessage>): List<ChatMessage> {
    val prior = current.messages.filter { it.questions.isNotEmpty() }.associateBy { it.id }
    if (prior.isEmpty()) return rows
    val offered = if (incoming.historyLoading) emptyMap() else incoming.messages.associateBy { it.id }
    val incomplete = incoming.historyLoading || incoming.partial
    val retained = prior.values.filter { old ->
        old.showsPendingQuestion && old.id !in offered && incomplete
    }.associateBy { it.id }
    val refreshed = rows.mapNotNull { row ->
        val old = prior[row.id]?.takeIf { it.turnId == row.turnId } ?: return@mapNotNull row
        val offer = offered[row.id]
        when {
            row.id in retained -> null // Reinsert at its original anchor below.
            offer == null -> if (old.showsPendingQuestion) null else row
            !old.questionItemId.isNullOrBlank() && old.answered && !row.answered &&
                row.questionItemId == old.questionItemId -> old
            row.answered && row.questionItemId == null -> row.copy(questionItemId = old.questionItemId)
            incomplete && old.showsPendingQuestion && !row.answered && row.questionItemId == null ->
                old.copy(questionRefreshing = true)
            else -> row
        }
    }
    if (retained.isEmpty()) return refreshed
    val anchors = refreshed.mapTo(mutableSetOf()) { it.id }
    val after = mutableMapOf<String?, MutableList<ChatMessage>>()
    var anchor: String? = null
    for (old in current.messages) {
        if (old.id in anchors) anchor = old.id
        retained[old.id]?.let { after.getOrPut(anchor) { mutableListOf() }.add(it.copy(questionRefreshing = true)) }
    }
    val anchored = buildList {
        addAll(after[null].orEmpty())
        for (row in refreshed) { add(row); addAll(after[row.id].orEmpty()) }
    }
    if (anchored.size <= MAX_MERGED_CHAT_MESSAGES) return anchored
    val keep = anchored.filter { it.showsPendingQuestion || it.kind == ChatMessageKind.PERMISSION }
        .takeLast(MAX_MERGED_CHAT_MESSAGES).mapTo(mutableSetOf()) { it.id }
    for (row in anchored.asReversed()) if (keep.size < MAX_MERGED_CHAT_MESSAGES) keep.add(row.id)
    return anchored.filter { it.id in keep }
}

/** Keep omitted approvals anchored to their neighbours while the task runs. Never grant authority from history. */
private fun retainApprovalRows(current: ChatSnapshot, incoming: ChatSnapshot, rows: List<ChatMessage>): List<ChatMessage> {
    if (current.messages.none { it.kind == ChatMessageKind.PERMISSION }) return rows
    // A delivered decision is final for its exact request, even if a pending snapshot was already in flight.
    val resolved = current.messages.filter { it.kind == ChatMessageKind.PERMISSION && it.resolved && it.approvalId != null }.associateBy { it.id }
    val refreshed = if (resolved.isEmpty()) rows else rows.map { row ->
        val prior = resolved[row.id]
        if (row.kind == ChatMessageKind.PERMISSION && prior != null && prior.turnId == row.turnId &&
            prior.approvalId == row.approvalId && !row.resolved) row.copy(resolved = true, canControl = false) else row
    }
    val offered = if (incoming.historyLoading) emptySet() else incoming.messages.mapTo(mutableSetOf()) { it.id }
    val omitted = current.messages.filter { it.kind == ChatMessageKind.PERMISSION && it.id !in offered }
    if (omitted.isEmpty()) return refreshed
    val missingIds = omitted.mapTo(mutableSetOf()) { it.id }
    val base = refreshed.filterNot { it.id in missingIds }
    val completedTurns = if (incoming.hasReadyHistory && incoming.status == SessionStatus.IDLE)
        incoming.messages.filter { it.kind == ChatMessageKind.MESSAGE && it.role == ChatRole.ASSISTANT &&
            it.phase == ChatPhase.FINAL_ANSWER && !it.liveAnswer && !it.needsAnswer }.mapTo(mutableSetOf()) { it.turnId }
        else emptySet()
    if (incoming.hasReadyHistory && incoming.status == SessionStatus.ERROR) return base
    val anchors = base.mapTo(mutableSetOf()) { it.id }
    val after = mutableMapOf<String?, MutableList<ChatMessage>>()
    var anchor: String? = null
    for (old in current.messages) {
        if (old.id in anchors) anchor = old.id
        if (old.id in missingIds && old.turnId !in completedTurns) after.getOrPut(anchor) { mutableListOf() }.add(
            old.copy(canControl = false, lastOfferedControls = old.lastOfferedControls ?: old.canControl))
    }
    val anchored = buildList {
        addAll(after[null].orEmpty())
        for (row in base) {
            add(row)
            addAll(after[row.id].orEmpty())
        }
    }
    if (anchored.size <= MAX_MERGED_CHAT_MESSAGES) return anchored
    // A busy turn can fill a history window while a decision is still on screen.
    val keep = anchored.filter { it.kind == ChatMessageKind.PERMISSION }.takeLast(MAX_MERGED_CHAT_MESSAGES).mapTo(mutableSetOf()) { it.id }
    anchored.asReversed().forEach { if (keep.size < MAX_MERGED_CHAT_MESSAGES) keep.add(it.id) }
    return anchored.filter { it.id in keep }
}

private fun mergeChatSnapshotContent(current: ChatSnapshot?, incoming: ChatSnapshot): ChatSnapshot {
    if (current == null || current.threadId != incoming.threadId) return incoming
    if (incoming.generatedAtMillis < current.generatedAtMillis) {
        // An older full inbox payload can fill a known preview, but cannot roll back
        // newer turns, status, permissions, request identity or completeness.
        if (!incoming.hasReadyHistory || !current.partial) return current
        val full = incoming.messages.associateBy { it.id }
        val hydrated = current.messages.map { preview ->
            val known = full[preview.id]
            if (known != null && preview.isPreviewOf(known)) preview.copy(text = known.text, truncated = false)
            else preview
        }
        // A full inbox window can arrive after a newer push containing only its
        // last few messages. It proves completeness only when that entire push is
        // a matching suffix of the full window; a new turn or an edit must wait
        // for a newer complete read. Preserve the push's current control metadata.
        val suffix = incoming.messages.takeLast(current.messages.size)
        val fullyCovered = !current.historyLoading && current.messages.isNotEmpty() &&
            suffix.size == current.messages.size && current.messages.zip(suffix).all { (preview, known) ->
                preview.id == known.id && preview.turnId == known.turnId && preview.role == known.role &&
                    preview.kind == known.kind &&
                    (preview.text == known.text && !preview.truncated || preview.isPreviewOf(known))
            }
        if (!fullyCovered) {
            // A newer push may already contain the next turn. Its arrival must
            // not throw away the older full window's known conversation prefix.
            val anchor = incoming.messages.indexOfFirst { old -> hydrated.any { it.id == old.id } }
            val prefix = if (anchor < 0) emptyList() else incoming.messages.take(anchor)
                .map { it.copy(canControl = false, answered = true, questionItemId = null) }
            return current.copy(
                messages = (prefix + hydrated).distinctBy { it.id }.takeLast(MAX_MERGED_CHAT_MESSAGES),
                revision = null,
            )
        }
        val latest = hydrated.associateBy { it.id }
        return current.copy(
            messages = incoming.messages.map { message ->
                latest[message.id] ?: message.copy(canControl = false, answered = true, questionItemId = null)
            }.takeLast(MAX_MERGED_CHAT_MESSAGES),
            partial = false,
            revision = null,
        )
    }
    if (incoming.historyLoading) return incoming.copy(
        browserQueue = incoming.browserQueue ?: current.browserQueue,
        savedBrowserDrafts = incoming.savedBrowserDrafts ?: current.savedBrowserDrafts,
        messages = current.messages.map { it.copy(canControl = false, answered = true, questionItemId = null) },
        paragraphs = current.paragraphs, partial = current.partial || incoming.partial,
        cloud = incoming.cloud ?: current.cloud,
        revision = null)
    if (!incoming.partial) {
        // Browser virtualization or a new document can supply a smaller recent
        // window. Shared identities prove its retained older prefix still belongs
        // to this chat; only the incoming window can carry live controls.
        val first = incoming.messages.firstOrNull()?.id
        val anchor = current.messages.indexOfFirst { it.id == first }
        return if (anchor > 0) incoming.copy(messages = (current.messages.take(anchor)
            .map { it.copy(canControl = false, answered = true, questionItemId = null) } + incoming.messages).takeLast(MAX_MERGED_CHAT_MESSAGES),
            browserQueue = incoming.browserQueue ?: current.browserQueue,
            savedBrowserDrafts = incoming.savedBrowserDrafts ?: current.savedBrowserDrafts)
        else incoming.copy(browserQueue = incoming.browserQueue ?: current.browserQueue,
            savedBrowserDrafts = incoming.savedBrowserDrafts ?: current.savedBrowserDrafts)
    }
    val currentIds = current.messages.map { it.id }.toSet()
    val firstOverlap = incoming.messages.firstOrNull { it.id in currentIds }?.id
    val kept = if (firstOverlap == null) current.messages else current.messages.takeWhile { it.id != firstOverlap }
    val known = current.messages.associateBy { it.id }
    val merged = LinkedHashMap<String, ChatMessage>()
    kept.forEach { merged[it.id] = it }
    incoming.messages.forEach { message ->
        val prior = known[message.id]
        // Preserve richer content only for a proven preview of the same message.
        // Always use incoming permission/question metadata, including resolution.
        merged[message.id] = if (prior != null && message.isPreviewOf(prior)) {
            message.copy(text = prior.text, truncated = prior.truncated)
        } else message
    }
    // A later heartbeat carrying only already-known messages cannot downgrade full history.
    val alreadyFull = current.hasReadyHistory && incoming.messages.isNotEmpty() &&
        incoming.messages.all { message ->
            known[message.id]?.let { prior -> message.turnId == prior.turnId && message.role == prior.role &&
                message.kind == prior.kind && (message.text == prior.text || message.isPreviewOf(prior)) } == true
        }
    val visible = if (alreadyFull) current.messages.map { prior ->
        merged[prior.id] ?: prior.copy(canControl = false, answered = true, questionItemId = null)
    } else merged.values.toList()
    return incoming.copy(messages = visible.takeLast(MAX_MERGED_CHAT_MESSAGES),
        partial = !alreadyFull, cloud = incoming.cloud ?: current.cloud,
        browserQueue = incoming.browserQueue ?: current.browserQueue,
        savedBrowserDrafts = incoming.savedBrowserDrafts ?: current.savedBrowserDrafts,
        revision = null)
}

private fun ChatMessage.isPreviewOf(full: ChatMessage): Boolean {
    if (id != full.id || turnId != full.turnId || role != full.role || kind != full.kind) return false
    // Legacy suffix recognition is confined to preview merging. Full/user text is
    // never stripped by a global replacement or guessed from its wording alone.
    val legacy = !truncated && text.endsWith(INLINE_CHAT_TRUNCATION_SUFFIX)
    if (!truncated && !legacy) return false
    val prefix = if (legacy) text.removeSuffix(INLINE_CHAT_TRUNCATION_SUFFIX) else text
    val fullText = if (full.truncated) full.text.removeSuffix(INLINE_CHAT_TRUNCATION_SUFFIX) else full.text
    return fullText.startsWith(prefix) && (fullText.length > prefix.length || !full.truncated)
}

internal const val INLINE_CHAT_TRUNCATION_SUFFIX = "\n[…continues on desktop]"

/** Dot and cloud chats run through the browser route, which cannot change model, effort or speed. */
fun supportsModelSelection(source: String?): Boolean = source != "dot" && source != "cloud"

sealed interface BridgePayload {
    val requestId: String

    data class SessionSync(override val requestId: String) : BridgePayload
    data class PrepareDraft(override val requestId: String) : BridgePayload
    data class CreateTranscription(
        override val requestId: String,
        val audioBase64: String,
        val mimeType: String,
        val threadId: String?,
        val previousText: String?,
        val backend: String? = null,
        val finalIntent: Boolean = false,
        val localEdit: Boolean = false,
        /** "Polish dictation": the Mac's edit model cleans up and structures a new Fluid Speech Pro dictation. */
        val polish: Boolean = false,
        /** Private builds: the Mac keeps a short troubleshooting record of this dictation for a screen capture. */
        val trace: Boolean = false,
    ) : BridgePayload
    data class SubmitTurn(
        override val requestId: String,
        val threadId: String?,
        val text: String,
        val model: String? = null,
        /** Null keeps the chat's own reasoning effort (sent as an explicit JSON null); only a user choice is ever sent. */
        val effort: String? = ReasoningEffortPolicy.DEFAULT,
        /** Cloud chats: [model] is a display name (may contain spaces) and this is the slider index. */
        val cloudEffortIndex: Int? = null,
        val cloudModel: Boolean = false,
        val followUpAction: FollowUpAction = FollowUpAction.DEFAULT,
        val cloudSelection: CloudSelectionRequest? = null,
        /** Keep a confirmed saved-browser review on its original browser route. */
        val browserOnly: Boolean = false,
        val fastMode: Boolean? = null,
        /** Starts a NEW T3 Code chat on this provider and model; null for every other turn. */
        val t3Selection: T3Choice? = null,
    ) : BridgePayload
    /** Answers an agent question; the bridge wraps it into the normal user-message path. */
    data class AnswerQuestion(
        override val requestId: String,
        val threadId: String,
        val questionItemId: String,
        val questionIndex: Int,
        val answer: String,
        val question: String? = null,
    ) : BridgePayload
    /** Fresh read-only receipt query; the nested encrypted request is evidence, never a resend. */
    data class CheckTurnDelivery(
        override val requestId: String,
        val originalRequestId: String,
        val threadId: String?,
        val originalEnvelope: String,
    ) : BridgePayload
    data class SetT3Permissions(override val requestId: String, val threadId: String, val instanceId: String, val runtimeMode: String, val expectedMode: String) : BridgePayload
    data class ApprovalResponse(
        override val requestId: String,
        val threadId: String,
        val approvalId: String,
        val decision: String,
        val approvalScope: String? = null,
        /** T3 cards only: remember an allow for the rest of the session ("session") or always ("always"). */
        val grant: String? = null,
    ) : BridgePayload
    data class SubmitFeedback(
        override val requestId: String,
        val threadId: String,
        val turnId: String,
        val itemId: String,
        val rating: FeedbackRating,
    ) : BridgePayload
    data class WatchChat(
        override val requestId: String,
        val threadId: String,
        val refreshPicker: Boolean = false,
        val background: Boolean = false,
        val knownChatRevision: String? = null,
        val knownSessionsRevision: String? = null,
    ) : BridgePayload
    data class UnwatchChat(
        override val requestId: String,
        val threadId: String,
    ) : BridgePayload
}
