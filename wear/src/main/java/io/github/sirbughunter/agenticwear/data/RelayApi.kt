package io.github.sirbughunter.agenticwear.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

data class PairingResult(
    val pairId: String,
    val watchCredential: String,
    val bridgePublicKey: String,
)

class RelayApi internal constructor(private val newRoute: () -> RelayNetworkRoute) {
    constructor() : this({ DefaultRelayNetworkRoute() })
    constructor(context: Context) : this({ WatchRelayNetworkRoute(context.applicationContext) })

    /** Retain recovery across send + inbox polls; cancellation always releases this lease. */
    internal suspend fun <T> withNetworkSession(block: suspend () -> T): T {
        if (currentCoroutineContext()[NetworkSession]?.owner === this) return block()
        val session = NetworkSession(this, newRoute())
        return try { withContext(session) { block() } } finally { session.route.close() }
    }

    /** Retry only within this explicit signaling session; never bind the process. */
    internal suspend fun recoverNetworkSession() {
        val session = currentCoroutineContext()[NetworkSession]?.takeIf { it.owner === this }
            ?: error("Relay network session is unavailable")
        session.recovery.withLock { session.route.recover() }
    }

    private class NetworkSession(val owner: RelayApi, val route: RelayNetworkRoute) :
        AbstractCoroutineContextElement(Key) {
        val recovery = Mutex()
        companion object Key : CoroutineContext.Key<NetworkSession>
    }
    suspend fun completePairing(
        relayUrl: String,
        authenticator: PairingAuthenticator,
        watchPublicKey: String,
        fcmInstallationId: String?,
    ): PairingResult {
        val normalizedUrl = RelayUrlPolicy.normalize(relayUrl)
        val pairingBody = JSONObject()
            .put("pairId", authenticator.pairId)
            .put("watchPublicKey", watchPublicKey)
        fcmInstallationId?.let { pairingBody.put("fcmInstallationId", it) }
        val response = request(
            op = RelayOp.PAIRING,
            url = "$normalizedUrl/v1/pair/complete",
            method = "POST",
            body = pairingBody.toString(),
        )
        val returnedPairId = response.getString("pairId")
        require(returnedPairId == authenticator.pairId) { "Relay returned a different pairing identifier" }
        val watchCredential = response.getString("watchCredential")
        val bridgePublicKey = response.getString("bridgePublicKey")
        val watchProof = authenticator.createProof("watch", bridgePublicKey, watchPublicKey)
        request(
            op = RelayOp.PAIRING,
            url = "$normalizedUrl/v1/pairs/${encodePath(returnedPairId)}/confirm-watch",
            method = "POST",
            bearer = watchCredential,
            body = JSONObject().put("watchProof", watchProof).toString(),
        )
        val deadline = System.currentTimeMillis() + PAIR_CONFIRMATION_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val status = request(
                op = RelayOp.PAIRING,
                url = "$normalizedUrl/v1/pairs/${encodePath(returnedPairId)}/watch-status",
                method = "GET",
                bearer = watchCredential,
            )
            val bridgeProof = status.optString("bridgeProof").takeIf(String::isNotBlank)
            if (status.optBoolean("paired") && bridgeProof != null) {
                require(authenticator.verifyProof("bridge", bridgePublicKey, watchPublicKey, bridgeProof)) {
                    "Pairing authentication failed: the relay presented an invalid bridge proof"
                }
                return PairingResult(returnedPairId, watchCredential, bridgePublicKey)
            }
            delay(400)
        }
        error("Timed out waiting for the bridge to authenticate pairing")
    }

    suspend fun sendToBridge(pairing: Pairing, envelope: JSONObject) {
        request(
            op = RelayOp.SEND_TO_BRIDGE,
            url = "${pairing.relayUrl}/v1/pairs/${encodePath(pairing.pairId)}/to-bridge",
            method = "POST",
            bearer = pairing.watchCredential,
            body = envelope.toString(),
            retryTransientFailures = true,
        )
    }

    suspend fun fetchInbox(pairing: Pairing, onExplicitlyEmpty: () -> Unit = {}): List<JSONObject> = request(
        op = RelayOp.FETCH_INBOX,
        url = "${pairing.relayUrl}/v1/pairs/${encodePath(pairing.pairId)}/inbox",
        method = "GET",
        bearer = pairing.watchCredential,
        retryTransientFailures = true,
    ).optJSONArray("messages").also { if (it?.length() == 0) onExplicitlyEmpty() }.toObjectList()

    suspend fun acknowledge(pairing: Pairing, messageIds: List<String>) {
        if (messageIds.isEmpty()) return
        request(
            op = RelayOp.ACKNOWLEDGE,
            url = "${pairing.relayUrl}/v1/pairs/${encodePath(pairing.pairId)}/ack",
            method = "POST",
            bearer = pairing.watchCredential,
            body = JSONObject().put("messageIds", JSONArray(messageIds.take(50))).toString(),
            retryTransientFailures = true,
        )
    }

    suspend fun updateFcmRegistration(pairing: Pairing, installationId: String) {
        request(
            op = RelayOp.FCM_REGISTRATION,
            url = "${pairing.relayUrl}/v1/pairs/${encodePath(pairing.pairId)}/registration",
            method = "PUT",
            bearer = pairing.watchCredential,
            body = JSONObject().put("fcmInstallationId", installationId).toString(),
            retryTransientFailures = true,
        )
    }

    private suspend fun request(
        op: String,
        url: String,
        method: String,
        bearer: String? = null,
        body: String? = null,
        retryTransientFailures: Boolean = false,
    ): JSONObject {
        val session = currentCoroutineContext()[NetworkSession]?.takeIf { it.owner === this }
        val route = session?.route ?: newRoute()
        try {
            var retryIndex = 0
            while (true) {
                try {
                    return requestOnce(route, url, method, bearer, body)
                } catch (error: RelayException) {
                    // Every failed attempt is recorded, metadata only; HTTP errors are never retried here.
                    RelayFailureLog.record(op, error.status, "RelayException", System.currentTimeMillis())
                    throw error
                } catch (error: IOException) {
                    RelayFailureLog.record(op, 0, error.javaClass.simpleName, System.currentTimeMillis())
                    val retryDelayMillis = if (retryTransientFailures) {
                        relayRetryDelayMillis(error, retryIndex)
                    } else {
                        null
                    }
                    if (retryDelayMillis == null) {
                        if (!retryTransientFailures) throw error
                        throw IOException(
                            "The Watch could not reach the relay after retrying. Check the Watch connection and try again.",
                            error,
                        )
                    }
                    retryIndex += 1
                    if (session == null) route.recover() else session.recovery.withLock { route.recover() }
                    delay(retryDelayMillis)
                }
            }
        } finally { if (session == null) route.close() }
    }

    private suspend fun requestOnce(
        route: RelayNetworkRoute,
        url: String,
        method: String,
        bearer: String?,
        body: String?,
    ): JSONObject = withRelayConnection({ route.open(URL(url)) }) { connection ->
        connection.requestMethod = method
        connection.connectTimeout = 8_000
        connection.readTimeout = 20_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "OpenAI File Downloader, XaiImageApiFetch/1.0")
        bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        body?.let { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_REQUEST_BYTES) { "Request is too large" }
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(bytes) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.let { BufferedInputStream(it).use(::readBounded) }
            ?: ByteArray(0)
        require(bytes.size <= MAX_RESPONSE_BYTES) { "Relay response is too large" }
        val text = String(bytes, Charsets.UTF_8)
        if (status !in 200..299) {
            val detail = runCatching { JSONObject(text).optString("error") }.getOrNull()
            throw RelayException(status, detail?.takeIf(String::isNotBlank) ?: "Relay request failed")
        }
        if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun encodePath(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
        .replace("+", "%20")

    private fun JSONArray?.toObjectList(): List<JSONObject> = buildList {
        val array = this@toObjectList ?: return@buildList
        for (index in 0 until minOf(array.length(), 50)) array.optJSONObject(index)?.let(::add)
    }

    private fun readBounded(input: BufferedInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1_024)
        while (output.size() <= MAX_RESPONSE_BYTES) {
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_RESPONSE_BYTES + 1 - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        private const val MAX_REQUEST_BYTES = 2_500_000
        private const val MAX_RESPONSE_BYTES = 768 * 1_024
        private const val PAIR_CONFIRMATION_TIMEOUT_MS = 30_000L
    }
}

/** The fixed operation names recorded in [RelayFailureLog] and accepted by the bridge's `relay.failures` schema. */
internal object RelayOp {
    const val PAIRING = "pairing"
    const val SEND_TO_BRIDGE = "sendToBridge"
    const val FETCH_INBOX = "fetchInbox"
    const val ACKNOWLEDGE = "acknowledge"
    const val FCM_REGISTRATION = "fcmRegistration"
}

internal fun relayRetryDelayMillis(error: Throwable, retryIndex: Int): Long? {
    if (error !is IOException || retryIndex < 0) return null
    return RELAY_RETRY_DELAYS_MILLIS.getOrNull(retryIndex)
}

private val RELAY_RETRY_DELAYS_MILLIS = longArrayOf(250L, 750L)

class RelayException(val status: Int, message: String) : Exception(message)
