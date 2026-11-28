package io.github.sirbughunter.agenticwear

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.sirbughunter.agenticwear.data.AgenticWearRepository
import io.github.sirbughunter.agenticwear.model.QuestionAnswer
import io.github.sirbughunter.agenticwear.notification.AgentNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Target of the option actions on question notifications. Not exported: only PendingIntents created
 * by this app can start it, so no other app can make the watch answer a question.
 */
class QuestionActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = AgentNotifier.currentBinding(this, intent)
        if (binding == null) { finish(); return }
        val threadId = intent.getStringExtra(MainActivity.EXTRA_THREAD_ID)
        val itemId = intent.getStringExtra(MainActivity.EXTRA_QUESTION_ITEM_ID)
        val answer = intent.getStringExtra(MainActivity.EXTRA_QUESTION_ANSWER)?.trim()
        val eventId = intent.getStringExtra(MainActivity.EXTRA_ALERT_EVENT_ID)
        val preferences = io.github.sirbughunter.agenticwear.data.AppPreferences(this)
        val alert = eventId?.let(preferences::alert)
        val snapshot = preferences.chatSnapshot?.takeIf { it.threadId == threadId }
        if (alert == null || alert.kind != io.github.sirbughunter.agenticwear.model.AlertKind.QUESTION ||
            alert.threadId != threadId || alert.questionItemId != itemId || answer !in alert.options.map(String::trim) ||
            snapshot?.messages?.any { it.questionItemId == itemId && it.answered } == true) {
            finish()
            return
        }
        if (!threadId.isNullOrBlank() && !itemId.isNullOrBlank() && !answer.isNullOrEmpty()) {
            val request = QuestionAnswer(
                threadId, itemId, alert.questionIndex, alert.detail.take(1_000), answer,
            )
            AgentNotifier.cancel(this, alert.eventId)
            val repository = AgenticWearRepository(applicationContext)
            // Outlives this activity; the outbox keeps the request if it is interrupted.
            sendScope.launch { runCatching { repository.submitQuestionAnswer(request, expectedPairBinding = binding) } }
            // Consumed: a replayed intent must not resend.
            intent = Intent()
        }
        if (!threadId.isNullOrBlank()) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(AgentNotifier.EXTRA_PAIR_BINDING, binding)
                    .putExtra(MainActivity.EXTRA_THREAD_ID, threadId),
            )
        }
        finish()
    }

    private companion object {
        val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
