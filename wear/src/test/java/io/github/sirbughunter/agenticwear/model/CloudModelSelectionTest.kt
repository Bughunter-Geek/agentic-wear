package io.github.sirbughunter.agenticwear.model

import io.github.sirbughunter.agenticwear.data.PayloadCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudModelSelectionTest {
    private val info = CloudModelInfo("GPT-6.1 Sol", listOf("GPT-6.1 Sol", "GPT-6 Astra"), 2, "Medium", listOf("Light", "Low", "Medium", "High", "Max"))

    private fun session(extra: JSONObject.() -> Unit) = JSONObject().put("version", 1).put("kind", "sessions.snapshot").put(
        "sessions", JSONArray().put(JSONObject().put("id", "c1").put("title", "Cloud").put("source", "cloud").apply(extra)))

    @Test
    fun `decodes cloud fields and tolerates absence`() {
        val s = PayloadCodec.decodeSessions(session {
            put("cloudModel", "GPT-6.1 Sol"); put("cloudModels", JSONArray(listOf("GPT-6.1 Sol", "GPT-6 Astra")))
            put("cloudEffort", JSONObject().put("index", 2).put("label", "Medium")); put("cloudEfforts", JSONArray(listOf("Light", "", "Medium")))
        }).single()
        assertEquals("GPT-6.1 Sol", s.cloud!!.model)
        assertEquals(2, s.cloud!!.effortIndex)
        assertEquals(listOf("Light", "", "Medium"), s.cloud!!.efforts)
        assertNull(PayloadCodec.decodeSessions(session { }).single().cloud)
        val restored = PayloadCodec.sessionsFromJson(PayloadCodec.sessionsToJson(listOf(s))).single()
        assertEquals(s.cloud, restored.cloud)
    }

    @Test
    fun `picker visibility`() {
        assertEquals(ModelPicker.MAC, modelPickerFor(null, null))
        assertEquals(ModelPicker.NONE, modelPickerFor("dot", info))
        assertEquals(ModelPicker.CLOUD, modelPickerFor("cloud", null))
        assertEquals(ModelPicker.CLOUD, modelPickerFor("cloud", info))
    }

    @Test
    fun `unavailable explicit intent is retained and blocks sending`() {
        val request = CloudSelectionRequest("c1", null, "Unknown", CloudEffortChoice("max", "Max", 4))
        org.junit.Assert.assertNotNull(cloudSelectionProblem(info, request, "c1"))
        assertEquals("Unknown", request.model)
        assertEquals("Max", request.effort!!.label)
    }

    @Test
    fun `missing observation cannot become an empty explicit send`() {
        val request = CloudSelectionRequest("c1", null, "Requested model")
        org.junit.Assert.assertNotNull(cloudSelectionProblem(null, request, "c1"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PayloadCodec.encode(BridgePayload.SubmitTurn("r", "c1", "hi", cloudSelection = request))
        }
    }

    @Test
    fun `payload carries cloud model with spaces and effort index only when set`() {
        val withCloud = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r1", "c1", "hi", "GPT-6 Astra", cloudEffortIndex = 4, cloudModel = true)))
        assertEquals("GPT-6 Astra", withCloud.getString("model"))
        assertEquals(4, withCloud.getInt("cloudEffortIndex"))
        val plain = JSONObject(PayloadCodec.encode(BridgePayload.SubmitTurn("r2", "c1", "hi")))
        assertEquals(false, plain.has("model") || plain.has("cloudEffortIndex"))
    }

    @Test fun `saved review requests browser only while ordinary wire format stays unchanged`() {
        val plain = BridgePayload.SubmitTurn("r", "c1", "hello")
        assertEquals(false, JSONObject(PayloadCodec.encode(plain)).has("browserOnly"))
        assertEquals(true, JSONObject(PayloadCodec.encode(plain.copy(browserOnly = true))).getBoolean("browserOnly"))
    }
}
