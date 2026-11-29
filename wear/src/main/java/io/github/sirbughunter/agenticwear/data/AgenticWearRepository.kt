package io.github.sirbughunter.agenticwear.data

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Base64
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.BridgePayload
import io.github.sirbughunter.agenticwear.model.QuestionAnswer
import io.github.sirbughunter.agenticwear.model.QuestionAnswerGuard
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.optimisticQuestionReplyText
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.FeedbackRating
import io.github.sirbughunter.agenticwear.model.withEditBase
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.MAX_TRANSCRIPT_CHARS
import io.github.sirbughunter.agenticwear.model.SessionStatus
import io.github.sirbughunter.agenticwear.model.FollowUpAction
import io.github.sirbughunter.agenticwear.model.terminalSubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.submissionPhaseFromWire
import io.github.sirbughunter.agenticwear.notification.AgentNotifier
import io.github.sirbughunter.agenticwear.notification.NotifyTraceRecorder
import io.github.sirbughunter.agenticwear.notification.DELIVERED_VIA_FETCH
import io.github.sirbughunter.agenticwear.notification.DELIVERED_VIA_PUSH
import io.github.sirbughunter.agenticwear.notification.PendingNotifyTraces
import io.github.sirbughunter.agenticwear.notification.AlertPresentation
import io.github.sirbughunter.agenticwear.notification.AppForeground
import io.github.sirbughunter.agenticwear.notification.AppSound
import io.github.sirbughunter.agenticwear.notification.MessagePop
import io.github.sirbughunter.agenticwear.notification.alertSound
import io.github.sirbughunter.agenticwear.notification.alertDecision
import io.github.sirbughunter.agenticwear.notification.alertPresentation
import io.github.sirbughunter.agenticwear.notification.postsNotification
import io.github.sirbughunter.agenticwear.notification.shouldNotifyInboxPayload
import io.github.sirbughunter.agenticwear.notification.shouldPostAlertNotification
import io.github.sirbughunter.agenticwear.tile.RecentSessionsTileService
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import android.os.SystemClock
import io.github.sirbughunter.agenticwear.voice.VoiceLatency
import org.json.JSONObject

/**
 * A voice note for Fluid Speech Pro. With [editBase] it is a spoken edit: the Mac applies the recording to
 * that text (`previousText` + `localEdit`, as for chat drafts). The bridge schema is strict, so every key matters.
 */
internal fun captureNoteTranscriptionPayload(requestId: String, audioBase64: String, editBase: String?): String =
    JSONObject()
        .put("version", 1)
        .put("kind", "transcription.create")
        .put("requestId", requestId)
        .put("audioBase64", audioBase64)
        .put("mimeType", "audio/aac")
        // Explicit JSONObject.NULL avoids Android omitting threadId on strict bridge schema validation.
        .put("threadId", JSONObject.NULL)
        .put("backend", "fluidvoice")
        .apply { editBase?.trim()?.takeIf(String::isNotEmpty)?.let { put("previousText", it.take(MAX_TRANSCRIPT_CHARS)).put("localEdit", true) } }
        .toString()

class AgenticWearRepository(private val context: Context, private val relay: RelayApi = RelayApi(context)) {
    private val pairingStore = SecurePairingStore(context)
    private val preferences = AppPreferences(context)
    private val crypto = CryptoBox(context)

    val isPaired: Boolean get() = pairingStore.read() != null
    internal val pairingBinding: String? get() = pairingStore.read()?.binding

    internal fun skipCoveredPushFetch(epoch: String?, ticket: Long, handled: Boolean): Boolean =
        pushInboxCoverage.canSkipOnStart(epoch, ticket, if (handled) pairingStore.read() else null)

    fun restoreUnconfirmedTurn() {
        val id = preferences.pendingTurnRequestId ?: return
        if (activeTurnConfirmations.contains(id)) return
        preferences.pending = false
        preferences.updateSubmittedTurn(id) { it.progress(SubmissionPhase.UNCERTAIN) }
    }

    suspend fun pair(code: String, relayUrl: String) {
        val normalizedUrl = RelayUrlPolicy.normalize(relayUrl)
        val authenticator = PairingAuthenticator.fromCode(code)
        val result = try {
            val fcmInstallationId = if (FirebaseProvider.configured) {
                FirebaseProvider.installationId(context)
            } else {
                null
            }
            relay.completePairing(
                relayUrl = normalizedUrl,
                authenticator = authenticator,
                watchPublicKey = crypto.publicKeyBase64(),
                fcmInstallationId = fcmInstallationId,
            )
        } finally {
            authenticator.clear()
        }
        val prior = pairingStore.read()
        if (prior == null || prior.pairId != result.pairId || prior.bridgePublicKey != result.bridgePublicKey) {
            io.github.sirbughunter.agenticwear.ui.FeedbackDraftStore.bindOriginalDraft(context, prior?.binding)
            clearCapturePairState()
        }
        pairingStore.write(
            Pairing(
                relayUrl = normalizedUrl,
                pairId = result.pairId,
                watchCredential = result.watchCredential,
                bridgePublicKey = result.bridgePublicKey,
            ),
        )
        preferences.relayUrl = normalizedUrl
    }

    suspend fun prepareDraft(polish: Boolean = true) {
        val backend = preferences.transcriptionEngine.bridgeBackend
        // Phonon, an edit, or a dictation that will be polished all use the Mac's edit model: load it while speaking.
        if (backend == "phonon" || preferences.revisionBase != null || (backend == "fluidvoice" && polishRequested(polish))) prepareDraftEditor()
    }

    /** Asks the Mac to load its editing model now, so a spoken edit doesn't wait for a cold start. */
    /** A new Fluid Speech Pro dictation is polished when the caller allows it, the setting is on and the Mac bridge supports it. */
    private fun polishRequested(allowed: Boolean): Boolean =
        allowed && preferences.polishDictation && preferences.draftPolishSupported

    /** Ask a compatible Mac for a dictation trace only when the user allows unmasked captures. */
    private fun dictationTraceRequested(): Boolean =
        preferences.dictationTraceSupported && !preferences.watchCapturePrivacyMask

    suspend fun prepareDraftEditor() {
        send(BridgePayload.PrepareDraft(UUID.randomUUID().toString()))
    }

    fun canRetryTranscript(requestId: String): Boolean =
        recordingRetry.available(requestId, SystemClock.elapsedRealtime())

    fun clearRetryRecording() {
        retryExpiryJob?.cancel()
        retryExpiryJob = null
        recordingRetry.clear()
    }

    suspend fun retryTranscript(previousReview: Transcript, requestId: String, notifyAfterMillis: Long? = null): String {
        check(!preferences.pending && preferences.pendingTranscriptionRequestId == null) { "A voice request is already active" }
        check(preferences.transcriptionEngine.usesBridge) { "Retry requires a Mac transcriber" }
        val replay = recordingRetry.replay(previousReview.requestId, requestId, SystemClock.elapsedRealtime())
            ?: error("Recording expired. Record again to enable Retry.")
        // Undo/cancellation returns the review, while the wire payload uses the
        // original edit base so replaying a voice edit never applies it twice.
        preferences.revisionBase = previousReview
        return transcribeBytes(replay.bytes, replay.threadId, requestId, replay.revisionBase, notifyAfterMillis)
    }

    suspend fun transcribe(
        audioFile: File,
        threadId: String?,
        requestId: String,
        notifyAfterMillis: Long? = null,
        polish: Boolean = true,
    ): String {
        val bytes = audioFile.readBytes()
        try {
            require(bytes.isNotEmpty() && bytes.size <= MAX_RECORDING_BYTES) { "Recording is too large; keep it under four minutes" }
            if (preferences.isTranscriptionCancelled(requestId)) throw CancellationException("Transcription was cancelled")
            recordingRetry.retain(bytes, requestId, threadId, preferences.revisionBase, SystemClock.elapsedRealtime())
            retryExpiryJob?.cancel()
            retryExpiryJob = retryScope.launch {
                delay(30L * 60L * 1_000L)
                recordingRetry.expire(SystemClock.elapsedRealtime())
                broadcastStateChanged()
            }
            return transcribeBytes(bytes, threadId, requestId, preferences.revisionBase, notifyAfterMillis, polish) {
                check(audioFile.delete() || !audioFile.exists()) { "Could not remove the sent recording" }
            }
        } finally {
            bytes.fill(0)
            audioFile.delete()
        }
    }

    private suspend fun transcribeBytes(
        bytes: ByteArray,
        threadId: String?,
        requestId: String,
        revisionBase: Transcript?,
        notifyAfterMillis: Long?,
        polish: Boolean = true,
        afterUpload: () -> Unit = {},
    ): String {
        val uploadStarted = SystemClock.elapsedRealtime()
        val tracePair = if (dictationTraceRequested()) pairingBinding else null
        try {
            if (preferences.isTranscriptionCancelled(requestId)) {
                throw kotlinx.coroutines.CancellationException("Transcription was cancelled")
            }
            require(bytes.isNotEmpty() && bytes.size <= MAX_RECORDING_BYTES) { "Recording is too large; keep it under four minutes" }
            preferences.pending = true
            preferences.pendingTranscriptionRequestId = requestId
            preferences.transcript = null
            preferences.lastError = null
            send(
                recordingTranscriptionPayload(
                    requestId, Base64.encodeToString(bytes, Base64.NO_WRAP), threadId,
                    revisionBase, preferences.transcriptionEngine.bridgeBackend, polishRequested(polish), dictationTraceRequested(),
                ),
            )
            VoiceLatency.duration("upload", uploadStarted)
            if (tracePair != null && tracePair == pairingBinding) {
                DictationTraceLog.sent(requestId, revisionBase != null, VoiceLatency.stoppedAt(), uploadStarted,
                    before = revisionBase?.text, sourceThreadId = threadId, pairBinding = tracePair)
            }
            afterUpload()
            // The Mac's edit model (a polish or an edit) may first load: keep listening for its answer for longer.
            val modelWork = revisionBase != null || polishRequested(polish) && preferences.transcriptionEngine.bridgeBackend == "fluidvoice"
            for (waitMillis in transcriptionReplyDelaysMs(modelWork)) {
                delay(waitMillis)
                refreshInboxBatch(notify = true, notifyAfterMillis = notifyAfterMillis)
                if (shouldFinishTranscriptionWait(requestId, preferences.pendingTranscriptionRequestId, preferences.transcript?.requestId)) break
            }
            return requestId
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (preferences.pendingTranscriptionRequestId == requestId ||
                preferences.pendingTranscriptionRequestId == null && preferences.isTranscriptionCancelled(requestId)) {
                preferences.revisionBase?.let { preferences.transcript = it }
                preferences.revisionBase = null
                preferences.pendingTranscriptionRequestId = null
                preferences.pending = false
            }
            throw cancelled
        } catch (error: Throwable) {
            preferences.revisionBase?.let { preferences.transcript = it }
            preferences.revisionBase = null
            preferences.pendingTranscriptionRequestId = null
            preferences.pending = false
            preferences.lastError = error.message
            throw error
        } finally {
            bytes.fill(0)
            broadcastStateChanged()
        }
    }

