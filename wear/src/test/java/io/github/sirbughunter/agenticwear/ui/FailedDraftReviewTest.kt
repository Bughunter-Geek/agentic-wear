package io.github.sirbughunter.agenticwear.ui
import io.github.sirbughunter.agenticwear.model.*
import org.junit.Assert.*
import org.junit.Test
class FailedDraftReviewTest {
 private val failed = SubmittedTurn("draft", "dot:lumen", "preserved text", 1L, SubmissionPhase.FAILED)
 @Test fun `review recovers a draft rejected before durable preparation`() {
  val state = WearUiState(selectedThreadId = failed.threadId, sendingDraft = failed)
  assertEquals(failed, failedDraftForReview(state))
  val ready = prepareTextReply(state, Transcript("edit", failed.text, failed.threadId))
  assertEquals(WearScreen.TRANSCRIPT, ready.screen); assertEquals(failed.text, ready.transcript?.text); assertNull(ready.sendingDraft)
 }
 @Test fun `another chat failed draft cannot replace Lumen reply button`() {
  val other=failed.copy(threadId="codex-other")
  val state=WearUiState(selectedThreadId="dot:lumen",sendingDraft=other)
  assertTrue(chatSubmissions(state).isEmpty()); assertNull(failedDraftForReview(state))
 }
 @Test fun `review still recovers a durable failed submission`() {
  assertEquals(failed, failedDraftForReview(WearUiState(selectedThreadId = failed.threadId, submittedTurns = listOf(failed))))
 }
 @Test fun `review never takes a draft from another chat or an unconfirmed send`() {
  assertNull(failedDraftForReview(WearUiState(selectedThreadId = "another", sendingDraft = failed)))
  assertNull(failedDraftForReview(WearUiState(selectedThreadId = failed.threadId, sendingDraft = failed.copy(phase = SubmissionPhase.UNCERTAIN))))
 }
}
