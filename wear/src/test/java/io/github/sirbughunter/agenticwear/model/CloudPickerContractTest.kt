package io.github.sirbughunter.agenticwear.model

import io.github.sirbughunter.agenticwear.data.CloudPickerCodec
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.ui.WearUiState
import io.github.sirbughunter.agenticwear.ui.withCloudChoice
import io.github.sirbughunter.agenticwear.ui.cloudInfoFor
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudPickerContractTest {
    private val now = 1_800_000_000_000L
    private val scope = CloudPickerScope("c1", "chatgpt.com", null, "00000000-0000-4000-8000-000000000001", "Fixture model")
    private val high = CloudEffortChoice("high", "High", 1)
    private val max = CloudEffortChoice("max", "Max", 2)
    private val cap = CloudCapabilities(CloudCapabilityRef("revision:1", scope), now, now, now, true, false,
        listOf("Fixture model", "Other model"), listOf(high, max))
    private val info = CloudModelInfo("Fixture model", cap.models, 1, "High", emptyList(), cap)
    private val request = CloudSelectionRequest("c1", cap.ref, "Fixture model", max)
    private fun problem(capability: CloudCapabilities?, choice: CloudSelectionRequest = request) =
        cloudSelectionProblem(info.copy(capabilities = capability), choice, "c1", now)

    @Test fun nativeCatalogShowsEachModelsOwnEffortsAndPreservesIntent() {
        val catalog = cap.copy(ref = cap.ref.copy(revision = "native-recovery:1"), effortsComplete = true,
            modelEfforts = listOf(CloudModelEfforts("Fixture model", listOf("low", "high", "max")),
                CloudModelEfforts("Other model", listOf("low", "high"))))
        val nativeInfo = info.copy(capabilities = catalog)
        val original = CloudSelectionRequest("c1", catalog.ref, "Fixture model", CloudEffortChoice("high", "High", 1))
        val state = WearUiState(cloudChoice = original, sessions = listOf(AgentSession("c1", "Fixture", now,
            SessionStatus.IDLE, false, true, source = "cloud", cloud = nativeInfo)))
        val switched = state.withCloudChoice("c1", model = "Other model")
        assertEquals(CloudEffortChoice("high", "High", 1), switched.cloudChoice?.effort)
        assertNull(cloudSelectionProblem(nativeInfo, switched.cloudChoice, "c1", now))
        val unsupported = switched.cloudChoice!!.copy(effort = CloudEffortChoice("max", "Max", 2))
        assertNotNull(cloudSelectionProblem(nativeInfo, unsupported, "c1", now))
        assertEquals(catalog, CloudPickerCodec.decodeCapabilities(CloudPickerCodec.capabilitiesJson(catalog)))
    }
    @Test fun firstModelSwitchInNativeCatalogSelectsDefaultEffort() {
        val catalog = cap.copy(ref = cap.ref.copy(revision = "native-recovery:1"), effortsComplete = true,
            models = listOf("Fixture model", "Other model", "Custom model"),
            modelEfforts = listOf(CloudModelEfforts("Fixture model", listOf("low", "medium", "high")),
                CloudModelEfforts("Other model", listOf("low", "medium", "high")),
                CloudModelEfforts("Custom model", listOf("low", "high"))))
        val nativeInfo = info.copy(capabilities = catalog)
        val state = WearUiState(sessions = listOf(AgentSession("c1", "Fixture", now,
            SessionStatus.IDLE, false, true, source = "cloud", cloud = nativeInfo)))
        val switchedDefault = state.withCloudChoice("c1", model = "Other model")
        assertEquals(CloudEffortChoice("medium", "Medium", 1), switchedDefault.cloudChoice?.effort)
        assertNull(cloudSelectionProblem(nativeInfo, switchedDefault.cloudChoice, "c1", now))
        val switchedNoMedium = state.withCloudChoice("c1", model = "Custom model")
        assertEquals(CloudEffortChoice("low", "Low", 0), switchedNoMedium.cloudChoice?.effort)
        assertNull(cloudSelectionProblem(nativeInfo, switchedNoMedium.cloudChoice, "c1", now))
    }
    @Test fun switchingToModelWithoutRequestedEffortRequiresNewChoice() {
        val catalog = cap.copy(ref = cap.ref.copy(revision = "native-recovery:1"),
            modelEfforts = listOf(CloudModelEfforts("Fixture model", listOf("low", "high", "max")),
                CloudModelEfforts("Other model", listOf("low", "high"))))
        val original = CloudSelectionRequest("c1", catalog.ref, "Fixture model", CloudEffortChoice("max", "Max", 2))
        val state = WearUiState(cloudChoice = original, sessions = listOf(AgentSession("c1", "Fixture", now,
            SessionStatus.IDLE, false, true, source = "cloud", cloud = info.copy(capabilities = catalog))))
        assertNull(state.withCloudChoice("c1", model = "Other model").cloudChoice?.effort)
    }
    @Test fun nativeLunaAliasRebindsOnlyWhenUniqueAndKeepsEffort() = kotlinx.coroutines.runBlocking {
        val lunaScope = scope.copy(model = "GPT-6 Luna")
        val next = cap.copy(ref = CloudCapabilityRef("native-recovery:2", lunaScope), models = listOf("GPT-6 Luna"),
            efforts = listOf(CloudEffortChoice("low", "Low", 0)),
            modelEfforts = listOf(CloudModelEfforts("GPT-6 Luna", listOf("low", "high"))))
        val old = CloudSelectionRequest("c1", CloudCapabilityRef("native-recovery:1", scope), "GPT-6-Luna", CloudEffortChoice("low", "Low", 0))
        val choice = prepareCloudSelection(info.copy(model="GPT-6 Luna",capabilities=next), old, "c1", now={now}) { info.copy(model="GPT-6 Luna",capabilities=next) }
        assertEquals("GPT-6 Luna",choice.model);assertEquals("low",choice.effort?.value)
        assertNull(cloudSelectionProblem(info.copy(model="GPT-6 Luna",capabilities=next),choice,"c1",now))
        assertNull(next.copy(models=listOf("GPT-6 Luna","GPT 6 Luna")).resolveModelName("GPT-6-Luna"))
    }
    @Test fun partialCatalogAllowsOnlyAnActuallyObservedSemanticChoice() {
        assertNull(problem(cap))
        assertNotNull(problem(cap.copy(efforts = listOf(high))))
        assertNotNull(problem(cap, request.copy(effort = CloudEffortChoice("ultra", "Ultra", 3))))
        assertEquals("Max", request.effort!!.label)
    }
    @Test fun reorderingRemovalAndRevisionChangesKeepIntentButBlockSending() {
        assertNotNull(problem(cap.copy(ref = cap.ref.copy(revision = "revision:2"))))
        assertNotNull(problem(cap.copy(models = listOf("Other model"))))
        assertNotNull(problem(cap.copy(efforts = listOf(max.copy(index = 1), high.copy(index = 2)))))
        assertEquals(2, request.effort!!.index)
        assertEquals("max", request.effort!!.value)
    }
    @Test fun staleMissingAndDifferentTargetObservationsAreRejected() {
        assertNotNull(problem(null))
        assertNotNull(problem(cap.copy(modelsObservedAt = now - 60_000)))
        assertNotNull(problem(cap.copy(effortsObservedAt = now - 60_000)))
        assertNotNull(cloudSelectionProblem(info, request, "other", now))
        for (changed in listOf(scope.copy(host = "other"), scope.copy(provider = "local"), scope.copy(sourceId = "another"), scope.copy(model = "Other model")))
            assertNotNull(problem(cap.copy(ref = cap.ref.copy(scope = changed))))
        assertNull(cloudSelectionProblem(null, null, "c1", now))
    }
    @Test fun modelChangeKeepsEffortAndBlocksUsingAnotherModelsChoices() {
        val state = WearUiState(sessions = listOf(AgentSession("c1", "Fixture", now, SessionStatus.IDLE, false, true, source = "cloud", cloud = info)), cloudChoice = request)
        val changed = state.withCloudChoice("c1", model = "Other model")
        assertEquals(max, changed.cloudChoice!!.effort)
        assertNotNull(cloudSelectionProblem(info, changed.cloudChoice, "c1", now))
        assertNull(problem(cap, request.copy(model = "Other model", effort = null)))
    }
    @Test fun persistedChoiceAndDraftSurviveReloadAndNewCatalog() {
        val restored = CloudPickerCodec.storedRequest(JSONObject(CloudPickerCodec.requestJson(request, true).toString()))
        assertEquals(request, restored)
        val state = WearUiState(transcript = Transcript("draft", "Keep this exact draft", "c1"), cloudChoice = restored)
        val refreshed = state.copy(sessions = listOf(AgentSession("c1", "Fixture", now, SessionStatus.IDLE, false, true,
            source = "cloud", cloud = info.copy(capabilities = cap.copy(ref = cap.ref.copy(revision = "revision:2"))))))
        assertEquals(state.transcript, refreshed.transcript)
        assertEquals(request, refreshed.cloudChoice)
        assertNotNull(cloudSelectionProblem(refreshed.cloudInfoFor("c1"), refreshed.cloudChoice, "c1", now))
        assertEquals(cap, CloudPickerCodec.decodeCapabilities(CloudPickerCodec.capabilitiesJson(cap)))
    }
    @Test fun requestPayloadIncludesSemanticLabelScopeAndRevisionInDuplicateFingerprint() {
        val payload = BridgePayload.SubmitTurn("r", "c1", "hello", cloudSelection = request)
        val encoded = JSONObject(PayloadCodec.encode(payload)).getJSONObject("cloudSelection")
        assertEquals("max", encoded.getJSONObject("effort").getString("value"))
        assertEquals("Max", encoded.getJSONObject("effort").getString("label"))
        assertEquals("revision:1", encoded.getJSONObject("capability").getString("revision"))
        assertFalse(encoded.has("threadId"))
        assertNotEquals(PayloadCodec.encode(payload), PayloadCodec.encode(payload.copy(cloudSelection = request.copy(effort = high))))
        assertNotEquals(PayloadCodec.encode(payload), PayloadCodec.encode(payload.copy(cloudSelection = request.copy(capability = cap.ref.copy(revision = "revision:2")))))
    }
    private fun refreshed(capability: CloudCapabilities = cap) = info.copy(capabilities = capability.copy(
        ref = capability.ref.copy(revision = "revision:2")))

    private fun fails(block: suspend () -> Unit) = kotlinx.coroutines.runBlocking {
        try { block(); fail("Unsafe settings must refuse before delivery") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }

    @Test fun staleModelAndEffortRefreshExactChatAndRecoverUnchangedIntent() = kotlinx.coroutines.runBlocking {
        val stale = info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000, effortsObservedAt = now - 60_000))
        assertNull(cloudSelectionReviewProblem(stale, request, "c1", now))
        var reads = 0
        val verified = prepareCloudSelection(stale, request, "c1", { now }) { thread ->
            assertEquals("c1", thread); reads++; refreshed()
        }
        assertEquals(1, reads)
        assertEquals(request.model, verified.model)
        assertEquals(max, verified.effort)
        assertEquals("revision:2", verified.capability!!.revision)
        assertNull(cloudSelectionProblem(refreshed(), verified, "c1", now))
    }

    @Test fun revisionOnlyRefreshRebindsFreshSemanticEffortIndex() = kotlinx.coroutines.runBlocking {
        val reordered = refreshed(cap.copy(efforts = listOf(max.copy(index = 0), high.copy(index = 1))))
        var reads = 0
        assertNull(cloudSelectionReviewProblem(reordered, request, "c1", now))
        val verified = prepareCloudSelection(reordered, request, "c1", { now }) { reads++; reordered }
        assertEquals(1, reads)
        assertEquals(max.copy(index = 0), verified.effort)
        assertNull(cloudSelectionProblem(reordered, verified, "c1", now))
    }

    @Test fun freshAlreadyVerifiedSettingsDoNotReadAgain() = kotlinx.coroutines.runBlocking {
        assertEquals(request, prepareCloudSelection(info, request, "c1", { now }) { error("Unnecessary read") })
    }

    @Test fun nullModelIntentIsPinnedBeforeNewBrowserDefaultCanReplaceIt() = kotlinx.coroutines.runBlocking {
        val implicitModel = request.copy(model = null, effort = null)
        val newDefault = refreshed(cap.copy(ref = cap.ref.copy(scope = scope.copy(model = "Other model"))))
            .copy(model = "Other model")
        val verified = prepareCloudSelection(newDefault, implicitModel, "c1", { now }) { newDefault }
        assertEquals("Fixture model", verified.model)
        assertNull(verified.effort)
        val restored = CloudPickerCodec.storedRequest(CloudPickerCodec.requestJson(verified, true))
        assertEquals("Fixture model", restored!!.model)
    }

    @Test fun effortOnlyIntentRetainsOriginalEffectiveModelAndExactEffort() = kotlinx.coroutines.runBlocking {
        val stale = info.copy(capabilities = cap.copy(effortsObservedAt = now - 60_000))
        val verified = prepareCloudSelection(stale, request.copy(model = null), "c1", { now }) { refreshed() }
        assertEquals("Fixture model", verified.model)
        assertEquals(max, verified.effort)
        val state = WearUiState(sessions = listOf(AgentSession("c1", "Fixture", now, SessionStatus.IDLE, false, true, source = "cloud", cloud = info)))
        assertEquals("Fixture model", state.withCloudChoice("c1", effort = max.index).cloudChoice!!.model)
    }

    @Test fun refreshedMissingModelOrEffortNeverSendsOrDropsRequestedEffort() {
        for (changed in listOf(cap.copy(models = listOf("Other model")), cap.copy(efforts = listOf(high)),
            cap.copy(efforts = emptyList()), cap.copy(efforts = listOf(max.copy(label = "Maximum"))),
            cap.copy(efforts = listOf(max.copy(value = "different"))), cap.copy(efforts = listOf(max, max.copy(index = 0))))) {
            var sent = false
            fails {
                val stale = info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000))
                prepareCloudSelection(stale, request, "c1", { now }) { refreshed(changed) }
                sent = true
            }
            assertFalse(sent)
            assertEquals(max, request.effort)
        }
    }

    @Test fun refreshedChatAuthorityOrReasoningModelMismatchRefuses() {
        for (changed in listOf(scope.copy(threadId = "other"), scope.copy(host = "other"),
            scope.copy(provider = "local"), scope.copy(sourceId = ""), scope.copy(model = "Other model"))) {
            fails {
                val stale = info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000))
                prepareCloudSelection(stale, request, "c1", { now }) { refreshed(cap.copy(ref = cap.ref.copy(scope = changed))) }
            }
        }
        fails { prepareCloudSelection(info.copy(model = "Other model"), request, "c1", { now }) { info } }
        fails { prepareCloudSelection(info, request, "other", { now }) { error("Must not refresh another target") } }
    }

    @Test fun missingStillStaleOrFutureRefreshCannotAuthorizeSend() {
        for (changed in listOf<CloudModelInfo?>(null, refreshed(cap.copy(effortsObservedAt = now - 60_000)),
            refreshed(cap.copy(modelsObservedAt = now - 60_000)), refreshed(cap.copy(effortsObservedAt = now + 5_001)))) {
            fails {
                val stale = info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000))
                prepareCloudSelection(stale, request, "c1", { now }) { changed }
            }
        }
    }

    @Test fun unsafeReviewChoicesStayBlockedRatherThanOpeningRefresh() {
        assertNotNull(cloudSelectionReviewProblem(info, request.copy(unresolvedEffortIndex = 3), "c1", now))
        assertNull(cloudSelectionReviewProblem(null, request, "c1", now))
        assertNotNull(cloudSelectionReviewProblem(info, request.copy(model = "missing"), "c1", now))
        assertNotNull(cloudSelectionReviewProblem(info, request, "other", now))
    }

    @Test fun noSendBeforeRefreshCompletesAndRefreshFailureKeepsDraft() = kotlinx.coroutines.runBlocking {
        val refreshed = kotlinx.coroutines.CompletableDeferred<CloudModelInfo?>()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val draft = Transcript("draft-request", "Keep exact text", "c1")
        val state = WearUiState(transcript = draft, cloudChoice = request)
        var sent = false
        val job = launch {
            prepareCloudSelection(info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000)), request, "c1", { now }) {
                entered.complete(Unit)
                refreshed.await()
            }
            sent = true
        }
        entered.await()
        assertFalse(sent)
        assertEquals(draft, state.transcript)
        refreshed.complete(info)
        job.join()
        assertTrue(sent)
        fails {
            prepareCloudSelection(info.copy(capabilities = cap.copy(modelsObservedAt = now - 60_000)), request, "c1", { now }) {
                error("Refresh failed")
            }
        }
        assertEquals(draft, state.transcript)
        assertEquals(request, state.cloudChoice)
    }

    @Test fun expiredBrowserOmissionOfEffortAndRevisionChangeRefreshesBeforeSend() = kotlinx.coroutines.runBlocking {
        val expired = refreshed(cap.copy(efforts = emptyList(), effortsObservedAt = 0))
        assertNull(cloudSelectionReviewProblem(expired, request, "c1", now))
        assertNotNull(cloudSelectionProblem(expired, request, "c1", now))
        var reads = 0
        val verified = prepareCloudSelection(expired, request.copy(model = null), "c1", { now }) {
            assertEquals("c1", it); reads++; refreshed()
        }
        assertEquals(1, reads)
        assertEquals("Fixture model", verified.model)
        assertEquals(max, verified.effort)
        assertNull(cloudSelectionProblem(refreshed(), verified, "c1", now))
    }

    @Test fun expiredEffortOmissionStillRefusesAbsentFreshEffortAndKeepsDraft() {
        val expired = refreshed(cap.copy(efforts = emptyList(), effortsObservedAt = 0))
        val draft = Transcript("same-request", "Keep exact draft", "c1")
        val state = WearUiState(transcript = draft, cloudChoice = request)
        var reads = 0
        var sent = false
        fails {
            prepareCloudSelection(expired, request, "c1", { now }) {
                reads++; refreshed(cap.copy(efforts = emptyList()))
            }
            sent = true
        }
        assertEquals(1, reads)
        assertFalse(sent)
        assertEquals(draft, state.transcript)
        assertEquals(request, state.cloudChoice)
        assertNotNull(cloudSelectionReviewProblem(refreshed(cap.copy(efforts = emptyList())), request, "c1", now))
    }

    @Test fun omittedStaleModelsRefreshButFreshMissingModelRefuses() = kotlinx.coroutines.runBlocking {
        for (at in listOf(0L, now - 60_000)) {
            val expired = refreshed(cap.copy(models = emptyList(), modelsObservedAt = at,
                efforts = emptyList(), effortsObservedAt = 0))
            assertNull(cloudSelectionReviewProblem(expired, request, "c1", now))
            var reads = 0
            assertEquals(max, prepareCloudSelection(expired, request, "c1", { now }) { reads++; refreshed() }.effort)
            assertEquals(1, reads)
            fails { prepareCloudSelection(expired, request, "c1", { now }) { refreshed(cap.copy(models = emptyList())) } }
        }
        assertNotNull(cloudSelectionReviewProblem(refreshed(cap.copy(models = emptyList())), request, "c1", now))
    }

    @Test fun unverifiedCatalogMayRefreshButExpiredCatalogCannotBypassIdentityOrIntentGuards() = kotlinx.coroutines.runBlocking {
        assertNull(cloudSelectionReviewProblem(null, request, "c1", now))
        assertEquals(max, prepareCloudSelection(null, request, "c1", { now }) { refreshed() }.effort)
        fails { prepareCloudSelection(null, request, "c1", { now }) { null } }
        val expired = cap.copy(models = emptyList(), modelsObservedAt = 0, efforts = emptyList(), effortsObservedAt = 0)
        for (changed in listOf(scope.copy(threadId = "other"), scope.copy(host = "other"),
            scope.copy(provider = "local"), scope.copy(sourceId = ""))) {
            val changedInfo = refreshed(expired.copy(ref = expired.ref.copy(scope = changed)))
            assertNotNull(cloudSelectionReviewProblem(changedInfo, request, "c1", now))
            fails { prepareCloudSelection(changedInfo, request, "c1", { now }) { error("Must not refresh changed authority") } }
        }
        for (unsafe in listOf(request.copy(unresolvedEffortIndex = 2), request.copy(capability = null),
            request.copy(effort = max.copy(label = "")), request.copy(effort = max.copy(value = "")))) {
            assertNotNull(cloudSelectionReviewProblem(refreshed(expired), unsafe, "c1", now))
            fails { prepareCloudSelection(refreshed(expired), unsafe, "c1", { now }) { error("Must not refresh unsafe intent") } }
        }
    }


    @Test fun reopenedDocumentRequiresFreshReadBeforeRebindingSameSemanticIntent() = kotlinx.coroutines.runBlocking {
        val current = refreshed(cap.copy(ref = cap.ref.copy(scope = scope.copy(sourceId = "00000000-0000-4000-8000-000000000003")),
            efforts = listOf(high, max.copy(index = 3))))
        val preserved = request.copy(model = null)
        assertNotNull(cloudSelectionProblem(current, preserved, "c1", now))
        assertNull(cloudSelectionReviewProblem(current, preserved, "c1", now))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val read = kotlinx.coroutines.CompletableDeferred<CloudModelInfo?>()
        var verified: CloudSelectionRequest? = null
        var reads = 0
        val task = launch {
            verified = prepareCloudSelection(current, preserved, "c1", { now }) {
                assertEquals("c1", it); reads++; entered.complete(Unit); read.await()
            }
        }
        entered.await()
        assertNull(verified)
        read.complete(current); task.join()
        assertEquals(1, reads)
        assertEquals("Fixture model", verified!!.model)
        assertEquals(max.copy(index = 3), verified!!.effort)
        assertEquals(current.capabilities!!.ref, verified!!.capability)
        assertNull(cloudSelectionProblem(current, verified, "c1", now))
        assertEquals(scope.sourceId, preserved.capability!!.scope.sourceId)
    }

    @Test fun reopenedDocumentCannotBorrowMissingStaleOrOtherChatChoices() {
        val reopened = cap.copy(ref = cap.ref.copy(scope = scope.copy(sourceId = "00000000-0000-4000-8000-000000000003")))
        val invalid = listOf(reopened.copy(models = emptyList()), reopened.copy(efforts = listOf(high)),
            reopened.copy(effortsObservedAt = now - 60_000), reopened.copy(modelsObservedAt = now + 5_001)) +
            listOf(scope.copy(threadId = "other"), scope.copy(host = "other"), scope.copy(provider = "local"),
                scope.copy(sourceId = ""), scope.copy(model = "Other model")).map { reopened.copy(ref = reopened.ref.copy(scope = it)) }
        for (changed in invalid) {
            var reads = 0
            fails { prepareCloudSelection(refreshed(reopened), request, "c1", { now }) { reads++; refreshed(changed) } }
            assertEquals(1, reads)
            assertEquals(max, request.effort)
            assertEquals(scope.sourceId, request.capability!!.scope.sourceId)
        }
    }

}
