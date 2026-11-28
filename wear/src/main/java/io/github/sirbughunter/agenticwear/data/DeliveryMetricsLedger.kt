package io.github.sirbughunter.agenticwear.data

import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

internal enum class DeliveryObservation(val wire: String) {
    SEND("watchSendAttempt"), HOST("watchHostAccepted"), REPLY("watchReplyArrived"),
}

/** Local-only deduplication. Only day, aggregate counts and an independent batch receipt leave this ledger. */
internal class DeliveryMetricsLedger(val state: JSONObject = JSONObject()) {
    private val days = state.optJSONObject("days") ?: JSONObject().also { state.put("days", it) }

    private fun prune(today: LocalDate) {
        val current = today.toString()
        if (state.optString("pruned") == current) return
        val valid = setOf(current, today.minusDays(1).toString())
        days.keys().asSequence().filter { it !in valid }.toList().forEach(days::remove)
        if (state.optJSONObject("batch")?.optString("day") !in valid) state.remove("batch")
        state.put("pruned", current)
    }

    fun observe(kind: DeliveryObservation, identity: String, today: LocalDate): Boolean {
        prune(today)
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
        val key = kind.name + token
        val priorDays = days.keys().asSequence().map { days.getJSONObject(it).getJSONObject("seen") }.toList()
        if (priorDays.any { it.has(key) }) return false
        if (kind == DeliveryObservation.HOST && priorDays.none { it.has(DeliveryObservation.SEND.name + token) }) return false
        val day = today.toString()
        val bucket = days.optJSONObject(day) ?: JSONObject().put("seen", JSONObject()).put("counts", JSONObject()).also { days.put(day, it) }
        val seen = bucket.getJSONObject("seen")
        if (seen.length() >= 512) return false
        seen.put(key, true)
        val counts = bucket.getJSONObject("counts")
        counts.put(kind.wire, counts.optInt(kind.wire) + 1)
        return true
    }

    fun next(today: LocalDate): JSONObject? {
        prune(today)
        state.optJSONObject("batch")?.let { return it }
        for (day in days.keys().asSequence().sorted()) {
            val bucket = days.getJSONObject(day)
            val counts = bucket.getJSONObject("counts")
            if (counts.length() == 0) continue
            val batch = JSONObject().put("version", 1).put("day", day)
                .put("receipt", UUID.randomUUID().toString()).put("counts", counts)
            bucket.put("counts", JSONObject())
            state.put("batch", batch)
            return batch
        }
        return null
    }

    fun finish(receipt: String) {
        if (state.optJSONObject("batch")?.optString("receipt") == receipt) state.remove("batch")
    }

}