    fun cancelTranscription(requestId: String? = preferences.pendingTranscriptionRequestId) {
        EditModelStatus.clear()
        requestId?.let(preferences::markTranscriptionCancelled)
        preferences.pendingTranscriptionRequestId = null
        preferences.revisionBase?.let { preferences.transcript = it }
        preferences.revisionBase = null
        preferences.pending = false
        preferences.lastError = null
        broadcastStateChanged()
    }

    suspend fun submitTurn(
        threadId: String?,
        text: String,
        model: String?,
        effort: String?,
        followUpAction: FollowUpAction = FollowUpAction.DEFAULT,
        cloudEffortIndex: Int? = null,
        cloudModel: Boolean = false,
        onPrepared: (String) -> Unit = {},
        questionAnswer: QuestionAnswer? = null,
        cloudSelection: io.github.sirbughunter.agenticwear.model.CloudSelectionRequest? = null,
        savedDraftIdentity: SavedDraftSendIdentity? = null,
        fastMode: Boolean? = null,
        t3Selection: io.github.sirbughunter.agenticwear.model.T3Choice? = null,
        expectedPairBinding: String? = null,
    ): String {
        require(text.isNotBlank()) { "Transcript is empty" }
        require(t3Selection == null || ((threadId == null || threadId.startsWith("t3:")) && questionAnswer == null && savedDraftIdentity == null))
        require(savedDraftIdentity == null || (questionAnswer == null && threadId != null))
        clearRetryRecording()
        // An unacknowledged POST may already be executing. Checking again must
        // retain its identity and must not dispatch a duplicate prompt.
        val pairing = pairingStore.read() ?: error("Pair Agentic Wear first")
        check(expectedPairBinding == null || pairing.binding == expectedPairBinding) { "This question belongs to an earlier pairing" }
        fun payload(id: String): BridgePayload = if (questionAnswer != null) {
            BridgePayload.AnswerQuestion(
                id, questionAnswer.threadId, questionAnswer.questionItemId, questionAnswer.questionIndex,
                questionAnswer.answer, questionAnswer.question,
            )
        } else {
            BridgePayload.SubmitTurn(id, threadId, text.trim(), model, effort, cloudEffortIndex, cloudModel, followUpAction, cloudSelection, browserOnly = savedDraftIdentity?.archiveId != null, fastMode = fastMode, t3Selection = t3Selection)
        }
        savedDraftIdentity?.originalRequestId?.let { originalId ->
            val original = preferences.submittedTurns.singleOrNull { it.requestId == originalId }
            check(preferences.savedDeliveryForReceipt(originalId, threadId) != null &&
                original != null && original.threadId == threadId && original.phase == SubmissionPhase.UNCERTAIN &&
                original.text.trim() == text.trim()) { "The original delivery changed. Review your draft again; nothing was sent." }
        }
        val fingerprint = turnDeliveryFingerprint(PayloadCodec.encode(payload("")), savedDraftIdentity)
        check(preferences.selectPendingTurnDelivery(threadId, activeTurnConfirmations::contains, fingerprint)) {
            "Another message is still being confirmed. Your draft is kept; try again when its check finishes."
        }
        val existingId = preferences.pendingTurnRequestId
        val review = preferences.transcript?.takeIf { draft -> draft.threadId == threadId && draft.text.trim() == text.trim() &&
            (draft.savedBrowserDraftId != null || preferences.hasReviewBaseline(draft.requestId) ||
                savedDraftIdentity?.originalRequestId != null) }
        if (savedDraftIdentity != null) check(review?.requestId == savedDraftIdentity.reviewId && review.savedBrowserDraftId == savedDraftIdentity.archiveId) {
            "The saved draft changed. Nothing was sent."
        }
        val delivery = prepareTurnDelivery(
            existingId,
            preferences.pendingTurnEnvelope,
            preferences.pendingTurnFingerprint,
            fingerprint,
            createEnvelope = { id ->
                crypto.encrypt(pairing.pairId, pairing.bridgePublicKey, PayloadCodec.encode(payload(id))).toString()
            },
            persist = { pending -> preferences.savePendingTurnDelivery(pending, review) },
        )
        val requestId = delivery.requestId
        // Keep the source review's identity, not just its text. A late receipt
        // may only dismiss this exact draft; a newer review belongs to the user.
        if (existingId == null) {
            preferences.transcript?.takeIf { it.threadId == threadId && it.text.trim() == text.trim() }
                ?.let { submittedDrafts.putIfAbsent(requestId, it) }
            preferences.changeSubmittedTurns { items ->
                if (items.any { it.requestId == requestId }) items
                else items + SubmittedTurn(requestId, threadId, text.trim(), System.currentTimeMillis())
            }
            preferences.setPendingTurnOwner(requestId, threadId)
            if (questionAnswer == null) WatchDeliveryMetrics.observe(context, DeliveryObservation.SEND, requestId)
            MessagePop.play(context, preferences.popSoundEnabled, AppSound.SEND)
        }
        onPrepared(requestId)
        return dispatchPreparedTurn(
            reused = existingId != null,
            sendInitial = { awaitTurnConfirmation(requestId) {
                relay.sendToBridge(pairing, JSONObject(delivery.envelope))
            } },
            checkExisting = {
                activeTurnConfirmations.joinIfActive(requestId)
                    ?: checkSavedDelivery(preferences.savedTurnDeliveries().firstOrNull { it.requestId == requestId }
                        ?: error("The preserved delivery is unavailable. No new message was sent."))
            },
        )
    }

    /**
     * Answers an agent question through exactly the turn.submit delivery path (same receipts, retries
     * and optimistic echo). The echo uses the bridge's display format so the next snapshot replaces it.
     */
    suspend fun submitQuestionAnswer(answer: QuestionAnswer, expectedPairBinding: String? = null, onPrepared: (String) -> Unit = {}): String {
        if (!QuestionAnswerGuard.claim(answer.questionItemId)) return answer.threadId
        try {
            return submitTurn(
                threadId = answer.threadId,
                text = optimisticQuestionReplyText(answer.question, answer.answer),
                model = null,
                effort = ReasoningEffortPolicy.DEFAULT,
                onPrepared = onPrepared,
                questionAnswer = answer,
                expectedPairBinding = expectedPairBinding,
            )
        } catch (error: Throwable) {
            QuestionAnswerGuard.release(answer.questionItemId)
            throw error
        }
    }

    /** Check the exact saved request using a fresh command that can only replay an existing receipt. */
    suspend fun retryTurnConfirmation(threadId: String?, originalRequestId: String): String {
        // A visible Watch receipt check owns one saved request. Never select a later
        // prompt, another chat or an unassigned chat as a fallback.
        val delivery = preferences.savedTurnDeliveries().firstOrNull {
            it.requestId == originalRequestId && it.threadId == threadId
        } ?: error("The original saved message is unavailable. Nothing was resent.")
        return checkSavedDelivery(delivery)
    }

    private suspend fun checkSavedDelivery(delivery: SavedTurnDelivery): String {
        activeTurnConfirmations.joinIfActive(delivery.requestId)?.let { return it }
        return activeStatusChecks.run(delivery.requestId) {
            // Subscribe before waiting: a background check may deliver the exact
            // receipt while the foreground check is waiting for its spacing.
            val result = CompletableDeferred<CheckedTurnOutcome>()
            checkedTurnReceipts[delivery.requestId] = result
            try {
                relay.withNetworkSession {
                    val shouldCheck = awaitSavedDeliveryCheckWindow(
                        hasReceipt = {
                            if (!result.isCompleted && preferences.savedDeliveryForReceipt(
                                    delivery.requestId, delivery.threadId) == null) {
                                // An authenticated receipt may have resolved this ID just
                                // before subscription. Never substitute text or another ID.
                                val settled = preferences.submittedTurns.singleOrNull {
                                    it.requestId == delivery.requestId &&
                                        (delivery.threadId == null || it.threadId == delivery.threadId)
                                }
                                when (settled?.phase) {
                                    SubmissionPhase.ACCEPTED, SubmissionPhase.QUEUED ->
                                        settled.threadId?.let { result.complete(CheckedTurnOutcome.Accepted(it)) }
                                    SubmissionPhase.FAILED -> result.complete(CheckedTurnOutcome.Failed(
                                        "The message was not sent. Your draft is kept."))
                                    else -> Unit
                                }
                            }
                            result.isCompleted
                        },
                        claimCheck = {
                            delivery.requestId !in backgroundTurnChecksInFlight &&
                                preferences.claimSavedTurnChecks(delivery.threadId.orEmpty(),
                                    { id -> activeTurnConfirmations.contains(id) },
                                    requestedId = delivery.requestId).isNotEmpty()
                        },
                    )
                    if (shouldCheck) send(BridgePayload.CheckTurnDelivery(UUID.randomUUID().toString(),
                        delivery.requestId, delivery.threadId, delivery.envelope))
                    for (waitMillis in TURN_REPLY_DELAYS_MS) {
                        if (result.isCompleted) break
                        delay(waitMillis)
                        refreshInboxBatch(notify = true, quietRequestIds = setOf(delivery.requestId))
                    }
                }
                when (val receipt = if (result.isCompleted) result.await() else null) {
                    is CheckedTurnOutcome.Accepted -> receipt.threadId
                    is CheckedTurnOutcome.Queued -> receipt.threadId
                    is CheckedTurnOutcome.Failed -> error(receipt.message)
                    CheckedTurnOutcome.Uncertain, null -> throw DeliveryStillUnconfirmed()
                }
            } finally {
                checkedTurnReceipts.remove(delivery.requestId, result)
            }
        }
    }

    /**
     * A send that ended unconfirmed is shown in its chat as a message ("Not confirmed · Check", tap for Edit & resend), so
     * its exact, untouched draft leaves the editor the moment that is known: the editor never reopens with the same text.
     */
    private fun releaseUnconfirmedDraft(requestId: String) {
        val source = submittedDrafts[requestId] ?: return
        if (preferences.transcript == source && preferences.revisionBase == null) preferences.transcript = null
    }

    private suspend fun awaitTurnConfirmation(requestId: String, sendOriginal: suspend () -> Unit): String {
        return activeTurnConfirmations.run(requestId) {
            relay.withNetworkSession { performTurnConfirmation(requestId, sendOriginal) }
        }
    }

