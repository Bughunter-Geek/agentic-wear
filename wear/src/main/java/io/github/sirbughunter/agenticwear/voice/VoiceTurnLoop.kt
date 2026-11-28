package io.github.sirbughunter.agenticwear.voice

import io.github.sirbughunter.agenticwear.model.ChatPhase
import io.github.sirbughunter.agenticwear.model.ChatRole
import io.github.sirbughunter.agenticwear.model.ChatSnapshot
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn

/** Turn-based voice conversation for Dot and cloud chats, which have no live call. */
enum class VoiceLoopPhase { IDLE, STARTING, LISTENING, SENDING, WAITING, SPEAKING }

sealed interface VoiceLoopEvent {
    data object Start : VoiceLoopEvent
    /** The microphone is really recording now. */
    data object RecordingStarted : VoiceLoopEvent
    /** Recording did not begin within [LOOP_START_TIMEOUT_MS]. */
    data object StartTimeout : VoiceLoopEvent
    /** Speech ended (silence) or the turn hit [LOOP_MAX_TURN_MS]; same as tapping the orb. */
    data class EndOfSpeech(val maxLength: Boolean = false) : VoiceLoopEvent
    data class Heard(val text: String) : VoiceLoopEvent
    data object Submitted : VoiceLoopEvent
    /** [quiet] is true under Do Not Disturb: the text stays in the chat, nothing is spoken. */
    data class Reply(val text: String, val quiet: Boolean) : VoiceLoopEvent
    data object SpeechDone : VoiceLoopEvent
    /** The user started talking over the spoken reply. */
    data object BargeIn : VoiceLoopEvent
    data object ReplyTimeout : VoiceLoopEvent
    data object Stop : VoiceLoopEvent
    /** [message] null means the error is already shown. */
    data class Fail(val message: String?) : VoiceLoopEvent
}

sealed interface VoiceLoopEffect {
    data object None : VoiceLoopEffect
    data object Listen : VoiceLoopEffect
    /** Stop recording and transcribe (the tap action). */
    data object FinishListening : VoiceLoopEffect
    data class Submit(val text: String) : VoiceLoopEffect
    data class Speak(val text: String) : VoiceLoopEffect
    data object StopAll : VoiceLoopEffect
    data class Fail(val message: String?) : VoiceLoopEffect
}

data class VoiceLoopStep(val phase: VoiceLoopPhase, val effect: VoiceLoopEffect)

const val LOOP_START_TIMEOUT_MS = 1_500L
/** voiceLevel is sqrt-scaled (see voiceActivityLevel), so 0.2 is roughly 4% of the amplitude range above the noise gate. */
const val LOOP_SPEECH_LEVEL = 0.2f
/** Hysteresis: once speaking, a level above this still counts as speech (not silence). */
const val LOOP_CONTINUE_LEVEL = 0.1f
const val LOOP_MIN_SPEECH_MS = 500L
const val LOOP_SILENCE_END_MS = 2_000L
/** Silence is ignored this long after listening starts. */
const val LOOP_IGNORE_SILENCE_MS = 1_500L
const val LOOP_BARGE_IN_MS = 300L
const val LOOP_WAIT_TIMEOUT_MS = 120_000L
const val LOOP_REPLY_TIMEOUT_MESSAGE = "No reply yet. Voice conversation stopped."
const val LOOP_MAX_TURN_MS = 60_000L
const val LOOP_START_FAILED_MESSAGE = "The microphone didn't start. Try again."

enum class EndpointDecision { CONTINUE, END_OF_SPEECH, MAX_LENGTH }

/** Pure end-of-speech detector fed with (level, time) samples while the loop is listening. */
class SpeechEndpointDetector(private val startMs: Long) {
    private var lastMs = startMs
    private var loudMs = 0L
    private var quietSinceMs: Long? = null

    fun update(level: Float, nowMs: Long): EndpointDecision {
        val dt = (nowMs - lastMs).coerceAtLeast(0L)
        lastMs = nowMs
        if (nowMs - startMs >= LOOP_MAX_TURN_MS) return EndpointDecision.MAX_LENGTH
        if (level >= LOOP_SPEECH_LEVEL) loudMs += dt
        val speaking = loudMs >= LOOP_MIN_SPEECH_MS
        val quiet = level < (if (speaking) LOOP_CONTINUE_LEVEL else LOOP_SPEECH_LEVEL)
        if (!quiet) quietSinceMs = null
        else if (quietSinceMs == null) quietSinceMs = maxOf(nowMs, startMs + LOOP_IGNORE_SILENCE_MS)
        val quietSince = quietSinceMs
        if (speaking && quietSince != null && nowMs - quietSince >= LOOP_SILENCE_END_MS) {
            return EndpointDecision.END_OF_SPEECH
        }
        return EndpointDecision.CONTINUE
    }
}

