package io.github.sirbughunter.agenticwear.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.ui.defaultWatchCapturePrivacyMask
import io.github.sirbughunter.agenticwear.model.AgentAlert
import io.github.sirbughunter.agenticwear.model.AgentSession
import io.github.sirbughunter.agenticwear.model.ApprovalMode
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.FeedbackRating
import io.github.sirbughunter.agenticwear.model.ModelOption
import io.github.sirbughunter.agenticwear.model.T3Catalog
import io.github.sirbughunter.agenticwear.model.T3Choice
import io.github.sirbughunter.agenticwear.model.ReasoningEffortPolicy
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.ParkedLocalDraft
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.boundedSubmittedTurns
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

class AppPreferences internal constructor(private val prefs: SharedPreferences, private val publicTrack: Boolean = BuildConfig.PUBLIC_TRACK) {
    constructor(context: Context) : this(context.getSharedPreferences("agentic_wear_state", Context.MODE_PRIVATE))

    private val playbackGainPreference = PlaybackGainPreference(
        read = {
            if (!prefs.contains("live_playback_gain")) null
            else try { prefs.getFloat("live_playback_gain", 0f) }
            catch (_: ClassCastException) { 0f }
        },
        write = { gain -> prefs.edit { putFloat("live_playback_gain", gain) } },
    )

    /** App-local remote playback gain, retained across calls and process restarts. */
    var livePlaybackGain: Float
        get() = playbackGainPreference.value
        set(value) { playbackGainPreference.value = value }

    var liveVoiceColour: String
        get() = prefs.getString("live_voice_colour", "Teal") ?: "Teal"
        set(value) = prefs.edit { putString("live_voice_colour", value) }

    /** The app-wide text size label ("Smaller", "Small", "Default", "Large"); unknown values read as the default. */
    var textSize: String
        get() = prefs.getString("text_size", "Default") ?: "Default"
        set(value) = prefs.edit { putString("text_size", value) }

    /** The Chats view the user last picked (All, Priority, Past, ...). Null until they choose one; the list then opens in it. */
    var sessionsView: String?
        get() = prefs.getString("sessions_view", null)
        set(value) = prefs.edit { putString("sessions_view", value) }

    /** App theme label (see AwThemeId); Graphite, the original look, until the user picks another. */
    var appTheme: String
        get() = prefs.getString("app_theme", "Graphite") ?: "Graphite"
        set(value) = prefs.edit { putString("app_theme", value) }

    /** Pure black background (AMOLED); on by default so the original look is unchanged. */
    var amoledBlack: Boolean
        get() = prefs.getBoolean("amoled_black", true)
        set(value) = prefs.edit { putBoolean("amoled_black", value) }

    /** Light version of the chosen theme; off by default. */
    var lightMode: Boolean
        get() = prefs.getBoolean("light_mode", false)
        set(value) = prefs.edit { putBoolean("light_mode", value) }

    /** The orb takes the theme's colour instead of [liveVoiceColour]; off by default. */
    var orbMatchesTheme: Boolean
        get() = prefs.getBoolean("orb_matches_theme", false)
        set(value) = prefs.edit { putBoolean("orb_matches_theme", value) }

    var dotAvatar: String
        get() = prefs.getString("dot_avatar", "Felipe") ?: "Felipe"
        set(value) = prefs.edit { putString("dot_avatar", value) }

    /** "Avatar" (default) or "Orb": what a Dot live call shows. */
    var dotCallVisual: String
        get() = prefs.getString("dot_call_visual", "Avatar") ?: "Avatar"
        set(value) = prefs.edit { putString("dot_call_visual", value) }

    var relayUrl: String
        get() = synchronized(relayEndpointMigration) {
            val stored = prefs.getString(KEY_RELAY_URL, null).orEmpty()
            // New installations use the configured endpoint, without applying a legacy mapping.
            if (stored.isEmpty()) BuildConfig.DEFAULT_RELAY_URL
            else relayEndpointMigration.read(stored) { target ->
                prefs.edit().putString(KEY_RELAY_URL, target).commit()
            }
        }
        set(value) = synchronized(relayEndpointMigration) {
            prefs.edit { putString(KEY_RELAY_URL, RelayUrlPolicy.normalize(value)) }
            relayEndpointMigration.reset()
        }

    var selectedThreadId: String?
        get() = prefs.getString(KEY_SELECTED_THREAD, null)
        set(value) = prefs.edit { putString(KEY_SELECTED_THREAD, value) }

    var cloudSelectionChoice: io.github.sirbughunter.agenticwear.model.CloudSelectionRequest?
        get() = prefs.getString("cloud_selection_request_v1", null)?.let { raw ->
            runCatching { CloudPickerCodec.storedRequest(JSONObject(raw)) }.getOrNull()
        }
        set(value) = prefs.edit {
            if (value == null) remove("cloud_selection_request_v1")
            else putString("cloud_selection_request_v1", CloudPickerCodec.requestJson(value, forStorage = true).toString())
        }

    var submitDraftAsNewSession: Boolean
        get() = synchronized(localDraftLock) { prefs.getBoolean(KEY_SUBMIT_DRAFT_AS_NEW_SESSION, false) }
        set(value) = synchronized(localDraftLock) { prefs.edit { putBoolean(KEY_SUBMIT_DRAFT_AS_NEW_SESSION, value) } }

    var transcriptionEngine: TranscriptionEngine
        get() = storedTranscriptionEngine(prefs.getString(KEY_ENGINE, null))
        set(value) = prefs.edit { putString(KEY_ENGINE, value.name) }

    var approvalMode: ApprovalMode
        get() = enumValue(prefs.getString(KEY_APPROVAL_MODE, null), ApprovalMode.ALERT_ONLY)
        set(value) = prefs.edit { putString(KEY_APPROVAL_MODE, value.name) }

    var collapseUpdates: Boolean
        get() = prefs.getBoolean(KEY_COLLAPSE_UPDATES, true)
        set(value) = prefs.edit { putBoolean(KEY_COLLAPSE_UPDATES, value) }

