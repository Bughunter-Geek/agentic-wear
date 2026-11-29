package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.SavedBrowserDraft
import io.github.sirbughunter.agenticwear.model.SavedChatSettings
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.CloudModelInfo
import io.github.sirbughunter.agenticwear.model.T3Catalog
import io.github.sirbughunter.agenticwear.model.T3ChatInfo
import io.github.sirbughunter.agenticwear.model.T3Choice
import io.github.sirbughunter.agenticwear.model.T3Model
import io.github.sirbughunter.agenticwear.model.T3Project
import io.github.sirbughunter.agenticwear.model.T3Provider
import io.github.sirbughunter.agenticwear.model.AlertKind
import io.github.sirbughunter.agenticwear.model.BridgePayload
import io.github.sirbughunter.agenticwear.model.ChatParagraph
import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatQuestion
import io.github.sirbughunter.agenticwear.model.MAX_QUESTION_OPTIONS
import io.github.sirbughunter.agenticwear.model.ChatMessage
import io.github.sirbughunter.agenticwear.model.ChatMessageKind
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.BrowserQueueItem
import io.github.sirbughunter.agenticwear.model.BrowserQueueState
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.ChatUnchanged
import io.github.sirbughunter.agenticwear.model.FeedbackRating
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.MAX_TRANSCRIPT_CHARS
import io.github.sirbughunter.agenticwear.model.MAX_LOCAL_SESSION_SNAPSHOT
import io.github.sirbughunter.agenticwear.model.ModelOption
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.notification.MAX_NOTIFY_TRACE_ALERTS
import io.github.sirbughunter.agenticwear.notification.NotifyTrace
import org.json.JSONArray
import org.json.JSONObject


/** How a user message entered the chat; anything else is ignored. */
internal val KNOWN_DELIVERY = setOf("steer", "queued")

/** What a chat can need from the user; anything else from a newer bridge is ignored. */
internal val KNOWN_ATTENTION = setOf("question", "approval", "secret")
object PayloadCodec {
    fun encode(payload: BridgePayload): String = when (payload) {
        is BridgePayload.SessionSync -> JSONObject()
            .put("version", 1)
            .put("kind", "session.sync")
            .put("requestId", payload.requestId)
            .toString()
        is BridgePayload.PrepareDraft -> JSONObject().put("version", 1).put("kind", "draft.prepare").put("requestId", payload.requestId).toString()
        is BridgePayload.CreateTranscription -> JSONObject()
            .put("version", 1)
            .put("kind", "transcription.create")
            .put("requestId", payload.requestId)
            .put("audioBase64", payload.audioBase64)
            .put("mimeType", payload.mimeType)
            .put("threadId", payload.threadId)
            .put("previousText", payload.previousText)
            .apply { if (payload.finalIntent) put("finalIntent", true); if (payload.localEdit) put("localEdit", true); if (payload.polish) put("polish", true); if (payload.trace) put("trace", true) }
            .apply { payload.backend?.let { put("backend", it) } }
            .toString()
        is BridgePayload.SubmitTurn -> JSONObject()
            .put("version", 1)
            .put("kind", "turn.submit")
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .put("text", payload.text)
            // JSONObject.put(key, null) would drop the key, which the bridge reads as "medium"; NULL says "keep the chat's own".
            .put("effort", payload.effort?.let(ReasoningEffortPolicy::normalize) ?: JSONObject.NULL)
            .apply { payload.model?.takeIf { if (payload.cloudModel) isSafeCloudLabel(it) else isSafeModelValue(it) }?.let { put("model", it) } }
            .apply { payload.cloudEffortIndex?.takeIf { it in 0..9 }?.let { put("cloudEffortIndex", it) } }
            .apply { payload.cloudSelection?.let { put("cloudSelection", CloudPickerCodec.requestJson(it)) } }
            .apply { payload.fastMode?.let { put("fastMode", it) } }
            .apply { payload.t3Selection?.takeIf { isSafeId(it.instanceId) && isSafeModelValue(it.model) }
                ?.let { put("t3Selection", JSONObject().put("instanceId", it.instanceId).put("model", it.model).apply { it.effort?.let { put("effort", it) }; it.runtimeMode?.let { mode -> require(mode in T3_RUNTIME_MODES); put("runtimeMode", mode) } }
                    .apply { it.serviceTier?.let { tier -> put("serviceTier", tier) } }
                    .apply { it.projectId?.takeIf(::isSafeId)?.let { project -> put("projectId", project) } }
                    .apply { if (it.prepare && it.effort != null) put("prepare", true) }) } }
            .apply { if (payload.browserOnly) put("browserOnly", true) }
            .apply { payload.followUpAction.wireOverride()?.let { put("followUpAction", it) } }
            .toString()
        is BridgePayload.AnswerQuestion -> JSONObject()
            .put("version", 1)
            .put("kind", "question.answer")
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .put("questionItemId", payload.questionItemId)
            .put("questionIndex", payload.questionIndex.coerceIn(0, MAX_QUESTION_INDEX))
            .put("answer", payload.answer.trim().take(MAX_TRANSCRIPT_CHARS))
            .apply { payload.question?.trim()?.takeIf(String::isNotEmpty)?.let { put("question", it.take(MAX_QUESTION_FALLBACK_CHARS)) } }
            .toString()
        is BridgePayload.CheckTurnDelivery -> JSONObject()
            .put("version", 1)
            .put("kind", "turn.check")
            .put("requestId", payload.requestId)
            .put("originalRequestId", payload.originalRequestId)
            .put("threadId", payload.threadId ?: JSONObject.NULL)
            .put("originalEnvelope", JSONObject(payload.originalEnvelope))
            .toString()
        is BridgePayload.SetT3Permissions -> JSONObject().put("version", 1).put("kind", "t3.permissions.set")
            .put("requestId", payload.requestId).put("threadId", payload.threadId).put("instanceId", payload.instanceId)
            .put("runtimeMode", payload.runtimeMode).put("expectedMode", payload.expectedMode).toString()
        is BridgePayload.ApprovalResponse -> JSONObject()
            .put("version", 1)
            .put("kind", "approval.respond")
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .put("approvalId", payload.approvalId)
            .put("decision", payload.decision)
            .apply { payload.approvalScope?.let { put("approvalScope", it) } }
            .apply { payload.grant?.let { put("grant", it) } }
            .toString()
        is BridgePayload.SubmitFeedback -> JSONObject()
            .put("version", 1)
            .put("kind", "feedback.submit")
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .put("turnId", payload.turnId)
            .put("itemId", payload.itemId)
            .put("rating", payload.rating.name.lowercase())
            .toString()
        is BridgePayload.WatchChat -> JSONObject()
            .put("version", 1)
            .put("kind", "chat.watch")
            .put("approvalProtocol", 2)
            .put("t3CommandApprovalProtocol", 1)
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .apply {
                if (payload.refreshPicker) {
                    put("refreshPicker", true)
                } else if (payload.background && (payload.knownChatRevision != null || payload.knownSessionsRevision != null)) {
                    put("background", true)
                    payload.knownChatRevision?.takeIf(REVISION_PATTERN::matches)?.let { put("knownChatRevision", it) }
                    payload.knownSessionsRevision?.takeIf(REVISION_PATTERN::matches)?.let { put("knownSessionsRevision", it) }
                }
            }
            .toString()
        is BridgePayload.UnwatchChat -> JSONObject()
            .put("version", 1)
            .put("kind", "chat.unwatch")
            .put("requestId", payload.requestId)
            .put("threadId", payload.threadId)
            .toString()
    }

    /**
     * Metadata-only notification timing for the bridge (`notify.trace`): epoch milliseconds on the
     * Watch clock plus per-alert decisions. Never carries titles, details or message text.
     */
    /** Value-free voice loop trace (`voice.loop.trace`): phase and reason names plus epoch ms. No audio or text. */
    internal fun encodeVoiceLoopTrace(requestId: String, phase: String, reason: String?, at: Long): String = JSONObject()
        .put("version", 1)
        .put("kind", "voice.loop.trace")
        .put("requestId", requestId)
        .put("phase", phase)
        .apply { if (reason != null) put("reason", reason) }
        .put("at", at)
        .toString()