    private suspend fun performTurnConfirmation(requestId: String, sendOriginal: suspend () -> Unit): String {
        try {
            queuedTurnProgress.remove(requestId)
            preferences.pending = true
            preferences.pendingTurnRequestId = requestId
            preferences.lastAcceptedThreadId = null
            preferences.lastAcceptedTurnRequestId = null
            preferences.lastSendNotice = null
            preferences.lastError = null
            broadcastStateChanged()
            // First delivery uses the saved authenticated ciphertext and immutable request ID.
            sendOriginal()
            for (waitMillis in TURN_REPLY_DELAYS_MS) {
                delay(waitMillis)
                refreshInboxBatch(notify = true)
                if (preferences.pendingTurnRequestId != requestId) break
                queuedTurnProgress.remove(requestId)?.let { queuedThread ->
                    activeTurnFailures.remove(requestId)?.let(::error)
                    preferences.lastError?.let(::error)
                    return queuedThread
                }
            }
            activeTurnFailures.remove(requestId)?.let(::error)
            preferences.lastError?.let(::error)
            if (preferences.pendingTurnRequestId == requestId) {
                preferences.pending = false
                val message = "Still waiting for Codex to confirm this prompt. It may already be running. Retry checks for its confirmation without sending another copy."
                preferences.updateSubmittedTurn(requestId) { it.progress(SubmissionPhase.UNCERTAIN) }
                releaseUnconfirmedDraft(requestId)
                error(message)
            }
            preferences.lastError?.let(::error)
            return preferences.lastAcceptedThreadId
                ?: error("Codex accepted the request without returning a session. Refresh Sessions and retry.")
        } catch (cancelled: CancellationException) {
            preferences.pending = false
            preferences.updateSubmittedTurn(requestId) { it.progress(SubmissionPhase.UNCERTAIN) }
            throw cancelled
        } catch (error: Throwable) {
            preferences.pending = false
            if (preferences.pendingTurnRequestId == requestId) {
                preferences.updateSubmittedTurn(requestId) { it.progress(SubmissionPhase.UNCERTAIN) }
            }
            val unconfirmed = preferences.submittedTurns.any { it.requestId == requestId && it.phase == SubmissionPhase.UNCERTAIN }
            if (unconfirmed) releaseUnconfirmedDraft(requestId)
            else if (preferences.lastError == null) preferences.lastError = error.message
            throw error
        } finally {
            activeTurnFailures.remove(requestId)
            queuedTurnProgress.remove(requestId)
            broadcastStateChanged()
        }
    }

    suspend fun setT3Permissions(threadId: String, instanceId: String, mode: String, expectedMode: String): ChatSnapshot? {
        require(threadId.startsWith("t3:") && PayloadCodec.isT3RuntimeMode(mode))
        val requestId = UUID.randomUUID().toString()
        return relay.withNetworkSession {
            chatReads.read(preferences, requestId, threadId,
                send = { send(BridgePayload.SetT3Permissions(requestId, threadId, instanceId, mode, expectedMode)) },
                fetch = { refreshInboxBatch(notify = true) })
        }
    }

    suspend fun watchChat(threadId: String, refreshPicker: Boolean = false): ChatSnapshot? {
        require(threadId.isNotBlank()) { "Choose a Codex session first" }
        val requestId = UUID.randomUUID().toString()
        return try {
            relay.withNetworkSession {
                chatReads.read(preferences, requestId, threadId,
                    send = { send(BridgePayload.WatchChat(requestId, threadId, refreshPicker)) },
                    fetch = { refreshInboxBatch(notify = true) },
                )
            }
        } finally {
            scheduleSavedTurnChecks(threadId)
        }
    }

    /** Keep a recovered radio available for the visible chat; navigation/cancellation releases it. */
    suspend fun <T> withChatConnection(block: suspend () -> T): T = relay.withNetworkSession(block)

    suspend fun refreshChatInbox() {
        refreshInboxBatch(notify = true)
    }

    suspend fun requestChatRefresh(threadId: String) {
        require(threadId.isNotBlank()) { "Choose a Codex session first" }
        val requestId = UUID.randomUUID().toString()
        val chatRev = preferences.chatSnapshot?.takeIf { it.threadId == threadId && it.hasReadyHistory }?.revision
        val sessionsRev = preferences.sessionsRevision
        try {
            chatReads.refresh(preferences, requestId, threadId, SystemClock.elapsedRealtime()) {
                send(
                    BridgePayload.WatchChat(
                        requestId = requestId,
                        threadId = threadId,
                        background = chatRev != null || sessionsRev != null,
                        knownChatRevision = chatRev,
                        knownSessionsRevision = sessionsRev,
                    ),
                )
            }
        } finally {
            scheduleSavedTurnChecks(threadId)
        }
    }