    var popSoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_POP_SOUND, DEFAULT_POP_SOUND_ENABLED)
        set(value) = prefs.edit { putBoolean(KEY_POP_SOUND, value) }

    /** On by default: a new Fluid Speech Pro dictation is cleaned up and structured by the Mac's edit model. */
    var polishDictation: Boolean
        get() = prefs.getBoolean("polish_dictation", true)
        set(value) = prefs.edit { putBoolean("polish_dictation", value) }

    /** The paired Mac bridge accepts `polish` on transcription requests (advertised in its session snapshot). */
    var draftPolishSupported: Boolean
        get() = prefs.getBoolean("draft_polish_supported", false)
        set(value) = prefs.edit { putBoolean("draft_polish_supported", value) }

    /** The paired Mac bridge proactively pushes the following read-aloud packet (advertised in its session snapshot). */
    var readAloudPushSupported: Boolean
        get() = prefs.getBoolean("read_aloud_push_supported", false)
        set(value) = prefs.edit { putBoolean("read_aloud_push_supported", value) }

    /** The paired Mac bridge keeps dictation records for private-build screen captures (advertised in its session snapshot). */
    var dictationTraceSupported: Boolean
        get() = prefs.getBoolean("dictation_trace_supported", false)
        set(value) = prefs.edit { putBoolean("dictation_trace_supported", value) }

    /** T3 chats: also read each update the agent finishes during a turn, not only its final reply. Off by default. */
    var readTurnUpdates: Boolean
        get() = prefs.getBoolean("read_turn_updates", false)
        set(value) = prefs.edit { putBoolean("read_turn_updates", value) }

    /** How many captures one message may carry through the paired Mac (advertised in its session snapshot); else one. */
    var captureAttachmentLimit: Int
        get() = prefs.getInt("capture_attachment_limit", 1).coerceIn(1, 15)
        set(value) = prefs.edit { putInt("capture_attachment_limit", value.coerceIn(1, 15)) }

    var dictationConsentSupported: Boolean
        get() = prefs.getBoolean("dictation_consent_supported", false)
        set(value) = prefs.edit { putBoolean("dictation_consent_supported", value) }

    /** Off by default: speech nobody asked for must be a choice. */
    var readRepliesAloud: Boolean
        get() = prefs.getBoolean("read_replies_aloud", false)
        set(value) = prefs.edit { putBoolean("read_replies_aloud", value) }

    private fun captureKey(key: String) = key + if (publicTrack) "_public" else "_private"

    /** Older versions saved explicit choices under the unscoped key. A missing key always uses the running build's default. */
    private fun captureSetting(key: String, default: Boolean): Boolean {
        val scoped = captureKey(key)
        return if (prefs.contains(scoped)) prefs.getBoolean(scoped, default) else prefs.getBoolean(key, default)
    }

    /** Floating screen capture button; defaults ON in private builds and OFF in public builds. */
    var watchCaptureEnabled: Boolean
        get() = captureSetting("watch_capture_enabled", !publicTrack)
        set(value) = prefs.edit { putBoolean(captureKey("watch_capture_enabled"), value) }

    /** Masks personal chat, command and draft text in captures; ON by default in public builds/track, OFF in private builds. */
    var watchCapturePrivacyMask: Boolean
        get() = captureSetting("watch_capture_privacy_mask", defaultWatchCapturePrivacyMask(publicTrack))
        set(value) = prefs.edit { putBoolean(captureKey("watch_capture_privacy_mask"), value) }

    var watchCaptureDotAngleDeg: Float
        get() = (try { prefs.getFloat("watch_capture_dot_angle", 18f) } catch (_: ClassCastException) { 18f })
            .let { if (it.isFinite()) it else 18f }
        set(value) = prefs.edit { putFloat("watch_capture_dot_angle", if (value.isFinite()) value else 18f) }

    var watchCaptureDefaultThreadId: String?
        get() = prefs.getString("watch_capture_default_thread_id", null)?.takeIf(String::isNotBlank)
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove("watch_capture_default_thread_id")
            else putString("watch_capture_default_thread_id", value)
        }

    var watchCaptureDefaultThreadTitle: String?
        get() = prefs.getString("watch_capture_default_thread_title", null)?.takeIf(String::isNotBlank)
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove("watch_capture_default_thread_title")
            else putString("watch_capture_default_thread_title", value)
        }

    var showReadAloudVolumeButtons: Boolean
        get() = prefs.getBoolean("show_read_aloud_volume_buttons", false)
        set(value) = prefs.edit { putBoolean("show_read_aloud_volume_buttons", value) }

    val hasFineReadAloudVolume: Boolean get() = prefs.contains("read_aloud_fine_volume")

    var readAloudVolume: Float
        get() {
            val fine = hasFineReadAloudVolume
            val key = if (fine) "read_aloud_fine_volume" else "read_aloud_volume"
            val value = try { prefs.getFloat(key, 1f) } catch (_: ClassCastException) { 1f }
            return if (value.isFinite()) value.coerceIn(if (fine) 0f else 0.5f, 2f) else 1f
        }
        set(value) = prefs.edit { putFloat("read_aloud_fine_volume", if (value.isFinite()) value.coerceIn(0f, 2f) else 1f) }

    var readAloudSpeed: Float
        get() = io.github.sirbughunter.agenticwear.ui.normalizeReadAloudSpeed(
            if (!prefs.contains("read_aloud_speed")) 1f else try { prefs.getFloat("read_aloud_speed", 1f) } catch (_: ClassCastException) { 1f }
        )
        set(value) = prefs.edit { putFloat("read_aloud_speed", io.github.sirbughunter.agenticwear.ui.normalizeReadAloudSpeed(value)) }

    /** Null means use the model selected by Codex on the bridge. */
    var selectedModel: String?
        get() = prefs.getString(KEY_MODEL, null)?.takeIf(::isSafeModel)
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MODEL) else putString(KEY_MODEL, value.takeIf(::isSafeModel))
        }

    var speedChoices: Map<String, Boolean>
        get() = runCatching { val j = org.json.JSONObject(prefs.getString("speed_choices", "{}").orEmpty()); j.keys().asSequence().filter { j.opt(it) is Boolean }.associateWith { j.getBoolean(it) } }.getOrDefault(emptyMap())
        set(value) = prefs.edit { putString("speed_choices", org.json.JSONObject(value).toString()) }

    var fastModeSupported: Boolean
        get() = prefs.getBoolean("fast_mode_supported", false)
        set(value) = prefs.edit { putBoolean("fast_mode_supported", value) }
    var fastModeEligible: Boolean
        get() = prefs.getBoolean("fast_mode_eligible", false)
        set(value) = prefs.edit { putBoolean("fast_mode_eligible", value) }

    var reasoningEffort: String
        get() = ReasoningEffortPolicy.normalize(prefs.getString(KEY_REASONING_EFFORT, null))
        set(value) = prefs.edit { putString(KEY_REASONING_EFFORT, ReasoningEffortPolicy.normalize(value)) }

    /** True when the connected bridge advertises that it can keep a chat's own model and effort (a null effort on turn.submit). */
    var chatSettingsInherit: Boolean
        get() = prefs.getBoolean("chat_settings_inherit", false)
        set(value) = prefs.edit { putBoolean("chat_settings_inherit", value) }

    var sessions: List<AgentSession>
        get() = sessionInventory.read(prefs.getString(KEY_SESSIONS, "[]").orEmpty())
        set(value) {
            val serialized = PayloadCodec.sessionsToJson(value)
            if (prefs.getString(KEY_SESSIONS, "[]") == serialized) return
            // Prepare the canonical persisted form on the snapshot writer, before preference listeners run.
            sessionInventory.read(serialized)
            prefs.edit { putString(KEY_SESSIONS, serialized) }
        }

    var sessionsRevision: String?
        get() = prefs.getString(KEY_SESSIONS_REVISION, null)
        set(value) {
            if (prefs.getString(KEY_SESSIONS_REVISION, null) == value) return
            prefs.edit {
                if (value == null) remove(KEY_SESSIONS_REVISION) else putString(KEY_SESSIONS_REVISION, value)
            }
        }

    /** Watch receipt time of an authenticated list snapshot, never a refresh attempt. */
    var sessionsGeneratedAtMillis: Long
        get() = prefs.getLong("sessions_generated_at", 0L)
        set(value) = prefs.edit { putLong("sessions_generated_at", value) }

    var sessionsUpdatedAtMillis: Long
        get() = prefs.getLong("sessions_updated_at", 0L)
        set(value) = prefs.edit { putLong("sessions_updated_at", value) }

    var localInventoryComplete: Boolean?
        get() = if (prefs.contains("local_inventory_complete")) prefs.getBoolean("local_inventory_complete", false) else null
        set(value) = prefs.edit {
            if (value == null) remove("local_inventory_complete") else putBoolean("local_inventory_complete", value)
        }

    var models: List<ModelOption>
        get() = PayloadCodec.modelsFromJson(prefs.getString(KEY_MODELS, "[]").orEmpty())
        set(value) = prefs.edit { putString(KEY_MODELS, PayloadCodec.modelsToJson(value)) }

    /** Models a new T3 Code chat can start on, from the last full chat-list snapshot; null when T3 is not reported. */
    var t3Catalog: T3Catalog?
        get() = prefs.getString(KEY_T3_CATALOG, null)?.let(PayloadCodec::t3CatalogFromJson)
        set(value) = prefs.edit { if (value == null) remove(KEY_T3_CATALOG) else putString(KEY_T3_CATALOG, PayloadCodec.t3CatalogJson(value)) }

    /** Why the bridge could not read T3 Code chats; null while T3 reads fine or is not installed. */
    var t3Problem: String?
        get() = prefs.getString(KEY_T3_PROBLEM, null)
        set(value) = prefs.edit { if (value == null) remove(KEY_T3_PROBLEM) else putString(KEY_T3_PROBLEM, value) }

    /** The T3 model chosen for the draft that starts a new T3 chat; cleared when the draft ends. */
    var t3NewChat: T3Choice?
        get() = prefs.getString(KEY_T3_NEW_CHAT, null)?.let(PayloadCodec::t3ChoiceFromJson)
        set(value) = prefs.edit { if (value == null) remove(KEY_T3_NEW_CHAT) else putString(KEY_T3_NEW_CHAT, PayloadCodec.t3ChoiceToJson(value)) }

    /** The T3 project the last new chat started in; preselected for the next one. */
    var lastT3ProjectId: String?
        get() = prefs.getString(KEY_T3_LAST_PROJECT, null)
        set(value) = prefs.edit { if (value == null) remove(KEY_T3_LAST_PROJECT) else putString(KEY_T3_LAST_PROJECT, value) }

    /**
     * A project, model and effort picked on the New chat screens, held until the dictation it belongs to produces a
     * draft; it then becomes [t3NewChat] and is cleared here, so it never carries over to a later chat.
     */
    var plannedT3NewChat: T3Choice?
        get() = prefs.getString(KEY_T3_PLANNED_CHAT, null)?.let(PayloadCodec::t3ChoiceFromJson)
        set(value) = prefs.edit { if (value == null) remove(KEY_T3_PLANNED_CHAT) else putString(KEY_T3_PLANNED_CHAT, PayloadCodec.t3ChoiceToJson(value)) }

    var latestAlert: AgentAlert?
        get() = alertHistory().lastOrNull() ?: prefs.getString(KEY_ALERT, null)?.let(PayloadCodec::alertFromJson)
        set(value) = synchronized(alertHistoryLock) {
            if (value == null) {
                prefs.edit { remove(KEY_ALERTS).remove(KEY_ALERT) }
            } else {
                val alerts = (alertHistory().filterNot { it.eventId == value.eventId } + value).takeLast(20)
                prefs.edit {
                    putString(KEY_ALERTS, PayloadCodec.alertsToJson(alerts))
                    remove(KEY_ALERT)
                }
            }
        }

    /** A foreground service can fail while no Activity is open. Commit its one local error
     * before teardown; remote alerts still use the usual notification/delivery path. */
    fun recordLocalActivityAlert(alert: AgentAlert): Boolean = synchronized(alertHistoryLock) {
        val existing = alertHistory()
        if (existing.any { it.eventId == alert.eventId }) return@synchronized true
        prefs.edit()
            .putString(KEY_ALERTS, PayloadCodec.alertsToJson((existing + alert).takeLast(20)))
            .remove(KEY_ALERT)
            .commit()
    }

    /** Per-chat "last opened on the watch" times, bounded; drives the Priority unread-reply rule. */
    fun chatLastOpened(): Map<String, Long> = decodeLastOpened(prefs.getString(KEY_CHAT_LAST_OPENED, null))

    fun chatActivity(): ChatActivitySnapshot = ChatActivitySnapshot(chatLastOpened(), chatInteractions())

    /** Local visits must repaint retained list rows without a relay response or another navigation. */
    fun observeChatActivity(): Flow<ChatActivitySnapshot> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_CHAT_LAST_OPENED || key == KEY_CHAT_INTERACTIONS) {
                trySend(chatActivity())
            }
        }
        // Register first, then read: a write during subscription must not be missed.
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(chatActivity())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.buffer(Channel.CONFLATED).distinctUntilChanged()

    fun markChatOpened(threadId: String, nowMillis: Long = System.currentTimeMillis()) = synchronized(lastOpenedLock) {
        prefs.edit { putString(KEY_CHAT_LAST_OPENED, encodeLastOpened(withChatOpened(chatLastOpened(), threadId, nowMillis))) }
        recordChatInteraction(chatOpenedInteraction(threadId, nowMillis), nowMillis)
    }

    fun chatInteractions(nowMillis: Long = System.currentTimeMillis()): List<ChatInteraction> =
        runCatching { decodeChatInteractions(prefs.getString(KEY_CHAT_INTERACTIONS, null), nowMillis) }.getOrDefault(emptyList())

    /** Best effort ranking metadata must never fail a send, open, or voice connection. */
    fun recordChatInteraction(item: ChatInteraction, nowMillis: Long = System.currentTimeMillis()) {
        runCatching {
            synchronized(chatInteractionsLock) {
                val previous = chatInteractions(nowMillis)
                val updated = withChatInteraction(previous, item, nowMillis)
                if (updated != previous) prefs.edit { putString(KEY_CHAT_INTERACTIONS, encodeChatInteractions(updated)) }
            }
        }
    }

    fun alert(eventId: String): AgentAlert? = alertHistory().firstOrNull { it.eventId == eventId }

    var transcript: Transcript?
        get() = synchronized(localDraftLock) { prefs.getString(KEY_TRANSCRIPT, null)?.let(::decodeTranscript) }
        set(value) = synchronized(localDraftLock) { prefs.edit {
            putString(KEY_TRANSCRIPT, value?.let(::encodeTranscript))
        } }

    var revisionBase: Transcript?
        get() = synchronized(localDraftLock) { prefs.getString(KEY_REVISION_BASE, null)?.let(::decodeTranscript) }
        set(value) = synchronized(localDraftLock) { prefs.edit { putString(KEY_REVISION_BASE, value?.let(::encodeTranscript)) } }

    /** Private, local drafts parked by an explicit switch. Never contains delivery claims. */
    fun parkedLocalDrafts(): List<ParkedLocalDraft> = synchronized(localDraftLock) { readParkedLocalDrafts() }

    private fun readParkedLocalDrafts(): List<ParkedLocalDraft> {
        val items = JSONArray(prefs.getString(KEY_PARKED_LOCAL_DRAFTS, "[]") ?: "[]")
        check(items.length() <= 16) { "Too many saved Watch drafts." }
        val result = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val draft = decodeTranscript(item.getString("transcript")) ?: error("A saved Watch draft cannot be read.")
            ParkedLocalDraft(draft, item.getBoolean("newSession"), item.optString("selectedThreadId").takeIf { it.isNotBlank() })
        }
        check(result.map { it.transcript.requestId }.distinct().size == result.size) { "Saved Watch draft IDs are not unique." }
        return result
    }

    /** Atomically park the foreground draft and open exactly one other draft. */
    fun switchLocalDraft(expected: Transcript?, next: ParkedLocalDraft, consumeParked: Boolean) = synchronized(localDraftLock) {
        check(transcript == expected && !pending && revisionBase == null) { "The current draft changed or is busy." }
        val parked = readParkedLocalDrafts().toMutableList()
        if (consumeParked) {
            val index = parked.indexOfFirst { it == next }
            check(index >= 0) { "The saved Watch draft changed." }
            parked.removeAt(index)
        } else check(parked.none { it.transcript.requestId == next.transcript.requestId }) { "Draft ID already exists." }
        if (expected != null && expected != next.transcript) {
            check(parked.none { it.transcript.requestId == expected.requestId }) { "Current draft ID already exists." }
            val kept = ParkedLocalDraft(expected, submitDraftAsNewSession, selectedThreadId)
            parked.removeAll { it.isSameMessageAs(kept) }
            parked.add(kept)
        }
        check(parked.size <= 16) { "Too many saved Watch drafts." }
        val encoded = JSONArray().apply { parked.forEach { draft ->
            put(JSONObject().put("transcript", encodeTranscript(draft.transcript)).put("newSession", draft.submitAsNewSession)
                .put("selectedThreadId", draft.selectedThreadId))
        } }.toString()
        val edit = prefs.edit().putString(KEY_PARKED_LOCAL_DRAFTS, encoded)
            .putString(KEY_TRANSCRIPT, encodeTranscript(next.transcript))
            .putBoolean(KEY_SUBMIT_DRAFT_AS_NEW_SESSION, next.submitAsNewSession)
            .putString(KEY_SELECTED_THREAD, next.selectedThreadId)
        // A reviewed Watch draft keeps its exact pre-edit version until the
        // user chooses Keep. This survives process recreation and lets No
        // restore the original without affecting other parked drafts.
        if (consumeParked) edit.putString(KEY_REVIEW_BASELINE, JSONObject()
            .put("transcript", encodeTranscript(next.transcript))
            .put("newSession", next.submitAsNewSession).put("selectedThreadId", next.selectedThreadId).toString())
        else edit.remove(KEY_REVIEW_BASELINE)
        check(edit.commit()) {
            "Could not save both drafts."
        }
    }

    /** Leave the review without losing edits; reopening never sends. */
    fun parkCurrentLocalDraft(expected: Transcript) = synchronized(localDraftLock) {
        check(transcript == expected && !pending && revisionBase == null) { "The current draft changed or is busy." }
        val parked = readParkedLocalDrafts().toMutableList()
        check(parked.none { it.transcript.requestId == expected.requestId }) { "Cannot add this Watch draft." }
        val kept = ParkedLocalDraft(expected, submitDraftAsNewSession, selectedThreadId)
        parked.removeAll { it.isSameMessageAs(kept) }
        check(parked.size < 16) { "Cannot add this Watch draft." }
        parked.add(kept)
        val encoded = JSONArray().apply { parked.forEach { draft ->
            put(JSONObject().put("transcript", encodeTranscript(draft.transcript)).put("newSession", draft.submitAsNewSession)
                .put("selectedThreadId", draft.selectedThreadId))
        } }.toString()
        check(prefs.edit().putString(KEY_PARKED_LOCAL_DRAFTS, encoded).remove(KEY_TRANSCRIPT).remove(KEY_REVIEW_BASELINE)
            .putBoolean(KEY_SUBMIT_DRAFT_AS_NEW_SESSION, false).commit()) { "Could not save the review draft." }
    }

    private fun reviewBaseline(requestId: String): ParkedLocalDraft? {
        val encoded = prefs.getString(KEY_REVIEW_BASELINE, null) ?: return null
        val item = JSONObject(encoded)
        val saved = decodeTranscript(item.getString("transcript")) ?: error("The original saved draft cannot be read.")
        if (saved.requestId != requestId) return null
        return ParkedLocalDraft(saved, item.getBoolean("newSession"), item.optString("selectedThreadId").takeIf { it.isNotBlank() })
    }

    fun hasReviewBaseline(requestId: String): Boolean = synchronized(localDraftLock) { reviewBaseline(requestId) != null }

    /** Locally dismissed browser drafts retain their original delivery records. */
    fun dismissedBrowserDrafts(): Set<Pair<String, String>> = synchronized(localDraftLock) { readDismissedBrowserDrafts() }

    private fun readDismissedBrowserDrafts(): Set<Pair<String, String>> {
        val rows = JSONArray(prefs.getString(KEY_DISMISSED_BROWSER_DRAFTS, "[]") ?: "[]")
        check(rows.length() <= 512) { "Too many dismissed browser drafts." }
        val entries = (0 until rows.length()).map { index ->
            val item = rows.getJSONObject(index)
            val thread = item.getString("threadId"); val draft = item.getString("draftId")
            check(thread.isNotBlank() && draft.isNotBlank()) { "A dismissed draft identity is invalid." }
            thread to draft
        }
        check(entries.distinct().size == entries.size) { "Dismissed draft identities are not unique." }
        return entries.toSet()
    }

    /** Explicitly remove this review from Saved drafts; keep delivery records unchanged. */
    fun discardSavedReview(expected: Transcript, archiveStillAvailable: Boolean, dismissLinkedArchive: Boolean = true) = synchronized(localDraftLock) {
        check(transcript == expected && !pending && revisionBase == null) { "The current draft changed or is busy." }
        val baseline = reviewBaseline(expected.requestId)
        check(baseline != null || (expected.savedBrowserDraftId != null && (archiveStillAvailable || !dismissLinkedArchive))) {
            "The original saved draft is unavailable. Your review is kept."
        }
        if (baseline != null) {
            check(baseline.transcript.savedBrowserDraftId == expected.savedBrowserDraftId &&
                (!dismissLinkedArchive || baseline.transcript.threadId == expected.threadId)) { "The original draft identity changed." }
        }
        check(readParkedLocalDrafts().none { it.transcript.requestId == expected.requestId }) { "The saved draft identity changed." }
        val dismissed = expected.savedBrowserDraftId?.takeIf { dismissLinkedArchive }?.let { archiveId ->
            val threadId = (baseline?.transcript?.threadId ?: expected.threadId)?.takeIf { it.isNotBlank() }
                ?: error("The saved draft has no chat.")
            readDismissedBrowserDrafts().plus(threadId to archiveId).also { check(it.size <= 512) { "Too many dismissed browser drafts." } }
        }
        val edit = prefs.edit().remove(KEY_TRANSCRIPT).remove(KEY_REVIEW_BASELINE)
            .putBoolean(KEY_SUBMIT_DRAFT_AS_NEW_SESSION, false)
        if (dismissed != null) edit.putString(KEY_DISMISSED_BROWSER_DRAFTS, JSONArray().apply {
            dismissed.sortedWith(compareBy({ it.first }, { it.second })).forEach { (thread, draft) ->
                put(JSONObject().put("threadId", thread).put("draftId", draft))
            }
        }.toString())
        check(edit.commit()) { "Could not remove this saved draft." }
    }

    fun clearParkedLocalDrafts() = synchronized(localDraftLock) { prefs.edit { remove(KEY_PARKED_LOCAL_DRAFTS) } }

    var chatSnapshot: ChatSnapshot?
        get() = prefs.getString(KEY_CHAT_SNAPSHOT, null)?.let(chatHistory::read)
        set(value) = saveChatSnapshot(value, prepareForForeground = false)

    internal fun saveChatSnapshot(value: ChatSnapshot?, prepareForForeground: Boolean) {
        val serialized = value?.let(PayloadCodec::chatSnapshotToJson)
        if (prefs.getString(KEY_CHAT_SNAPSHOT, null) == serialized) {
            if (serialized != null && prepareForForeground) chatHistory.read(serialized)
            return
        }
        if (serialized == null) chatHistory.clear()
        else if (prepareForForeground) chatHistory.read(serialized)
        prefs.edit { putString(KEY_CHAT_SNAPSHOT, serialized) }
    }

    // Same private on-device storage as drafts/history; never logged or sent as telemetry.
    val submittedTurns: List<SubmittedTurn>
        get() = synchronized(submissionLock) { runCatching {
            val data = JSONArray(prefs.getString("submitted_turns", "[]"))
            (0 until data.length()).mapNotNull { index ->
                val item = data.getJSONObject(index)
                val id = item.optString("requestId").takeIf(::isSafeModel) ?: return@mapNotNull null
                val text = item.optString("text").takeIf { it.isNotBlank() && it.length <= 12_000 } ?: return@mapNotNull null
                SubmittedTurn(id, item.optString("threadId").takeIf(::isSafeModel), text,
                    item.optLong("createdAt"), runCatching { SubmissionPhase.valueOf(item.getString("phase")) }.getOrDefault(SubmissionPhase.UNCERTAIN),
                    item.optString("nativeTurnId").takeIf(::isSafeModel), item.optString("nativeMessageId").takeIf(::isSafeModel),
                    item.optLong("statusObservedAt"))
            }.let { boundedSubmittedTurns(it, System.currentTimeMillis(), savedTurnRequestIds()) }
        }.getOrDefault(emptyList()) }

    fun changeSubmittedTurns(change: (List<SubmittedTurn>) -> List<SubmittedTurn>) = synchronized(submissionLock) {
        val previous = submittedTurns
        val updated = boundedSubmittedTurns(change(previous), System.currentTimeMillis(), savedTurnRequestIds())
        if (updated == previous) return@synchronized
        val data = JSONArray()
        updated.forEach { item ->
            data.put(JSONObject().put("requestId", item.requestId).put("threadId", item.threadId)
                .put("text", item.text).put("createdAt", item.createdAtMillis).put("phase", item.phase.name)
                .put("nativeTurnId", item.nativeTurnId).put("nativeMessageId", item.nativeMessageId)
                .put("statusObservedAt", item.statusObservedAtMillis))
        }
        check(prefs.edit().putString("submitted_turns", data.toString()).commit()) { "Could not preserve the submitted message safely." }
        updated.mapNotNull(::confirmedChatInteraction).forEach { recordChatInteraction(it) }
    }

    /** Local only: removes the echo and abandons its pending delivery so "Check status" cannot return. Sends nothing. */
    fun dismissSubmittedTurn(requestId: String) {
        synchronized(pendingDeliveryLock) {
            val parked = JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}")
            parked.keys().asSequence().toList().filter { parked.getJSONObject(it).getString("id") == requestId }.forEach(parked::remove)
            check(prefs.edit().putString("parked_turn_deliveries", parked.toString()).commit()) { "Could not dismiss the saved delivery." }
        }
        val pendingId = pendingTurnRequestId
        val result = io.github.sirbughunter.agenticwear.model.dismissStuckSend(submittedTurns, pendingId, requestId)
        if (result.clearPendingDelivery) {
            pendingTurnRequestId = null // also drops the stored envelope and fingerprint
            pending = false
            lastError = null
            lastAcceptedTurnRequestId = null
        }
        changeSubmittedTurns { io.github.sirbughunter.agenticwear.model.dismissSubmittedTurn(it, requestId) }
    }

    fun updateSubmittedTurn(requestId: String, change: (SubmittedTurn) -> SubmittedTurn) =
        changeSubmittedTurns { items -> items.map { if (it.requestId == requestId) change(it) else it } }

    var chatFeedback: Map<String, FeedbackRating>
        get() = runCatching {
            val data = JSONArray(prefs.getString(KEY_CHAT_FEEDBACK, "[]").orEmpty())
            buildMap {
                for (index in 0 until minOf(data.length(), MAX_CHAT_FEEDBACK)) {
                    val item = data.optJSONObject(index) ?: continue
                    val itemId = item.optString("itemId").takeIf(::isSafeModel) ?: continue
                    val rating = runCatching { FeedbackRating.valueOf(item.optString("rating")) }.getOrNull()
                        ?: continue
                    put(itemId, rating)
                }
            }
        }.getOrDefault(emptyMap())
        set(value) = prefs.edit {
            val data = JSONArray()
            value.entries.toList().takeLast(MAX_CHAT_FEEDBACK).forEach { (itemId, rating) ->
                if (isSafeModel(itemId)) {
                    data.put(JSONObject().put("itemId", itemId).put("rating", rating.name))
                }
            }
            putString(KEY_CHAT_FEEDBACK, data.toString())
        }

    // Already encrypted for the paired bridge; no prompt plaintext is stored.
    var pendingTurnEnvelope: String?
        get() = prefs.getString("pending_turn_envelope", null)
        set(value) = prefs.edit(commit = true) { putString("pending_turn_envelope", value) }

    var pendingTurnFingerprint: String?
        get() = prefs.getString("pending_turn_fingerprint", null)
        private set(value) = prefs.edit { putString("pending_turn_fingerprint", value) }

    /** Includes parked ciphertext and an orphaned active envelope even after its echo was pruned. */
    internal fun savedTurnDeliveries(): List<SavedTurnDelivery> = synchronized(pendingDeliveryLock) {
        val submissions = submittedTurns
        val saved = runCatching { JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        val parked = saved.keys().asSequence().mapNotNull { key ->
            runCatching {
                val item = saved.getJSONObject(key)
                val id = item.getString("id")
                val owner = if (item.has("threadId")) item.optString("threadId").takeIf { !item.isNull("threadId") && it.isNotBlank() }
                    else key.takeUnless { it == "new-chat" || it == id }
                SavedTurnDelivery(id, owner, item.getString("envelope").takeUnless { item.isNull("envelope") } ?: return@runCatching null,
                    item.takeUnless { it.isNull("fingerprint") }?.optString("fingerprint")?.takeIf(String::isNotBlank),
                    item.optLong("createdAt"))
            }.getOrNull()
        }.toList()
        val activeId = pendingTurnRequestId
        val envelope = pendingTurnEnvelope
        val active = if (activeId == null || envelope == null || parked.any { it.requestId == activeId }) null
            else SavedTurnDelivery(activeId,
                prefs.getString("pending_turn_thread", null)
                    ?: submissions.firstOrNull { it.requestId == activeId }?.threadId,
                envelope, pendingTurnFingerprint,
                submissions.firstOrNull { it.requestId == activeId }?.createdAtMillis ?: 0L)
        parked + listOfNotNull(active)
    }

    /** This lookup avoids acquiring the delivery lock from inside the submission lock. */
    private fun savedTurnRequestIds(): Set<String> {
        val activeId = pendingTurnRequestId
        val parked = runCatching { JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        return parked.keys().asSequence().mapNotNull { key ->
            runCatching { parked.getJSONObject(key).getString("id") }.getOrNull()
        }.toSet() + listOfNotNull(activeId)
    }

    /** One small round across open/refresh, with durable per-ID and global 15-second spacing. */
    internal fun claimSavedTurnChecks(threadId: String, isActive: (String) -> Boolean,
        nowMillis: Long = System.currentTimeMillis(), limit: Int = 3,
        requestedId: String? = null): List<SavedTurnDelivery> = synchronized(pendingDeliveryLock) {
        val recentRound = prefs.getLong("turn_check_round_at", 0L)
        // A visible exact-ID check observes its own spacing, not an unrelated
        // chat's background round. Per-ID spacing below still applies.
        if (requestedId == null && nowMillis >= recentRound && nowMillis - recentRound < 15_000L)
            return@synchronized emptyList()
        val stored = runCatching { JSONObject(prefs.getString("turn_checked_at", "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        val all = savedTurnDeliveries()
        val available = all.filter { (requestedId == null || it.requestId == requestedId) &&
            // Receipts live in the sending page; a long-settled send cannot change on its own.
            (requestedId != null || nowMillis - it.createdAtMillis < AUTOMATIC_RECEIPT_CHECK_MAX_AGE_MILLIS) &&
            (it.threadId == null || it.threadId == threadId) && !isActive(it.requestId) &&
            (nowMillis < stored.optLong(it.requestId) || nowMillis - stored.optLong(it.requestId) >= 15_000L) }
            // Check never-seen IDs first, then the least recently checked, so a small
            // round cannot repeatedly starve the fourth through sixteenth delivery.
            .sortedWith(compareBy<SavedTurnDelivery> { stored.optLong(it.requestId) }
                .thenBy { it.createdAtMillis }).take(limit)
        if (available.isEmpty()) return@synchronized emptyList()
        val updated = JSONObject()
        all.forEach { if (stored.has(it.requestId)) updated.put(it.requestId, stored.optLong(it.requestId)) }
        available.forEach { updated.put(it.requestId, nowMillis) }
        check(prefs.edit().putString("turn_checked_at", updated.toString())
            .putLong("turn_check_round_at", nowMillis).commit()) { "Could not save delivery check spacing." }
        available
    }

    internal fun savedDeliveryForReceipt(requestId: String, threadId: String?): SavedTurnDelivery? =
        savedTurnDeliveries().firstOrNull { it.requestId == requestId &&
            (it.threadId == null || it.threadId == threadId) }

    /** Authenticated receipt applies to its saved owner; uncertain retains every recoverable byte. */
    internal fun applySavedTurnReceipt(requestId: String, threadId: String?, phase: SubmissionPhase,
        definitive: Boolean, observedAtMillis: Long = 0L): SavedTurnReceipt? = synchronized(pendingDeliveryLock) {
        val delivery = savedDeliveryForReceipt(requestId, threadId) ?: return@synchronized null
        val active = pendingTurnRequestId == requestId
        if (definitive && phase == SubmissionPhase.ACCEPTED) {
            consumeConfirmedReview(requestId, threadId)
            dropDeliveredCopies(requestId, threadId)
        }
        updateSubmittedTurn(requestId) { item ->
            val accepted = phase == SubmissionPhase.ACCEPTED || phase == SubmissionPhase.QUEUED
            val progressed = item.progress(phase, if (accepted) threadId else item.threadId,
                observedAtMillis = observedAtMillis)
            // A fresh authoritative receipt overrides a previously pessimistic local error.
            if (accepted && progressed.phase == SubmissionPhase.FAILED) progressed.copy(phase = phase) else progressed
        }
        // Older installations may have lost the plaintext metadata before this
        // outbox pin existed. A rejection is not permission to erase its last
        // recoverable copy. Parking still leaves a different reply independent.
        val reviewableFailure = submittedTurns.any { it.requestId == requestId && it.text.isNotBlank() }
        if (definitive && (phase != SubmissionPhase.FAILED || reviewableFailure)) {
            if (phase == SubmissionPhase.FAILED) forgetSentReview(requestId)
            resolveSavedTurnDelivery(requestId, threadId)
        }
        SavedTurnReceipt(delivery, active)
    }

    /** Removes only this authenticated original ID, never a later foreground send. */
    internal fun resolveSavedTurnDelivery(requestId: String, threadId: String?): Boolean? = synchronized(pendingDeliveryLock) {
        if (savedDeliveryForReceipt(requestId, threadId) == null) return@synchronized null
        val active = pendingTurnRequestId == requestId
        val parked = JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}")
        parked.keys().asSequence().toList().filter {
            runCatching { parked.getJSONObject(it).getString("id") == requestId }.getOrDefault(false)
        }.forEach(parked::remove)
        val editor = prefs.edit().putString("parked_turn_deliveries", parked.toString())
        if (active) editor.remove(KEY_PENDING_TURN_REQUEST).remove("pending_turn_envelope")
            .remove("pending_turn_fingerprint").remove("pending_turn_thread")
        check(editor.commit()) { "Could not save delivery confirmation." }
        active
    }

    /** Preserve unresolved requests individually; another prompt never retries or discards them. */
    internal fun selectPendingTurnDelivery(threadId: String?, isActive: (String) -> Boolean): Boolean =
        selectPendingTurnDelivery(threadId, isActive, null)

    internal fun selectPendingTurnDelivery(threadId: String?, isActive: (String) -> Boolean,
        requestedFingerprint: String?): Boolean = synchronized(pendingDeliveryLock) {
        val submissions = submittedTurns
        val currentId = pendingTurnRequestId
        val currentThread = prefs.getString("pending_turn_thread", null)
            ?: currentId?.let { id -> submissions.firstOrNull { it.requestId == id }?.threadId }
        if (currentId != null && currentThread == threadId &&
            pendingTurnEnvelope != null && (requestedFingerprint == null || pendingTurnFingerprint == requestedFingerprint)) return@synchronized true
        if (currentId != null && isActive(currentId)) return@synchronized false
        val saved = JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}")
        val parked = JSONObject()
        // Migrate the earlier one-entry-per-chat layout without changing any ciphertext or request ID.
        for (key in saved.keys()) {
            val item = JSONObject(saved.getJSONObject(key).toString())
            val id = item.getString("id")
            if (!item.has("threadId")) item.put("threadId", if (key == "new-chat") JSONObject.NULL else key)
            parked.put(id, item)
        }
        if (currentId != null) {
            val submission = submissions.firstOrNull { it.requestId == currentId }
            val envelope = pendingTurnEnvelope
            val fingerprint = pendingTurnFingerprint
            check(!parked.has(currentId)) { "This delivery is already parked. Check its status first." }
            parked.put(currentId, JSONObject().put("id", currentId).put("threadId", currentThread ?: JSONObject.NULL)
                .put("createdAt", submission?.createdAtMillis ?: 0L)
                .put("envelope", envelope ?: JSONObject.NULL).put("fingerprint", fingerprint ?: JSONObject.NULL))
        }
        val restored = parked.keys().asSequence().map(parked::getJSONObject)
            .filter { it.has("envelope") && !it.isNull("envelope") &&
                (if (it.isNull("threadId")) null else it.getString("threadId")) == threadId &&
                (requestedFingerprint == null || !it.isNull("fingerprint") && it.getString("fingerprint") == requestedFingerprint) }
            .maxByOrNull { it.optLong("createdAt") }
        if (restored != null) parked.remove(restored.getString("id"))
        check(parked.length() < 16) { "There are 16 unconfirmed messages. Check or dismiss one before sending another; all messages are preserved." }
        check(prefs.edit()
            .putString("parked_turn_deliveries", parked.toString())
            .putString(KEY_PENDING_TURN_REQUEST, restored?.getString("id"))
            .putString("pending_turn_envelope", restored?.getString("envelope"))
            .putString("pending_turn_fingerprint", restored?.takeIf { !it.isNull("fingerprint") }?.optString("fingerprint")?.takeIf(String::isNotBlank))
            .putString("pending_turn_thread", restored?.takeIf { !it.isNull("threadId") }?.optString("threadId")?.takeIf(String::isNotBlank))
            .commit()) { "Could not preserve pending deliveries safely. Nothing was sent." }
        true
    }

    /** Canonical request/message identity confirms receipt; text similarity alone never does. */
    internal fun reconcileTurnDelivery(snapshot: ChatSnapshot): String? = synchronized(pendingDeliveryLock) {
        val saved = savedTurnDeliveries().associateBy { it.requestId }
        val confirmed = submittedTurns.filter { item ->
            saved[item.requestId]?.let { it.threadId == null || it.threadId == snapshot.threadId } == true &&
                item.threadId == snapshot.threadId && snapshot.messages.any(item::matches)
        }
        changeSubmittedTurns { items -> items.map { item ->
            if (saved[item.requestId]?.threadId?.let { it != snapshot.threadId } == true) item
            else item.reconcile(snapshot)
        } }
        if (confirmed.isEmpty()) return@synchronized null
        val ids = confirmed.map { it.requestId }.toSet()
        ids.forEach { consumeConfirmedReview(it, snapshot.threadId); dropDeliveredCopies(it, snapshot.threadId) }
        val parked = JSONObject(prefs.getString("parked_turn_deliveries", "{}") ?: "{}")
        parked.keys().asSequence().toList().filter { key ->
            val item = parked.getJSONObject(key)
            item.getString("id") in ids && saved[item.getString("id")]?.let {
                it.threadId == null || it.threadId == snapshot.threadId
            } == true
        }.forEach(parked::remove)
        val active = pendingTurnRequestId?.takeIf { it in ids }
        val editor = prefs.edit().putString("parked_turn_deliveries", parked.toString())
        if (active != null) editor.remove(KEY_PENDING_TURN_REQUEST).remove("pending_turn_envelope").remove("pending_turn_fingerprint").remove("pending_turn_thread")
            .putString(KEY_LAST_ACCEPTED_TURN_REQUEST, active).putString(KEY_LAST_ACCEPTED_THREAD, snapshot.threadId)
        check(editor.commit()) { "Could not save delivery confirmation." }
        active
    }

    internal fun clearSavedTurnDeliveries() = synchronized(pendingDeliveryLock) {
        pendingTurnRequestId = null
        check(prefs.edit().remove("parked_turn_deliveries").remove("sent_review_links").commit()) { "Could not clear saved deliveries." }
    }

    /** Persist the exact reviewed draft identity beside its new encrypted delivery claim. */
    internal fun savePendingTurnDelivery(delivery: PendingTurnDelivery, review: Transcript? = null) = synchronized(localDraftLock) {
        val links = JSONObject(prefs.getString("sent_review_links", "{}") ?: "{}")
        if (review != null) {
            check(transcript == review) { "The reviewed draft changed. Nothing was sent." }
            check(links.length() < 128 || links.has(delivery.requestId)) { "Too many saved review receipts. Nothing was sent." }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(encodeTranscript(review).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            links.put(delivery.requestId, JSONObject().put("reviewId", review.requestId)
                .put("threadId", review.threadId ?: JSONObject.NULL)
                .put("archiveId", review.savedBrowserDraftId ?: JSONObject.NULL).put("digest", digest))
        }
        check(prefs.edit()
            .putString(KEY_PENDING_TURN_REQUEST, delivery.requestId)
            .putString("pending_turn_envelope", delivery.envelope)
            .putString("pending_turn_fingerprint", delivery.fingerprint)
            .putString("pending_turn_thread", submittedTurns.firstOrNull { it.requestId == delivery.requestId }?.threadId)
            .putString("sent_review_links", links.toString())
            .commit()) { "Could not save the prompt safely. Nothing was sent." }
    }

    private fun forgetSentReview(requestId: String) = synchronized(localDraftLock) {
        val links = JSONObject(prefs.getString("sent_review_links", "{}") ?: "{}")
        if (links.has(requestId)) {
            links.remove(requestId)
            check(prefs.edit().putString("sent_review_links", links.toString()).commit()) { "Could not update the saved draft." }
        }
    }

    /** Hide only the exact review whose new delivery was definitively accepted; keep original receipts and archives. */
    /**
     * The message is in its chat now, so a draft saved on this watch with exactly its text, for that chat, is a leftover
     * (for example the copy kept while it was unconfirmed). Drafts for other chats, other text or a new chat stay.
     */
    internal fun dropDeliveredCopies(requestId: String, acceptedThreadId: String?) = synchronized(localDraftLock) {
        val text = submittedTurns.firstOrNull { it.requestId == requestId }?.text?.trim()?.takeIf { it.isNotEmpty() } ?: return@synchronized
        val threadId = acceptedThreadId ?: return@synchronized
        val parked = readParkedLocalDrafts()
        val kept = parked.filterNot { !it.submitAsNewSession && it.transcript.savedBrowserDraftId == null &&
            (it.selectedThreadId == null || it.selectedThreadId == threadId) && it.transcript.threadId == threadId &&
            it.transcript.text.trim() == text }
        if (kept.size == parked.size) return@synchronized
        val encoded = JSONArray().apply { kept.forEach { draft ->
            put(JSONObject().put("transcript", encodeTranscript(draft.transcript)).put("newSession", draft.submitAsNewSession)
                .put("selectedThreadId", draft.selectedThreadId))
        } }.toString()
        check(prefs.edit().putString(KEY_PARKED_LOCAL_DRAFTS, encoded).commit()) { "Could not remove the delivered draft copy." }
    }

    internal fun consumeConfirmedReview(requestId: String, acceptedThreadId: String?) = synchronized(localDraftLock) {
        val links = JSONObject(prefs.getString("sent_review_links", "{}") ?: "{}")
        val link = links.optJSONObject(requestId) ?: return@synchronized
        val reviewId = link.optString("reviewId"); val threadId = link.optString("threadId").takeIf { !link.isNull("threadId") && it.isNotBlank() }
        val archiveId = link.optString("archiveId").takeIf { !link.isNull("archiveId") && it.isNotBlank() }
        val wanted = link.optString("digest")
        if (reviewId.isBlank() || wanted.isBlank() || (threadId != null && threadId != acceptedThreadId)) return@synchronized
        fun matches(draft: Transcript): Boolean {
            if (draft.requestId != reviewId || draft.threadId != threadId || draft.savedBrowserDraftId != archiveId) return false
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(encodeTranscript(draft).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return digest == wanted
        }
        val current = transcript
        val currentMatched = current != null && matches(current)
        val parked = readParkedLocalDrafts()
        val matching = parked.filter { matches(it.transcript) }
        check(matching.size <= 1 && !(currentMatched && matching.isNotEmpty())) { "The sent draft identity is ambiguous." }
        val matched = currentMatched || matching.isNotEmpty()
        val editor = prefs.edit()
        if (currentMatched) {
            editor.remove(KEY_TRANSCRIPT)
            if (reviewBaseline(reviewId) != null) editor.remove(KEY_REVIEW_BASELINE)
        }
        if (matching.isNotEmpty()) {
            val remaining = parked.filterNot { matches(it.transcript) }
            val encoded = JSONArray().apply { remaining.forEach { item ->
                put(JSONObject().put("transcript", encodeTranscript(item.transcript)).put("newSession", item.submitAsNewSession)
                    .put("selectedThreadId", item.selectedThreadId))
            } }
            editor.putString(KEY_PARKED_LOCAL_DRAFTS, encoded.toString())
        }
        if (matched && archiveId != null && threadId != null) {
            val dismissed = readDismissedBrowserDrafts().plus(threadId to archiveId)
            check(dismissed.size <= 512) { "Too many dismissed browser drafts." }
            editor.putString(KEY_DISMISSED_BROWSER_DRAFTS, JSONArray().apply {
                dismissed.sortedWith(compareBy({ it.first }, { it.second })).forEach { (thread, draft) ->
                    put(JSONObject().put("threadId", thread).put("draftId", draft))
                }
            }.toString())
        }
        links.remove(requestId)
        check(editor.putString("sent_review_links", links.toString()).commit()) { "Could not update the sent draft." }
    }

    internal fun setPendingTurnOwner(requestId: String, threadId: String?) = synchronized(pendingDeliveryLock) {
        if (pendingTurnRequestId == requestId) {
            check(prefs.edit().putString("pending_turn_thread", threadId).commit()) { "Could not save the delivery owner." }
        }
    }

    var pendingTurnRequestId: String?
        get() = prefs.getString(KEY_PENDING_TURN_REQUEST, null)
        set(value) = prefs.edit(commit = true) {
            putString(KEY_PENDING_TURN_REQUEST, value)
            if (value == null) {
                remove("pending_turn_envelope")
                remove("pending_turn_fingerprint")
                remove("pending_turn_thread")
            }
        }

    var pendingTranscriptionRequestId: String?
        get() = prefs.getString(KEY_PENDING_TRANSCRIPTION_REQUEST, null)
        set(value) = prefs.edit { putString(KEY_PENDING_TRANSCRIPTION_REQUEST, value) }

    fun markTranscriptionCancelled(requestId: String) {
        if (!isSafeModel(requestId)) return
        synchronized(cancelledTranscriptionLock) {
            val updated = appendBoundedRequestId(cancelledTranscriptionRequestIds(), requestId)
            prefs.edit(commit = true) {
                putString(KEY_CANCELLED_TRANSCRIPTION_REQUESTS, JSONArray(updated).toString())
            }
        }
    }

    fun isTranscriptionCancelled(requestId: String): Boolean = synchronized(cancelledTranscriptionLock) {
        requestId in cancelledTranscriptionRequestIds()
    }

    fun consumeCancelledTranscription(requestId: String): Boolean = synchronized(cancelledTranscriptionLock) {
        val current = cancelledTranscriptionRequestIds()
        if (requestId !in current) return@synchronized false
        prefs.edit(commit = true) {
            putString(
                KEY_CANCELLED_TRANSCRIPTION_REQUESTS,
                JSONArray(current.filterNot { it == requestId }).toString(),
            )
        }
        true
    }

    var lastReadyChatRequestId: String?
        get() = prefs.getString("last_ready_chat_request", null)
        set(value) = prefs.edit { putString("last_ready_chat_request", value) }

    var pendingChatRequestId: String?
        get() = prefs.getString(KEY_PENDING_CHAT_REQUEST, null)
        set(value) = prefs.edit { putString(KEY_PENDING_CHAT_REQUEST, value) }

    var pendingFeedbackRequestId: String?
        get() = prefs.getString(KEY_PENDING_FEEDBACK_REQUEST, null)
        set(value) = prefs.edit { putString(KEY_PENDING_FEEDBACK_REQUEST, value) }

    var pendingApprovalId: String?
        get() = prefs.getString("pending_approval_capability", null)
        set(value) = prefs.edit { putString("pending_approval_capability", value) }

    var pendingApprovalThreadId: String?
        get() = prefs.getString("pending_approval_thread", null)
        set(value) = prefs.edit { putString("pending_approval_thread", value) }

    var pendingApprovalRequestId: String?
        get() = prefs.getString(KEY_PENDING_APPROVAL_REQUEST, null)
        set(value) = prefs.edit { putString(KEY_PENDING_APPROVAL_REQUEST, value) }

    var lastAcceptedThreadId: String?
        get() = prefs.getString(KEY_LAST_ACCEPTED_THREAD, null)
        set(value) = prefs.edit { putString(KEY_LAST_ACCEPTED_THREAD, value) }

    var lastAcceptedTurnRequestId: String?
        get() = prefs.getString(KEY_LAST_ACCEPTED_TURN_REQUEST, null)
        set(value) = prefs.edit { putString(KEY_LAST_ACCEPTED_TURN_REQUEST, value) }

    var lastSendNotice: String?
        get() = prefs.getString(KEY_LAST_SEND_NOTICE, null)
        set(value) = prefs.edit { putString(KEY_LAST_SEND_NOTICE, value) }

    var pending: Boolean
        get() = synchronized(localDraftLock) { prefs.getBoolean(KEY_PENDING, false) }
        set(value) = synchronized(localDraftLock) { prefs.edit { putBoolean(KEY_PENDING, value) } }

    val acknowledgedUnconfirmed: Set<String>
        get() = prefs.getStringSet(KEY_ACKNOWLEDGED_UNCONFIRMED, null)?.toSet().orEmpty()

    /** Records that the user saw this warning. Delivery records and encrypted messages are untouched. */
    internal fun acknowledgeUnconfirmed(keys: Set<String>): Set<String> {
        val merged = (acknowledgedUnconfirmed + keys).toList().takeLast(MAX_ACKNOWLEDGED_UNCONFIRMED).toSet()
        prefs.edit { putStringSet(KEY_ACKNOWLEDGED_UNCONFIRMED, merged) }
        return merged
    }

    var lastError: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)
        set(value) = synchronized(chatErrorLock) {
            prefs.edit {
                putString(KEY_LAST_ERROR, value)
                // Any other error write, even identical text, revokes opening-error ownership.
                putString("chat_opening_error", null)
                remove(KEY_LAST_ERROR_CHAT)
            }
        }

    /** An error about one chat. It is forgotten by itself once that chat is fine again (see [forgetRecoveredChatError]). */
    internal fun setChatError(message: String, threadId: String?, atMillis: Long) = synchronized(chatErrorLock) {
        prefs.edit {
            putString(KEY_LAST_ERROR, message)
            putString("chat_opening_error", null)
            if (threadId != null) putString(KEY_LAST_ERROR_CHAT, JSONObject().put("threadId", threadId).put("message", message)
                .put("at", atMillis).toString()) else remove(KEY_LAST_ERROR_CHAT)
        }
    }

    /**
     * Before 298 an unconfirmed browser send also became a general error (the bridge's "Browser delivery is uncertain…"),
     * which then stayed on Home for good. That message is now shown on the message itself, so a leftover copy is dropped.
     */
    internal fun forgetLegacyUnconfirmedError() = synchronized(chatErrorLock) {
        if (lastError?.startsWith("Browser delivery is uncertain.") == true && prefs.getString(KEY_LAST_ERROR_CHAT, null) == null)
            prefs.edit { remove(KEY_LAST_ERROR); putString("chat_opening_error", null) }
    }

    /**
     * The chat an error came from has been fine since: it answered, or its history read cleanly after the error. Then the
     * error no longer describes anything, so Home and the chat stop showing it. Errors about nothing in particular stay.
     */
    internal fun forgetRecoveredChatError(threadId: String, fineAtMillis: Long): Boolean = synchronized(chatErrorLock) {
        val error = lastError ?: return@synchronized false
        val owner = prefs.getString(KEY_LAST_ERROR_CHAT, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val opening = prefs.getString("chat_opening_error", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val (ownerThread, since) = when {
            owner != null && owner.optString("message") == error -> owner.optString("threadId") to owner.optLong("at")
            opening != null && opening.optString("message") == error ->
                opening.optString("threadId") to maxOf(opening.optLong("failedAt"), opening.optLong("priorGeneration"))
            else -> return@synchronized false
        }
        if (ownerThread != threadId || fineAtMillis <= since) return@synchronized false
        prefs.edit { remove(KEY_LAST_ERROR); remove(KEY_LAST_ERROR_CHAT); putString("chat_opening_error", null) }
        true
    }

    internal fun recordChatOpeningError(requestId: String, threadId: String, message: String, failedAtMillis: Long) = synchronized(chatErrorLock) {
        val priorGeneration = chatSnapshot?.takeIf { it.threadId == threadId }?.generatedAtMillis ?: 0L
        prefs.edit {
            putString(KEY_LAST_ERROR, message)
            remove(KEY_LAST_ERROR_CHAT)
            putString("chat_opening_error", JSONObject().put("requestId", requestId).put("threadId", threadId)
                .put("message", message).put("failedAt", failedAtMillis).put("priorGeneration", priorGeneration).toString())
        }
    }

    internal fun isChatOpeningError(threadId: String, message: String?): Boolean = synchronized(chatErrorLock) {
        runCatching {
            val error = JSONObject(prefs.getString("chat_opening_error", null) ?: return@runCatching false)
            error.optString("threadId") == threadId && error.optString("message") == message && lastError == message
        }.getOrDefault(false)
    }

    /**
     * The chat whose last open failed, until history newer than that failure arrives for it. Unlike the error text,
     * this survives leaving the chat, so the chat list can still show which chat could not be opened.
     */
    internal fun failedChatOpening(): String? = synchronized(chatErrorLock) {
        val error = runCatching { JSONObject(prefs.getString("chat_opening_error", null) ?: return@synchronized null) }.getOrNull()
            ?: return@synchronized null
        val threadId = error.optString("threadId").takeIf { it.isNotEmpty() } ?: return@synchronized null
        val failedAfter = maxOf(error.optLong("priorGeneration"), error.optLong("failedAt"))
        val recovered = chatSnapshot?.takeIf { it.threadId == threadId }?.let { it.hasReadyHistory && it.generatedAtMillis > failedAfter } == true
        threadId.takeUnless { recovered }
    }

    /** The opening failure this chat still shows (recorded for it and still the current error), or null. */
    internal fun chatOpeningErrorMessage(threadId: String): String? = synchronized(chatErrorLock) {
        lastError?.takeIf { isChatOpeningError(threadId, it) }
    }

    /** A delayed complete reply may arrive while a later background refresh owns the pending ID. */
    internal fun isOwnedChatOpeningReply(snapshot: ChatSnapshot): Boolean = synchronized(chatErrorLock) {
        if (!snapshot.hasReadyHistory || snapshot.threadId != selectedThreadId) return@synchronized false
        val saved = prefs.getString("chat_opening_error", null) ?: return@synchronized false
        val error = runCatching { JSONObject(saved) }.getOrNull() ?: return@synchronized false
        error.optString("threadId") == snapshot.threadId &&
            error.optString("requestId") == snapshot.requestId &&
            isChatOpeningError(snapshot.threadId, error.optString("message")) &&
            snapshot.generatedAtMillis >= error.optLong("priorGeneration")
    }

    internal fun recoverChatOpeningError(snapshot: ChatSnapshot) {
        synchronized(chatErrorLock) {
            if (!snapshot.hasReadyHistory || snapshot.threadId != selectedThreadId) return
            val error = runCatching { JSONObject(prefs.getString("chat_opening_error", null) ?: return) }.getOrNull() ?: return
            if (!isChatOpeningError(snapshot.threadId, error.optString("message"))) return
            if (snapshot.generatedAtMillis < error.optLong("priorGeneration")) return
            if (snapshot.requestId != error.optString("requestId") && snapshot.generatedAtMillis < error.optLong("failedAt")) return
            lastError = null
        }
    }

    fun markEventHandled(eventId: String): Boolean {
        return claimHandledEvent(
            eventId = eventId,
            read = { prefs.getString(KEY_HANDLED_IDS, null) },
            write = { ids -> prefs.edit(commit = true) { putString(KEY_HANDLED_IDS, ids) } },
        )
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String?, fallback: T): T =
        value?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: fallback

    fun alertHistory(): List<AgentAlert> = PayloadCodec.alertsFromJson(
        prefs.getString(KEY_ALERTS, "[]").orEmpty(),
    )

    private fun cancelledTranscriptionRequestIds(): List<String> = runCatching {
        val values = JSONArray(prefs.getString(KEY_CANCELLED_TRANSCRIPTION_REQUESTS, "[]").orEmpty())
        buildList {
            for (index in 0 until values.length()) {
                values.optString(index).takeIf(::isSafeModel)?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

    private fun encodeTranscript(transcript: Transcript): String = JSONObject()
        .put("requestId", transcript.requestId)
        .put("text", transcript.text)
        .put("threadId", transcript.threadId)
        .put("revised", transcript.revised)
        .put("undoText", transcript.undoText)
        .put("editNotice", transcript.editNotice)
        .put("editChoices", JSONArray(transcript.editChoices))
        .apply { transcript.savedBrowserDraftId?.let { put("savedBrowserDraftId", it) } }
        .apply { transcript.rawText?.let { put("rawText", it) } }
        .apply { transcript.chosenModel?.let { put("chosenModel", it) } }
        .apply { transcript.chosenEffort?.let { put("chosenEffort", it) } }
        .toString()

    private fun decodeTranscript(encoded: String): Transcript? = runCatching {
        val json = JSONObject(encoded)
        Transcript(
            requestId = json.getString("requestId"),
            text = json.getString("text"),
            threadId = json.optString("threadId").ifEmpty { null },
            revised = json.optBoolean("revised", false),
            undoText = json.optString("undoText").takeIf { json.has("undoText") && !json.isNull("undoText") && it.isNotBlank() },
            editNotice = json.optString("editNotice").takeIf { json.has("editNotice") && !json.isNull("editNotice") && it.isNotBlank() },
            editChoices = (json.optJSONArray("editChoices") ?: JSONArray()).let { choices -> (0 until minOf(choices.length(), 5)).map { choices.optString(it) } },
            rawText = if (json.has("rawText")) json.optString("rawText").takeIf { it.isNotBlank() } else null,
            savedBrowserDraftId = json.optString("savedBrowserDraftId").takeIf { it.isNotBlank() },
            chosenModel = json.optString("chosenModel").takeIf { it.isNotBlank() && isSafeModel(it) },
            chosenEffort = json.optString("chosenEffort").takeIf { it.isNotBlank() && ReasoningEffortPolicy.isSafeValue(it) },
        )
    }.getOrNull()

    companion object {
        private val sessionInventory = StoredJsonCache(PayloadCodec::sessionsFromJson)
        private val chatHistory = StoredJsonCache(PayloadCodec::chatSnapshotFromJson)
        private val localDraftLock = Any()
        private const val KEY_PARKED_LOCAL_DRAFTS = "parked_local_drafts_v1"
        private const val KEY_REVIEW_BASELINE = "saved_review_baseline_v1"
        private const val KEY_DISMISSED_BROWSER_DRAFTS = "dismissed_browser_drafts_v1"
        internal val pendingDeliveryLock = Any()
        private val alertHistoryLock = Any()
        private val submissionLock = Any()
        private val chatErrorLock = Any()
        private val relayEndpointMigration = RelayEndpointMigration(
            RelayEndpointPolicy(BuildConfig.RELAY_MIGRATION_FROM, BuildConfig.RELAY_MIGRATION_TO),
        )
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_SELECTED_THREAD = "selected_thread"
        private const val KEY_SUBMIT_DRAFT_AS_NEW_SESSION = "submit_draft_as_new_session"
        private const val KEY_ENGINE = "transcription_engine"
        private const val KEY_APPROVAL_MODE = "approval_mode"
        private const val KEY_COLLAPSE_UPDATES = "collapse_updates"
        internal const val DEFAULT_POP_SOUND_ENABLED = true
        private const val KEY_POP_SOUND = "pop_sound_enabled"
        private const val KEY_MODEL = "model"
        private const val KEY_REASONING_EFFORT = "reasoning_effort"
        private const val KEY_SESSIONS = "sessions"
        private const val KEY_SESSIONS_REVISION = "sessions_revision"
        private const val KEY_MODELS = "models"
        private const val KEY_T3_CATALOG = "t3_catalog"
        private const val KEY_T3_PROBLEM = "t3_problem"
        private const val KEY_T3_NEW_CHAT = "t3_new_chat"
        private const val KEY_T3_LAST_PROJECT = "t3_last_project"
        private const val KEY_T3_PLANNED_CHAT = "t3_planned_chat"
        private const val KEY_ALERT = "latest_alert"
        private const val KEY_ALERTS = "recent_alerts"
        private const val KEY_CHAT_LAST_OPENED = "chat_last_opened"
        private val lastOpenedLock = Any()
        private const val KEY_CHAT_INTERACTIONS = "chat_interactions"
        private val chatInteractionsLock = Any()
        private const val KEY_TRANSCRIPT = "transcript"
        private const val KEY_REVISION_BASE = "revision_base"
        private const val KEY_CHAT_SNAPSHOT = "chat_snapshot"
        private const val KEY_CHAT_FEEDBACK = "chat_feedback"
        private const val KEY_PENDING_TURN_REQUEST = "pending_turn_request"
        private const val KEY_PENDING_TRANSCRIPTION_REQUEST = "pending_transcription_request"
        private const val KEY_CANCELLED_TRANSCRIPTION_REQUESTS = "cancelled_transcription_requests"
        private const val KEY_PENDING_CHAT_REQUEST = "pending_chat_request"
        private const val KEY_PENDING_FEEDBACK_REQUEST = "pending_feedback_request"
        private const val KEY_PENDING_APPROVAL_REQUEST = "pending_approval_request"
        private const val KEY_LAST_ACCEPTED_THREAD = "last_accepted_thread"
        private const val KEY_LAST_ACCEPTED_TURN_REQUEST = "last_accepted_turn_request"
        private const val KEY_LAST_SEND_NOTICE = "last_send_notice"
        private const val KEY_PENDING = "pending"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_LAST_ERROR_CHAT = "last_error_chat"
        private const val KEY_ACKNOWLEDGED_UNCONFIRMED = "acknowledged_unconfirmed"
        private const val AUTOMATIC_RECEIPT_CHECK_MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L
        private const val MAX_ACKNOWLEDGED_UNCONFIRMED = 256
        private const val KEY_HANDLED_IDS = "handled_ids"
        private const val MAX_CHAT_FEEDBACK = 100
    }
}

internal data class SavedTurnDelivery(
    val requestId: String,
    val threadId: String?,
    val envelope: String,
    val fingerprint: String?,
    val createdAtMillis: Long,
)

internal data class SavedTurnReceipt(val delivery: SavedTurnDelivery, val wasActive: Boolean)

private fun isSafeModel(value: String): Boolean = value.length in 1..128 &&
    value.all { it.isLetterOrDigit() || it in "-_.:/" }

private val handledEventClaimLock = Any()
private val cancelledTranscriptionLock = Any()

internal fun appendBoundedRequestId(
    existing: List<String>,
    requestId: String,
    limit: Int = 16,
): List<String> = (existing.filterNot { it == requestId } + requestId).takeLast(limit)

internal fun claimHandledEvent(
    eventId: String,
    read: () -> String?,
    write: (String) -> Unit,
): Boolean = synchronized(handledEventClaimLock) {
    val ids = read()
        .orEmpty()
        .split(',')
        .filter(String::isNotBlank)
        .toMutableList()
    if (eventId in ids) return@synchronized false
    ids += eventId
    write(ids.takeLast(100).joinToString(","))
    true
}

/** Whisper is no longer offered: new installs and former Whisper (or GPT) choices use Fluid Speech Pro. */
internal fun storedTranscriptionEngine(value: String?): TranscriptionEngine = when (value) {
    TranscriptionEngine.BRIDGE_PHONON.name -> TranscriptionEngine.BRIDGE_PHONON
    TranscriptionEngine.BRIDGE_BARK_CLEAN.name -> TranscriptionEngine.BRIDGE_BARK_CLEAN
    TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO.name -> TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO
    TranscriptionEngine.DEVICE_SPEECH.name -> TranscriptionEngine.DEVICE_SPEECH
    else -> TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO
}

object RelayUrlPolicy {
    fun normalize(value: String): String {
        val trimmed = value.trim().trimEnd('/')
        require(trimmed.length in 10..300) { "Enter a complete relay URL" }
        val uri = java.net.URI(trimmed)
        val allowedScheme = uri.scheme == "https" || (BuildConfig.DEBUG && uri.scheme == "http")
        require(allowedScheme && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "Use an HTTPS relay URL"
        }
        require(uri.query == null && uri.fragment == null) { "Relay URL cannot include a query or fragment" }
        return trimmed
    }
}

internal const val MAX_CHAT_LAST_OPENED = 200

/** Records [threadId] as opened now, evicting the oldest-opened entries beyond [max]. */
internal fun withChatOpened(
    current: Map<String, Long>,
    threadId: String,
    nowMillis: Long,
    max: Int = MAX_CHAT_LAST_OPENED,
): Map<String, Long> {
    if (threadId.isBlank()) return current
    val merged = current.toMutableMap().apply { put(threadId, nowMillis) }
    if (merged.size <= max) return merged
    return merged.entries.sortedByDescending { it.value }.take(max).associate { it.key to it.value }
}

private fun encodeLastOpened(map: Map<String, Long>): String =
    JSONObject().also { json -> map.forEach { (id, at) -> json.put(id, at) } }.toString()

private fun decodeLastOpened(raw: String?): Map<String, Long> = runCatching {
    val json = JSONObject(raw ?: return emptyMap())
    buildMap { json.keys().forEach { id -> put(id, json.optLong(id, 0L)) } }
}.getOrDefault(emptyMap())
