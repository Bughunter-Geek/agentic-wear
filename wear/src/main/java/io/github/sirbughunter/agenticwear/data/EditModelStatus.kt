package io.github.sirbughunter.agenticwear.data

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** What the Mac's edit model is doing for the current dictation or edit, after recognition. */
internal enum class EditStage { PREPARING, EDITING }

internal data class EditStageState(val stage: EditStage, val sinceMillis: Long)

/**
 * The Mac reports when its edit model has to load first (`draft.model.preparing`, after its idle unload), when it is
 * loaded (`draft.model.ready`) and when it starts editing or polishing the text (`draft.model.editing`). The Watch
 * shows these on the dictation screen so a few seconds of waiting read as normal. Purely a notice: it never changes
 * what is sent or how a reply is handled.
 */
internal object EditModelStatus {
    private val current = MutableStateFlow<EditStageState?>(null)
    val stage: StateFlow<EditStageState?> = current.asStateFlow()

    /** Handles the three notice kinds; returns false for anything else. */
    fun receive(payload: JSONObject, now: () -> Long = SystemClock::elapsedRealtime): Boolean {
        if (payload.optInt("version") != 1) return false
        when (payload.optString("kind")) {
            "draft.model.preparing" -> {
                val nowMillis = now()
                val shown = current.value
                // Keep the first start of an ongoing preparation; replace a stale one whose "ready" was lost.
                if (shown?.stage != EditStage.PREPARING || !showsEditStage(shown, nowMillis)) {
                    current.value = EditStageState(EditStage.PREPARING, nowMillis)
                }
            }
            "draft.model.editing" -> current.value = EditStageState(EditStage.EDITING, now())
            // "Ready" ends only the preparation; editing that already started keeps its label.
            "draft.model.ready" -> if (current.value?.stage == EditStage.PREPARING) current.value = null
            else -> return false
        }
        return true
    }

    /** A finished or failed transcription ends any notice. */
    fun clear() { current.value = null }
}

/** A lost "ready" or result never leaves a notice up: each stage shows for a bounded time. */
internal const val EDIT_MODEL_NOTICE_MAX_MILLIS = 45_000L

internal fun showsEditStage(state: EditStageState?, nowMillis: Long): Boolean =
    state != null && nowMillis - state.sinceMillis in 0..EDIT_MODEL_NOTICE_MAX_MILLIS