    /** Silent one-round recovery after a visible chat read, never on the active send's ID. */
    private fun scheduleSavedTurnChecks(threadId: String) {
        if (!isPaired || preferences.selectedThreadId != threadId) return
        val due = runCatching { preferences.claimSavedTurnChecks(threadId,
            { id -> activeTurnConfirmations.contains(id) || activeStatusChecks.contains(id) || id in backgroundTurnChecksInFlight }) }
            .getOrDefault(emptyList())
        val claimed = due.filter { backgroundTurnChecksInFlight.add(it.requestId) }
        if (claimed.isEmpty()) return
        backgroundTurnCheckScope.launch {
            try {
                relay.withNetworkSession {
                    var sent = false
                    for (delivery in claimed) {
                        if (activeTurnConfirmations.contains(delivery.requestId) ||
                            activeStatusChecks.contains(delivery.requestId) ||
                            preferences.savedDeliveryForReceipt(delivery.requestId, delivery.threadId) == null) continue
                        val delivered = withTimeoutOrNull(4_000L) {
                            send(BridgePayload.CheckTurnDelivery(UUID.randomUUID().toString(), delivery.requestId,
                                delivery.threadId, delivery.envelope))
                            true
                        }
                        sent = sent || delivered == true
                    }
                    if (sent) withTimeoutOrNull(4_000L) {
                        delay(400L)
                        refreshInboxBatch(notify = true, quietRequestIds = claimed.map { it.requestId }.toSet())
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed read-only check cannot affect the visible chat or saved ciphertext.
            } finally {
                claimed.forEach { backgroundTurnChecksInFlight.remove(it.requestId) }
            }
        }
    }

    suspend fun unwatchChat(threadId: String) {
        send(BridgePayload.UnwatchChat(UUID.randomUUID().toString(), threadId))
    }

    suspend fun respondToApproval(approvalId: String, approve: Boolean, threadId: String, approvalScope: String? = null, grant: String? = null) {
        require(approvalScope == null || approvalScope == "conversation") { "Unsupported approval scope" }
        require(isValidApprovalGrant(approve, approvalScope, grant) && (grant == null || isT3ApprovalToken(approvalId))) { "Unsupported approval grant" }
        val requestId = UUID.randomUUID().toString()
        preferences.pending = true
        preferences.pendingApprovalRequestId = requestId
        preferences.pendingApprovalId = approvalId
        preferences.pendingApprovalThreadId = threadId
        preferences.lastError = null
        try {
            send(
                BridgePayload.ApprovalResponse(
                    requestId = requestId,
                    threadId = threadId,
                    approvalId = approvalId,
                    decision = if (approve) "accept" else "decline",
                    approvalScope = approvalScope,
                    grant = grant,
                ),
            )
            for (waitMillis in APPROVAL_REPLY_DELAYS_MS) {
                delay(waitMillis)
                refreshInboxBatch(notify = true)
                if (preferences.pendingApprovalRequestId != requestId) break
            }
            if (preferences.pendingApprovalRequestId == requestId) {
                preferences.pendingApprovalRequestId = null
                preferences.pending = false
                preferences.chatSnapshot?.let { snapshot ->
                    preferences.chatSnapshot = snapshot.copy(
                        messages = snapshot.messages.map {
                            if (it.approvalId == approvalId) it.copy(canControl = false) else it
                        },
                        revision = null,
                    )
                }
                error(PERMISSION_DECISION_UNCONFIRMED)
            }
            preferences.lastError?.let(::error)
        } catch (cancelled: CancellationException) {
            if (preferences.pendingApprovalRequestId == requestId) {
                preferences.pendingApprovalRequestId = null
            }
            preferences.pending = false
            throw cancelled
        } catch (error: Throwable) {
            if (preferences.pendingApprovalRequestId == requestId) {
                preferences.pendingApprovalRequestId = null
            }
            preferences.pending = false
            if (preferences.lastError == null) preferences.lastError = error.message
            throw error
        } finally {
            broadcastStateChanged()
        }
    }

    internal suspend fun loadChatVideo(threadId: String, imageId: String, target: File) {
        relay.withNetworkSession {
            ChatVideoReplies.download(threadId, imageId, target) { fields, reply ->
                awaitInboxReply(reply, 12_000L,
                    send = { sendEncoded(fields.toString()) },
                    fetch = { refreshInboxBatch(notify = true) },
                )
            }
        }
    }

    internal suspend fun loadChatImage(threadId: String, imageId: String, thumbnail: Boolean): ByteArray =
        ChatImageReplies.load(threadId, imageId, thumbnail) { fields, reply ->
            relay.withNetworkSession {
                awaitInboxReply(reply, 12_000L,
                    send = { sendEncoded(fields.toString()) },
                    fetch = { refreshInboxBatch(notify = true) },
                )
            }
        }

    /** With [editBase], the recording is a spoken edit: the Mac applies it to that text and returns the edited text. */
    internal suspend fun transcribeCaptureNote(audioFile: File, requestId: String, editBase: String? = null): SpokenNote {
        val bytes = try {
            audioFile.readBytes()
        } finally {
            audioFile.delete()
        }
        try {
            require(bytes.size > 1_024) { "Didn't catch enough audio. Tap the mic and try again." }
            require(bytes.size <= io.github.sirbughunter.agenticwear.ui.WATCH_CAPTURE_MAX_VOICE_BYTES) {
                "Voice note is too long to attach; keep it under 90 seconds"
            }
            val payload = captureNoteTranscriptionPayload(requestId, Base64.encodeToString(bytes, Base64.NO_WRAP), editBase)
            return relay.withNetworkSession {
                WatchCaptureReplies.awaitTranscription(requestId) { reply ->
                    awaitInboxReply(
                        reply,
                        30_000L,
                        send = { sendEncoded(payload) },
                        fetch = { refreshInboxBatch(notify = true, quietRequestIds = setOf(requestId)) },
                    )
                }
            }
        } finally {
            bytes.fill(0)
        }
    }

    internal suspend fun uploadWatchCapture(
        captureId: String,
        bytes: ByteArray,
        mediaType: String,
        threadId: String?,
        screen: String,
        textSize: String,
        width: Int,
        height: Int,
        durationMs: Long,
        noteText: String? = null,
        audioBytes: ByteArray? = null,
        audioMimeType: String? = null,
        dictation: DictationTraceLog.Entry? = null,
        followUpAction: FollowUpAction,
        beforeSendPart: (Boolean) -> Unit,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        t3Selection: io.github.sirbughunter.agenticwear.model.T3Choice? = null,
        /** Kept on the Mac until a later capture names it; nothing is delivered by this upload. */
        hold: Boolean = false,
        /** Held captures that arrive in the same message, before this one. */
        attachmentIds: List<String> = emptyList(),
    ): WatchCaptureReplyResult = WatchCaptureReplies.withUploadLane {
        try {
            if (audioBytes != null) {
                require(audioBytes.size <= io.github.sirbughunter.agenticwear.ui.WATCH_CAPTURE_MAX_VOICE_BYTES) {
                    "Voice note is too long to attach; keep it under 90 seconds"
                }
            }
            val chunks = io.github.sirbughunter.agenticwear.ui.splitCaptureChunks(bytes)
            val digest = io.github.sirbughunter.agenticwear.ui.sha256Hex(bytes)
            val pairing = pairingStore.read() ?: error("Pair Agentic Wear first")
            var finalResult: WatchCaptureReplyResult? = null
            relay.withNetworkSession {
                for (index in chunks.indices) {
                    onProgress(index + 1, chunks.size)
                    val requestId = UUID.randomUUID().toString()
                    val isLast = index == chunks.lastIndex
                    val fields = org.json.JSONObject()
                        .put("version", 1)
                        .put("kind", "watch.capture.upload")
                        .put("requestId", requestId)
                        .put("captureId", captureId)
                        .put("chunkIndex", index)
                        .put("chunkCount", chunks.size)
                        .put("mediaType", mediaType)
                        .put("dataBase64", Base64.encodeToString(chunks[index], Base64.NO_WRAP))
                        .put("sha256", digest)
                        .put("screen", screen)
                        .put("buildCode", io.github.sirbughunter.agenticwear.BuildConfig.VERSION_CODE)
                        .put("textSize", textSize)
                        .put("width", width)
                        .put("height", height)
                        .put("durationMs", durationMs)
                    fields.put("threadId", threadId ?: JSONObject.NULL)
                    if (followUpAction != FollowUpAction.DEFAULT) fields.put("followUpAction", followUpAction.wireValue)
                    if (isLast && hold) fields.put("hold", true)
                    if (isLast && attachmentIds.isNotEmpty()) fields.put("attachmentIds", org.json.JSONArray(attachmentIds))
                    if (isLast && t3Selection != null && threadId?.startsWith("t3:") == true)
                        fields.put("t3Selection", PayloadCodec.captureSelectionJson(t3Selection))
                    val cleanNote = noteText?.trim()?.takeIf(String::isNotBlank)
                    if (isLast && cleanNote != null) fields.put("noteText", cleanNote)
                    if (isLast && dictation != null && dictation.pairBinding == pairing.binding && preferences.dictationTraceSupported &&
                        (threadId == null || dictation.sourceThreadId == threadId || dictation.confirmedDestination == threadId)) {
                        fields.put("dictationRequestId", dictation.requestId)
                        fields.put("dictationWatchTimings", dictation.watchTimings())
                        if (threadId != null && dictation.confirmedDestination == threadId && preferences.dictationConsentSupported) {
                            fields.put("dictationConfirmedDestination", threadId)
                        }
                    }
                    if (isLast && cleanNote == null && audioBytes != null && audioMimeType != null) {
                        fields.put("audioBase64", Base64.encodeToString(audioBytes, Base64.NO_WRAP))
                        fields.put("audioMimeType", audioMimeType)
                        fields.put("audioBackend", requireNotNull(preferences.transcriptionEngine.bridgeBackend) { "Choose a Mac transcription engine to attach recorded audio" })
                    }
                    check(pairingStore.read() == pairing) { "The paired Mac changed during capture" }
                    var attempted = false
                    try {
                        val outcome = WatchCaptureReplies.awaitChunk(requestId, captureId, index) { reply ->
                            WatchCaptureReplies.sendChunkAndAwaitReply(reply, isLast, send = {
                                val envelope = crypto.encrypt(pairing.pairId, pairing.bridgePublicKey, fields.toString())
                                beforeSendPart(isLast)
                                attempted = true
                                relay.sendToBridge(pairing, envelope)
                            }, fetch = { refreshInboxBatch(notify = true) })
                        }
                        if (isLast) {
                            val result = outcome.ready ?: throw IOException("Missing final capture receipt")
                            check(result.threadId == threadId && result.delivered == (threadId != null)) { "Capture destination differs from your selection" }
                            finalResult = result
                        } else check(outcome.ack) { "Missing capture chunk acknowledgement" }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        // A held capture delivers nothing, so a lost reply leaves nothing unconfirmed.
                        if (isLast && attempted && !hold) throw UnconfirmedWatchCapture(error)
                        throw error
                    }
                }
            }
            finalResult ?: throw IOException("Your Mac did not confirm the Watch capture")
        } finally {
            audioBytes?.fill(0)
        }
    }

    suspend fun submitFeedback(
        threadId: String,
        turnId: String,
        itemId: String,
        rating: FeedbackRating,
    ) {
        val requestId = UUID.randomUUID().toString()
        try {
            feedbackConfirmations.await(requestId, threadId, itemId, rating,
                register = {
                    preferences.pendingFeedbackRequestId = requestId
                    preferences.lastError = null
                },
                sendAndPoll = { reply ->
                    relay.withNetworkSession {
                        awaitInboxReply(reply, FeedbackConfirmation.FEEDBACK_POLL_TIMEOUT_MS,
                            send = { send(BridgePayload.SubmitFeedback(requestId, threadId, turnId, itemId, rating)) },
                            fetch = { refreshInboxBatch(notify = true) },
                        )
                    }
                },
            )
        } catch (error: IOException) {
            val message = FeedbackConfirmation.FEEDBACK_NETWORK_UNCONFIRMED_MESSAGE
            if (preferences.pendingFeedbackRequestId == requestId && preferences.lastError == null) preferences.lastError = message
            throw IOException(message, error)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (preferences.pendingFeedbackRequestId == requestId && preferences.lastError == null) {
                preferences.lastError = error.message
            }
            throw error
        } finally {
            broadcastStateChanged()
        }
    }

    /**
     * [pushReceivedAt] (Watch wall clock) is set only for refreshes started by an FCM push. It enables
     * a metadata-only `notify.trace` to the bridge; it never changes what is fetched or notified.
     * [fetchAttempt] is the 1-based attempt of the push fetch and only labels that trace.
     */
    suspend fun refreshInbox(notify: Boolean = true, pushReceivedAt: Long? = null, fetchAttempt: Int = 1): Int {
        return refreshInboxBatch(notify, pushReceivedAt = pushReceivedAt, fetchAttempt = fetchAttempt).handled
    }

    suspend fun refreshInboxAndSessions(notify: Boolean = true, notifyAfterMillis: Long? = null): Boolean {
        val requestId = UUID.randomUUID().toString()
        return relay.withNetworkSession {
            sessionListRefresher.refresh(requestId,
                send = { send(BridgePayload.SessionSync(requestId)) },
                fetch = { refreshInboxBatch(notify, notifyAfterMillis) },
            )
        }
    }

    private suspend fun refreshInboxBatch(
        notify: Boolean,
        notifyAfterMillis: Long? = null,
        pushReceivedAt: Long? = null,
        fetchAttempt: Int = 1,
        quietRequestIds: Set<String> = emptySet(),
    ): InboxRefreshResult {
        val trace = pushReceivedAt?.let { NotifyTraceRecorder(it, fetchAttempt, DELIVERED_VIA_FETCH) }
        val result = refreshInboxExclusively(notify, notifyAfterMillis, trace, quietRequestIds)
        trace?.result()?.let(pendingNotifyTraces::add)
        // Diagnostics must not delay a visible reply, even when the next network request stalls.
        if (result.fetchSucceeded && (pendingNotifyTraces.hasPending() || RelayFailureLog.hasPending() || PushDiagnostics.hasPending()) &&
            inboxDiagnosticsInFlight.compareAndSet(false, true)) {
            inboxDiagnosticsScope.launch {
                try {
                    sendPendingPushTracesBestEffort()
                    sendRelayFailuresBestEffort()
                    sendPushDiagnosticsBestEffort()
                } finally { inboxDiagnosticsInFlight.set(false) }
            }
        }
        return result
    }

    private suspend fun refreshInboxExclusively(
        notify: Boolean,
        notifyAfterMillis: Long?,
        trace: NotifyTraceRecorder?,
        quietRequestIds: Set<String>,
    ): InboxRefreshResult {
        val pairing = pairingStore.read() ?: return InboxRefreshResult(0, false, fetchSucceeded = false)
        return inboxDelivery.fetchAndApply(fetch = {
            val fetchedAt = SystemClock.elapsedRealtime()
            trace?.fetchStarted(System.currentTimeMillis())
            val through = pushInboxCoverage.beforeFetch()
            val envelopes = relay.fetchInbox(pairing) {
                if (notify && notifyAfterMillis == null) pushInboxCoverage.empty(pairing, through)
            }
            trace?.fetchCompleted(System.currentTimeMillis())
            VoiceLatency.duration("inbox_fetch", fetchedAt)
            envelopes
        }, apply = { envelopes ->
            if (pairingStore.read() != pairing) return@fetchAndApply InboxRefreshResult(0, false, fetchSucceeded = false)
            val acknowledged = mutableListOf<String>()
            var handled = 0
            var stateChanged = false
            var receivedSessionSnapshot = false
            val decrypted = ArrayList<Triple<String, Long, JSONObject>>(envelopes.size)
            envelopes.forEach { envelope ->
                val messageId = envelope.optString("messageId")
                if (recentInboxMessages.handled(messageId)) {
                    // Already processed; only its asynchronous acknowledgement was still in flight.
                    acknowledged += messageId
                    return@forEach
                }
                val sentAt = envelope.optLong("sentAt")
                runCatching { crypto.decrypt(pairing.pairId, pairing.bridgePublicKey, envelope) }
                    .onSuccess { payload -> decrypted += Triple(messageId, sentAt, payload) }
            }
            // Deliver latency-critical read-aloud packets before persisting heavy chat/session snapshots.
            val (speechEnvelopes, otherEnvelopes) = decrypted.partition { (_, _, payload) ->
                payload.optString("kind") in setOf("readAloud.chunk", "readAloud.error")
            }
            for ((messageId, sentAt, payload) in speechEnvelopes + otherEnvelopes) {
                if (processPayload(pairing, payload, notify, notifyAfterMillis, messageId, sentAt, trace, quietRequestIds)) stateChanged = true
                if (payload.optString("kind") == "sessions.snapshot") receivedSessionSnapshot = true
                if (messageId.isNotBlank()) {
                    acknowledged += messageId
                    recentInboxMessages.remember(messageId)
                }
                handled += 1
            }
            val acknowledgedAt = SystemClock.elapsedRealtime()
            publishBeforeAcknowledgement(
                publish = { if (stateChanged) broadcastStateChanged() },
                queue = inboxAcknowledgements,
                hasAcknowledgements = acknowledged.isNotEmpty(),
                acknowledge = { relay.acknowledge(pairing, acknowledged); VoiceLatency.duration("inbox_ack", acknowledgedAt) },
            )
            InboxRefreshResult(handled, receivedSessionSnapshot, fetchSucceeded = true)
        })
    }

    /**
     * Handles the end-to-end encrypted envelope that the relay carried inside the FCM push, so an alert
     * can be shown while the Watch has no network. Never throws for bad input and never touches the
     * network: it does not acknowledge (the later inbox fetch sees the id as handled and acknowledges it).
     */
    suspend fun processPushedEnvelope(envelopeJson: String, pushReceivedAt: Long): String {
        val envelope = try { JSONObject(envelopeJson) } catch (_: Exception) { return PUSH_OUTCOME_BAD_JSON }
        val messageId = envelope.optString("messageId")
        val sentAt = envelope.optLong("sentAt")
        pushedEnvelopeRejection(
            envelopeJson.length,
            envelope.optString("sender").ifEmpty { null },
            envelope.optString("recipient").ifEmpty { null },
            messageId,
            sentAt,
            System.currentTimeMillis(),
        )?.let { return it }
        var outcome = PUSH_OUTCOME_PROCESSED
        var processedHere = false
        var stateChanged = false
        val trace = NotifyTraceRecorder(pushReceivedAt, fetchAttempt = 1, deliveredVia = DELIVERED_VIA_PUSH)
        inboxDelivery.apply {
            val pairing = pairingStore.read()
            if (pairing == null) { outcome = PUSH_OUTCOME_NO_PAIRING; return@apply }
            if (recentInboxMessages.handled(messageId)) { outcome = PUSH_OUTCOME_ALREADY_HANDLED; return@apply }
            val payload = try {
                crypto.decrypt(pairing.pairId, pairing.bridgePublicKey, envelope)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                outcome = PUSH_OUTCOME_DECRYPT_FAILED
                return@apply
            }
            trace.fetchStarted(pushReceivedAt)
            trace.fetchCompleted(pushReceivedAt)
            stateChanged = processPayload(pairing, payload, true, null, messageId, sentAt, trace)
            recentInboxMessages.remember(messageId)
            processedHere = true
        }
        if (!processedHere) return outcome
        trace.result()?.let { pendingNotifyTraces.add(it) }
        if (stateChanged) broadcastStateChanged()
        return outcome
    }

    /** Diagnostics only, like [sendRelayFailuresBestEffort]: reports recorded pushes in one `push.diagnostics` payload. */
    private suspend fun sendPushDiagnosticsBestEffort() {
        val pushes = PushDiagnostics.snapshot()
        if (pushes.isEmpty()) return
        if (!pushDiagnosticsReportInFlight.compareAndSet(false, true)) return
        try {
            val sent = withTimeoutOrNull(RELAY_FAILURES_SEND_TIMEOUT_MS) {
                sendEncoded(PayloadCodec.encodePushDiagnostics(UUID.randomUUID().toString(), pushes))
                true
            }
            if (sent == true) PushDiagnostics.clear(pushes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best effort by design.
        } finally {
            pushDiagnosticsReportInFlight.set(false)
        }
    }

    /** Diagnostics only: reports traces recorded while offline; each one sent successfully is forgotten. */
    private suspend fun sendPendingPushTracesBestEffort() {
        for (trace in pendingNotifyTraces.snapshot()) {
            try {
                val sent = withTimeoutOrNull(NOTIFY_TRACE_SEND_TIMEOUT_MS) {
                    sendEncoded(PayloadCodec.encodeNotifyTrace(UUID.randomUUID().toString(), trace))
                    true
                }
                if (sent == true) pendingNotifyTraces.remove(listOf(trace))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
        }
    }

    suspend fun updateFcmRegistration(installationId: String) {
        val pairing = pairingStore.read() ?: return
        registrationUpdates.update(pairing, installationId) {
            if (pairingStore.read() == pairing) relay.updateFcmRegistration(pairing, installationId)
        }
    }

    private fun clearCapturePairState() {
        preferences.watchCaptureDefaultThreadId = null
        preferences.watchCaptureDefaultThreadTitle = null
        preferences.dictationConsentSupported = false
        preferences.dictationTraceSupported = false
        preferences.captureAttachmentLimit = 1
        DictationTraceLog.clear()
    }

    fun disconnect() = synchronized(AppPreferences.pendingDeliveryLock) {
        val previousBinding = pairingBinding
        WatchDeliveryMetrics.setEnabled(context, false)
        io.github.sirbughunter.agenticwear.live.LiveVoiceService.disconnect(context)
        clearCapturePairState()
        clearRetryRecording()
        pairingStore.clear()
        AgentNotifier.cancelStale(context, null)
        crypto.clearPairingKey()
        preferences.sessions = emptyList()
        preferences.sessionsRevision = null
        preferences.sessionsGeneratedAtMillis = 0L
        preferences.sessionsUpdatedAtMillis = 0L
        preferences.changeSubmittedTurns { emptyList() }
        preferences.localInventoryComplete = null
        preferences.models = emptyList()
        preferences.t3Catalog = null
        preferences.t3Problem = null
        preferences.t3NewChat = null
        preferences.latestAlert = null
        preferences.transcript = null
        preferences.revisionBase = null
        preferences.clearParkedLocalDrafts()
        chatReads.clear(preferences)
        preferences.chatFeedback = emptyMap()
        preferences.clearSavedTurnDeliveries()
        preferences.pendingFeedbackRequestId = null
        preferences.pendingApprovalRequestId = null
        preferences.lastAcceptedThreadId = null
        preferences.lastAcceptedTurnRequestId = null
        preferences.lastSendNotice = null
        preferences.pending = false
        preferences.lastError = null
        RecentSessionsTileService.requestUpdate(context)
        broadcastStateChanged()
        // The next pairing also checks ownership before storing new credentials.
        runCatching { io.github.sirbughunter.agenticwear.ui.FeedbackDraftStore.bindOriginalDraft(context, previousBinding) }
    }

    private suspend fun send(payload: BridgePayload) = sendEncoded(PayloadCodec.encode(payload))

    private suspend fun sendEncoded(plaintext: String) {
        val pairing = pairingStore.read() ?: error("Pair Agentic Wear first")
        relay.sendToBridge(pairing, crypto.encrypt(pairing.pairId, pairing.bridgePublicKey, plaintext))
    }

    /** Diagnostics only: any failure or delay here is dropped and never reaches inbox handling or notifications. */
    suspend fun sendVoiceLoopTraceBestEffort(phase: String, reason: String?, at: Long) {
        try {
            withTimeoutOrNull(NOTIFY_TRACE_SEND_TIMEOUT_MS) {
                sendEncoded(PayloadCodec.encodeVoiceLoopTrace(UUID.randomUUID().toString(), phase, reason, at))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics only.
        }
    }

    /**
     * Diagnostics only: reports the recent failed relay attempts (operation,
     * status, exception class, time; no text) in one `relay.failures` payload and forgets exactly the entries it
     * reported once the relay accepted it. Any failure or delay is dropped; the entries then wait for the next
     * successful refresh. Skipped while another refresh is already reporting, so a push and a foreground
     * refresh finishing together do not send the same entries twice.
     */
    private suspend fun sendRelayFailuresBestEffort() {
        val failures = RelayFailureLog.snapshot()
        if (failures.isEmpty()) return
        if (!relayFailureReportInFlight.compareAndSet(false, true)) return
        try {
            val sent = withTimeoutOrNull(RELAY_FAILURES_SEND_TIMEOUT_MS) {
                sendEncoded(PayloadCodec.encodeRelayFailures(UUID.randomUUID().toString(), failures))
                true
            }
            if (sent == true) RelayFailureLog.clear(failures)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best effort by design.
        } finally {
            relayFailureReportInFlight.set(false)
        }
    }

    private fun processPayload(
        pairing: Pairing,
        payload: JSONObject,
        notificationsEnabled: Boolean,
        notifyAfterMillis: Long?,
        envelopeMessageId: String,
        envelopeSentAt: Long,
        trace: NotifyTraceRecorder? = null,
        quietRequestIds: Set<String> = emptySet(),
    ): Boolean = synchronized(AppPreferences.pendingDeliveryLock) {
        if (pairingStore.read() != pairing) return false
        val notify = shouldNotifyInboxPayload(notificationsEnabled, payload.optString("kind"), payload.optString("requestId"), quietRequestIds)
        if (payload.optString("kind") in setOf("chat.video.ready", "chat.video.error")) {
            ChatVideoReplies.receive(payload)
            return false
        }
        if (payload.optString("kind") == "chat.image.ready" || payload.optString("kind") == "chat.image.error") {
            ChatImageReplies.receive(payload)
            return false
        }
        if (payload.optString("kind") in setOf("watch.capture.ack", "watch.capture.ready", "watch.capture.error")) {
            WatchCaptureReplies.receive(payload)
            return false
        }
        if (EditModelStatus.receive(payload)) return false
        if (payload.optString("kind") in setOf("transcription.ready", "transcription.error")) EditModelStatus.clear()
        if (payload.optString("kind") in setOf("transcription.ready", "transcription.error") &&
            WatchCaptureReplies.tryReceiveTranscription(payload)
        ) {
            return false
        }
        if (payload.optString("kind") in setOf("readAloud.chunk", "readAloud.error")) {
            io.github.sirbughunter.agenticwear.voice.ReadAloudTransport.receive(payload)
            return false
        }
        if (payload.optString("kind").startsWith("live.")) {
            io.github.sirbughunter.agenticwear.live.LiveSignaling.receive(payload, context)
            return false
        }
        processStatePayload(pairing, payload, notify, notifyAfterMillis, envelopeMessageId, envelopeSentAt, trace)
        true
    }

    private fun processStatePayload(
        pairing: Pairing, payload: JSONObject, notify: Boolean, notifyAfterMillis: Long?,
        envelopeMessageId: String, envelopeSentAt: Long, trace: NotifyTraceRecorder?,
    ) {
        when (payload.optString("kind")) {
            "sessions.snapshot" -> {
                synchronized(sessionListRefresher) {
                    val generatedAt = sessionSnapshotTime(payload.optLong("generatedAt"), envelopeSentAt)
                    if (shouldApplySessionSnapshot(preferences.sessionsGeneratedAtMillis, generatedAt)) {
                        val sessions = PayloadCodec.decodeSessions(payload)
                        io.github.sirbughunter.agenticwear.live.DotVoicePreparation.updatePolicy(
                            pairing.binding, payload.opt("nativeDotPreparation") == false,
                        )
                        preferences.sessions = sessions
                        RecentSessionsTileService.requestIfChanged(context, sessions)
                        preferences.forgetLegacyUnconfirmedError()
                        // A chat that has answered since its error, and that the bridge can open, is fine again.
                        sessions.filter { (it.status == SessionStatus.IDLE || it.status == SessionStatus.ACTIVE) && !it.openFailed }
                            .forEach { preferences.forgetRecoveredChatError(it.id, it.updatedAtMillis) }
                        preferences.localInventoryComplete = payload.optJSONObject("discovery")
                            ?.takeIf { it.optString("scope") == "local" }?.optBoolean("complete", false)
                        if (payload.has("models")) {
                            preferences.models = PayloadCodec.decodeModels(payload)
                            val fast = payload.optJSONObject("fastMode")
                            preferences.fastModeSupported = fast?.optInt("protocolVersion") == 1 && fast.optBoolean("supported")
                            preferences.fastModeEligible = preferences.fastModeSupported && fast?.optBoolean("eligible") == true
                            // Older bridges reject a null effort without answering, so "keep the chat's own" is sent only when advertised.
                            preferences.chatSettingsInherit = payload.optJSONObject("chatSettings")
                                ?.let { it.optInt("protocolVersion") == 1 && it.optBoolean("inherit") } == true
                            // Older bridges reject an unknown "polish" key without answering: ask only when advertised.
                            preferences.draftPolishSupported = payload.optJSONObject("draftPolish")
                                ?.let { it.optInt("protocolVersion") == 1 && it.optBoolean("supported") } == true
                            preferences.readAloudPushSupported = payload.optJSONObject("readAloudPush")
                                ?.let { it.optInt("protocolVersion") == 1 && it.optBoolean("supported") } == true
                            // Likewise "trace" and the capture's dictation fields.
                            preferences.dictationConsentSupported = payload.optJSONObject("dictationTrace")
                                ?.optBoolean("destinationConsent") == true
                            preferences.dictationTraceSupported = payload.optJSONObject("dictationTrace")
                                ?.let { it.optInt("protocolVersion") == 1 && it.optBoolean("supported") } == true
                            // Older bridges reject "hold" and "attachmentIds": send several captures only when advertised.
                            preferences.captureAttachmentLimit = payload.optJSONObject("captureBundle")
                                ?.takeIf { it.optInt("protocolVersion") == 1 }?.optInt("maxAttachments", 1) ?: 1
                            // A full snapshot without a T3 catalog means T3 offers nothing right now.
                            preferences.t3Catalog = PayloadCodec.decodeT3Catalog(payload.optJSONObject("t3Catalog"))
                        }
                        preferences.t3Problem = PayloadCodec.decodeT3Problem(payload)
                        preferences.sessionsRevision = PayloadCodec.decodeRevision(payload)
                        preferences.sessionsGeneratedAtMillis = generatedAt
                        preferences.sessionsUpdatedAtMillis = System.currentTimeMillis()
                    }
                    // A matching older reply still acknowledges this request; keep the newer list.
                    sessionListRefresher.received(payload.optString("requestId").takeIf(String::isNotBlank))
                }
                // Catalog refresh is unrelated to a failed chat/dictation request.
            }
            "transcription.ready" -> {
                val transcript = PayloadCodec.decodeTranscript(payload) ?: return
                val requestId = transcript.requestId
                when {
                    preferences.consumeCancelledTranscription(requestId) -> Unit
                    shouldAcceptTranscriptionResult(
                        pendingRequestId = preferences.pendingTranscriptionRequestId,
                        incomingRequestId = requestId,
                    ) -> {
                        preferences.transcript = preferences.revisionBase?.let { base ->
                            transcript.withEditBase(base)
                        } ?: transcript
                        preferences.revisionBase = null
                        preferences.pendingTranscriptionRequestId = null
                        preferences.pending = false
                        preferences.lastError = null
                        DictationTraceLog.received(requestId, heard = transcript.rawText, result = transcript.text)
                        VoiceLatency.ready()
                    }
                }
            }
            "chat.snapshot" -> {
                PayloadCodec.decodeChatSnapshot(payload)?.let { snapshot ->
                    val pendingId = preferences.pendingTurnRequestId
                    val submitted = preferences.submittedTurns.firstOrNull { it.requestId == pendingId }
                    val confirmed = preferences.reconcileTurnDelivery(snapshot)
                    if (confirmed != null && submitted != null) {
                        val sourceDraft = submittedDrafts.remove(confirmed)
                        if (shouldPresentTurnReceipt(preferences.selectedThreadId, submitted.threadId, snapshot.threadId, false,
                                preferences.transcript, sourceDraft, preferences.revisionBase)) {
                            if (sourceDraft != null && preferences.transcript == sourceDraft) preferences.transcript = null
                            if (preferences.pendingTranscriptionRequestId == null && preferences.pendingApprovalRequestId == null) {
                                preferences.pending = false
                                if (!preferences.isChatOpeningError(snapshot.threadId, preferences.lastError)) preferences.lastError = null
                            }
                        }
                    }
                    chatReads.receiveSnapshot(preferences, snapshot)
                    if (snapshot.hasReadyHistory) preferences.forgetRecoveredChatError(snapshot.threadId, snapshot.generatedAtMillis)
                    // The sound belongs to the moment the reply is shown, not to the alert that follows it.
                    val shown = preferences.chatSnapshot?.takeIf { it.threadId == snapshot.threadId && it.threadId == preferences.selectedThreadId }
                    if (shown != null && chatReads.replyArrivals.observe(shown, SystemClock.elapsedRealtime()) && AppForeground.isForeground) {
                        if (WatchDeliveryMetrics.enabled(context)) {
                            io.github.sirbughunter.agenticwear.notification.newestReply(shown)?.let { reply ->
                                WatchDeliveryMetrics.observe(context, DeliveryObservation.REPLY, shown.threadId + "\u0000" + reply.id)
                            }
                        }
                        val call = io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value
                        if (!io.github.sirbughunter.agenticwear.notification.suppressCompletionDuringDotCall(
                                io.github.sirbughunter.agenticwear.model.AlertKind.COMPLETE, shown.threadId, call.taskId, call.phase)
                        ) {
                            MessagePop.playArrival(context, preferences.popSoundEnabled, shown.threadId)
                            io.github.sirbughunter.agenticwear.notification.newestReply(shown)?.let { reply ->
                                io.github.sirbughunter.agenticwear.notification.ReplyArrivals.announce(
                                    io.github.sirbughunter.agenticwear.notification.ReplyArrived(shown.threadId, reply.id, SystemClock.elapsedRealtime()))
                            }
                        }
                    }
                }
            }
            "chat.unchanged" -> {
                PayloadCodec.decodeChatUnchanged(payload)?.let { unchanged ->
                    if (chatReads.receiveUnchanged(preferences, unchanged.requestId, unchanged.threadId, unchanged.revision) &&
                        unchanged.generatedAtMillis > 0L
                    ) {
                        preferences.forgetRecoveredChatError(unchanged.threadId, unchanged.generatedAtMillis)
                    }
                    // The open chat was read again and has not changed: it is still watched, so its next reply is noticed
                    // (arrival sound and automatic reading) even after a long turn with nothing new to show.
                    chatReads.replyArrivals.observeUnchanged(preferences.chatSnapshot, preferences.selectedThreadId,
                        unchanged.threadId, unchanged.revision, SystemClock.elapsedRealtime())
                }
            }
            "terminal.completed", "terminal.failed", "terminal.interrupted", "terminal.blocked",
            "approval.request", "question.request" -> PayloadCodec.decodeAlert(payload)?.let { alert ->
                // The question alert already told the user; a separate "finished" alert would duplicate it.
                val alertNotify = notify && !PayloadCodec.hasQuestion(payload)
                preferences.latestAlert = alert
                if (preferences.pendingTurnRequestId == null) preferences.pending = false
                if (payload.optString("kind") in setOf("terminal.completed", "terminal.failed", "terminal.interrupted")) {
                    val requestId = payload.optString("requestId")
                    if (requestId.isNotBlank()) preferences.updateSubmittedTurn(requestId) {
                        if (it.threadId != alert.threadId) it else it.progress(terminalSubmissionPhase(payload.optString("kind"), payload.optString("deliveryState"), it.phase))
                    }
                }
                val firstDelivery = preferences.markEventHandled(alert.eventId)
                val suppressedByLiveCall = presentAlert(context, pairing.binding, alert, firstDelivery, shouldPostAlertNotification(alertNotify, alert.occurredAtMillis, notifyAfterMillis))
                if (trace != null && payload.optString("kind").startsWith("terminal.")) {
                    trace.alertDecided(
                        alert.eventId,
                        alertDecision(firstDelivery, alertNotify, alert.occurredAtMillis, notifyAfterMillis, suppressedByLiveCall),
                        System.currentTimeMillis(),
                    )
                }
            }
            "chat.error" -> {
                chatReads.receiveError(preferences, payload.optString("requestId"), payload.optString("threadId"),
                    payload.optString("message", "Could not load this Codex chat"), envelopeSentAt)
            }
            "transcription.error", "turn.error", "approval.error", "bridge.error" -> {
                val errorKind = payload.optString("kind")
                val requestId = payload.optString("requestId")
                if (errorKind == "transcription.error") {
                    val cancelled = preferences.consumeCancelledTranscription(requestId)
                    val expected = shouldAcceptTranscriptionResult(
                        pendingRequestId = preferences.pendingTranscriptionRequestId,
                        incomingRequestId = requestId,
                    )
                    if (cancelled || !expected) return
                    DictationTraceLog.failed(requestId, payload.optString("message"))
                    preferences.pendingTranscriptionRequestId = null
                }
                val deferredFailure = errorKind == "turn.error" && payload.optBoolean("deferred")
                val errorThread = payload.optString("threadId").takeIf(String::isNotBlank)
                val savedTurn = if (errorKind == "turn.error")
                    preferences.savedDeliveryForReceipt(requestId, errorThread) else null
                val activeTurn = savedTurn != null && preferences.pendingTurnRequestId == requestId
                val deferredOwner = deferredFailure && savedTurn == null &&
                    requestId == preferences.lastAcceptedTurnRequestId && preferences.pendingTurnRequestId == null
                val staleTurnError = errorKind == "turn.error" && savedTurn == null && !deferredOwner
                val submitted = if (errorKind == "turn.error" && !staleTurnError)
                    preferences.submittedTurns.firstOrNull { it.requestId == requestId } else null
                val presentTurnError = submitted != null && (activeTurn || deferredOwner) && shouldPresentTurnReceipt(
                    preferences.selectedThreadId, submitted.threadId,
                    errorThread, deferredFailure,
                    preferences.transcript, submittedDrafts[requestId], preferences.revisionBase)
                val queueProgress = if (errorKind == "turn.error") browserQueueProgress(payload, savedTurn, submitted) else null
                if (queueProgress != null && savedTurn != null) {
                    val applied = preferences.applySavedTurnReceipt(requestId, queueProgress.threadId,
                        queueProgress.phase, definitive = false, observedAtMillis = envelopeSentAt)
                    if (applied != null) {
                        if (activeTurn && preferences.pendingTranscriptionRequestId == null && preferences.pendingApprovalRequestId == null)
                            preferences.pending = false
                        if (activeTurn && activeTurnConfirmations.contains(requestId)) queuedTurnProgress[requestId] = queueProgress.threadId
                        if (presentTurnError) preferences.lastSendNotice = if (queueProgress.phase == SubmissionPhase.SENDING)
                            "Sending on desktop; waiting for confirmation." else "Queued on desktop; waiting to start."
                        checkedTurnReceipts[requestId]?.complete(CheckedTurnOutcome.Queued(queueProgress.threadId))
                    }
                    // Queue presence is not an accepted delivery. Keep the exact
                    // outbox ciphertext and never create an error alert for it.
                    return
                }
                if (deferredFailure && !staleTurnError) {
                    payload.optString("draftText").takeIf { it.isNotBlank() && it.length <= 12_000 }?.let { draft ->
                        if (presentTurnError && preferences.transcript == null)
                            preferences.transcript = Transcript(requestId, draft, payload.optString("threadId").takeIf(String::isNotBlank))
                    }
                    if (deferredOwner) preferences.lastAcceptedTurnRequestId = null
                }
                if (!staleTurnError && (errorKind != "turn.error" || activeTurn) &&
                    preferences.pendingTranscriptionRequestId == null && preferences.pendingApprovalRequestId == null)
                    preferences.pending = false
                if (errorKind == "transcription.error") {
                    preferences.revisionBase?.let { preferences.transcript = it }
                    preferences.revisionBase = null
                }
                if (errorKind == "turn.error" && !staleTurnError) {
                    val uncertain = payload.optBoolean("deliveryUncertain")
                    if (savedTurn != null) {
                        preferences.applySavedTurnReceipt(requestId, errorThread,
                            if (uncertain) SubmissionPhase.UNCERTAIN else SubmissionPhase.FAILED,
                            definitive = !uncertain, observedAtMillis = envelopeSentAt)
                        if (uncertain) releaseUnconfirmedDraft(requestId)
                        if (!uncertain) {
                            submittedDrafts.remove(requestId)
                        }
                        checkedTurnReceipts[requestId]?.complete(if (uncertain) CheckedTurnOutcome.Uncertain else
                            CheckedTurnOutcome.Failed(payload.optString("message", "The message was not sent.")))
                    } else if (deferredOwner) {
                        preferences.updateSubmittedTurn(requestId) { it.progress(SubmissionPhase.FAILED) }
                    }
                    if (activeTurn) activeTurnFailures[requestId] = payload.optString("message", "The request failed")
                }
                if (errorKind == "approval.error" && requestId == preferences.pendingApprovalRequestId) {
                    preferences.pendingApprovalRequestId = null
                }
                val selectedSession = preferences.sessions.firstOrNull { it.id == preferences.selectedThreadId }
                    ?: preferences.sessions.firstOrNull()
                val alert = PayloadCodec.decodeRequestError(
                    json = payload,
                    envelopeMessageId = envelopeMessageId,
                    envelopeSentAt = envelopeSentAt,
                    fallbackThreadId = selectedSession?.id,
                    fallbackTitle = selectedSession?.title,
                )
                // An unconfirmed message is shown in its chat ("Not confirmed · Check"); it is not a general error to keep on Home.
                val shownInChat = errorKind == "turn.error" && payload.optBoolean("deliveryUncertain") && submitted != null
                if (!staleTurnError && !shownInChat && (errorKind != "turn.error" || presentTurnError)) {
                    val message = alert?.detail ?: payload.optString("message", "The request could not be completed")
                    // A failed send belongs to its chat: it clears itself once that chat answers again.
                    if (errorKind == "turn.error") preferences.setChatError(message, errorThread ?: submitted?.threadId, envelopeSentAt)
                    else preferences.lastError = message
                }
                if (alert != null && !staleTurnError && !shownInChat && (errorKind != "turn.error" || presentTurnError)) {
                    preferences.latestAlert = alert
                    val firstDelivery = preferences.markEventHandled(alert.eventId)
                    presentAlert(context, pairing.binding, alert, firstDelivery, shouldPostAlertNotification(notify, alert.occurredAtMillis, notifyAfterMillis))
                }
            }
            "turn.accepted" -> {
                val requestId = payload.optString("requestId")
                val acceptedThreadId = payload.optString("threadId").takeIf(String::isNotBlank) ?: return
                if (preferences.savedDeliveryForReceipt(requestId, acceptedThreadId) != null) {
                    if (payload.optString("state") == "running") WatchDeliveryMetrics.observe(context, DeliveryObservation.HOST, requestId)
                    val wasActive = preferences.pendingTurnRequestId == requestId
                    val submitted = preferences.submittedTurns.firstOrNull { it.requestId == requestId }
                    val sourceDraft = submittedDrafts.remove(requestId)
                    val showInForeground = wasActive && submitted != null && shouldPresentTurnReceipt(
                        preferences.selectedThreadId, submitted.threadId, acceptedThreadId, false,
                        preferences.transcript, sourceDraft, preferences.revisionBase)
                    preferences.applySavedTurnReceipt(requestId, acceptedThreadId,
                        if (payload.optString("state") == "waiting") SubmissionPhase.QUEUED else SubmissionPhase.ACCEPTED,
                        definitive = true, observedAtMillis = envelopeSentAt)
                    checkedTurnReceipts[requestId]?.complete(CheckedTurnOutcome.Accepted(acceptedThreadId))
                    if (wasActive) {
                        preferences.lastAcceptedThreadId = acceptedThreadId
                        preferences.lastAcceptedTurnRequestId = requestId
                    }
                    if (showInForeground) {
                        preferences.selectedThreadId = acceptedThreadId
                        preferences.lastSendNotice = payload.optString("message").takeIf(String::isNotBlank)
                        if (sourceDraft != null && preferences.transcript == sourceDraft) preferences.transcript = null
                        preferences.lastError = null
                    }
                    if (wasActive && preferences.pendingTranscriptionRequestId == null && preferences.pendingApprovalRequestId == null)
                        preferences.pending = false
                }
            }
            "turn.started" -> {
                val requestId = payload.optString("requestId")
                val startedThreadId = payload.optString("threadId").takeIf(String::isNotBlank)
                val submitted = preferences.submittedTurns.firstOrNull { it.requestId == requestId }
                val savedOwner = preferences.savedTurnDeliveries().firstOrNull { it.requestId == requestId }?.threadId
                if (!acceptsStartedTurn(submitted?.threadId, savedOwner, startedThreadId, submitted != null)) return
                if (payload.optString("deliveryState") == "running" || payload.optBoolean("selectionApplied")) {
                    WatchDeliveryMetrics.observe(context, DeliveryObservation.HOST, requestId)
                }
                preferences.updateSubmittedTurn(requestId) {
                    it.progress(submissionPhaseFromWire(payload.optString("deliveryState")) ?: if (payload.optBoolean("selectionApplied")) SubmissionPhase.RUNNING else it.phase,
                        startedThreadId, payload.optString("nativeTurnId").takeIf { value -> value.isNotBlank() && value != "null" },
                        observedAtMillis = envelopeSentAt)
                }
                if (shouldPresentStartedTurn(requestId, preferences.lastAcceptedTurnRequestId,
                        startedThreadId!!, preferences.selectedThreadId, preferences.pendingTurnRequestId,
                        preferences.transcript, preferences.revisionBase, preferences.lastError)) {
                    preferences.lastSendNotice = payload.optString("message").takeIf(String::isNotBlank)
                }
            }
            "approval.resolved", "approval.uncertain" -> {
                if (payload.optString("requestId") == preferences.pendingApprovalRequestId &&
                    payload.optString("approvalId") == preferences.pendingApprovalId &&
                    payload.optString("threadId") == preferences.pendingApprovalThreadId) {
                    val resolved = payload.optString("kind") == "approval.resolved"
                    preferences.pendingApprovalRequestId = null
                    preferences.pending = false
                    preferences.lastError = if (resolved) null else PERMISSION_DECISION_UNCONFIRMED
                    val approvalId = payload.optString("approvalId")
                    // A T3 card already shows its own "Allowed"/"Declined" state, so it needs no extra note.
                    preferences.lastSendNotice = if (resolved && !isT3ApprovalToken(approvalId)) "Codex resolved the permission request. Final decision and command result are not confirmed here." else null
                    preferences.chatSnapshot?.let { snapshot ->
                        preferences.chatSnapshot = snapshot.copy(
                            messages = snapshot.messages.map { message ->
                                if (message.approvalId == approvalId) {
                                    message.copy(canControl = false, resolved = resolved, lastOfferedControls = null)
                                } else {
                                    message
                                }
                            },
                            revision = null,
                        )
                    }
                }
            }
            "feedback.accepted" -> {
                val requestId = payload.optString("requestId")
                if (requestId.isNotBlank() && requestId == preferences.pendingFeedbackRequestId) {
                    val itemId = payload.optString("itemId")
                    val rating = when (payload.optString("rating")) {
                        "liked" -> FeedbackRating.LIKED
                        "disliked" -> FeedbackRating.DISLIKED
                        else -> null
                    }
                    if (itemId.isNotBlank() && rating != null) {
                        feedbackConfirmations.accept(requestId, payload.optString("threadId"), itemId, rating) {
                            val updated = LinkedHashMap(preferences.chatFeedback)
                            updated.remove(itemId)
                            updated[itemId] = rating
                            preferences.chatFeedback = updated
                            preferences.pendingFeedbackRequestId = null
                            if (preferences.lastError == FeedbackConfirmation.FEEDBACK_UNCONFIRMED_MESSAGE ||
                                preferences.lastError == FeedbackConfirmation.FEEDBACK_NETWORK_UNCONFIRMED_MESSAGE) {
                                preferences.lastError = null
                            }
                        }
                    }
                }
            }
            "feedback.error" -> {
                val requestId = payload.optString("requestId")
                if (requestId.isNotBlank() && requestId == preferences.pendingFeedbackRequestId) {
                    val message = payload.optString("message").takeIf(String::isNotBlank) ?: "Codex rejected the feedback"
                    feedbackConfirmations.reject(requestId, payload.optString("threadId"), message) {
                        preferences.pendingFeedbackRequestId = null
                        preferences.lastError = message
                    }
                }
            }
        }
    }

    private fun broadcastStateChanged() {
        context.sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(context.packageName))
    }

    companion object {
        private val activeTurnConfirmations = TurnConfirmationCoordinator()
        private val activeStatusChecks = TurnConfirmationCoordinator()
        private val checkedTurnReceipts = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<CheckedTurnOutcome>>()
        private val activeTurnFailures = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val queuedTurnProgress = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val backgroundTurnChecksInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val backgroundTurnCheckScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val submittedDrafts = java.util.concurrent.ConcurrentHashMap<String, Transcript>()
        private const val NOTIFY_TRACE_SEND_TIMEOUT_MS = 4_000L
        private const val RELAY_FAILURES_SEND_TIMEOUT_MS = 4_000L
        private val relayFailureReportInFlight = AtomicBoolean(false)
        private val pushDiagnosticsReportInFlight = AtomicBoolean(false)
        const val ACTION_STATE_CHANGED = "io.github.sirbughunter.agenticwear.STATE_CHANGED"
        private const val MAX_RECORDING_BYTES = 1_300_000
        private val recordingRetry = RecordingRetryCache()
        private val retryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var retryExpiryJob: kotlinx.coroutines.Job? = null
        private val sessionListRefresher = SessionListRefresher()
        private val TURN_REPLY_DELAYS_MS = longArrayOf(150, 250, 400, 600, 900, 1_200, 1_600, 2_000, 2_500, 3_000, 2_500)
        private val chatReads = ChatReadCoordinator()
        private val feedbackConfirmations = FeedbackConfirmation()
        private val APPROVAL_REPLY_DELAYS_MS = longArrayOf(150, 250, 400, 700, 1_000, 1_500, 2_000, 3_000)
        private val inboxDelivery = InboxDelivery()
        private val registrationUpdates = FcmRegistrationUpdates(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        internal val pushInboxCoverage = PushInboxCoverage()
        private val inboxDiagnosticsInFlight = AtomicBoolean(false)
        private val inboxDiagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val inboxAcknowledgements = InboxAcknowledgements(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        private val recentInboxMessages = RecentInboxMessages()
        private val pendingNotifyTraces = PendingNotifyTraces()
    }
}

/** A delivery check found no new evidence: the message stays "Not confirmed" in its chat. Not an error to show. */
class DeliveryStillUnconfirmed : IllegalStateException("Delivery remains unconfirmed. Your original message is preserved; no copy was sent.")

private sealed interface CheckedTurnOutcome {
    data class Accepted(val threadId: String) : CheckedTurnOutcome
    data class Queued(val threadId: String) : CheckedTurnOutcome
    data class Failed(val message: String) : CheckedTurnOutcome
    data object Uncertain : CheckedTurnOutcome
}

internal data class BrowserQueueProgress(val threadId: String, val phase: SubmissionPhase)

/** Only the exact unresolved request and chat can report a live desktop queue. */
internal fun browserQueueProgress(payload: JSONObject, delivery: SavedTurnDelivery?, submitted: SubmittedTurn?): BrowserQueueProgress? {
    val threadId = payload.optString("threadId").takeIf(String::isNotBlank) ?: return null
    val requestId = payload.optString("requestId").takeIf(String::isNotBlank) ?: return null
    if (!payload.optBoolean("deliveryUncertain") || payload.optBoolean("deferred") ||
        delivery?.requestId != requestId || delivery.threadId != threadId ||
        submitted?.requestId != requestId || submitted.threadId != threadId) return null
    val phase = when (payload.optString("browserQueueState")) {
        "sending" -> SubmissionPhase.SENDING
        "queued" -> SubmissionPhase.QUEUED
        else -> return null
    }
    return BrowserQueueProgress(threadId, phase)
}

private data class InboxRefreshResult(
    val handled: Int,
    val receivedSessionSnapshot: Boolean,
    /** True once `relay.fetchInbox` returned; false when there was no pairing to fetch for. */
    val fetchSucceeded: Boolean,
)

/** Command-approval outcome text. It belongs to the approval card, never to a permission-level change. */
internal const val PERMISSION_DECISION_UNCONFIRMED = "Permission decision unconfirmed. Check this chat in Codex on your Mac before trying again."

/** A permission-level change starts a fresh action: it must not inherit an approval card's unconfirmed notice. */
internal fun errorAfterPermissionChange(lastError: String?): String? =
    if (lastError == PERMISSION_DECISION_UNCONFIRMED) null else lastError

internal const val MAX_PUSHED_ENVELOPE_CHARS = 3_000
internal const val PUSHED_ENVELOPE_MAX_SKEW_MS = 10 * 60 * 1_000L

internal const val PUSH_OUTCOME_PROCESSED = "processed"
internal const val PUSH_OUTCOME_TOO_LONG = "too_long"
internal const val PUSH_OUTCOME_BAD_JSON = "bad_json"
internal const val PUSH_OUTCOME_BAD_STRUCTURE = "bad_structure"
internal const val PUSH_OUTCOME_TOO_OLD_OR_FUTURE = "too_old_or_future"
internal const val PUSH_OUTCOME_NO_PAIRING = "no_pairing"
internal const val PUSH_OUTCOME_ALREADY_HANDLED = "already_handled"
internal const val PUSH_OUTCOME_DECRYPT_FAILED = "decrypt_failed"
internal const val PUSH_OUTCOME_TIMEOUT = "timeout"
internal const val PUSH_OUTCOME_ERROR = "error"
internal const val PUSH_OUTCOME_NO_ENVELOPE = "no_envelope"

/** The specific reason a pushed envelope fails the cheap checks (null when acceptable). Checked in this order. */
internal fun pushedEnvelopeRejection(
    length: Int,
    sender: String?,
    recipient: String?,
    messageId: String?,
    sentAt: Long,
    now: Long,
): String? = when {
    length > MAX_PUSHED_ENVELOPE_CHARS -> PUSH_OUTCOME_TOO_LONG
    sender != "bridge" || recipient != "watch" || messageId.isNullOrBlank() -> PUSH_OUTCOME_BAD_STRUCTURE
    kotlin.math.abs(now - sentAt) > PUSHED_ENVELOPE_MAX_SKEW_MS -> PUSH_OUTCOME_TOO_OLD_OR_FUTURE
    else -> null
}

/** Cheap structural checks on an envelope carried in a push, before any decryption is attempted. */
internal fun pushedEnvelopeAcceptable(
    length: Int,
    sender: String?,
    recipient: String?,
    messageId: String?,
    sentAt: Long,
    now: Long,
): Boolean = pushedEnvelopeRejection(length, sender, recipient, messageId, sentAt, now) == null

internal fun transcriptionReplyDelaysMs(modelWork: Boolean = false): LongArray =
    // Foreground voice only: avoid adding up to two seconds of scheduled
    // idle time after the Mac has finished. Requests remain sequential.
    // Model work (a polish or an edit, possibly after a cold load) keeps checking every half second up to about 35 s.
    LongArray(if (modelWork) 91 else 41) { index -> when { index == 0 -> 150L; index == 1 -> 200L; index < 41 -> 250L; else -> 500L } }

internal fun shouldAcceptTranscriptionResult(
    pendingRequestId: String?,
    incomingRequestId: String,
): Boolean = pendingRequestId != null && incomingRequestId == pendingRequestId

internal fun shouldAcceptChatSnapshot(
    selectedThreadId: String?,
    pendingRequestId: String?,
    currentGeneratedAtMillis: Long?,
    incomingThreadId: String,
    incomingRequestId: String?,
    incomingGeneratedAtMillis: Long,
): Boolean {
    if (selectedThreadId != null && incomingThreadId != selectedThreadId) return false
    if (selectedThreadId == null && (pendingRequestId == null || incomingRequestId != pendingRequestId)) return false
    if (currentGeneratedAtMillis != null && incomingGeneratedAtMillis < currentGeneratedAtMillis) return false
    return incomingRequestId == null || pendingRequestId == null || incomingRequestId == pendingRequestId
}

internal fun shouldAcceptChatError(
    selectedThreadId: String?,
    pendingRequestId: String?,
    incomingThreadId: String,
    incomingRequestId: String,
): Boolean = selectedThreadId != null &&
    incomingThreadId == selectedThreadId &&
    pendingRequestId != null &&
    incomingRequestId == pendingRequestId

internal fun shouldAcceptTurnError(
    pendingRequestId: String?,
    incomingRequestId: String,
): Boolean = pendingRequestId != null && incomingRequestId == pendingRequestId

/** An authenticated started event may only advance a known request in its own chat. */
internal fun acceptsStartedTurn(submittedThreadId: String?, savedThreadId: String?,
    incomingThreadId: String?, hasSubmission: Boolean): Boolean = hasSubmission &&
    !incomingThreadId.isNullOrBlank() &&
    (submittedThreadId == null || submittedThreadId == incomingThreadId) &&
    (savedThreadId == null || savedThreadId == incomingThreadId)

/** Late progress cannot overwrite a different chat's error, notice or editable review. */
internal fun shouldPresentStartedTurn(requestId: String, lastAcceptedRequestId: String?,
    incomingThreadId: String, selectedThreadId: String?, pendingRequestId: String?,
    draft: Transcript?, revisionBase: Transcript?, foregroundError: String?): Boolean =
    requestId == lastAcceptedRequestId && pendingRequestId == null &&
        incomingThreadId == selectedThreadId && draft == null && revisionBase == null && foregroundError == null

/** Receipt identity clears the outbox; foreground ownership stays with the user's latest chat/review. */
internal fun shouldPresentTurnReceipt(
    selectedThreadId: String?, submittedThreadId: String?, resultThreadId: String?, deferred: Boolean,
    currentDraft: Transcript?, submittedDraft: Transcript?, revisionBase: Transcript?,
): Boolean {
    if (revisionBase != null || currentDraft != null && currentDraft != submittedDraft) return false
    // A new-session send starts without a thread ID. Once accepted, its later
    // deferred error is scoped to the newly created thread instead.
    val expectedThreadId = if (deferred && submittedThreadId == null) resultThreadId else submittedThreadId
    return selectedThreadId == expectedThreadId
}

internal data class PendingTurnDelivery(val requestId: String, val envelope: String, val fingerprint: String)

/** The archive remains unchanged; a confirmed review has its own stable send identity. */
data class SavedDraftSendIdentity(val archiveId: String?, val reviewId: String, val originalRequestId: String? = null) {
    init {
        require(reviewId.isNotBlank())
        require((archiveId != null) != (originalRequestId != null))
        require(archiveId == null || archiveId.isNotBlank())
        require(originalRequestId == null || originalRequestId.isNotBlank())
    }
}

internal fun turnDeliveryFingerprint(payload: String, saved: SavedDraftSendIdentity?): String {
    // Keep the exact legacy fingerprint for all ordinary turns and question answers.
    val input = if (saved == null) payload else {
        // Picker document/revision and slider position can change on refresh
        // without changing the requested model or named effort. They must not
        // turn an uncertain retry of the same review into another dispatch.
        val semantic = JSONObject(payload)
        semantic.optJSONObject("cloudSelection")?.let { choice ->
            choice.remove("capability")
            choice.optJSONObject("effort")?.remove("index")
        }
        // A local review gets one copy identity, independent of which older
        // uncertain request is still visible. Retapping cannot mint another copy.
        if (saved.archiveId != null)
            JSONObject().put("payload", semantic).put("archiveId", saved.archiveId).put("reviewId", saved.reviewId).toString()
        else JSONObject().put("payload", semantic).put("localReview", true).put("reviewId", saved.reviewId).toString()
    }
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Original encrypted commands are dispatched once; subsequent Send taps only check their receipt. */
internal suspend fun <T> dispatchPreparedTurn(
    reused: Boolean,
    sendInitial: suspend () -> T,
    checkExisting: suspend () -> T,
): T = if (reused) checkExisting() else sendInitial()

internal fun prepareTurnDelivery(
    existingId: String?,
    existingEnvelope: String?,
    existingFingerprint: String?,
    fingerprint: String,
    createEnvelope: (String) -> String,
    persist: (PendingTurnDelivery) -> Unit,
): PendingTurnDelivery {
    if (existingId != null) {
        check(existingEnvelope != null && existingFingerprint == fingerprint) {
            "An earlier prompt is still awaiting confirmation. This edited prompt has not been sent. Refresh the earlier chat before sending a different prompt."
        }
        return PendingTurnDelivery(existingId, existingEnvelope, fingerprint)
    }
    val id = UUID.randomUUID().toString()
    return PendingTurnDelivery(id, createEnvelope(id), fingerprint).also(persist)
}

/** Unrelated chat/catalog errors must not end a still-pending dictation. */
internal fun shouldFinishTranscriptionWait(requestId: String, pendingRequestId: String?, readyRequestId: String?): Boolean =
    readyRequestId == requestId || pendingRequestId != requestId

/** A newer uncorrelated stream snapshot may replace the matching reply in the same inbox batch. */
internal fun isAcknowledgedChatRead(requestId: String, snapshotRequestId: String?, acknowledgedRequestId: String?): Boolean =
    snapshotRequestId == requestId || acknowledgedRequestId == requestId

internal fun isReadyChatRead(requestId: String, threadId: String, snapshot: ChatSnapshot?, acknowledgedRequestId: String?): Boolean =
    snapshot != null && snapshot.threadId == threadId && snapshot.hasReadyHistory &&
        isAcknowledgedChatRead(requestId, snapshot.requestId, acknowledgedRequestId)

private fun presentAlert(context: Context, binding: String, alert: AgentAlert, firstDelivery: Boolean, shouldNotify: Boolean): Boolean {
    val call = io.github.sirbughunter.agenticwear.live.LiveVoiceService.state.value
    val suppressedByLiveCall = io.github.sirbughunter.agenticwear.notification.suppressCompletionDuringDotCall(
        alert.kind, alert.threadId, call.taskId, call.phase)
    val presentation = alertPresentation(
        firstDelivery, shouldNotify && !suppressedByLiveCall, AppForeground.isForeground, alert.kind,
        isInteractive = context.getSystemService(PowerManager::class.java)?.isInteractive == true,
    )
    if (presentation.postsNotification()) AgentNotifier.post(context, binding, alert)
    val sound = alertSound(presentation, alert.kind)
        .takeIf { io.github.sirbughunter.agenticwear.notification.isCurrentArrival(alert.occurredAtMillis, System.currentTimeMillis()) }
    when (sound) {
        AppSound.ERROR -> MessagePop.playErrorOnce(context, AppPreferences(context).popSoundEnabled, alert.eventId, alert.detail)
        AppSound.POP -> MessagePop.playArrival(context, AppPreferences(context).popSoundEnabled, alert.threadId)
        AppSound.SEND, null -> Unit
    }
    return suppressedByLiveCall
}
