package io.github.sirbughunter.agenticwear.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.CoroutineWorker
import androidx.work.workDataOf
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal object WatchDeliveryMetrics {
    private const val NAME = "watch-delivery-metrics"
    private const val CONSENT = "consent"
    private const val LEDGER = "ledger"
    private var cached: DeliveryMetricsLedger? = null

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun today() = LocalDate.now(ZoneOffset.UTC)
    private fun ledger(context: Context) = cached ?: DeliveryMetricsLedger(
        runCatching { JSONObject(prefs(context).getString(LEDGER, "{}") ?: "{}") }.getOrDefault(JSONObject())
    ).also { cached = it }

    fun enabled(context: Context) = prefs(context).contains(CONSENT)

    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled == enabled(context)) return
        cached = null
        val edit = prefs(context).edit().clear()
        if (enabled) edit.putString(CONSENT, UUID.randomUUID().toString())
        edit.apply()
        if (enabled) scheduleIfEnabled(context) else WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }

    @Synchronized fun scheduleIfEnabled(context: Context) {
        val consent = prefs(context).getString(CONSENT, null) ?: return
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true).build()
        val work = PeriodicWorkRequestBuilder<DeliveryMetricsWorker>(6, TimeUnit.HOURS)
            .setInitialDelay(30, TimeUnit.MINUTES).setConstraints(constraints)
            .setInputData(workDataOf(CONSENT to consent)).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, work)
    }

    @Synchronized fun observe(context: Context, kind: DeliveryObservation, identity: String) {
        if (!enabled(context)) return
        val ledger = ledger(context)
        if (ledger.observe(kind, identity, today())) prefs(context).edit().putString(LEDGER, ledger.state.toString()).apply()
    }

    fun consentMatches(context: Context, consent: String) = prefs(context).getString(CONSENT, null) == consent

    @Synchronized fun next(context: Context, consent: String): JSONObject? {
        if (!consentMatches(context, consent)) return null
        val ledger = ledger(context)
        val batch = ledger.next(today())
        // A timeout or process death must retry precisely the bytes already handed to the network.
        if (!prefs(context).edit().putString(LEDGER, ledger.state.toString()).commit()) throw IOException("Metrics storage unavailable")
        return batch
    }

    @Synchronized fun finish(context: Context, consent: String, receipt: String) {
        if (!consentMatches(context, consent)) return
        val ledger = ledger(context)
        ledger.finish(receipt)
        prefs(context).edit().putString(LEDGER, ledger.state.toString()).apply()
    }
}

class DeliveryMetricsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val consent = inputData.getString("consent") ?: return Result.success()
        val context = applicationContext
        try {
            repeat(3) {
                val batch = WatchDeliveryMetrics.next(context, consent) ?: return Result.success()
                val bytes = batch.toString().toByteArray(Charsets.UTF_8)
                val status = withRelayConnection(
                    open = { URL("https://agentic-wear-metrics.cleanuxlabs.workers.dev/v1/reports").openConnection() as HttpURLConnection },
                    request = { connection ->
                        connection.requestMethod = "POST"
                        connection.instanceFollowRedirects = false
                        connection.useCaches = false
                        connection.connectTimeout = 8_000
                        connection.readTimeout = 8_000
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.setRequestProperty("User-Agent", "OpenAI File Downloader, XaiImageApiFetch/1.0")
                        connection.setFixedLengthStreamingMode(bytes.size)
                        if (isStopped || !WatchDeliveryMetrics.consentMatches(context, consent)) return@withRelayConnection 0
                        connection.outputStream.use { it.write(bytes) }
                        connection.responseCode
                    },
                )
                when (status) {
                    0 -> return Result.success()
                    200, 201, 400, 409, 413, 415 -> WatchDeliveryMetrics.finish(context, consent, batch.getString("receipt"))
                    else -> return Result.retry()
                }
            }
        } catch (_: IOException) {
            return Result.retry()
        }
        return Result.success()
    }
}