fun reduceVoiceLoop(phase: VoiceLoopPhase, event: VoiceLoopEvent): VoiceLoopStep {
    val stay = VoiceLoopStep(phase, VoiceLoopEffect.None)
    if (event is VoiceLoopEvent.Stop) {
        return if (phase == VoiceLoopPhase.IDLE) stay else VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.StopAll)
    }
    if (event is VoiceLoopEvent.StartTimeout) {
        return if (phase == VoiceLoopPhase.STARTING) VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.Fail(LOOP_START_FAILED_MESSAGE)) else stay
    }
    if (event is VoiceLoopEvent.ReplyTimeout) {
        return if (phase == VoiceLoopPhase.WAITING) VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.Fail(LOOP_REPLY_TIMEOUT_MESSAGE)) else stay
    }
    if (event is VoiceLoopEvent.Fail) {
        return if (phase == VoiceLoopPhase.IDLE) stay else VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.Fail(event.message))
    }
    return when (phase) {
        VoiceLoopPhase.IDLE -> if (event is VoiceLoopEvent.Start) VoiceLoopStep(VoiceLoopPhase.STARTING, VoiceLoopEffect.Listen) else stay
        VoiceLoopPhase.STARTING -> if (event is VoiceLoopEvent.RecordingStarted) VoiceLoopStep(VoiceLoopPhase.LISTENING, VoiceLoopEffect.None) else stay
        VoiceLoopPhase.LISTENING -> when {
            event is VoiceLoopEvent.Heard && event.text.isBlank() ->
                VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.Fail("Didn't catch that. Tap the orb to try again."))
            event is VoiceLoopEvent.EndOfSpeech -> VoiceLoopStep(VoiceLoopPhase.LISTENING, VoiceLoopEffect.FinishListening)
            event is VoiceLoopEvent.Heard -> VoiceLoopStep(VoiceLoopPhase.SENDING, VoiceLoopEffect.Submit(event.text.trim()))
            else -> stay
        }
        VoiceLoopPhase.SENDING -> if (event is VoiceLoopEvent.Submitted) VoiceLoopStep(VoiceLoopPhase.WAITING, VoiceLoopEffect.None) else stay
        VoiceLoopPhase.WAITING -> when {
            event is VoiceLoopEvent.Reply && (event.quiet || event.text.isBlank()) -> VoiceLoopStep(VoiceLoopPhase.IDLE, VoiceLoopEffect.StopAll)
            event is VoiceLoopEvent.Reply -> VoiceLoopStep(VoiceLoopPhase.SPEAKING, VoiceLoopEffect.Speak(event.text))
            else -> stay
        }
        VoiceLoopPhase.SPEAKING ->
            if (event is VoiceLoopEvent.SpeechDone || event is VoiceLoopEvent.BargeIn) VoiceLoopStep(VoiceLoopPhase.STARTING, VoiceLoopEffect.Listen) else stay
    }
}

fun voiceLoopLabel(phase: VoiceLoopPhase): String = when (phase) {
    VoiceLoopPhase.IDLE -> ""
    VoiceLoopPhase.STARTING -> "Starting microphone…"
    VoiceLoopPhase.LISTENING -> "Listening"
    VoiceLoopPhase.SENDING -> "Sending"
    VoiceLoopPhase.WAITING -> "Waiting for reply…"
    VoiceLoopPhase.SPEAKING -> "Speaking"
}

/** The assistant's final answer for [submission]'s turn, once the reply has synced. */
fun finalReplyFor(submission: SubmittedTurn?, chat: ChatSnapshot?): String? {
    if (submission == null || chat == null || submission.threadId != chat.threadId) return null
    if (submission.phase != SubmissionPhase.COMPLETED) return null
    val turn = submission.nativeTurnId ?: return null
    return chat.messages.lastOrNull { it.turnId == turn && it.role == ChatRole.ASSISTANT && it.phase == ChatPhase.FINAL_ANSWER }?.text
}

const val MAX_SPOKEN_CHARS = 1_500

/** Markdown reduced to speakable plain text, capped at [MAX_SPOKEN_CHARS]. */
fun speechPlainText(markdown: String, maxChars: Int = MAX_SPOKEN_CHARS): String {
    var text = markdown.replace("\r\n", "\n")
    text = Regex("```[\\s\\S]*?```").replace(text, " code omitted. ")
    text = Regex("!?\\[([^\\]]*)]\\([^)]*\\)").replace(text, "$1")
    text = Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+").replace(text, "")
    text = text.replace(Regex("[`*_~]+"), "")
    text = Regex("\\s*\\n\\s*").replace(text, ". ").replace(Regex("\\.(\\s*\\.)+"), ".")
    text = Regex("\\s{2,}").replace(text, " ").trim()
    return if (text.length <= maxChars) text else text.take(maxChars).trimEnd() + "…"
}
