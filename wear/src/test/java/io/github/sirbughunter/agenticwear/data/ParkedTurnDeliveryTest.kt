package io.github.sirbughunter.agenticwear.data
import android.content.SharedPreferences
import io.github.sirbughunter.agenticwear.model.SubmissionPhase
import io.github.sirbughunter.agenticwear.model.SubmittedTurn
import io.github.sirbughunter.agenticwear.model.Transcript
import io.github.sirbughunter.agenticwear.model.ParkedLocalDraft
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
class ParkedTurnDeliveryTest {
 @Test fun `an error about a chat is forgotten once that chat is fine again, other errors stay`() {
  val p=prefs(OutboxPreferences())
  p.setChatError("Not sent","dot:1",100L)
  assertFalse(p.forgetRecoveredChatError("dot:2",500L))   // another chat being fine says nothing
  assertFalse(p.forgetRecoveredChatError("dot:1",100L))   // nothing newer than the error yet
  assertEquals("Not sent",p.lastError)
  assertTrue(p.forgetRecoveredChatError("dot:1",101L));assertNull(p.lastError)
  p.lastError="Microphone unavailable"                    // not about a chat: only the user closes it
  assertFalse(p.forgetRecoveredChatError("dot:1",10_000L));assertEquals("Microphone unavailable",p.lastError)
  p.recordChatOpeningError("open","dot:1","Couldn't open",500L)
  assertFalse(p.forgetRecoveredChatError("dot:1",400L))
  assertTrue(p.forgetRecoveredChatError("dot:1",600L));assertNull(p.lastError);assertNull(p.failedChatOpening())
  // A leftover unconfirmed-send error from before 298 is dropped; the message itself shows that state now.
  p.lastError="Browser delivery is uncertain. Send was clicked but the posted message could not be verified."
  p.forgetLegacyUnconfirmedError();assertNull(p.lastError)
 }
 @Test fun `a saved draft with exactly the delivered text is removed once the message is in its chat`() {
  val memory=OutboxPreferences();val p=prefs(memory)
  val kept=Transcript("draft-1","This is the newest version. Does it still work?","dot:1");p.transcript=kept;p.parkCurrentLocalDraft(kept)
  val other=Transcript("draft-2","Something else","dot:1");p.transcript=other;p.parkCurrentLocalDraft(other)
  val elsewhere=Transcript("draft-3","This is the newest version. Does it still work?","chat:2");p.transcript=elsewhere;p.parkCurrentLocalDraft(elsewhere)
  assertTrue(p.selectPendingTurnDelivery("dot:1"){false})
  p.savePendingTurnDelivery(PendingTurnDelivery("sent","cipher","hash"));p.setPendingTurnOwner("sent","dot:1")
  p.changeSubmittedTurns { it+SubmittedTurn("sent","dot:1","This is the newest version. Does it still work?",1L) }
  assertNotNull(p.applySavedTurnReceipt("sent","dot:1",SubmissionPhase.ACCEPTED,true))
  assertEquals(listOf("draft-2","draft-3"),p.parkedLocalDrafts().map { it.transcript.requestId })
 }
 @Test fun `saving the same message again keeps one saved draft, not a second copy`() {
  val memory=OutboxPreferences();val p=prefs(memory)
  val first=Transcript("draft-1","Does it still work now?","dot:1");p.transcript=first;p.parkCurrentLocalDraft(first)
  // The same text comes back under another identity (the unconfirmed message's Review) and is saved again.
  val again=Transcript("review-1","Does it still work now? ","dot:1");p.transcript=again;p.parkCurrentLocalDraft(again)
  assertEquals(listOf("review-1"),p.parkedLocalDrafts().map { it.transcript.requestId })
  // Another message, or the same text for another chat, is its own draft.
  val other=Transcript("draft-2","Something else","dot:1");p.transcript=other;p.parkCurrentLocalDraft(other)
  val elsewhere=Transcript("draft-3","Does it still work now?","chat:2");p.transcript=elsewhere;p.parkCurrentLocalDraft(elsewhere)
  assertEquals(listOf("review-1","draft-2","draft-3"),p.parkedLocalDrafts().map { it.transcript.requestId })
  // Switching to a saved draft parks the open one the same way.
  val copy=Transcript("draft-4","Something else","dot:1");p.transcript=copy
  p.switchLocalDraft(copy,p.parkedLocalDrafts().first { it.transcript.requestId=="review-1" },consumeParked=true)
  assertEquals(listOf("draft-3","draft-4"),p.parkedLocalDrafts().map { it.transcript.requestId })
 }
 @Test fun `confirmed local review sends one new copy while preserving the original uncertain request`() {
  val memory=OutboxPreferences();val p=prefs(memory)
  val wire="""{"text":"same payload"}""";val legacy=turnDeliveryFingerprint(wire,null)
  p.savePendingTurnDelivery(PendingTurnDelivery("old","original-cipher",legacy));p.setPendingTurnOwner("old","other")
  val review=Transcript("local-review","same payload","other");p.transcript=review
  val intent=SavedDraftSendIdentity(null,review.requestId,"old")
  val fingerprint=turnDeliveryFingerprint(wire,intent)
  assertNotEquals(legacy,fingerprint)
  assertEquals(fingerprint,turnDeliveryFingerprint(wire,intent.copy(originalRequestId="later-uncertain")))
  assertTrue(p.selectPendingTurnDelivery("other",{false},fingerprint))
  assertNull(p.pendingTurnRequestId)
  p.savePendingTurnDelivery(PendingTurnDelivery("copy","copy-cipher",fingerprint),review);p.setPendingTurnOwner("copy","other")
  val recreated=AppPreferences(memory.value)
  assertTrue(recreated.selectPendingTurnDelivery("other",{false},fingerprint))
  assertEquals("copy",recreated.pendingTurnRequestId)
  assertEquals("original-cipher",recreated.savedDeliveryForReceipt("old","other")?.envelope)
  recreated.applySavedTurnReceipt("copy","other",SubmissionPhase.ACCEPTED,true)
  assertNull(recreated.transcript)
  assertEquals("original-cipher",recreated.savedDeliveryForReceipt("old","other")?.envelope)
  assertTrue(recreated.dismissedBrowserDrafts().isEmpty())
 }
 @Test fun `foreground exact receipt check bypasses unrelated round but retains own cooldown and data`() {
  val memory=OutboxPreferences();val p=prefs(memory)
  assertEquals(listOf("old"), p.claimSavedTurnChecks("other",{false},nowMillis=100_000L).map {it.requestId})
  assertTrue(p.selectPendingTurnDelivery("chat",{false},"new-hash"))
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher","new-hash"));p.setPendingTurnOwner("new","chat")
  val draft=Transcript("draft","Keep my edit","chat");p.transcript=draft
  p.selectedModel="chosen-model";p.reasoningEffort="high"
  val restored=AppPreferences(memory.value)
  assertTrue(restored.claimSavedTurnChecks("chat",{false},nowMillis=101_000L).isEmpty())
  assertEquals(listOf("new"),restored.claimSavedTurnChecks("chat",{false},nowMillis=101_000L,requestedId="new").map {it.requestId})
  assertTrue(restored.claimSavedTurnChecks("chat",{false},nowMillis=115_999L,requestedId="new").isEmpty())
  assertTrue(restored.claimSavedTurnChecks("wrong-chat",{false},nowMillis=116_000L,requestedId="new").isEmpty())
  assertTrue(restored.claimSavedTurnChecks("chat",{true},nowMillis=116_000L,requestedId="new").isEmpty())
  assertEquals(listOf("new"),restored.claimSavedTurnChecks("chat",{false},nowMillis=116_000L,requestedId="new").map {it.requestId})
  assertEquals("ciphertext",restored.savedDeliveryForReceipt("old","other")?.envelope)
  assertEquals("new-cipher",restored.pendingTurnEnvelope);assertEquals(draft,restored.transcript)
  assertEquals("chosen-model",restored.selectedModel);assertEquals("high",restored.reasoningEffort)
  assertEquals(SubmissionPhase.UNCERTAIN,restored.submittedTurns.single().phase)
 }
 @Test fun `accepted saved review is dismissed by exact identity after recreation`() {
  val memory=OutboxPreferences();val p=prefs(memory);assertTrue(p.selectPendingTurnDelivery("chat"){false})
  val review=Transcript("review","edited", "chat",savedBrowserDraftId="archive");p.transcript=review
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher","new-hash"),review);p.setPendingTurnOwner("new","chat")
  val restored=AppPreferences(memory.value)
  assertNotNull(restored.applySavedTurnReceipt("new","chat",SubmissionPhase.UNCERTAIN,false))
  assertEquals(review,restored.transcript);assertTrue(restored.dismissedBrowserDrafts().isEmpty())
  assertNull(restored.applySavedTurnReceipt("new","wrong",SubmissionPhase.ACCEPTED,true))
  assertNotNull(restored.applySavedTurnReceipt("new","chat",SubmissionPhase.ACCEPTED,true))
  val after=AppPreferences(memory.value);assertNull(after.transcript);assertEquals(setOf("chat" to "archive"),after.dismissedBrowserDrafts())
  assertEquals("ciphertext",after.savedDeliveryForReceipt("old","other")?.envelope)
 }
 @Test fun `late acceptance does not discard a newer edit of the review`() {
  val p=prefs();assertTrue(p.selectPendingTurnDelivery("chat"){false})
  val review=Transcript("review","sent", "chat",savedBrowserDraftId="archive");p.transcript=review
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher","new-hash"),review);p.setPendingTurnOwner("new","chat")
  val newer=review.copy(text="newer unsent edit");p.transcript=newer
  assertNotNull(p.applySavedTurnReceipt("new","chat",SubmissionPhase.ACCEPTED,true))
  assertEquals(newer,p.transcript);assertTrue(p.dismissedBrowserDrafts().isEmpty())
 }
 @Test fun `accepted exact parked review removes only that entry`() {
  val p=prefs();assertTrue(p.selectPendingTurnDelivery("chat"){false})
  val review=Transcript("review","sent", "chat",savedBrowserDraftId="archive");p.transcript=review
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher","new-hash"),review);p.setPendingTurnOwner("new","chat")
  p.pending=false;p.parkCurrentLocalDraft(review)
  val other=Transcript("other-draft","keep", "chat");p.transcript=other
  assertNotNull(p.applySavedTurnReceipt("new","chat",SubmissionPhase.ACCEPTED,true))
  assertEquals(other,p.transcript);assertTrue(p.parkedLocalDrafts().isEmpty());assertEquals(setOf("chat" to "archive"),p.dismissedBrowserDrafts())
 }
 @Test fun `definitive rejection retains the reviewed draft and archive`() {
  val p=prefs();assertTrue(p.selectPendingTurnDelivery("chat"){false})
  val review=Transcript("review","not sent", "chat",savedBrowserDraftId="archive");p.transcript=review
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher","new-hash"),review);p.setPendingTurnOwner("new","chat")
  assertNotNull(p.applySavedTurnReceipt("new","chat",SubmissionPhase.FAILED,true))
  assertEquals(review,p.transcript);assertTrue(p.dismissedBrowserDrafts().isEmpty())
 }
 @Test fun `saved draft decision removes its original or replaces it exactly once`() {
  val memory=OutboxPreferences();val p=prefs(memory);p.selectedThreadId="chat"
  val original=Transcript("review","Before edit","chat")
  val other=Transcript("other","Other saved draft","chat")
  p.transcript=original;p.parkCurrentLocalDraft(original)
  p.transcript=other;p.parkCurrentLocalDraft(other)
  val stored=p.parkedLocalDrafts().first { it.transcript.requestId=="review" }
  p.switchLocalDraft(null,stored,true);p.transcript=original.copy(text="Changed")
  val recreated=AppPreferences(memory.value)
  assertTrue(recreated.hasReviewBaseline("review"))
  recreated.discardSavedReview(recreated.transcript!!,false)
  assertNull(recreated.transcript);assertEquals(listOf(other),recreated.parkedLocalDrafts().map { it.transcript })
  assertTrue(recreated.dismissedBrowserDrafts().isEmpty())
  recreated.transcript=original;recreated.parkCurrentLocalDraft(original)
  recreated.switchLocalDraft(null,recreated.parkedLocalDrafts().first { it.transcript.requestId=="review" },true)
  val edited=original.copy(text="Kept edit");recreated.transcript=edited;recreated.parkCurrentLocalDraft(edited)
  val last=AppPreferences(memory.value)
  assertEquals(setOf(edited,other),last.parkedLocalDrafts().map { it.transcript }.toSet())
  assertFalse(last.hasReviewBaseline("review"));assertEquals("ciphertext",last.pendingTurnEnvelope)
  assertEquals(SubmissionPhase.UNCERTAIN,last.submittedTurns.single().phase)
 }
 @Test fun `archive review is discarded only while exact original is available`() {
  val memory=OutboxPreferences();val p=prefs(memory);val review=Transcript("review","Edited","chat",savedBrowserDraftId="archive")
  p.transcript=review
  assertThrows(IllegalStateException::class.java){p.discardSavedReview(review,false)}
  assertEquals(review,p.transcript)
  assertThrows(IllegalStateException::class.java){p.discardSavedReview(review.copy(text="stale"),true)}
  p.discardSavedReview(review,true)
  assertNull(p.transcript);assertEquals("ciphertext",p.pendingTurnEnvelope)
  assertEquals(setOf("chat" to "archive"),AppPreferences(memory.value).dismissedBrowserDrafts())
 }
 @Test fun `discarding a linked saved review hides only its exact archive without changing outbox`() {
  val memory=OutboxPreferences();val p=prefs(memory);p.selectedThreadId="chat"
  val review=Transcript("review","Saved","chat",savedBrowserDraftId="archive")
  val other=Transcript("other","Unrelated","chat")
  p.transcript=review;p.parkCurrentLocalDraft(review);p.transcript=other;p.parkCurrentLocalDraft(other)
  p.switchLocalDraft(null,p.parkedLocalDrafts().first { it.transcript.requestId=="review" },true)
  p.transcript=review.copy(text="edited")
  p.discardSavedReview(p.transcript!!,false)
  val restored=AppPreferences(memory.value)
  assertEquals(listOf(other),restored.parkedLocalDrafts().map { it.transcript })
  assertEquals(setOf("chat" to "archive"),restored.dismissedBrowserDrafts())
  assertEquals("ciphertext",restored.pendingTurnEnvelope)
  assertEquals(SubmissionPhase.UNCERTAIN,restored.submittedTurns.single().phase)
 }
 @Test fun `discarding a new-session review does not dismiss its source archive`() {
  val p=prefs();val original=Transcript("review","Saved","chat",savedBrowserDraftId="archive")
  p.transcript=original;p.parkCurrentLocalDraft(original)
  p.switchLocalDraft(null,p.parkedLocalDrafts().single(),true)
  val newSession=original.copy(threadId=null,text="New chat edit");p.transcript=newSession
  p.discardSavedReview(newSession,false,dismissLinkedArchive=false)
  assertTrue(p.dismissedBrowserDrafts().isEmpty());assertNull(p.transcript)
  assertEquals("ciphertext",p.pendingTurnEnvelope)
 }
 @Test fun `queue progress retains the exact outbox across restart and never confirms delivery`() {
  val memory=OutboxPreferences();val p=prefs(memory);p.setPendingTurnOwner("old","other")
  assertNotNull(p.applySavedTurnReceipt("old","other",SubmissionPhase.SENDING,definitive=false))
  assertEquals("old",p.pendingTurnRequestId);assertEquals("ciphertext",p.pendingTurnEnvelope)
  assertNotNull(p.applySavedTurnReceipt("old","other",SubmissionPhase.QUEUED,definitive=false))
  val restored=AppPreferences(memory.value)
  assertEquals(SubmissionPhase.QUEUED,restored.submittedTurns.single().phase)
  assertEquals("old",restored.pendingTurnRequestId);assertEquals("ciphertext",restored.pendingTurnEnvelope)
  assertNull(restored.applySavedTurnReceipt("old","wrong-chat",SubmissionPhase.ACCEPTED,definitive=true))
  assertEquals("ciphertext",restored.pendingTurnEnvelope)
  assertNotNull(restored.applySavedTurnReceipt("old","other",SubmissionPhase.ACCEPTED,definitive=true))
  assertNull(restored.pendingTurnRequestId);assertNull(restored.pendingTurnEnvelope)
 }
 @Test fun `confirmed saved review gets one new identity while the original survives recreation`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  val wire="""{"text":"same payload"}"""; val legacy=turnDeliveryFingerprint(wire,null)
  val oldHash=java.security.MessageDigest.getInstance("SHA-256").digest(wire.toByteArray(Charsets.UTF_8))
   .joinToString("") { "%02x".format(it) }
  assertEquals(oldHash,legacy)
  val intent=SavedDraftSendIdentity("archive","review")
  val copy=turnDeliveryFingerprint(wire,intent)
  assertNotEquals(legacy,copy)
  assertNotEquals(copy,turnDeliveryFingerprint(wire,intent.copy(reviewId="another")))
  assertNotEquals(copy,turnDeliveryFingerprint(wire,intent.copy(archiveId="another")))
  assertNotEquals(copy,turnDeliveryFingerprint("""{"text":"edited payload"}""",intent))
  val picked="""{"text":"same","cloudSelection":{"model":"Terra","capability":{"revision":"old"},"effort":{"value":"extended","label":"Extended","index":2}}}"""
  val refreshed="""{"text":"same","cloudSelection":{"model":"Terra","capability":{"revision":"new"},"effort":{"value":"extended","label":"Extended","index":3}}}"""
  assertEquals(turnDeliveryFingerprint(picked,intent),turnDeliveryFingerprint(refreshed,intent))
  assertNotEquals(turnDeliveryFingerprint(picked,intent),turnDeliveryFingerprint(refreshed.replace("Extended","High"),intent))
  p.savePendingTurnDelivery(PendingTurnDelivery("old","original-cipher",legacy));p.setPendingTurnOwner("old","other")
  assertFalse(p.selectPendingTurnDelivery("other",{ true },copy))
  assertEquals("original-cipher",p.pendingTurnEnvelope)
  assertTrue(p.selectPendingTurnDelivery("other",{ false },copy))
  assertNull(p.pendingTurnRequestId)
  assertEquals("original-cipher",p.savedDeliveryForReceipt("old","other")?.envelope)
  p.savePendingTurnDelivery(PendingTurnDelivery("new","new-cipher",copy));p.setPendingTurnOwner("new","other")
  val recreated=AppPreferences(memory.value)
  assertTrue(recreated.selectPendingTurnDelivery("other",{ false },turnDeliveryFingerprint(wire,intent)))
  assertEquals("new",recreated.pendingTurnRequestId);assertEquals("new-cipher",recreated.pendingTurnEnvelope)
  assertEquals("original-cipher",recreated.savedDeliveryForReceipt("old","other")?.envelope)
  assertTrue(recreated.selectPendingTurnDelivery("other",{ false },legacy))
  assertEquals("old",recreated.pendingTurnRequestId);assertEquals("original-cipher",recreated.pendingTurnEnvelope)
  assertEquals("new-cipher",recreated.savedDeliveryForReceipt("new","other")?.envelope)
 }
 @Test fun `switch and return retain both exact drafts across preference recreation without touching receipts`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  p.selectedThreadId="chat"; p.selectedModel="model-a"; p.reasoningEffort="high"
  val current=Transcript("current", "Keep this", "chat", undoText="Earlier text")
  val reviewed=Transcript("review", "Archived text", "chat", savedBrowserDraftId="archive")
  p.transcript=current
  p.switchLocalDraft(current, ParkedLocalDraft(reviewed,false), consumeParked=false)
  val reopened=AppPreferences(memory.value)
  assertEquals(reviewed,reopened.transcript); assertEquals(listOf(ParkedLocalDraft(current,false)),reopened.parkedLocalDrafts())
  assertEquals("old",reopened.pendingTurnRequestId); assertEquals("ciphertext",reopened.pendingTurnEnvelope)
  assertEquals(SubmissionPhase.UNCERTAIN,reopened.submittedTurns.single().phase)
  assertEquals("model-a",reopened.selectedModel); assertEquals("high",reopened.reasoningEffort)
  val edited=reviewed.copy(text="Edited archived text")
  reopened.transcript=edited
  reopened.parkCurrentLocalDraft(edited)
  val second=AppPreferences(memory.value)
  assertNull(second.transcript);assertEquals(listOf(current,edited),second.parkedLocalDrafts().map { it.transcript })
  second.switchLocalDraft(null,second.parkedLocalDrafts().first(),consumeParked=true)
  val third=AppPreferences(memory.value)
  assertEquals(current,third.transcript);assertEquals(edited,third.parkedLocalDrafts().single().transcript)
  assertEquals("archive",third.parkedLocalDrafts().single().transcript.savedBrowserDraftId)
 }
 @Test fun `new session target survives switching while revision and busy states refuse`() {
  val memory=OutboxPreferences();val p=AppPreferences(memory.value)
  p.selectedThreadId="chat";p.submitDraftAsNewSession=true
  val current=Transcript("new", "new-chat text", null);p.transcript=current
  val review=ParkedLocalDraft(Transcript("review","archived","chat"),false)
  p.pending=true;assertThrows(IllegalStateException::class.java){p.switchLocalDraft(current,review,false)}
  p.pending=false;p.revisionBase=current;assertThrows(IllegalStateException::class.java){p.switchLocalDraft(current,review,false)}
  p.revisionBase=null;p.switchLocalDraft(current,review,false)
  val old=p.parkedLocalDrafts().single();assertTrue(old.submitAsNewSession);assertEquals("chat",old.selectedThreadId)
  p.switchLocalDraft(review.transcript,old,true)
  assertTrue(p.submitDraftAsNewSession);assertEquals(current,p.transcript);assertEquals("chat",p.selectedThreadId)
 }
 @Test fun `stale or unreadable storage never replaces the foreground draft`() {
  val memory=OutboxPreferences();val p=AppPreferences(memory.value)
  val current=Transcript("current","keep", "chat");p.transcript=current
  val next=ParkedLocalDraft(Transcript("next","other","chat"),false)
  assertThrows(IllegalStateException::class.java){p.switchLocalDraft(current.copy(text="stale"),next,false)}
  memory.value.edit().putString("parked_local_drafts_v1","invalid").commit()
  assertThrows(Exception::class.java){p.switchLocalDraft(current,next,false)}
  assertEquals(current,p.transcript);assertEquals("invalid",memory.value.getString("parked_local_drafts_v1",null))
 }
 @Test fun `parking a normal reply keeps an uncertain delivery and its ciphertext across recreation`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  val draft=Transcript("editor-id", "Reply remains editable", "other", undoText="Previous edit")
  p.selectedThreadId="other"; p.selectedModel="chosen"; p.reasoningEffort="high"; p.transcript=draft
  p.parkCurrentLocalDraft(draft)
  val reopened=AppPreferences(memory.value)
  assertNull(reopened.transcript); assertEquals(draft,reopened.parkedLocalDrafts().single().transcript)
  assertEquals("old",reopened.pendingTurnRequestId); assertEquals("ciphertext",reopened.pendingTurnEnvelope)
  assertEquals(SubmissionPhase.UNCERTAIN,reopened.submittedTurns.single().phase)
  assertEquals("chosen",reopened.selectedModel); assertEquals("high",reopened.reasoningEffort)
 }
 @Test fun `parking refusal leaves the original draft and delivery untouched`() {
  val p=prefs(); val draft=Transcript("editor-id", "Keep", "other"); p.transcript=draft; p.pending=true
  assertThrows(IllegalStateException::class.java){p.parkCurrentLocalDraft(draft)}
  assertEquals(draft,p.transcript); assertEquals("old",p.pendingTurnRequestId)
  assertEquals("ciphertext",p.pendingTurnEnvelope); assertTrue(p.parkedLocalDrafts().isEmpty())
 }
 private fun prefs(memory: OutboxPreferences = OutboxPreferences()): AppPreferences {
  memory.value.edit().putString("submitted_turns", """[{"requestId":"old","threadId":"other","text":"original","createdAt":${System.currentTimeMillis()},"phase":"UNCERTAIN"}]""").commit()
  return AppPreferences(memory.value).also { it.savePendingTurnDelivery(PendingTurnDelivery("old", "ciphertext", "fingerprint")) }
 }
 @Test fun `another chat can send while original uncertain identity remains recoverable`() {
  val p=prefs(); assertTrue(p.selectPendingTurnDelivery("dot:lumen") { false }); assertNull(p.pendingTurnRequestId)
  assertTrue(p.selectPendingTurnDelivery("other") { false }); assertEquals("old",p.pendingTurnRequestId)
  assertEquals("ciphertext",p.pendingTurnEnvelope); assertEquals("fingerprint",p.pendingTurnFingerprint)
 }
 @Test fun `parked identity survives repository recreation`() {
  val memory=OutboxPreferences(); val p=prefs(memory); p.selectPendingTurnDelivery("dot:lumen") { false }
  val recreated=AppPreferences(memory.value); recreated.selectPendingTurnDelivery("other") { false }
  assertEquals("old",recreated.pendingTurnRequestId); assertEquals("ciphertext",recreated.pendingTurnEnvelope)
 }
 @Test fun `disconnect clears parked ciphertext as well as active delivery`() {
  val p=prefs(); p.selectPendingTurnDelivery("dot:lumen") { false }; p.clearSavedTurnDeliveries()
  p.selectPendingTurnDelivery("other") { false }; assertNull(p.pendingTurnRequestId); assertNull(p.pendingTurnEnvelope)
 }
 @Test fun `active confirmation cannot be displaced`() {
  val p=prefs(); assertFalse(p.selectPendingTurnDelivery("dot:lumen") { true }); assertEquals("old",p.pendingTurnRequestId)
 }
 @Test fun `same chat retains duplicate protection`() {
  val p=prefs(); assertTrue(p.selectPendingTurnDelivery("other") { false })
  assertThrows(IllegalStateException::class.java) { prepareTurnDelivery(p.pendingTurnRequestId,p.pendingTurnEnvelope,p.pendingTurnFingerprint,"edited", {error("No new send")},{error("No new identity")}) }
 }

 @Test fun `late parked acceptance changes only its saved request while newer foreground remains active`() {
  val p=prefs()
  assertTrue(p.selectPendingTurnDelivery("chat") { false })
  p.changeSubmittedTurns { it + SubmittedTurn("new", "chat", "next", System.currentTimeMillis()) }
  p.savePendingTurnDelivery(PendingTurnDelivery("new", "cipher-new", "hash-new"))
  p.setPendingTurnOwner("new", "chat")
  val draft=Transcript("draft-new", "next", "chat")
  p.transcript=draft; p.pending=true; p.selectedThreadId="chat"
  assertEquals(false, p.applySavedTurnReceipt("old", "other", SubmissionPhase.ACCEPTED, true)?.wasActive)
  assertNull(p.savedDeliveryForReceipt("old", "other"))
  assertEquals(SubmissionPhase.ACCEPTED, p.submittedTurns.first { it.requestId=="old" }.phase)
  assertEquals("new", p.pendingTurnRequestId)
  assertEquals("cipher-new", p.pendingTurnEnvelope)
  assertEquals(draft, p.transcript)
  assertEquals("chat", p.selectedThreadId)
  assertTrue(p.pending)
 }

 @Test fun `parked wrong-thread receipt is ignored and uncertain remains recoverable until definite not-sent`() {
  val p=prefs(); assertTrue(p.selectPendingTurnDelivery("chat") { false })
  p.savePendingTurnDelivery(PendingTurnDelivery("new", "cipher-new", "hash-new"))
  p.setPendingTurnOwner("new", "chat")
  assertNull(p.applySavedTurnReceipt("old", "chat", SubmissionPhase.ACCEPTED, true))
  assertEquals("ciphertext", p.savedDeliveryForReceipt("old", "other")?.envelope)
  assertEquals(false, p.applySavedTurnReceipt("old", "other", SubmissionPhase.UNCERTAIN, false)?.wasActive)
  assertEquals("ciphertext", p.savedDeliveryForReceipt("old", "other")?.envelope)
  assertEquals(false, p.applySavedTurnReceipt("old", "other", SubmissionPhase.FAILED, true)?.wasActive)
  assertNull(p.savedDeliveryForReceipt("old", "other"))
  assertEquals("new", p.pendingTurnRequestId)
  assertEquals("cipher-new", p.pendingTurnEnvelope)
  assertEquals(SubmissionPhase.FAILED, p.submittedTurns.first { it.requestId=="old" }.phase)
 }

 @Test fun `orphan active envelope parks with unknown owner after metadata disappears and survives restart`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  // Simulate a pre-owner-key installation whose submission record was already pruned.
  memory.value.edit().putString("submitted_turns", "[]").remove("pending_turn_thread").commit()
  assertTrue(p.selectPendingTurnDelivery("chat", { false }, "new-hash"))
  assertNull(p.pendingTurnRequestId)
  val restored=AppPreferences(memory.value)
  val orphan=restored.savedTurnDeliveries().single()
  assertEquals("old", orphan.requestId)
  assertNull(orphan.threadId)
  assertEquals("ciphertext", orphan.envelope)
  assertEquals("fingerprint", orphan.fingerprint)
  restored.savePendingTurnDelivery(PendingTurnDelivery("new", "new-cipher", "new-hash"))
  restored.setPendingTurnOwner("new", "chat")
  assertEquals(false, restored.applySavedTurnReceipt("old", "previous-unknown-chat", SubmissionPhase.ACCEPTED, true)?.wasActive)
  assertNull(restored.savedDeliveryForReceipt("old", "previous-unknown-chat"))
  assertEquals("new", restored.pendingTurnRequestId)
  assertEquals("new-cipher", restored.pendingTurnEnvelope)
 }

 @Test fun `definitive orphan rejection retains ciphertext without blocking a different reply`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  memory.value.edit().putString("submitted_turns", "[]").remove("pending_turn_thread").commit()
  assertTrue(p.selectPendingTurnDelivery("chat", { false }, "new-hash"))
  p.savePendingTurnDelivery(PendingTurnDelivery("new", "new-cipher", "new-hash"))
  p.setPendingTurnOwner("new", "chat")
  assertEquals(false, p.applySavedTurnReceipt("old", "previous-unknown-chat", SubmissionPhase.FAILED,
   definitive=true, observedAtMillis=System.currentTimeMillis())?.wasActive)
  val restored=AppPreferences(memory.value)
  assertEquals("ciphertext", restored.savedDeliveryForReceipt("old", "previous-unknown-chat")?.envelope)
  assertEquals("fingerprint", restored.savedDeliveryForReceipt("old", "previous-unknown-chat")?.fingerprint)
  assertEquals("new", restored.pendingTurnRequestId)
  assertEquals("new-cipher", restored.pendingTurnEnvelope)
  assertTrue(restored.selectPendingTurnDelivery("chat", { false }, "new-hash"))
 }

 @Test fun `pruning cannot drop a parked delivery metadata after 24 hours`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  p.changeSubmittedTurns { it.map { turn -> turn.copy(createdAtMillis=System.currentTimeMillis()-48L*60*60*1000) } }
  assertTrue(p.selectPendingTurnDelivery("chat") { false })
  val restored=AppPreferences(memory.value)
  assertEquals(listOf("old"), restored.submittedTurns.map { it.requestId })
  assertEquals("ciphertext", restored.savedTurnDeliveries().single().envelope)
 }

 @Test fun `definite late not sent failure keeps old text and its original order after ciphertext clears`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  val now=System.currentTimeMillis()
  val originalCreatedAt=now-48L*60*60*1000
  p.changeSubmittedTurns { it.map { turn -> turn.copy(createdAtMillis=originalCreatedAt) } }
  p.setPendingTurnOwner("old", "other")
  val receipt=p.applySavedTurnReceipt("old", "other", SubmissionPhase.FAILED,
   definitive=true, observedAtMillis=now)
  assertEquals(true, receipt?.wasActive)
  assertNull(p.savedDeliveryForReceipt("old", "other"))
  val retained=AppPreferences(memory.value).submittedTurns.single()
  assertEquals("old", retained.requestId)
  assertEquals("original", retained.text)
  assertEquals(SubmissionPhase.FAILED, retained.phase)
  assertEquals(originalCreatedAt, retained.createdAtMillis)
  assertEquals(now, retained.statusObservedAtMillis)
  assertEquals(listOf("old"), io.github.sirbughunter.agenticwear.model.pruneSubmittedTurns(
   listOf(retained), now+23L*60*60*1000).map { it.requestId })
  assertTrue(io.github.sirbughunter.agenticwear.model.pruneSubmittedTurns(
   listOf(retained), now+25L*60*60*1000).isEmpty())
 }

 @Test fun `status rounds are capped spaced and skip active confirmations including two requests in one chat`() {
  val memory=OutboxPreferences(); val p=prefs(memory)
  p.changeSubmittedTurns { it.map { old -> old.copy(threadId="chat") } }
  p.setPendingTurnOwner("old", "chat")
  assertTrue(p.selectPendingTurnDelivery("chat", { false }, "different-hash"))
  p.changeSubmittedTurns { it + SubmittedTurn("new", "chat", "second", System.currentTimeMillis()) }
  p.savePendingTurnDelivery(PendingTurnDelivery("new", "cipher-new", "hash-new"))
  p.setPendingTurnOwner("new", "chat")
  assertEquals(listOf("old"), p.claimSavedTurnChecks("chat", { it=="new" }, nowMillis=100_000L).map { it.requestId })
  assertTrue(AppPreferences(memory.value).claimSavedTurnChecks("chat", { false }, nowMillis=114_999L).isEmpty())
  assertEquals(setOf("old", "new"), AppPreferences(memory.value)
   .claimSavedTurnChecks("chat", { false }, nowMillis=115_000L, limit=2).map { it.requestId }.toSet())
  assertTrue(p.claimSavedTurnChecks("chat", { false }, nowMillis=115_001L).isEmpty())
  assertTrue(p.claimSavedTurnChecks("different-chat", { false }, nowMillis=130_000L).isEmpty())
 }

 @Test fun `five uncertain requests receive fair status checks over two bounded rounds`() {
  val memory=OutboxPreferences()
  val parked=org.json.JSONObject()
  (1..5).forEach { index ->
   val id="request-$index"
   parked.put(id, org.json.JSONObject().put("id",id).put("threadId","chat")
    .put("createdAt",index.toLong()).put("envelope","cipher-$index").put("fingerprint","hash-$index"))
  }
  memory.value.edit().putString("parked_turn_deliveries", parked.toString()).commit()
  val p=AppPreferences(memory.value)
  val first=p.claimSavedTurnChecks("chat", { false }, nowMillis=100_000L)
  assertEquals(listOf("request-1","request-2","request-3"), first.map { it.requestId })
  first.forEach { saved ->
   assertEquals(false, p.applySavedTurnReceipt(saved.requestId, "chat", SubmissionPhase.UNCERTAIN, false)?.wasActive)
  }
  assertTrue(p.claimSavedTurnChecks("chat", { false }, nowMillis=114_999L).isEmpty())
  val second=AppPreferences(memory.value).claimSavedTurnChecks("chat", { false }, nowMillis=115_000L)
  assertEquals(listOf("request-4","request-5","request-1"), second.map { it.requestId })
  val reopened=AppPreferences(memory.value).savedTurnDeliveries().associateBy { it.requestId }
  assertEquals(5, reopened.size)
  (1..5).forEach { index ->
   assertEquals("cipher-$index", reopened["request-$index"]?.envelope)
   assertEquals("hash-$index", reopened["request-$index"]?.fingerprint)
  }
 }

 @Test fun `started receipt keeps known owner and cannot replace another foreground error or draft`() {
  assertTrue(acceptsStartedTurn("chat", "chat", "chat", true))
  assertFalse(acceptsStartedTurn("chat", "chat", "other", true))
  assertFalse(acceptsStartedTurn(null, "chat", "other", true))
  assertFalse(acceptsStartedTurn("chat", null, null, true))
  assertFalse(acceptsStartedTurn("chat", null, "chat", false))
  assertTrue(shouldPresentStartedTurn("accepted", "accepted", "chat", "chat", null, null, null, null))
  assertFalse(shouldPresentStartedTurn("accepted", "accepted", "chat", "other", null, null, null, null))
  assertFalse(shouldPresentStartedTurn("accepted", "accepted", "chat", "chat", "new", null, null, null))
  assertFalse(shouldPresentStartedTurn("accepted", "accepted", "chat", "chat", null,
   Transcript("draft", "new reply", "chat"), null, null))
  assertFalse(shouldPresentStartedTurn("accepted", "accepted", "chat", "chat", null, null, null, "New foreground error"))
  assertFalse(shouldPresentStartedTurn("old", "accepted", "chat", "chat", null, null, null, null))
 }
}
private class OutboxPreferences {
    private val values = mutableMapOf<String, Any?>()
    val value: SharedPreferences = proxy(SharedPreferences::class.java) { method, args ->
        when (method) {
            "getString", "getLong", "getBoolean" -> synchronized(values) { values[args[0]] ?: args[1] }
            "edit" -> editor()
            else -> error("Unexpected preferences operation: $method")
        }
    }

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = proxy(SharedPreferences.Editor::class.java) { method, args ->
            when (method) {
                "remove" -> { changes[args[0] as String] = null; editor }
                "putString", "putLong", "putBoolean" -> { changes[args[0] as String] = args[1]; editor }
                "apply", "commit" -> {
                    synchronized(values) { values.putAll(changes) }
                    if (method == "commit") true else null
                }
                else -> error("Unexpected editor operation: $method")
            }
        }
        return editor
    }

    private fun <T : Any> proxy(type: Class<T>, invoke: (String, Array<out Any?>) -> Any?): T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            invoke(method.name, args ?: emptyArray())
        }))
}
