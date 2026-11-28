package io.github.sirbughunter.agenticwear.live

import org.junit.Assert.*
import org.junit.Test

class VoiceTraceWindowTest {
    @Test fun nativeCloudDiagnosticsAreEnabledWithoutClaimingCompanionOrChangingLocalCalls() {
        val local = VoiceAudioDiagnostics()
        assertNull(local.configure(false, false))
        assertNull(local.observe("listening", false, .5f, .5f))
        val native = VoiceAudioDiagnostics()
        assertEquals(2, native.configure(false, true)!!.count)
        assertNull(native.configure(false, true))
        val input = native.observe("listening", true, .1f, .5f)!!
        assertEquals(VoiceTraceStage.VOICE_INPUT_DIAG, input.stage)
        assertEquals("OVERLAP", input.state)
        assertEquals(20, input.count)
        assertEquals(1, VoiceAudioDiagnostics().configure(true, false)!!.count)
    }
    @Test fun diagnosticVolumeIsBoundedAndOutputDeltasDoNotFloodTheTrace() {
        val d = VoiceAudioDiagnostics(); d.configure(false, true)
        assertEquals("STARTED", d.observe("speaking", false, 0f, 1f)!!.state)
        repeat(100) { assertNull(d.observe("speaking", true, 0f, 1f)) }
        assertEquals("STOPPED", d.observe("ready", true, 0f, 0f)!!.state)
        repeat(12) { assertNotNull(d.observe("listening", false, 0f, 0f)) }
        assertNull(d.observe("listening", false, 0f, 0f))
        repeat(5) {
            assertNotNull(d.observe("speaking", false, 0f, 1f))
            assertNotNull(d.observe("ready", true, 0f, 0f))
        }
        assertNull(d.observe("speaking", false, 0f, 1f))
        assertNull(d.observe("ready", true, 0f, 0f))
        val w = VoiceTraceWindow({ 0L }, "call", "thread")
        assertEquals("STARTED", w.event(VoiceTraceStage.VOICE_OUTPUT_DIAG, "STARTED")!!["state"])
        assertEquals("STOPPED", w.event(VoiceTraceStage.VOICE_OUTPUT_DIAG, "STOPPED")!!["state"])
    }
    @Test fun voiceDiagnosticUsesOnlyBoundedCoarseActivityBuckets() {
        assertEquals(0, voiceDiagnosticBuckets(0f, 0f))
        assertEquals(17, voiceDiagnosticBuckets(.01f, .01f))
        assertEquals(136, voiceDiagnosticBuckets(1f, 1f))
        assertEquals(0, voiceDiagnosticBuckets(Float.NaN, Float.POSITIVE_INFINITY))
        val window = VoiceTraceWindow({ 5L }, "call", "task")
        val event = window.event(VoiceTraceStage.VOICE_INPUT_DIAG, "OVERLAP", count = 17, atEpochMs = 1000L)!!
        assertEquals(setOf("stage", "elapsedMs", "callHash", "threadHash", "state", "count", "atEpochMs"), event.keys)
        assertEquals("OVERLAP", event["state"])
    }
    @Test fun hashesIdentifiersAndRejectsArbitraryState() {
        val event = VoiceTraceWindow({ 10L }, "private-call", "private-task")
            .event(VoiceTraceStage.OFFER_READY, "secret transcript / credential", 3)!!
        assertEquals(setOf("stage", "elapsedMs", "callHash", "threadHash", "count"), event.keys)
        assertEquals(12, (event["callHash"] as String).length)
        assertFalse(event.toString().contains("private")); assertFalse(event.toString().contains("secret"))
    }
    @Test fun retainsTenMinuteDisconnectAndEndAfterStartupBudget() {
        var now = 0L
        val window = VoiceTraceWindow({ now }, "call", "task")
        repeat(100) { now += 1; window.event(VoiceTraceStage.ICE_STATE, "NEW") }
        now = 600_000
        window.event(VoiceTraceStage.PEER_STATE, "DISCONNECTED")
        now = 610_000
        window.event(VoiceTraceStage.END, "MEDIA_DISCONNECTED", durationMs = 600_000, atEpochMs = 1_792_000_000_000)
        assertEquals(80, window.events().size)
        assertEquals(listOf("PEER_STATE", "END"), window.events().takeLast(2).map { it["stage"] })
        assertEquals(610_000L, window.events().last()["elapsedMs"])
        assertEquals("MEDIA_DISCONNECTED", window.events().last()["state"])
        assertEquals(600_000L, window.events().last()["durationMs"])
        assertEquals(1_792_000_000_000L, window.events().last()["atEpochMs"])
        now = 7_200_001
        assertNull(window.event(VoiceTraceStage.END))
    }
    @Test fun preservesOrderTimingAndSafeCandidateCount() {
        var now = 100L
        val window = VoiceTraceWindow({ now }, "call", "task")
        val first = window.event(VoiceTraceStage.OFFER_BEGIN)!!; now = 450
        val last = window.event(VoiceTraceStage.OFFER_NO_CANDIDATE, count = 0)!!
        assertEquals(first["callHash"], last["callHash"]); assertEquals(350L, last["elapsedMs"])
        assertEquals(0, last["count"])
    }
    @Test fun recordsNetworkLabelsForTheBridgeTraceOnly() {
        val window = VoiceTraceWindow({ 5L }, "call", "task")
        window.event(VoiceTraceStage.NETWORK_REQUEST, "BLUETOOTH")
        window.event(VoiceTraceStage.NETWORK_READY, "WIFI")
        window.event(VoiceTraceStage.NETWORK_READY, "BLUETOOTH_TIMEOUT")
        window.event(VoiceTraceStage.NETWORK_READY, "wlan0 192.168.1.4")
        val events = window.events()
        assertEquals(listOf("BLUETOOTH", "WIFI", "BLUETOOTH_TIMEOUT", null), events.map { it["state"] })
        assertTrue(events.all { it.keys.all { key -> key in setOf("stage", "elapsedMs", "callHash", "threadHash", "state", "count") } })
    }
}
