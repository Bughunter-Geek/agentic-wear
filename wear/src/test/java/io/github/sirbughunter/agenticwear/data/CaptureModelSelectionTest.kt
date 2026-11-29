package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.T3Catalog
import io.github.sirbughunter.agenticwear.model.T3Choice
import io.github.sirbughunter.agenticwear.model.T3Model
import io.github.sirbughunter.agenticwear.model.T3Provider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureModelSelectionTest {
    private val providers = listOf(T3Provider("codex", "Codex", listOf(T3Model("m-1", "M 1", listOf("low", "high"))), emptyList(), "codex"))

    @Test fun `the picker shows only when the bridge says it accepts a capture model`() {
        assertTrue(PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(T3Catalog(providers, null, captureSelection = true)))!!.captureSelection)
        assertFalse(PayloadCodec.t3CatalogFromJson(PayloadCodec.t3CatalogJson(T3Catalog(providers, null)))!!.captureSelection)
    }

    @Test fun `a capture sends only the model fields the bridge accepts`() {
        val json = PayloadCodec.captureSelectionJson(T3Choice("codex", "Codex", "m-1", "M 1", effort = "high",
            threadId = "t3:x", runtimeMode = "full-access", prepare = true))
        assertEquals(setOf("instanceId", "model", "effort"), json.keys().asSequence().toSet())
        assertEquals("high", json.getString("effort"))
    }
}
