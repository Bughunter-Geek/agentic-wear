package io.github.sirbughunter.agenticwear.data

import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeliveryMetricsLedgerTest {
    private val day = LocalDate.of(2026, 11, 28)

    @Test fun correlatedHostReceiptsAreCountedOnceAndBatchesSurviveRestart() {
        val ledger = DeliveryMetricsLedger()
        assertFalse(ledger.observe(DeliveryObservation.HOST, "pre-consent", day))
        assertTrue(ledger.observe(DeliveryObservation.SEND, "private-request", day))
        assertFalse(ledger.observe(DeliveryObservation.SEND, "private-request", day))
        val first = ledger.next(day)!!
        assertTrue(ledger.observe(DeliveryObservation.HOST, "private-request", day))
        assertFalse(ledger.observe(DeliveryObservation.HOST, "private-request", day))
        val restarted = DeliveryMetricsLedger(JSONObject(ledger.state.toString()))
        assertEquals(first.toString(), restarted.next(day)!!.toString())
        assertEquals(setOf("version", "day", "counts", "receipt"), first.keys().asSequence().toSet())
        assertFalse(ledger.state.toString().contains("private-request"))
        restarted.finish(first.getString("receipt"))
        assertEquals(1, restarted.next(day)!!.getJSONObject("counts").getInt("watchHostAccepted"))
    }

    @Test fun independentRepliesDoNotImplyAnOutgoingDeliveryAndExpiredBatchesDisappear() {
        val ledger = DeliveryMetricsLedger()
        assertTrue(ledger.observe(DeliveryObservation.REPLY, "chat/reply", day))
        assertFalse(ledger.observe(DeliveryObservation.REPLY, "chat/reply", day.plusDays(1)))
        val batch = ledger.next(day.plusDays(1))!!
        assertEquals(day.toString(), batch.getString("day"))
        assertEquals(setOf("watchReplyArrived"), batch.getJSONObject("counts").keys().asSequence().toSet())
        assertNull(ledger.next(day.plusDays(2)))
    }
}