    internal fun encodeNotifyTrace(requestId: String, trace: NotifyTrace): String = JSONObject()
        .put("version", 1)
        .put("kind", "notify.trace")
        .put("requestId", requestId)
        .put("pushReceivedAt", trace.pushReceivedAtMillis)
        .put("fetchStartedAt", trace.fetchStartedAtMillis)
        .put("fetchCompletedAt", trace.fetchCompletedAtMillis)
        .put("fetchAttempt", trace.fetchAttempt.coerceIn(1, MAX_NOTIFY_TRACE_FETCH_ATTEMPT))
        .put("deliveredVia", trace.deliveredVia)
        .put(
            "alerts",
            JSONArray().apply {
                trace.alerts.take(MAX_NOTIFY_TRACE_ALERTS).forEach { alert ->
                    put(
                        JSONObject()
                            .put("eventId", alert.eventId)
                            .put("decision", alert.decision.wire)
                            .put("decidedAt", alert.decidedAtMillis),
                    )
                }
            },
        )
        .toString()

    /**
     * Metadata-only relay failure report for the bridge (`relay.failures`): the operation name, HTTP
     * status (0 = no response), exception class name and Watch epoch milliseconds of each failed
     * attempt. Never a message, URL, id, token or error text. Values are clamped to what the
     * bridge schema accepts so one odd entry cannot get the whole report rejected.
     */
    internal fun encodeRelayFailures(requestId: String, failures: List<RelayFailure>): String = JSONObject()
        .put("version", 1)
        .put("kind", "relay.failures")
        .put("requestId", requestId)
        .put(
            "failures",
            JSONArray().apply {
                failures.takeLast(RelayFailureLog.MAX_ENTRIES).forEach { failure ->
                    put(
                        JSONObject()
                            .put("op", failure.op)
                            .put("status", failure.status.coerceIn(0, MAX_RELAY_FAILURE_STATUS))
                            .put("errorClass", safeErrorClass(failure.errorClass))
                            .put("at", failure.at.coerceAtLeast(0L)),
                    )
                }
            },
        )
        .toString()

    internal fun encodePushDiagnostics(requestId: String, pushes: List<PushRecord>): String = JSONObject()
        .put("version", 1)
        .put("kind", "push.diagnostics")
        .put("requestId", requestId)
        .put(
            "pushes",
            JSONArray().apply {
                pushes.takeLast(PushDiagnostics.MAX_ENTRIES).forEach { push ->
                    put(
                        JSONObject()
                            .put("receivedAt", push.receivedAt.coerceAtLeast(0L))
                            .put("sentTime", push.sentTime.coerceAtLeast(0L))
                            .put("priority", push.priority.coerceIn(0, 2))
                            .put("originalPriority", push.originalPriority.coerceIn(0, 2))
                            .put("envelopePresent", push.envelopePresent)
                            .put("envelopeChars", push.envelopeChars.coerceIn(0, 10_000))
                            .put("outcome", push.outcome)
                            .put("outcomeAt", push.outcomeAt.coerceAtLeast(0L)),
                    )
                }
            },
        )
        .toString()

    private fun safeErrorClass(value: String): String {
        val safe = value.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == '$' }
            .take(MAX_ERROR_CLASS_CHARS)
        return safe.ifEmpty { "Unknown" }
    }

    fun decodeSessions(json: JSONObject): List<AgentSession> {
        if (json.optInt("version") != 1 || json.optString("kind") != "sessions.snapshot") return emptyList()
        val data = json.optJSONArray("sessions") ?: return emptyList()
        return buildList {
            for (index in 0 until minOf(data.length(), MAX_LOCAL_SESSION_SNAPSHOT)) {
                val value = data.optJSONObject(index) ?: continue
                val id = value.optString("id").takeIf(::isSafeId) ?: continue
                val title = clean(value.optString("title"), 300).ifEmpty { "Untitled session" }
                val status = when (value.optString("status")) {
                    "active" -> SessionStatus.ACTIVE
                    "idle" -> SessionStatus.IDLE
                    "error" -> SessionStatus.ERROR
                    else -> SessionStatus.NOT_LOADED
                }
                add(
                    AgentSession(
                        id = id,
                        title = title,
                        updatedAtMillis = value.optLong("updatedAt", 0L).coerceAtLeast(0L),
                        status = status,
                        ownedByWear = value.optBoolean("ownedByWear", false),
                        canAcceptDirectInput = value.optBoolean("canAcceptDirectInput", false),
                        watchReady = value.optBoolean("watchReady", false),
                        voiceReady = if (value.has("voiceReady")) value.optBoolean("voiceReady") else null,
                        pinned = value.optBoolean("pinned", false),
                        source = value.optString("source").takeIf { it in KNOWN_SESSION_SOURCES },
                        attention = value.optString("attention").takeIf { it in KNOWN_ATTENTION },
                        cloud = decodeCloudInfo(value),
                        compacting = status == SessionStatus.ACTIVE && value.optBoolean("compacting", false),
                        t3 = decodeT3Info(value.optJSONObject("t3")),
                        openFailed = status == SessionStatus.ERROR && value.optBoolean("openFailed", false),
                    ),
                )
            }
        }
    }

    /** Reads cloudModel/cloudModels/cloudEffort/cloudEfforts; null when no model list was reported. */
    fun decodeCloudInfo(json: JSONObject): CloudModelInfo? {
        val models = json.optJSONArray("cloudModels")?.let { array ->
            (0 until minOf(array.length(), MAX_CLOUD_OPTIONS)).mapNotNull { array.optString(it).trim().takeIf(::isSafeCloudLabel) }.distinct()
        }.orEmpty()
        val capabilities = CloudPickerCodec.decodeCapabilities(json.optJSONObject("cloudCapabilities"))
        if (models.isEmpty() && capabilities == null && !json.has("cloudModel")) return null
        val efforts = json.optJSONArray("cloudEfforts")?.let { array ->
            (0 until minOf(array.length(), MAX_CLOUD_OPTIONS)).map { index ->
                array.optString(index).trim().takeIf(::isSafeCloudLabel).orEmpty()
            }
        }.orEmpty()
        val effort = json.optJSONObject("cloudEffort")
        return CloudModelInfo(
            model = json.optString("cloudModel").trim().takeIf(::isSafeCloudLabel),
            models = models,
            effortIndex = effort?.takeIf { it.has("index") }?.optInt("index", -1)?.takeIf { it in 0 until MAX_CLOUD_OPTIONS },
            effortLabel = effort?.optString("label")?.trim()?.takeIf(::isSafeCloudLabel),
            efforts = efforts,
            capabilities = capabilities,
        )
    }

    private fun putCloudInfo(target: JSONObject, info: CloudModelInfo?) {
        if (info == null) return
        info.model?.let { target.put("cloudModel", it) }
        target.put("cloudModels", JSONArray(info.models))
        if (info.effortIndex != null) target.put("cloudEffort", JSONObject().put("index", info.effortIndex).put("label", info.effortLabel ?: ""))
        target.put("cloudEfforts", JSONArray(info.efforts))
        info.capabilities?.let { target.put("cloudCapabilities", CloudPickerCodec.capabilitiesJson(it)) }
    }

    private fun isSafeT3Label(value: String): Boolean = value.length in 1..64 && value.none { it.isISOControl() }

    fun decodeT3Info(json: JSONObject?): T3ChatInfo? {
        json ?: return null
        val instanceId = json.optString("instanceId").takeIf(::isSafeId) ?: return null
        val model = json.optString("model").takeIf(::isSafeModelValue) ?: return null
        val effort = json.optString("effort").trim().takeIf { json.has("effort") && !json.isNull("effort") && ReasoningEffortPolicy.isSafeValue(it) }
        return T3ChatInfo(
            instanceId = instanceId,
            provider = json.optString("provider").trim().takeIf(::isSafeT3Label) ?: instanceId,
            model = model,
            modelLabel = json.optString("modelLabel").trim().takeIf(::isSafeT3Label) ?: model,
            project = json.optString("project").trim().takeIf { json.has("project") && !json.isNull("project") && isSafeT3Label(it) },
            effort = effort,
            runtimeMode = json.optString("runtimeMode").takeIf { it in T3_RUNTIME_MODES },
            serviceTier = json.optString("serviceTier").takeIf { it in T3_CODEX_TIERS },
        )
    }

    private fun t3InfoJson(info: T3ChatInfo): JSONObject = JSONObject()
        .put("instanceId", info.instanceId).put("provider", info.provider).put("model", info.model)
        .put("modelLabel", info.modelLabel).put("project", info.project)
        .apply { info.effort?.let { put("effort", it) } }
        .apply { info.runtimeMode?.let { put("runtimeMode", it) } }
        .apply { info.serviceTier?.let { put("serviceTier", it) } }

    /** Reads `t3Catalog` from a sessions snapshot; null when the bridge reported no T3 models. */
    fun decodeT3Catalog(json: JSONObject?): T3Catalog? {
        json ?: return null
        val providers = json.optJSONArray("providers")?.let { array ->
            (0 until minOf(array.length(), MAX_T3_PROVIDERS)).mapNotNull { index ->
                val provider = array.optJSONObject(index) ?: return@mapNotNull null
                val instanceId = provider.optString("instanceId").takeIf(::isSafeId) ?: return@mapNotNull null
                val models = provider.optJSONArray("models")?.let { items ->
                    (0 until minOf(items.length(), MAX_T3_MODELS)).mapNotNull { modelIndex ->
                        val item = items.optJSONObject(modelIndex) ?: return@mapNotNull null
                        val model = item.optString("model").takeIf(::isSafeModelValue) ?: return@mapNotNull null
                        val efforts = item.optJSONArray("reasoningEfforts")?.let { values ->
                            (0 until minOf(values.length(), 8)).mapNotNull { effortIndex ->
                                values.optString(effortIndex).takeIf(ReasoningEffortPolicy::isSafeValue)
                            }.distinct()
                        }.orEmpty()
                        T3Model(model, item.optString("label").trim().takeIf(::isSafeT3Label) ?: model, efforts, item.optBoolean("codexSpeed"))
                    }.distinctBy { it.model }
                }.orEmpty()
                if (models.isEmpty()) null
                else T3Provider(instanceId, provider.optString("label").trim().takeIf(::isSafeT3Label) ?: instanceId, models,
                    provider.optJSONArray("runtimeModes")?.let { modes -> (0 until minOf(modes.length(), T3_RUNTIME_MODES.size)).mapNotNull { modes.optString(it).takeIf { mode -> mode in T3_RUNTIME_MODES } }.distinct() }.orEmpty(),
                    provider.optString("driver").takeIf { it in T3_DRIVERS })
            }
        }.orEmpty().distinctBy { it.instanceId }
        if (providers.isEmpty()) return null
        val project = json.optJSONObject("project")?.optString("title")?.trim()?.takeIf(::isSafeT3Label)
        val projects = json.optJSONArray("projects")?.let { array ->
            (0 until minOf(array.length(), MAX_T3_PROJECTS)).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").takeIf(::isSafeId) ?: return@mapNotNull null
                val title = item.optString("title").trim().takeIf(::isSafeT3Label) ?: return@mapNotNull null
                T3Project(id, title)
            }.distinctBy { it.id }
        }.orEmpty()
        return T3Catalog(providers, project, projects, json.optBoolean("captureSelection"))
    }

    fun t3CatalogJson(catalog: T3Catalog): String = JSONObject()
        .put("providers", JSONArray().apply {
            catalog.providers.take(MAX_T3_PROVIDERS).forEach { provider ->
                put(JSONObject().put("instanceId", provider.instanceId).put("label", provider.label)
                    .put("runtimeModes", JSONArray(provider.runtimeModes))
                    .apply { provider.driver?.let { put("driver", it) } }
                    .put("models", JSONArray().apply {
                        provider.models.take(MAX_T3_MODELS).forEach { model ->
                            put(JSONObject().put("model", model.model).put("label", model.label)
                                .put("reasoningEfforts", JSONArray(model.reasoningEfforts.take(8)))
                                .apply { if (model.codexSpeed) put("codexSpeed", true) })
                        }
                    }))
            }
        })
        .apply { catalog.projectTitle?.let { put("project", JSONObject().put("title", it)) } }
        .apply { if (catalog.captureSelection) put("captureSelection", true) }
        .apply {
            if (catalog.projects.isNotEmpty()) put("projects", JSONArray().apply {
                catalog.projects.take(MAX_T3_PROJECTS).forEach { put(JSONObject().put("id", it.id).put("title", it.title)) }
            })
        }
        .toString()

    /** The model switch sent with a capture to a T3 chat. */
    fun captureSelectionJson(choice: T3Choice): JSONObject {
        require(isSafeId(choice.instanceId) && isSafeModelValue(choice.model))
        return JSONObject().put("instanceId", choice.instanceId).put("model", choice.model).apply {
            choice.effort?.let { put("effort", it) }
            choice.serviceTier?.let { put("serviceTier", it) }
        }
    }

    fun t3CatalogFromJson(value: String): T3Catalog? = runCatching { decodeT3Catalog(JSONObject(value)) }.getOrNull()

    fun t3ChoiceToJson(choice: T3Choice): String = JSONObject()
        .put("instanceId", choice.instanceId).put("provider", choice.provider).put("model", choice.model).put("label", choice.label)
        .apply { choice.threadId?.let { put("threadId", it) } }
        .apply { choice.effort?.let { put("effort", it) } }
        .apply { choice.runtimeMode?.let { require(it in T3_RUNTIME_MODES); put("runtimeMode", it) } }
        .apply { choice.serviceTier?.let { put("serviceTier", it) } }
        .apply { choice.projectId?.let { put("projectId", it) } }
        .apply { choice.projectTitle?.let { put("projectTitle", it) } }
        .apply { if (choice.prepare) put("prepare", true) }
        .toString()

    fun t3ChoiceFromJson(value: String): T3Choice? = runCatching {
        val json = JSONObject(value)
        val instanceId = json.optString("instanceId").takeIf(::isSafeId) ?: return@runCatching null
        val model = json.optString("model").takeIf(::isSafeModelValue) ?: return@runCatching null
        val threadId = json.optString("threadId").takeIf { json.has("threadId") && isSafeId(it) && it.startsWith("t3:") }
        val effort = json.optString("effort").takeIf { json.has("effort") && !json.isNull("effort") && ReasoningEffortPolicy.isSafeValue(it) }
        val projectId = json.optString("projectId").takeIf { json.has("projectId") && isSafeId(it) }
        val projectTitle = json.optString("projectTitle").takeIf { json.has("projectTitle") && isSafeT3Label(it) }
        T3Choice(instanceId, json.optString("provider").takeIf(::isSafeT3Label) ?: instanceId, model,
            json.optString("label").takeIf(::isSafeT3Label) ?: model, effort = effort, threadId = threadId,
            projectId = projectId, projectTitle = projectTitle, prepare = json.optBoolean("prepare", false),
            runtimeMode = if (json.has("runtimeMode")) json.getString("runtimeMode").also { require(it in T3_RUNTIME_MODES) } else null,
            serviceTier = json.optString("serviceTier").takeIf { it in T3_CODEX_TIERS })
    }.getOrNull()

    /** A short, single-line reason the bridge could not read T3 Code chats. */
    fun decodeT3Problem(json: JSONObject): String? =
        json.optString("t3Problem").trim().takeIf { json.has("t3Problem") && it.isNotEmpty() }?.filter { !it.isISOControl() }?.take(160)

    private val T3_CODEX_TIERS = setOf("default", "priority")
    private val T3_RUNTIME_MODES = setOf("approval-required", "auto-accept-edits", "auto", "full-access")

    /** The one list of permission names the Watch may send or accept; keep every caller on this, never a copy. */
    fun isT3RuntimeMode(mode: String): Boolean = mode in T3_RUNTIME_MODES
    private val T3_DRIVERS = setOf("codex", "claudeAgent", "antigravity")

    private const val MAX_T3_PROJECTS = 12
    private const val MAX_T3_PROVIDERS = 6
    private const val MAX_T3_MODELS = 16

    private fun isSafeCloudLabel(value: String): Boolean = value.length in 1..64 && value.none { it.isISOControl() }

    fun decodeModels(json: JSONObject): List<ModelOption> {
        if (json.optInt("version") != 1 || json.optString("kind") != "sessions.snapshot") return emptyList()
        val data = json.optJSONArray("models") ?: return emptyList()
        return buildList {
            for (index in 0 until minOf(data.length(), 50)) {
                val value = data.optJSONObject(index) ?: continue
                val model = value.optString("model").takeIf(::isSafeModelValue) ?: continue
                val id = value.optString("id").takeIf(::isSafeModelValue) ?: model
                val displayName = clean(value.optString("displayName"), 80).ifEmpty { model }
                val efforts = value.optJSONArray("supportedReasoningEfforts")
                    ?.let { effortArray ->
                        buildList {
                            for (effortIndex in 0 until minOf(effortArray.length(), 8)) {
                                val effort = effortArray.optString(effortIndex)
                                    .takeIf(ReasoningEffortPolicy::isSafeValue)
                                    ?: continue
                                add(ReasoningEffortPolicy.normalize(effort))
                            }
                        }
                    }
                    ?.distinct()
                    .orEmpty()
                val supportedEfforts = if (efforts.isEmpty()) ReasoningEffortPolicy.FALLBACK_OPTIONS else efforts
                val defaultEffort = ReasoningEffortPolicy.normalize(value.optString("defaultReasoningEffort"))
                    .takeIf(supportedEfforts::contains)
                    ?: supportedEfforts.first()
                add(ModelOption(id, displayName, model, defaultEffort, supportedEfforts, value.optString("fastTier").takeIf { it == "priority" }, value.optBoolean("isDefault")))
            }
        }.distinctBy { it.model }
    }

    fun decodeAlert(json: JSONObject): AgentAlert? {
        if (json.optInt("version") != 1) return null
        val wireKind = json.optString("kind")
        if (!acceptsAlertEnvelope(wireKind, json.optString("turnScope"))) return null
        val kind = when (wireKind) {
            "terminal.completed" -> AlertKind.COMPLETE
            "terminal.failed", "terminal.interrupted", "terminal.blocked" -> AlertKind.ERROR
            "approval.request" -> AlertKind.PERMISSION
            "question.request" -> AlertKind.QUESTION
            else -> return null
        }
        val eventId = json.optString("eventId").takeIf(::isSafeId) ?: return null
        val threadId = json.optString("threadId").takeIf(::isSafeId) ?: return null
        val title = clean(json.optString("title"), 100).ifEmpty { "Agent session" }
        val detail = alertDetailFor(kind, json.optString("detail")).ifEmpty {
            when (kind) {
                AlertKind.COMPLETE -> "The agent finished its work."
                AlertKind.PERMISSION -> "The agent needs your decision."
                AlertKind.ERROR -> "The agent stopped before completing its work."
                AlertKind.QUESTION -> "The agent has a question for you."
            }
        }
        val options = if (kind == AlertKind.QUESTION) {
            decodeQuestionOptions(json.optJSONArray("options"), MAX_QUESTION_OPTIONS, MAX_QUESTION_OPTION_CHARS)
        } else emptyList()
        return AgentAlert(
            eventId = eventId,
            kind = kind,
            threadId = threadId,
            title = title,
            detail = detail,
            occurredAtMillis = json.optLong("occurredAt", System.currentTimeMillis()),
            approvalId = json.optString("approvalId").takeIf(::isSafeId),
            canControl = json.optBoolean("canControl", false),
            options = options,
            questionItemId = if (kind == AlertKind.QUESTION) json.optString("questionItemId").takeIf(::isSafeId) else null,
            questionIndex = json.optInt("questionIndex", 0).coerceIn(0, MAX_QUESTION_INDEX),
        )
    }

    /** True when a `terminal.completed` payload says its final answer already raised a question alert. */
    fun hasQuestion(json: JSONObject): Boolean =
        json.optString("kind") == "terminal.completed" && json.optBoolean("hasQuestion", false)

    private fun decodeQuestionOptions(array: JSONArray?, maxOptions: Int, maxChars: Int): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.optString(index, "").trim()
                if (value.isEmpty() || contains(value)) continue
                add(value.take(maxChars))
                if (size >= maxOptions) break
            }
        }
    }

    private fun decodeChatQuestions(array: JSONArray?): List<ChatQuestion> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until minOf(array.length(), MAX_CHAT_QUESTIONS)) {
                val item = array.optJSONObject(index) ?: continue
                val title = item.optString("title").trim().take(MAX_QUESTION_TITLE_CHARS)
                if (title.isEmpty()) continue
                val (options, details) = decodeQuestionChoices(item.optJSONArray("options"), item.optJSONArray("details"))
                val header = item.optString("header").trim().take(MAX_QUESTION_HEADER_CHARS).takeIf { it.isNotEmpty() }
                add(ChatQuestion(title, options, details, header, ownWords = item.optBoolean("ownWords", true) || options.isEmpty()))
            }
        }
    }

    private fun chatQuestionsToJson(questions: List<ChatQuestion>): JSONArray = JSONArray().apply {
        questions.take(MAX_CHAT_QUESTIONS).forEach { q ->
            put(JSONObject().put("title", q.title).put("options", JSONArray(q.options)).apply {
                if (q.details.any { it.isNotEmpty() }) put("details", JSONArray(q.details))
                q.header?.let { put("header", it) }
                if (!q.ownWords) put("ownWords", false)
            })
        }
    }

    /** Options with their explanations kept beside them; duplicates and blanks are dropped together. */
    private fun decodeQuestionChoices(options: JSONArray?, details: JSONArray?): Pair<List<String>, List<String>> {
        if (options == null) return emptyList<String>() to emptyList()
        val labels = mutableListOf<String>()
        val notes = mutableListOf<String>()
        for (index in 0 until options.length()) {
            val label = options.optString(index, "").trim().take(MAX_CHAT_OPTION_CHARS)
            if (label.isEmpty() || label in labels) continue
            labels += label
            notes += details?.optString(index, "")?.trim()?.take(MAX_CHAT_OPTION_DETAIL_CHARS).orEmpty()
            if (labels.size >= MAX_CHAT_QUESTION_OPTIONS) break
        }
        return labels to if (notes.any { it.isNotEmpty() }) notes else emptyList()
    }

    fun decodeRequestError(
        json: JSONObject,
        envelopeMessageId: String,
        envelopeSentAt: Long,
        fallbackThreadId: String?,
        fallbackTitle: String?,
    ): AgentAlert? {
        if (json.optInt("version") != 1 || !isRequestErrorKind(json.optString("kind"))) return null
        val eventId = envelopeMessageId.takeIf(::isSafeId) ?: return null
        val threadId = json.optString("threadId").takeIf(::isSafeId)
            ?: fallbackThreadId?.takeIf(::isSafeId)
            ?: "agentic-wear"
        val title = clean(json.optString("title"), 100).ifEmpty {
            clean(fallbackTitle.orEmpty(), 100).ifEmpty { "Agentic Wear request" }
        }
        val detail = fullAlertDetail(json.optString("message"))
            .ifEmpty { "The request could not be completed." }
        return AgentAlert(
            eventId = eventId,
            kind = AlertKind.ERROR,
            threadId = threadId,
            title = title,
            detail = detail,
            occurredAtMillis = envelopeSentAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }

    fun decodeTranscript(json: JSONObject): Transcript? {
        if (json.optInt("version") != 1 || json.optString("kind") != "transcription.ready") return null
        val requestId = json.optString("requestId").takeIf(::isSafeId) ?: return null
        // A polished draft can be a list: keep its line breaks (the draft is sent as written).
        val text = cleanDraftText(json.optString("text"), MAX_TRANSCRIPT_CHARS)
        if (text.isEmpty()) return null
        return Transcript(
            requestId = requestId,
            text = text,
            threadId = json.optString("threadId").takeIf(::isSafeId),
            revised = json.optBoolean("revised", false),
            editNotice = clean(json.optString("editNotice"), 240).takeIf { it.isNotEmpty() },
            editChoices = (json.optJSONArray("editChoices") ?: JSONArray()).let { choices ->
                (0 until minOf(choices.length(), 5)).mapNotNull { i -> cleanDraftText(choices.optString(i), MAX_TRANSCRIPT_CHARS).takeIf { it.isNotEmpty() } }
            },
            rawText = if (json.has("rawText")) cleanDraftText(json.optString("rawText"), MAX_TRANSCRIPT_CHARS).takeIf { it.isNotEmpty() } else null,
        )
    }

    /** Composer queue is current browser UI evidence. Invalid rows cannot become history or receipts. */
    private fun decodeBrowserQueue(array: JSONArray?): List<BrowserQueueItem>? {
        if (array == null) return null
        val seen = HashSet<String>()
        return buildList {
            for (index in 0 until minOf(array.length(), MAX_BROWSER_QUEUE_ITEMS)) {
                val row = array.optJSONObject(index) ?: continue
                val id = (row.opt("id") as? String)?.takeIf(::isSafeId) ?: continue
                val text = (row.opt("text") as? String)?.let { cleanChatText(it, MAX_BROWSER_QUEUE_TEXT) } ?: continue
                val state = when (row.optString("state")) {
                    "queued" -> BrowserQueueState.QUEUED
                    "sending" -> BrowserQueueState.SENDING
                    "blocked" -> BrowserQueueState.BLOCKED
                    "uncertain" -> BrowserQueueState.UNCERTAIN
                    else -> continue
                }
                if (!seen.add(id)) continue
                add(BrowserQueueItem(id, text, state,
                    (row.opt("watchRequestId") as? String)?.takeIf(::isSafeId)))
            }
        }
    }

    /** Acknowledged host archive only; cannot become a sendable queue or accepted turn. */
    private fun decodeSavedBrowserDrafts(array: JSONArray?): List<SavedBrowserDraft>? {
        if (array == null) return null
        val seen = HashSet<String>()
        return buildList {
            for (index in 0 until minOf(array.length(), MAX_BROWSER_QUEUE_ITEMS)) {
                val row = array.optJSONObject(index) ?: continue
                val id = (row.opt("id") as? String)?.takeIf(::isSafeId) ?: continue
                val requestId = (row.opt("watchRequestId") as? String)?.takeIf(::isSafeId) ?: continue
                val text = (row.opt("text") as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_BROWSER_QUEUE_TEXT } ?: continue
                val retired = row.opt("retired") as? Boolean ?: continue
                val savedAt = row.optLong("savedAt").takeIf { it > 0L } ?: continue
                if (row.optString("delivery") != "unconfirmed" || !seen.add(id)) continue
                add(SavedBrowserDraft(id, requestId, text, retired, savedAt))
            }
        }
    }

    internal fun decodeActivityHeadline(json: JSONObject?): io.github.sirbughunter.agenticwear.model.ActivityHeadline? {
        if (json == null) return null
        val icon = io.github.sirbughunter.agenticwear.model.ActivityIcon.entries.firstOrNull {
            it.name.equals(json.optString("icon"), ignoreCase = true)
        } ?: return null
        val title = json.optString("title").trim()
        if (title.isEmpty() || title.length > 96 || title.any { it.isISOControl() || it == '<' || it == '>' }) return null
        return io.github.sirbughunter.agenticwear.model.ActivityHeadline(icon, title)
    }

    fun decodeChatSnapshot(json: JSONObject): ChatSnapshot? {
        if (json.optInt("version") != 1 || json.optString("kind") != "chat.snapshot") return null
        val threadId = json.optString("threadId").takeIf(::isSafeId) ?: return null
        val paragraphsJson = json.optJSONArray("paragraphs") ?: JSONArray()
        val paragraphs = buildList {
            for (index in 0 until minOf(paragraphsJson.length(), 5)) {
                val item = paragraphsJson.optJSONObject(index) ?: continue
                val id = item.optString("id").takeIf(::isSafeId) ?: continue
                val text = cleanChatText(item.optString("text"), MAX_CHAT_MESSAGE_CHARS)
                if (text.isEmpty()) continue
                val phase = when (item.optString("phase")) {
                    "commentary" -> ChatPhase.COMMENTARY
                    "final_answer" -> ChatPhase.FINAL_ANSWER
                    else -> ChatPhase.UNKNOWN
                }
                add(ChatParagraph(id, text, phase))
            }
        }
        val messagesJson = json.optJSONArray("messages")
        val messages = if (messagesJson == null) {
            paragraphs.map { paragraph ->
                ChatMessage(
                    id = paragraph.id,
                    turnId = paragraph.id,
                    role = ChatRole.ASSISTANT,
                    text = paragraph.text,
                    phase = paragraph.phase,
                )
            }
        } else {
            decodeChatMessages(messagesJson)
        }
        val status = when (json.optString("status")) {
            "active" -> SessionStatus.ACTIVE
            "idle" -> SessionStatus.IDLE
            "error" -> SessionStatus.ERROR
            else -> SessionStatus.NOT_LOADED
        }
        val partial = json.optBoolean("partial", false) || messages.any { it.truncated }
        val historyLoading = json.optBoolean("historyLoading", false)
        return ChatSnapshot(
            threadId = threadId,
            title = clean(json.optString("title"), 100).ifEmpty { "Codex session" },
            status = status,
            paragraphs = paragraphs,
            generatedAtMillis = json.optLong("generatedAt", System.currentTimeMillis()),
            requestId = json.optString("requestId").takeIf(::isSafeId),
            messages = messages,
            partial = partial,
            historyLoading = historyLoading,
            cloud = decodeCloudInfo(json),
            approvalRoute = json.optString("approvalRoute").takeIf { it == "watch" || it == "computer" },
            browserQueue = decodeBrowserQueue(json.optJSONArray("browserQueue")),
            savedBrowserDrafts = decodeSavedBrowserDrafts(json.optJSONArray("savedBrowserDrafts")),
            agents = AgentActivityCodec.decode(json.optJSONArray("agents")),
            compacting = json.optBoolean("compacting", false),
            activitySteps = ActivityHistoryCodec.decode(json.optJSONArray("activitySteps")),
            activityTail = ActivityHistoryCodec.decode(json.optJSONArray("activityTail")),
            activityHeadline = if (status == SessionStatus.ACTIVE) decodeActivityHeadline(json.optJSONObject("activityHeadline")) else null,
            savedSettings = decodeSavedSettings(json.optJSONObject("savedSettings")),
            revision = if (!partial && !historyLoading) decodeRevision(json) else null,
        )
    }

    /** What Codex has saved for a local chat, for display only. Unsafe, empty or missing values read as unknown (null). */
    private fun decodeSavedSettings(json: JSONObject?): SavedChatSettings? {
        json ?: return null
        val model = json.optString("model").takeIf { json.has("model") && !json.isNull("model") && isSafeModelValue(it) }
        val effort = json.optString("effort").takeIf { json.has("effort") && !json.isNull("effort") && ReasoningEffortPolicy.isSafeValue(it) }
        return if (model == null && effort == null) null else SavedChatSettings(model, effort)
    }

    private fun encodeSavedSettings(saved: SavedChatSettings): JSONObject = JSONObject()
        .apply { saved.model?.let { put("model", it) } }
        .apply { saved.effort?.let { put("effort", it) } }

    fun chatSnapshotToJson(snapshot: ChatSnapshot): String = JSONObject()
        .put("threadId", snapshot.threadId)
        .put("historyLoading", snapshot.historyLoading)
        .put("partial", snapshot.partial)
        .put("title", snapshot.title)
        .put("status", snapshot.status.name)
        .put("compacting", snapshot.compacting)
        .apply { snapshot.savedSettings?.let { put("savedSettings", encodeSavedSettings(it)) } }
        .apply { snapshot.activitySteps?.let { put("activitySteps", ActivityHistoryCodec.encode(it)) } }
        .apply { snapshot.activityHeadline?.takeIf { snapshot.status == SessionStatus.ACTIVE }?.let { headline ->
            put("activityHeadline", JSONObject().put("icon", headline.icon.name.lowercase()).put("title", headline.title))
        } }
        .apply { snapshot.agents?.let { put("agents", AgentActivityCodec.encode(it)) } }
        .put("generatedAt", snapshot.generatedAtMillis)
        .put("approvalRoute", snapshot.approvalRoute)
        .put("requestId", snapshot.requestId)
        .apply { snapshot.revision?.let { put("revision", it) } }
        .also { putCloudInfo(it, snapshot.cloud) }
        .apply { snapshot.browserQueue?.let { queue ->
            put("browserQueue", JSONArray().apply {
                queue.take(MAX_BROWSER_QUEUE_ITEMS).forEach { row ->
                    put(JSONObject().put("id", row.id).put("text", row.text)
                        .put("state", row.state.name.lowercase())
                        .apply { row.watchRequestId?.let { put("watchRequestId", it) } })
                }
            })
        } }
        .apply { snapshot.savedBrowserDrafts?.let { drafts ->
            put("savedBrowserDrafts", JSONArray().apply {
                drafts.take(MAX_BROWSER_QUEUE_ITEMS).forEach { draft ->
                    put(JSONObject().put("id", draft.id).put("watchRequestId", draft.watchRequestId)
                        .put("text", draft.text).put("delivery", "unconfirmed")
                        .put("retired", draft.retired).put("savedAt", draft.savedAtMillis))
                }
            })
        } }
        .put(
            "paragraphs",
            JSONArray().apply {
                snapshot.paragraphs.takeLast(5).forEach { paragraph ->
                    put(
                        JSONObject()
                            .put("id", paragraph.id)
                            .put("text", paragraph.text)
                            .put("phase", paragraph.phase.name),
                    )
                }
            },
        )
        .put(
            "messages",
            JSONArray().apply {
                snapshot.messages.takeLast(MAX_CHAT_MESSAGES).forEach { message ->
                    put(
                        JSONObject()
                            .put("id", message.id)
                            .put("turnId", message.turnId)
                            .put("role", message.role.name)
                            .put("kind", message.kind.name)
                            .put("text", message.text)
                            .put("phase", message.phase.name)
                            .put("approvalId", message.approvalId)
                            .put("approvalScope", message.approvalScope)
                            .put("canControl", message.canControl)
                            .apply { message.lastOfferedControls?.let { put("lastOfferedControls", it) } }
                            .put("resolved", message.resolved)
                            .put("watchRequestId", message.watchRequestId)
                            .put("truncated", message.truncated)
                            .apply { message.delivery?.let { put("delivery", it) } }
                            .apply {
                                if (message.questions.isNotEmpty()) put("questions", chatQuestionsToJson(message.questions))
                                message.questionItemId?.let { put("questionItemId", it) }
                                if (message.answered) put("answered", true)
                                if (message.questionRefreshing) put("questionRefreshing", true)
                                if (message.liveAnswer) put("liveAnswer", true)
                                if (message.settled) put("settled", true)
                                if (message.approvalGrants.isNotEmpty()) put("approvalGrants", JSONArray(message.approvalGrants))
                                message.approvalTitle?.let { put("approvalTitle", it) }
                                message.approvalSource?.let { put("approvalSource", it) }
                                if (message.images.isNotEmpty()) put("images", JSONArray().apply {
                                    message.images.forEach { image ->
                                        put(JSONObject().put("id", image.id).put("label", image.label).put("prototype", image.prototype).put("video", image.video))
                                    }
                                })
                            },
                    )
                }
            },
        )
        .toString()

    fun chatSnapshotFromJson(value: String): ChatSnapshot? = runCatching {
        val json = JSONObject(value)
        val threadId = json.getString("threadId")
        val paragraphsJson = json.optJSONArray("paragraphs") ?: JSONArray()
        val paragraphs = buildList {
            for (index in 0 until minOf(paragraphsJson.length(), 5)) {
                val item = paragraphsJson.getJSONObject(index)
                add(
                    ChatParagraph(
                        id = item.getString("id"),
                        text = cleanChatText(item.getString("text"), MAX_CHAT_MESSAGE_CHARS),
                        phase = runCatching { ChatPhase.valueOf(item.getString("phase")) }.getOrDefault(ChatPhase.UNKNOWN),
                    ),
                )
            }
        }
        val storedMessagesJson = json.optJSONArray("messages")
        val partial = json.optBoolean("partial", false) ||
            storedMessagesJson?.let { messages ->
                (0 until messages.length()).any { index ->
                    val message = messages.optJSONObject(index)
                    message?.optBoolean("truncated", false) == true ||
                        // Old storage dropped the preview bit. Keep suspect legacy
                        // content intact, but require full history before readiness.
                        (!json.has("partial") && message?.optString("text")
                            ?.endsWith(io.github.sirbughunter.agenticwear.model.INLINE_CHAT_TRUNCATION_SUFFIX) == true)
                }
            } == true
        val historyLoading = json.optBoolean("historyLoading", false)
        ChatSnapshot(
            threadId = threadId,
            title = clean(json.getString("title"), 100),
            status = runCatching { SessionStatus.valueOf(json.getString("status")) }.getOrDefault(SessionStatus.NOT_LOADED),
            paragraphs = paragraphs,
            generatedAtMillis = json.optLong("generatedAt"),
            partial = partial,
            historyLoading = historyLoading,
            cloud = decodeCloudInfo(json),
            approvalRoute = json.optString("approvalRoute").takeIf { it == "watch" || it == "computer" },
            browserQueue = decodeBrowserQueue(json.optJSONArray("browserQueue")),
            savedBrowserDrafts = decodeSavedBrowserDrafts(json.optJSONArray("savedBrowserDrafts")),
            agents = AgentActivityCodec.decode(json.optJSONArray("agents")),
            compacting = json.optBoolean("compacting", false),
            activitySteps = ActivityHistoryCodec.decode(json.optJSONArray("activitySteps")),
            activityTail = ActivityHistoryCodec.decode(json.optJSONArray("activityTail")),
            activityHeadline = if (json.optString("status") == SessionStatus.ACTIVE.name)
                decodeActivityHeadline(json.optJSONObject("activityHeadline")) else null,
            savedSettings = decodeSavedSettings(json.optJSONObject("savedSettings")),
            requestId = json.optString("requestId").takeIf(::isSafeId),
            messages = storedMessagesJson?.let(::decodeStoredChatMessages)
                ?: paragraphs.map { paragraph ->
                    ChatMessage(
                        id = paragraph.id,
                        turnId = paragraph.id,
                        role = ChatRole.ASSISTANT,
                        text = paragraph.text,
                        phase = paragraph.phase,
                    )
                },
            revision = if (!partial && !historyLoading) decodeRevision(json) else null,
        )
    }.getOrNull()

    fun sessionsToJson(sessions: List<AgentSession>): String = JSONArray().apply {
        sessions.take(MAX_LOCAL_SESSION_SNAPSHOT).forEach { session ->
            put(
                JSONObject()
                    .put("id", session.id)
                    .put("title", session.title)
                    .put("updatedAt", session.updatedAtMillis)
                    .put("status", session.status.name)
                    .put("compacting", session.compacting)
                    .put("openFailed", session.openFailed)
                    .put("ownedByWear", session.ownedByWear)
                    .put("canAcceptDirectInput", session.canAcceptDirectInput)
                    .put("watchReady", session.watchReady)
                    .apply { session.voiceReady?.let { put("voiceReady", it) } }
                    .put("pinned", session.pinned)
                    .put("source", session.source)
                    .put("attention", session.attention)
                    .apply { session.t3?.let { put("t3", t3InfoJson(it)) } }
                    .also { putCloudInfo(it, session.cloud) },
            )
        }
    }.toString()

    fun modelsToJson(models: List<ModelOption>): String = JSONArray().apply {
        models.take(50).forEach { model ->
            put(
                JSONObject()
                    .put("id", model.id)
                    .put("displayName", model.displayName)
                    .put("model", model.model)
                    .put("defaultReasoningEffort", model.defaultReasoningEffort)
                    .put("fastTier", model.fastTier ?: JSONObject.NULL)
                    .apply { if (model.isDefault) put("isDefault", true) }
                    .put("supportedReasoningEfforts", JSONArray(model.supportedReasoningEfforts.take(8))),
            )
        }
    }.toString()

    fun modelsFromJson(value: String): List<ModelOption> = runCatching {
        val data = JSONArray(value)
        buildList {
            for (index in 0 until minOf(data.length(), 50)) {
                val item = data.optJSONObject(index) ?: continue
                val model = item.optString("model").takeIf(::isSafeModelValue) ?: continue
                val id = item.optString("id").takeIf(::isSafeModelValue) ?: model
                val displayName = clean(item.optString("displayName"), 80).ifEmpty { model }
                val efforts = item.optJSONArray("supportedReasoningEfforts")
                    ?.let { effortArray ->
                        buildList {
                            for (effortIndex in 0 until minOf(effortArray.length(), 8)) {
                                effortArray.optString(effortIndex)
                                    .takeIf(ReasoningEffortPolicy::isSafeValue)
                                    ?.let { add(ReasoningEffortPolicy.normalize(it)) }
                            }
                        }
                    }
                    ?.distinct()
                    .orEmpty()
                val supportedEfforts = if (efforts.isEmpty()) ReasoningEffortPolicy.FALLBACK_OPTIONS else efforts
                val defaultEffort = ReasoningEffortPolicy.normalize(item.optString("defaultReasoningEffort"))
                    .takeIf(supportedEfforts::contains)
                    ?: supportedEfforts.first()
                add(ModelOption(id, displayName, model, defaultEffort, supportedEfforts, item.optString("fastTier").takeIf { it == "priority" }, item.optBoolean("isDefault")))
            }
        }.distinctBy { it.model }
    }.getOrDefault(emptyList())

    fun sessionsFromJson(value: String): List<AgentSession> = runCatching {
        val data = JSONArray(value)
        buildList {
            for (index in 0 until minOf(data.length(), MAX_LOCAL_SESSION_SNAPSHOT)) {
                val item = data.optJSONObject(index) ?: continue
                val id = item.optString("id").takeIf(::isSafeId) ?: continue
                add(
                    AgentSession(
                        id = id,
                        title = clean(item.optString("title"), 300),
                        updatedAtMillis = item.optLong("updatedAt"),
                        status = runCatching { SessionStatus.valueOf(item.optString("status")) }
                            .getOrDefault(SessionStatus.NOT_LOADED),
                        ownedByWear = item.optBoolean("ownedByWear"),
                        canAcceptDirectInput = item.optBoolean("canAcceptDirectInput"),
                        watchReady = item.optBoolean("watchReady"),
                        voiceReady = if (item.has("voiceReady")) item.optBoolean("voiceReady") else null,
                        pinned = item.optBoolean("pinned"),
                        source = item.optString("source").takeIf { !item.isNull("source") && it in KNOWN_SESSION_SOURCES },
                        attention = item.optString("attention").takeIf { !item.isNull("attention") && it in KNOWN_ATTENTION },
                        cloud = decodeCloudInfo(item),
                        compacting = item.optBoolean("compacting", false),
                        t3 = decodeT3Info(item.optJSONObject("t3")),
                        openFailed = item.optBoolean("openFailed", false),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    fun alertToJson(alert: AgentAlert): String = JSONObject()
        .put("eventId", alert.eventId)
        .put("kind", alert.kind.name)
        .put("threadId", alert.threadId)
        .put("title", alert.title)
        .put("detail", alert.detail)
        .put("occurredAt", alert.occurredAtMillis)
        .put("approvalId", alert.approvalId)
        .put("canControl", alert.canControl)
        .apply {
            if (alert.options.isNotEmpty()) put("options", JSONArray(alert.options))
            alert.questionItemId?.let { put("questionItemId", it) }
            if (alert.questionIndex != 0) put("questionIndex", alert.questionIndex)
        }
        .toString()

    fun alertsToJson(alerts: List<AgentAlert>): String = JSONArray().apply {
        alerts.takeLast(20).forEach { put(JSONObject(alertToJson(it))) }
    }.toString()

    fun alertsFromJson(value: String): List<AgentAlert> = runCatching {
        val data = JSONArray(value)
        buildList {
            for (index in 0 until minOf(data.length(), 20)) {
                data.optJSONObject(index)?.let { item -> alertFromJson(item.toString())?.let(::add) }
            }
        }
    }.getOrDefault(emptyList())

    fun alertFromJson(value: String): AgentAlert? = runCatching {
        val item = JSONObject(value)
        AgentAlert(
            eventId = item.getString("eventId"),
            kind = AlertKind.valueOf(item.getString("kind")),
            threadId = item.getString("threadId"),
            title = clean(item.getString("title"), 100),
            detail = alertDetailFor(AlertKind.valueOf(item.getString("kind")), item.getString("detail")),
            occurredAtMillis = item.getLong("occurredAt"),
            approvalId = item.optString("approvalId").takeIf(::isSafeId),
            canControl = item.optBoolean("canControl"),
            options = decodeQuestionOptions(item.optJSONArray("options"), MAX_QUESTION_OPTIONS, MAX_QUESTION_OPTION_CHARS),
            questionItemId = item.optString("questionItemId").takeIf(::isSafeId),
            questionIndex = item.optInt("questionIndex", 0).coerceIn(0, MAX_QUESTION_INDEX),
        )
    }.getOrNull()

    private val chatImageId = Regex("t3-image:[a-f0-9]{32}")

    private fun decodeChatImages(array: JSONArray?): List<io.github.sirbughunter.agenticwear.model.ChatImage> = buildList {
        if (array == null) return@buildList
        // One Watch message can carry up to fifteen captures.
        for (index in 0 until minOf(array.length(), 15)) {
            val entry = array.optJSONObject(index) ?: continue
            val id = entry.optString("id").takeIf(chatImageId::matches) ?: continue
            val label = cleanChatText(entry.optString("label"), 80).ifBlank { "Image" }
            add(io.github.sirbughunter.agenticwear.model.ChatImage(id, label, entry.optBoolean("prototype"), entry.optBoolean("video")))
        }
    }.distinctBy { it.id }

    private fun decodeChatMessages(data: JSONArray): List<ChatMessage> = buildList {
        for (index in maxOf(0, data.length() - MAX_CHAT_MESSAGES) until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.optString("id").takeIf(::isSafeId) ?: continue
            val turnId = item.optString("turnId").takeIf(::isSafeId) ?: continue
            val role = when (item.optString("role")) {
                "user" -> ChatRole.USER
                "assistant" -> ChatRole.ASSISTANT
                else -> continue
            }
            val text = cleanChatText(item.optString("text"), MAX_CHAT_MESSAGE_CHARS)
            val images = decodeChatImages(item.optJSONArray("images"))
            if (text.isEmpty() && images.isEmpty()) continue
            val phase = when (item.optString("phase")) {
                "commentary" -> ChatPhase.COMMENTARY
                "final_answer" -> ChatPhase.FINAL_ANSWER
                else -> ChatPhase.UNKNOWN
            }
            val kind = when (item.optString("kind")) {
                "permission" -> ChatMessageKind.PERMISSION
                else -> ChatMessageKind.MESSAGE
            }
            add(
                ChatMessage(
                    id = id,
                    turnId = turnId,
                    role = role,
                    text = text,
                    phase = phase,
                    kind = kind,
                    approvalId = item.optString("approvalId").takeIf(::isSafeId),
                    approvalScope = item.optString("approvalScope").takeIf { it.isNotBlank() && it != "null" },
                    canControl = item.optBoolean("canControl", false) && item.optString("approvalScope") in setOf("", "null", "conversation"),
                    resolved = item.optBoolean("resolved", false),
                    watchRequestId = item.optString("watchRequestId").takeIf(::isSafeId),
                    delivery = item.optString("delivery").takeIf { role == ChatRole.USER && it in KNOWN_DELIVERY },
                    questions = if (role == ChatRole.ASSISTANT) decodeChatQuestions(item.optJSONArray("questions")) else emptyList(),
                    questionItemId = item.optString("questionItemId").takeIf(::isSafeId),
                    answered = item.optBoolean("answered", false),
                    truncated = item.optBoolean("truncated", false),
                    liveAnswer = role == ChatRole.ASSISTANT && item.optBoolean("liveAnswer", false),
                    settled = role == ChatRole.ASSISTANT && item.optBoolean("settled", false),
                    approvalGrants = decodeApprovalGrants(item),
                    approvalTitle = decodeApprovalPiece(item, "approvalTitle", MAX_APPROVAL_TITLE_CHARS),
                    approvalSource = decodeApprovalPiece(item, "approvalSource", MAX_APPROVAL_SOURCE_CHARS),
                    images = images,
                ),
            )
        }
    }

    private fun decodeStoredChatMessages(data: JSONArray): List<ChatMessage> = buildList {
        for (index in maxOf(0, data.length() - MAX_CHAT_MESSAGES) until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.optString("id").takeIf(::isSafeId) ?: continue
            val turnId = item.optString("turnId").takeIf(::isSafeId) ?: continue
            val role = runCatching { ChatRole.valueOf(item.optString("role")) }.getOrNull() ?: continue
            val text = cleanChatText(item.optString("text"), MAX_CHAT_MESSAGE_CHARS)
            val images = decodeChatImages(item.optJSONArray("images"))
            if (text.isEmpty() && images.isEmpty()) continue
            val phase = runCatching { ChatPhase.valueOf(item.optString("phase")) }.getOrDefault(ChatPhase.UNKNOWN)
            val kind = runCatching { ChatMessageKind.valueOf(item.optString("kind")) }
                .getOrDefault(ChatMessageKind.MESSAGE)
            add(
                ChatMessage(
                    id = id,
                    turnId = turnId,
                    role = role,
                    text = text,
                    phase = phase,
                    kind = kind,
                    approvalId = item.optString("approvalId").takeIf(::isSafeId),
                    approvalScope = item.optString("approvalScope").takeIf { it.isNotBlank() && it != "null" },
                    canControl = item.optBoolean("canControl", false) && item.optString("approvalScope") in setOf("", "null", "conversation"),
                    lastOfferedControls = item.opt("lastOfferedControls") as? Boolean,
                    questionRefreshing = item.optBoolean("questionRefreshing", false),
                    resolved = item.optBoolean("resolved", false),
                    watchRequestId = item.optString("watchRequestId").takeIf(::isSafeId),
                    delivery = item.optString("delivery").takeIf { role == ChatRole.USER && it in KNOWN_DELIVERY },
                    questions = if (role == ChatRole.ASSISTANT) decodeChatQuestions(item.optJSONArray("questions")) else emptyList(),
                    questionItemId = item.optString("questionItemId").takeIf(::isSafeId),
                    answered = item.optBoolean("answered", false),
                    truncated = item.optBoolean("truncated", false),
                    liveAnswer = role == ChatRole.ASSISTANT && item.optBoolean("liveAnswer", false),
                    settled = role == ChatRole.ASSISTANT && item.optBoolean("settled", false),
                    approvalGrants = decodeApprovalGrants(item),
                    approvalTitle = decodeApprovalPiece(item, "approvalTitle", MAX_APPROVAL_TITLE_CHARS),
                    approvalSource = decodeApprovalPiece(item, "approvalSource", MAX_APPROVAL_SOURCE_CHARS),
                    images = images,
                ),
            )
        }
    }

    /**
     * Grants exist only on a T3 card the bridge marked controllable, and only the known ones, weakest first. Anything else
     * (another approval path, an unknown word, a card that is no longer controllable) yields none, so no hold option can appear.
     */
    private fun decodeApprovalGrants(item: JSONObject): List<String> {
        val array = item.optJSONArray("approvalGrants") ?: return emptyList()
        if (!item.optBoolean("canControl", false) || !isT3ApprovalToken(item.optString("approvalId"))) return emptyList()
        val named = buildSet { for (index in 0 until minOf(array.length(), 4)) add(array.optString(index)) }
        return APPROVAL_GRANTS.filter { it in named }
    }

    private fun decodeApprovalPiece(item: JSONObject, key: String, limit: Int): String? =
        if (item.isNull(key)) null else cleanChatText(item.optString(key), limit).takeIf { piece -> piece.isNotEmpty() && piece.none { it.isISOControl() && it != '\n' } }

    private const val MAX_APPROVAL_TITLE_CHARS = 2_000
    private const val MAX_APPROVAL_SOURCE_CHARS = 420

    private fun clean(value: String, limit: Int): String = cleanFullText(value).take(limit)

    private fun cleanFullText(value: String): String = fullAlertDetail(value)

    private fun cleanChatText(value: String, limit: Int): String = value
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trim()
        .take(limit)

    private fun isSafeId(value: String): Boolean = value.length in 1..128 &&
        value.all { it.isLetterOrDigit() || it in "-_.:" }

    private fun isSafeModelValue(value: String): Boolean = value.length in 1..128 &&
        value.all { it.isLetterOrDigit() || it in "-_.:/" }

    private const val MAX_NOTIFY_TRACE_FETCH_ATTEMPT = 10
    private const val MAX_RELAY_FAILURE_STATUS = 599
    private const val MAX_ERROR_CLASS_CHARS = 80
    private const val MAX_CHAT_MESSAGES = 120
    private const val MAX_BROWSER_QUEUE_ITEMS = 16
    private const val MAX_BROWSER_QUEUE_TEXT = 4_000
    private const val MAX_CLOUD_OPTIONS = 16
    private val KNOWN_SESSION_SOURCES = setOf("cloud", "dot", "automation", "t3")
    private const val MAX_CHAT_MESSAGE_CHARS = 6_000
    private const val MAX_QUESTION_INDEX = 9
    private const val MAX_QUESTION_FALLBACK_CHARS = 1_000
    private const val MAX_QUESTION_OPTION_CHARS = 40
    private const val MAX_CHAT_QUESTIONS = 3
    private const val MAX_QUESTION_HEADER_CHARS = 60
    private const val MAX_CHAT_OPTION_DETAIL_CHARS = 240
    private const val MAX_CHAT_QUESTION_OPTIONS = 6
    private const val MAX_QUESTION_TITLE_CHARS = 600
    internal fun decodeRevision(json: JSONObject): String? =
        json.optString("revision").takeIf(REVISION_PATTERN::matches)

    fun decodeChatUnchanged(json: JSONObject): ChatUnchanged? {
        val requestId = json.optString("requestId").takeIf(::isSafeId) ?: return null
        val threadId = json.optString("threadId").takeIf(::isSafeId) ?: return null
        val revision = decodeRevision(json) ?: return null
        return ChatUnchanged(
            requestId = requestId,
            threadId = threadId,
            revision = revision,
            generatedAtMillis = json.optLong("generatedAt", 0L),
        )
    }

    private val REVISION_PATTERN = Regex("^[a-f0-9]{64}$")
    private const val MAX_CHAT_OPTION_CHARS = 120
}

internal fun FollowUpAction.wireOverride(): String? =
    wireValue.takeUnless { this == FollowUpAction.DEFAULT }

/** Replies and questions keep their line breaks so the notification can render markdown blocks. */
internal fun alertDetailFor(kind: AlertKind, value: String): String =
    if (kind == AlertKind.COMPLETE || kind == AlertKind.QUESTION) multilineAlertDetail(value) else fullAlertDetail(value)

internal fun multilineAlertDetail(value: String): String = value
    .replace("\r\n", "\n")
    .replace('\r', '\n')
    .lines()
    .joinToString("\n") { it.replace(Regex("[ \\t]+"), " ").trim() }
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()

internal fun fullAlertDetail(value: String): String = value.trim().replace(Regex("\\s+"), " ")

/** Draft text keeps its lines (a polished list): spaces collapse within a line, and at most one blank line remains. */
internal fun cleanDraftText(value: String, limit: Int): String = value
    .replace("\r\n", "\n").replace('\r', '\n')
    .split('\n')
    .joinToString("\n") { it.replace(Regex("[\\s&&[^\\n]]+"), " ").trim() }
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()
    .take(limit)

internal fun acceptsAlertEnvelope(kind: String, turnScope: String): Boolean = when (kind) {
    "terminal.completed", "terminal.failed", "terminal.interrupted", "terminal.blocked" ->
        turnScope == "topLevel"
    "approval.request", "question.request" -> true
    else -> false
}

internal fun isRequestErrorKind(kind: String): Boolean = kind in setOf(
    "transcription.error",
    "turn.error",
    "approval.error",
    "bridge.error",
)
